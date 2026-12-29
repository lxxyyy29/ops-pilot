import { Alert, Button, Input, InputNumber } from 'antd';
import { Database, KeyRound, RefreshCw, Trash2 } from 'lucide-react';
import { useEffect, useState } from 'react';
import {
  clearLlmApiKey,
  getLlmSettings,
  getStandaloneStatus,
  isDesktopApp,
  saveLlmSettings,
  type LlmSettingsView,
  type StandaloneStatus,
} from '../api/desktopBridge';
import { getAuthToken } from '../api/opspilotApi';

interface ImportTableReport {
  tableName: string;
  sourceRows: number;
  targetRows: number;
  mappedColumns: number;
  sampledJsonCells: number;
  matched: boolean;
}

interface ImportResult {
  ok: boolean;
  rolledBack: boolean;
  stagedForRestart: boolean;
  totalSourceRows: number;
  totalTargetRows: number;
  message: string;
  tables: ImportTableReport[];
}

interface StandaloneSettingsSectionProps {
  apiBaseUrl: string;
  isAdmin: boolean;
  onShowToast?: (msg: string) => void;
  onRestartStandalone?: () => Promise<void>;
}

export function StandaloneSettingsSection({
  apiBaseUrl,
  isAdmin,
  onShowToast,
  onRestartStandalone,
}: StandaloneSettingsSectionProps) {
  const [status, setStatus] = useState<StandaloneStatus | null>(null);
  const [llm, setLlm] = useState<LlmSettingsView | null>(null);
  const [baseUrl, setBaseUrl] = useState('https://api.deepseek.com/v1');
  const [model, setModel] = useState('deepseek-chat');
  const [apiKeyInput, setApiKeyInput] = useState('');
  const [saving, setSaving] = useState(false);
  const [restarting, setRestarting] = useState(false);

  const [importOpen, setImportOpen] = useState(false);
  const [myHost, setMyHost] = useState('127.0.0.1');
  const [myPort, setMyPort] = useState<number>(13306);
  const [myDb, setMyDb] = useState('opspilot');
  const [myUser, setMyUser] = useState('root');
  const [myPass, setMyPass] = useState('');
  const [importing, setImporting] = useState(false);
  const [importRes, setImportRes] = useState<ImportResult | null>(null);

  useEffect(() => {
    if (!isDesktopApp()) return;
    getStandaloneStatus().then((st) => setStatus(st));
    getLlmSettings().then((cfg) => {
      if (!cfg) return;
      setLlm(cfg);
      setBaseUrl(cfg.baseUrl);
      setModel(cfg.model);
    });
  }, []);

  if (!isDesktopApp() || (!status?.available && !llm?.supported)) {
    return null;
  }

  const handleSaveLlm = async () => {
    setSaving(true);
    try {
      const next = await saveLlmSettings({
        apiKey: apiKeyInput.trim() || undefined,
        baseUrl: baseUrl.trim(),
        model: model.trim(),
      });
      setLlm(next);
      setApiKeyInput('');
      onShowToast?.('已加密保存到本机 secrets.dat；点击「重启本地服务生效」后生效。');
    } catch (err) {
      onShowToast?.(err instanceof Error ? err.message : '保存 AI 设置失败');
    } finally {
      setSaving(false);
    }
  };

  const handleClearKey = async () => {
    setSaving(true);
    try {
      const next = await clearLlmApiKey();
      setLlm(next);
      setApiKeyInput('');
      onShowToast?.('已清除本机保存的 AI Key，排查将恢复规则兜底。');
    } catch (err) {
      onShowToast?.(err instanceof Error ? err.message : '清除 AI Key 失败');
    } finally {
      setSaving(false);
    }
  };

  const handleRestart = async () => {
    if (!onRestartStandalone) return;
    setRestarting(true);
    try {
      await onRestartStandalone();
      const st = await getStandaloneStatus();
      setStatus(st);
    } finally {
      setRestarting(false);
    }
  };

  const handleImportMysql = async () => {
    const token = getAuthToken();
    if (!token) {
      onShowToast?.('请先使用管理员账号登录本地服务后再导入。');
      return;
    }
    setImporting(true);
    setImportRes(null);
    try {
      const target = `${(apiBaseUrl || status?.baseUrl || '').replace(/\/+$/, '')}/api/standalone/import-mysql`;
      const resp = await fetch(target, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${token}`,
        },
        body: JSON.stringify({
          host: myHost.trim(),
          port: myPort,
          database: myDb.trim(),
          username: myUser.trim(),
          password: myPass,
          sampleSize: 20,
        }),
      });
      setMyPass('');
      const json = (await resp.json()) as { code: number; message: string; data?: ImportResult };
      if (!resp.ok || json.code !== 0 || !json.data) {
        onShowToast?.(json.message || 'MySQL 导入失败');
        return;
      }
      setImportRes(json.data);
      onShowToast?.(json.data.ok ? '12 表核对通过，重启本地服务即可切换。' : '核对未通过，已自动回滚。');
    } catch (err) {
      setMyPass('');
      onShowToast?.(err instanceof Error ? err.message : '导入请求异常');
    } finally {
      setImporting(false);
    }
  };

  return (
    <div className="ops-settings-block" data-testid="standalone-settings-section">
      <div className="ops-settings-title">
        <KeyRound size={14} className="text-volt shrink-0" aria-hidden="true" />
        <span>AI 模型设置（本地加密）</span>
      </div>
      <p className="ops-settings-desc">
        {llm?.keyHint || '未配置，排查时将自动用规则兜底'}。密钥只用 Windows DPAPI 加密存放在本机 <code>secrets.dat</code>，仅注入后端进程内存，不写明文、不进日志。
      </p>

      <div className="flex flex-col gap-2">
        <Input
          size="small"
          aria-label="AI 接口地址"
          value={baseUrl}
          onChange={(e) => setBaseUrl(e.target.value)}
          placeholder="https://api.deepseek.com/v1"
        />
        <div className="flex gap-2">
          <Input
            size="small"
            aria-label="模型名称"
            value={model}
            onChange={(e) => setModel(e.target.value)}
            placeholder="deepseek-chat"
          />
          <Input.Password
            size="small"
            aria-label="AI API Key"
            value={apiKeyInput}
            onChange={(e) => setApiKeyInput(e.target.value)}
            placeholder={llm?.configured ? '留空表示不修改现有 Key' : '填入 AI API Key'}
            autoComplete="off"
          />
        </div>
        <div className="flex items-center justify-end gap-2 flex-wrap">
          {llm?.configured && (
            <Button size="small" icon={<Trash2 size={12} />} loading={saving} onClick={() => void handleClearKey()}>
              清除 Key
            </Button>
          )}
          <Button size="small" type="primary" loading={saving} onClick={() => void handleSaveLlm()}>
            加密保存
          </Button>
          {onRestartStandalone && (
            <Button size="small" icon={<RefreshCw size={12} />} loading={restarting} onClick={() => void handleRestart()}>
              重启本地服务生效
            </Button>
          )}
        </div>
      </div>

      {status && (
        <div className="ops-settings-snippet mt-2">
          <div className="min-w-0 flex-1 flex flex-col gap-0.5">
            <div className="text-[12px] text-ink-2 font-medium">本机数据与日志目录（卸载不删数据）</div>
            <div className="ops-mono text-[11px] text-ink-3 truncate" title={status.dataDir}>
              数据：{status.dataDir}
            </div>
            <div className="ops-mono text-[11px] text-ink-3 truncate" title={status.logFile}>
              日志：{status.logFile}
            </div>
            <div className="text-[11px] text-ink-3">
              {status.uninstallNote} 桌面版仅在软件运行期间自动巡检；如需 7×24 无人值守巡检请使用 Docker 服务器版。
            </div>
          </div>
        </div>
      )}

      {isAdmin && (
        <div className="mt-2">
          <Button size="small" icon={<Database size={12} />} onClick={() => setImportOpen((v) => !v)}>
            {importOpen ? '收起 MySQL 数据导入' : '从已有 MySQL 导入（可选）'}
          </Button>
          {importOpen && (
            <div className="flex flex-col gap-2 mt-2 p-2.5 rounded-lg border border-line bg-surface-2">
              <div className="text-[11px] text-ink-3">
                源库只读不动，按列名导入全部 12 张表并核对行数与抽样 JSON 哈希；失败自动删除临时文件回滚，密码不落盘。
              </div>
              <div className="grid grid-cols-3 gap-2">
                <Input size="small" value={myHost} onChange={(e) => setMyHost(e.target.value)} placeholder="主机 127.0.0.1" />
                <InputNumber size="small" className="w-full" min={1} max={65535} value={myPort} onChange={(v) => setMyPort(v || 13306)} />
                <Input size="small" value={myDb} onChange={(e) => setMyDb(e.target.value)} placeholder="opspilot" />
              </div>
              <div className="grid grid-cols-2 gap-2">
                <Input size="small" value={myUser} onChange={(e) => setMyUser(e.target.value)} placeholder="用户名" />
                <Input.Password size="small" value={myPass} onChange={(e) => setMyPass(e.target.value)} placeholder="密码（不保存）" autoComplete="off" />
              </div>
              <div className="flex justify-end">
                <Button size="small" type="primary" loading={importing} onClick={() => void handleImportMysql()}>
                  只读导入并核对
                </Button>
              </div>
              {importRes && (
                <Alert
                  type={importRes.ok ? 'success' : 'warning'}
                  showIcon
                  message={`${importRes.message}（源 ${importRes.totalSourceRows} 行 / 目标 ${importRes.totalTargetRows} 行）`}
                />
              )}
            </div>
          )}
        </div>
      )}
    </div>
  );
}
