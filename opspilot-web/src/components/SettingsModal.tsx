import { Alert, Button, Input, Modal } from 'antd';
import { CheckCircle2, Globe, Server } from 'lucide-react';
import { useEffect, useState } from 'react';
import { checkBackendHealth, getApiBaseUrl, setApiBaseUrl } from '../api/opspilotApi';

interface SettingsModalProps {
  open: boolean;
  onCancel: () => void;
  onSaved: (baseUrl: string, online: boolean) => void;
}

export function SettingsModal({ open, onCancel, onSaved }: SettingsModalProps) {
  const [baseUrl, setBaseUrl] = useState('');
  const [testing, setTesting] = useState(false);
  const [status, setStatus] = useState<{ ok: boolean; msg: string } | null>(null);

  useEffect(() => {
    if (open) {
      setBaseUrl(getApiBaseUrl());
      setStatus(null);
    }
  }, [open]);

  const handleTest = async () => {
    setTesting(true);
    setStatus(null);
    const prev = getApiBaseUrl();
    setApiBaseUrl(baseUrl);
    try {
      const ok = await checkBackendHealth();
      setStatus({
        ok,
        msg: ok ? '健康检查通过（/actuator/health = UP）' : '无法连通目标后端，请检查地址或跨域配置',
      });
    } finally {
      setApiBaseUrl(prev);
      setTesting(false);
    }
  };

  const handleSave = async () => {
    setTesting(true);
    setApiBaseUrl(baseUrl);
    try {
      const ok = await checkBackendHealth();
      onSaved(getApiBaseUrl(), ok);
    } finally {
      setTesting(false);
    }
  };

  return (
    <Modal
      open={open}
      onCancel={onCancel}
      footer={null}
      width={440}
      destroyOnClose
      title={
        <div className="flex items-center gap-2 text-ink-1">
          <Server size={16} className="text-volt" aria-hidden="true" />
          <span className="ops-display tracking-[0.02em]">后端连接设置</span>
        </div>
      }
    >
      <p className="text-[13px] leading-relaxed text-ink-3 mb-3">
        留空时默认使用同源反代（Web / Nginx 推荐）；桌面端或跨机联调可填入完整后端地址。
      </p>

      <div className="flex flex-col gap-3">
        <div>
          <label className="block text-[12px] text-ink-3 mb-1" htmlFor="opspilot-api-base">
            API Base URL
          </label>
          <Input
            id="opspilot-api-base"
            prefix={<Globe size={14} className="text-ink-3" aria-hidden="true" />}
            value={baseUrl}
            onChange={(e) => setBaseUrl(e.target.value)}
            placeholder="例如：http://127.0.0.1:8080 或 https://ops.example.com"
          />
        </div>

        <div className="flex flex-wrap gap-2">
          <Button size="small" onClick={() => setBaseUrl('')}>同源反代</Button>
          <Button size="small" onClick={() => setBaseUrl('http://127.0.0.1:8080')}>本地 :8080</Button>
        </div>

        {status && (
          <Alert
            type={status.ok ? 'success' : 'warning'}
            showIcon
            icon={status.ok ? <CheckCircle2 size={14} /> : undefined}
            message={status.msg}
          />
        )}

        <div className="flex items-center justify-end gap-2 mt-1">
          <Button onClick={handleTest} loading={testing}>测试连通性</Button>
          <Button type="primary" onClick={handleSave} loading={testing}>保存并检测</Button>
        </div>
      </div>
    </Modal>
  );
}
