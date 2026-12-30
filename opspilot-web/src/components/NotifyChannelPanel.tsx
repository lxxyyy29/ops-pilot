import { Alert, Button, Checkbox, Input, Popconfirm, Select, Switch, Table } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { Bell, Copy, Plus, RefreshCw, Send, ShieldCheck, Trash2 } from 'lucide-react';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { getApiBaseUrl, liveApi, type AuthUser } from '../api/opspilotApi';
import type {
  NotifyChannelTypeInfo,
  NotifyChannelView,
  NotifyDeliveryRecord,
} from '../types/opspilot';
import { DashboardEmptyState } from './UiStates';

const ALL_EVENTS = [
  { value: 'TICKET_CREATED', label: '发现新故障建单' },
  { value: 'RCA_READY', label: '排查结论出炉' },
  { value: 'PENDING_APPROVAL', label: '高危操作等你确认' },
  { value: 'EXECUTION_RESULT', label: '修复与复查结果' },
  { value: 'MANUAL_REQUIRED', label: '需要人工处理' },
];

const EVENT_LABELS: Record<string, string> = Object.fromEntries(
  ALL_EVENTS.map((e) => [e.value, e.label]),
);

const DEMO_TYPES: NotifyChannelTypeInfo[] = [
  {
    type: 'feishu',
    displayName: '飞书',
    supportsInteractiveApproval: true,
    supportsWebhookSecret: true,
    capabilityHint: '只填群机器人地址就能收卡片提醒；高级选项填校验密钥和审批人名单后可在飞书内直接审批。',
  },
  {
    type: 'dingtalk',
    displayName: '钉钉',
    supportsInteractiveApproval: false,
    supportsWebhookSecret: true,
    capabilityHint: '支持加签提醒卡片并跳转控制台查看；自定义群机器人暂不支持群内直接审批。',
  },
  {
    type: 'wecom',
    displayName: '企业微信',
    supportsInteractiveApproval: false,
    supportsWebhookSecret: false,
    capabilityHint: '只需填群机器人地址即可收到故障提醒并点击跳转查看。',
  },
  {
    type: 'slack',
    displayName: 'Slack',
    supportsInteractiveApproval: true,
    supportsWebhookSecret: false,
    capabilityHint: '填通知地址即可收提醒；如需卡片内审批，请展开高级设置填写密钥和审批人名单。',
  },
  {
    type: 'webhook',
    displayName: '自定义通知地址',
    supportsInteractiveApproval: true,
    supportsWebhookSecret: true,
    capabilityHint: '向你的接口发送签名 JSON 通知；配回调密钥和审批人名单后可接收审批结果。',
  },
];

const DEMO_CHANNELS: NotifyChannelView[] = [
  {
    id: 1,
    channelName: '核心值班飞书群 (演示)',
    channelType: 'feishu',
    webhookUrlMasked: 'https://open.feishu.cn/****demo',
    hasWebhookSecret: true,
    hasCallbackSecret: true,
    interactiveEnabled: true,
    enabled: true,
    subscribedEvents: ['RCA_READY', 'PENDING_APPROVAL', 'MANUAL_REQUIRED'],
    projectKey: null,
    approverAllowlist: 'ou_sre_alice,ou_sre_bob',
    callbackPath: '/api/notify/callbacks/feishu/1',
    successCount: 18,
    failedCount: 0,
    createTime: '2026-12-20T16:00:00',
    updateTime: '2026-12-20T16:00:00',
  },
];

interface NotifyChannelPanelProps {
  mode: 'demo' | 'live';
  authUser: AuthUser | null;
}

export function NotifyChannelPanel({ mode, authUser }: NotifyChannelPanelProps) {
  const isAdmin = mode === 'demo' || authUser?.role === 'ADMIN';
  const [types, setTypes] = useState<NotifyChannelTypeInfo[]>(mode === 'demo' ? DEMO_TYPES : []);
  const [channels, setChannels] = useState<NotifyChannelView[]>(mode === 'demo' ? DEMO_CHANNELS : []);
  const [deliveries, setDeliveries] = useState<NotifyDeliveryRecord[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const [channelName, setChannelName] = useState('');
  const [channelType, setChannelType] = useState('feishu');
  const [webhookUrl, setWebhookUrl] = useState('');
  const [webhookSecret, setWebhookSecret] = useState('');
  const [callbackSecret, setCallbackSecret] = useState('');
  const [interactiveEnabled, setInteractiveEnabled] = useState(false);
  const [projectKey, setProjectKey] = useState('');
  const [approverAllowlist, setApproverAllowlist] = useState('');
  const [subscribedEvents, setSubscribedEvents] = useState<string[]>([
    'TICKET_CREATED',
    'RCA_READY',
    'PENDING_APPROVAL',
    'EXECUTION_RESULT',
    'MANUAL_REQUIRED',
  ]);
  const [submitting, setSubmitting] = useState(false);

  const selectedTypeMeta = useMemo(
    () => types.find((t) => t.type === channelType) ?? DEMO_TYPES.find((t) => t.type === channelType),
    [types, channelType],
  );

  const refresh = useCallback(async () => {
    setError(null);
    setNotice(null);
    if (mode === 'demo') {
      setTypes(DEMO_TYPES);
      setChannels(DEMO_CHANNELS);
      setDeliveries([]);
      return;
    }
    setTypes([]);
    setChannels([]);
    setDeliveries([]);
    if (!isAdmin) return;
    setLoading(true);
    try {
      const [tList, cList, dList] = await Promise.all([
        liveApi.listNotifyChannelTypes(),
        liveApi.listNotifyChannels(),
        liveApi.listNotifyDeliveries({ limit: 30 }),
      ]);
      setTypes(tList);
      setChannels(cList);
      setDeliveries(dList);
    } catch (e) {
      setError(e instanceof Error ? e.message : '加载通知渠道失败');
    } finally {
      setLoading(false);
    }
  }, [mode, isAdmin]);

  useEffect(() => {
    void refresh();
  }, [refresh]);

  const handleCreate = async () => {
    if (mode === 'demo') {
      setNotice('当前为互动演示模式；切换到直连后端并使用 ADMIN 账号登录后即可真实添加通知渠道。');
      return;
    }
    setSubmitting(true);
    setError(null);
    setNotice(null);
    try {
      const created = await liveApi.createNotifyChannel({
        channelName: channelName.trim(),
        channelType,
        webhookUrl: webhookUrl.trim(),
        webhookSecret: webhookSecret.trim() || undefined,
        callbackSecret: callbackSecret.trim() || undefined,
        interactiveEnabled: Boolean(selectedTypeMeta?.supportsInteractiveApproval && interactiveEnabled),
        enabled: true,
        subscribedEvents,
        projectKey: projectKey.trim() || undefined,
        approverAllowlist: approverAllowlist.trim() || undefined,
      });
      setChannelName('');
      setWebhookUrl('');
      setWebhookSecret('');
      setCallbackSecret('');
      setInteractiveEnabled(false);
      setProjectKey('');
      setApproverAllowlist('');
      setNotice(`已添加渠道「${created.channelName}」，可点击「测试」验证群里是否收到卡片。`);
      await refresh();
    } catch (e) {
      setError(e instanceof Error ? e.message : '创建通知渠道失败');
    } finally {
      setSubmitting(false);
    }
  };

  const handleCopy = (text: string, label: string) => {
    navigator.clipboard?.writeText(text).then(
      () => setNotice(`已复制 ${label}`),
      () => setError(`复制失败，请手动复制：${text}`),
    );
  };

  const columns: ColumnsType<NotifyChannelView> = [
    {
      title: '渠道名称 / 类型',
      key: 'name',
      render: (_, r) => (
        <div className="flex flex-col gap-0.5">
          <span className="font-medium text-slate-100">{r.channelName}</span>
          <span className="text-[11px] font-mono text-slate-400">
            {r.channelType} · {r.webhookUrlMasked}
          </span>
        </div>
      ),
    },
    {
      title: '能力与安全',
      key: 'caps',
      render: (_, r) => (
        <div className="flex items-center gap-1.5 flex-wrap text-[11px]">
          <span className="ops-badge ops-badge-info">
            {r.interactiveEnabled ? '通知 + 卡片审批' : '仅通知'}
          </span>
          {r.hasWebhookSecret && <span className="ops-badge">出站加签</span>}
          {r.hasCallbackSecret && <span className="ops-badge ops-badge-ok">回调验签</span>}
          {r.projectKey && <span className="ops-badge">项目:{r.projectKey}</span>}
        </div>
      ),
    },
    {
      title: '投递统计',
      key: 'stats',
      render: (_, r) => (
        <span className="text-xs font-mono text-slate-300">
          成功 {r.successCount} / 失败 {r.failedCount}
        </span>
      ),
    },
    {
      title: '启用',
      key: 'enabled',
      width: 72,
      render: (_, r) => (
        <Switch
          size="small"
          checked={r.enabled}
          disabled={mode === 'demo'}
          onChange={async (checked) => {
            try {
              await liveApi.setNotifyChannelEnabled(r.id, checked);
              await refresh();
            } catch (e) {
              setError(e instanceof Error ? e.message : '更新状态失败');
            }
          }}
        />
      ),
    },
    {
      title: '操作',
      key: 'ops',
      width: 210,
      render: (_, r) => {
        const base = getApiBaseUrl() || window.location.origin;
        const fullCallback = r.callbackPath ? `${base}${r.callbackPath}` : '';
        return (
          <div className="flex items-center gap-1.5 flex-wrap">
            <Button
              size="small"
              icon={<Send size={12} />}
              disabled={mode === 'demo'}
              onClick={async () => {
                setError(null);
                try {
                  const res = await liveApi.sendNotifyChannelTest(r.id);
                  if (res.success) {
                    setNotice(`测试推送成功（HTTP ${res.httpStatus ?? 200}，耗时 ${res.costMs}ms）`);
                  } else {
                    setError(`测试推送失败：${res.errorMsg ?? `HTTP ${res.httpStatus}`}`);
                  }
                  await refresh();
                } catch (e) {
                  setError(e instanceof Error ? e.message : '测试发送失败');
                }
              }}
            >
              测试
            </Button>
            {fullCallback && (
              <Button
                size="small"
                icon={<Copy size={12} />}
                onClick={() => handleCopy(fullCallback, '回调地址')}
              >
                回调 URL
              </Button>
            )}
            <Popconfirm
              title="确认删除该通知渠道？"
              onConfirm={async () => {
                try {
                  await liveApi.deleteNotifyChannel(r.id);
                  await refresh();
                } catch (e) {
                  setError(e instanceof Error ? e.message : '删除失败');
                }
              }}
            >
              <Button size="small" danger icon={<Trash2 size={12} />} disabled={mode === 'demo'} />
            </Popconfirm>
          </div>
        );
      },
    },
  ];

  const deliveryColumns: ColumnsType<NotifyDeliveryRecord> = [
    { title: '时间', dataIndex: 'createTime', width: 170, render: (v: string) => <span className="font-mono text-[11px]">{v?.replace('T', ' ').slice(0, 19)}</span> },
    { title: '渠道', key: 'ch', render: (_, r) => <span className="text-xs">{r.channelName ?? `#${r.channelId}`} ({r.channelType})</span> },
    { title: '事件', dataIndex: 'eventType', width: 150, render: (v: string) => <span className="text-xs">{EVENT_LABELS[v] ?? v}</span> },
    {
      title: '结果',
      key: 'st',
      width: 110,
      render: (_, r) => (
        <span className={r.status === 'SUCCESS' ? 'ops-badge ops-badge-ok' : 'ops-badge ops-badge-danger'}>
          {r.status} {r.httpStatus ?? ''}
        </span>
      ),
    },
    { title: '重试/耗时', key: 'rt', width: 110, render: (_, r) => <span className="font-mono text-[11px]">{r.attempts}次 · {r.costMs}ms</span> },
    { title: '错误信息', dataIndex: 'errorMsg', render: (v: string | null) => <span className="text-[11px] text-slate-400">{v ?? '-'}</span> },
  ];

  if (!isAdmin) {
    return (
      <section className="ops-panel p-6">
        <DashboardEmptyState
          title="仅管理员可配置通知渠道"
          description="通知渠道包含群机器人地址与安全密钥。请使用管理员账号登录后配置飞书 / 钉钉 / 企业微信 / Slack 等通知渠道。"
        />
      </section>
    );
  }

  return (
    <div className="flex flex-col gap-4">
      <section className="ops-panel p-4 flex flex-col gap-3">
        <div className="flex items-center justify-between gap-2 flex-wrap">
          <div className="flex items-center gap-2">
            <Bell size={16} className="text-[var(--ops-volt)]" />
            <h3 className="text-sm font-semibold text-slate-100 m-0">
              通知渠道（飞书 / 钉钉 / 企业微信等）
            </h3>
          </div>
          <Button size="small" icon={<RefreshCw size={12} />} loading={loading} onClick={() => void refresh()}>
            刷新
          </Button>
        </div>

        <p className="text-xs text-slate-400 m-0">
          支持同时启用多个通知渠道，单个渠道失败会自动重试，不影响排查流程。所有密钥均加密保存，列表只显示脱敏尾号。
        </p>

        {error && <Alert type="error" showIcon message={error} closable onClose={() => setError(null)} />}
        {notice && <Alert type="success" showIcon message={notice} closable onClose={() => setNotice(null)} />}

        <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-3">
          <div className="flex flex-col gap-1">
            <label className="text-[11px] text-slate-400">通知软件</label>
            <Select
              value={channelType}
              onChange={(v) => {
                setChannelType(v);
                setInteractiveEnabled(false);
              }}
              options={(types.length ? types : DEMO_TYPES).map((t) => ({
                value: t.type,
                label: `${t.displayName}${t.supportsInteractiveApproval ? ' · 支持群内审批' : ' · 仅通知'}`,
              }))}
            />
          </div>
          <div className="flex flex-col gap-1">
            <label className="text-[11px] text-slate-400">群聊 / 渠道名称</label>
            <Input
              placeholder="如：核心交易值班群"
              value={channelName}
              onChange={(e) => setChannelName(e.target.value)}
            />
          </div>
          <div className="flex flex-col gap-1">
            <label className="text-[11px] text-slate-400">只通知哪个项目（留空=全部项目）</label>
            <Input
              placeholder="留空通知所有项目，或填项目代号如 my-api"
              value={projectKey}
              onChange={(e) => setProjectKey(e.target.value)}
            />
          </div>
          <div className="flex flex-col gap-1 md:col-span-2">
            <label className="text-[11px] text-slate-400">群机器人通知地址</label>
            <Input
              placeholder="https://open.feishu.cn/open-apis/bot/v2/hook/..."
              value={webhookUrl}
              onChange={(e) => setWebhookUrl(e.target.value)}
            />
          </div>
          {selectedTypeMeta?.supportsWebhookSecret && (
            <div className="flex flex-col gap-1">
              <label className="text-[11px] text-slate-400">安全签名密钥（可选）</label>
              <Input.Password
                placeholder="加密保存，留空则不加签"
                value={webhookSecret}
                onChange={(e) => setWebhookSecret(e.target.value)}
              />
            </div>
          )}
        </div>

        {selectedTypeMeta && (
          <div className="text-[11px] text-slate-400 flex items-center gap-1.5">
            <ShieldCheck size={13} className="text-emerald-400 shrink-0" />
            <span>{selectedTypeMeta.capabilityHint}</span>
          </div>
        )}

        {selectedTypeMeta?.supportsInteractiveApproval && (
          <details className="ops-disclosure">
            <summary>高级：开启群卡片内直接审批（需公网回调地址，可选）</summary>
            <div className="ops-disclosure-body grid grid-cols-1 md:grid-cols-3 gap-3">
              <div className="flex items-center gap-2">
                <Switch size="small" checked={interactiveEnabled} onChange={setInteractiveEnabled} />
                <span className="text-xs text-slate-200">开启卡片内审批</span>
              </div>
              <Input.Password
                disabled={!interactiveEnabled}
                placeholder="回调校验密钥（可选）"
                value={callbackSecret}
                onChange={(e) => setCallbackSecret(e.target.value)}
              />
              <Input
                disabled={!interactiveEnabled}
                placeholder="允许审批的人 ID（逗号分隔，留空不允许群内审批）"
                value={approverAllowlist}
                onChange={(e) => setApproverAllowlist(e.target.value)}
              />
            </div>
          </details>
        )}

        <div className="flex flex-col gap-1.5">
          <label className="text-[11px] text-slate-400">哪些情况发送通知</label>
          <Checkbox.Group
            value={subscribedEvents}
            onChange={(vals) => setSubscribedEvents(vals.map(String))}
            options={ALL_EVENTS}
          />
        </div>

        <div className="flex justify-end">
          <Button
            type="primary"
            icon={<Plus size={14} />}
            loading={submitting}
            disabled={!channelName.trim() || !webhookUrl.trim()}
            onClick={() => void handleCreate()}
          >
            添加通知渠道
          </Button>
        </div>
      </section>

      <section className="ops-panel p-4 flex flex-col gap-3">
        <h3 className="text-sm font-semibold text-slate-100 m-0">已接入渠道 ({channels.length})</h3>
        <Table
          size="small"
          rowKey="id"
          columns={columns}
          dataSource={channels}
          pagination={false}
          locale={{ emptyText: '尚未配置任何通知渠道' }}
        />
      </section>

      {mode === 'live' && (
        <section className="ops-panel p-4 flex flex-col gap-3">
          <h3 className="text-sm font-semibold text-slate-100 m-0">最近投递与重试记录 ({deliveries.length})</h3>
          <Table
            size="small"
            rowKey="id"
            columns={deliveryColumns}
            dataSource={deliveries}
            pagination={{ pageSize: 10 }}
            locale={{ emptyText: '暂无投递记录' }}
          />
        </section>
      )}
    </div>
  );
}
