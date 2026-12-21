import { Alert, Button, Input, Modal } from 'antd';
import { Lock, ShieldCheck, User } from 'lucide-react';
import { useState } from 'react';
import type { AuthUser } from '../api/opspilotApi';
import { liveApi } from '../api/opspilotApi';

interface LoginModalProps {
  open: boolean;
  onCancel: () => void;
  onSuccess: (user: AuthUser) => void;
  hint?: string | null;
}

export function LoginModal({ open, onCancel, onSuccess, hint }: LoginModalProps) {
  const [username, setUsername] = useState('oncall-sre');
  const [password, setPassword] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!username.trim() || !password) {
      setError('请输入用户名和密码');
      return;
    }
    setSubmitting(true);
    setError(null);
    try {
      const res = await liveApi.login(username.trim(), password);
      setPassword('');
      onSuccess({ username: res.username, role: res.role });
    } catch (err) {
      setError(err instanceof Error ? err.message : '登录失败，请检查账号或后端配置');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <Modal
      open={open}
      onCancel={onCancel}
      footer={null}
      width={400}
      destroyOnClose
      title={
        <div className="flex items-center gap-2 text-ink-1">
          <ShieldCheck size={16} className="text-volt" aria-hidden="true" />
          <span className="ops-display tracking-[0.02em]">登录 OpsPilot 直连后端</span>
        </div>
      }
    >
      <p className="text-[13px] leading-relaxed text-ink-3 mb-4">
        {hint || '直连模式受无状态 JWT 与 RBAC 保护；也可取消后继续免登录体验「演示模式」。'}
      </p>

      {error && (
        <Alert
          type="error"
          showIcon
          message={error}
          className="mb-3"
        />
      )}

      <form onSubmit={handleSubmit} className="flex flex-col gap-3">
        <div>
          <label className="block text-[12px] text-ink-3 mb-1" htmlFor="opspilot-login-user">
            账号
          </label>
          <Input
            id="opspilot-login-user"
            aria-label="账号"
            prefix={<User size={14} className="text-ink-3" aria-hidden="true" />}
            value={username}
            onChange={(e) => setUsername(e.target.value)}
            placeholder="admin / oncall-sre / viewer"
            autoComplete="username"
          />
        </div>

        <div>
          <label className="block text-[12px] text-ink-3 mb-1" htmlFor="opspilot-login-pass">
            密码
          </label>
          <Input.Password
            id="opspilot-login-pass"
            aria-label="密码"
            prefix={<Lock size={14} className="text-ink-3" aria-hidden="true" />}
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            placeholder="输入 .env 中配置的对应密码"
            autoComplete="current-password"
          />
        </div>

        <div className="rounded-lg border border-white/10 bg-white/[0.03] px-3 py-2 text-[12px] text-ink-3 leading-5">
          <div>角色权限：<code>VIEWER</code> 只读 · <code>ONCALL_SRE</code> 诊断/HITL 审批 · <code>ADMIN</code> 靶场/熔断重置</div>
        </div>

        <div className="flex items-center justify-end gap-2 mt-1">
          <Button onClick={onCancel} disabled={submitting}>
            返回演示模式
          </Button>
          <Button type="primary" htmlType="submit" loading={submitting}>
            登录并连接
          </Button>
        </div>
      </form>
    </Modal>
  );
}
