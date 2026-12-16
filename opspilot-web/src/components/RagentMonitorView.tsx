import {
  AlertTriangle,
  ArrowRight,
  BookOpen,
  CheckCircle2,
  FileText,
  Radar,
  RefreshCw,
  Server,
  Stethoscope,
} from 'lucide-react';
import type { RagentDiagnosisResult, RagentStatusSnapshot } from '../types/opspilot';

interface RagentMonitorViewProps {
  mode: 'live' | 'demo';
  snapshot: RagentStatusSnapshot | null;
  diagnosis: RagentDiagnosisResult | null;
  busy: boolean;
  onRefresh: () => void;
  onSeedSops: () => void;
  onDiagnose: () => void;
  onOpenTicket: (ticketId: number) => void;
}

export function RagentMonitorView({
  mode,
  snapshot,
  diagnosis,
  busy,
  onRefresh,
  onSeedSops,
  onDiagnose,
  onOpenTicket,
}: RagentMonitorViewProps) {
  const upCount = snapshot?.upCount ?? 0;
  const totalCount = snapshot?.totalCount ?? 9;
  const overall = snapshot?.overallStatus ?? 'DEGRADED';

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      <section className="card" style={{ padding: 18 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', flexWrap: 'wrap', gap: 14 }}>
          <div style={{ maxWidth: 680 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
              <h2 style={{ margin: 0, fontSize: 15.5 }}>
                真实外部项目监控示范：本地 Ragent 智能体平台
              </h2>
              <span
                className={`badge ${
                  overall === 'HEALTHY' ? 'badge-ok' : overall === 'DOWN' ? 'badge-danger' : 'badge-warn'
                }`}
              >
                {overall === 'HEALTHY' ? (
                  <CheckCircle2 size={12} aria-hidden="true" />
                ) : (
                  <AlertTriangle size={12} aria-hidden="true" />
                )}
                在线 {upCount} / {totalCount} 组件
              </span>
              {mode === 'demo' && <span className="badge badge-neutral">演示模式（切到「直连后端」可实时探测本机端口）</span>}
            </div>
            <p style={{ margin: '6px 0 0', color: '#cbd5e1', fontSize: 13 }}>
              零侵入接入：不改 Ragent 一行源码，直接通过只读 HTTP/TCP 探针检测本地 9 个组件端口、扫描{' '}
              <code className="mono">ragent-main/backend.log</code> 异常日志，并自动匹配 PG16 知识库里的 Ragent 排查手册生成诊断工单。
            </p>
          </div>

          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
            <button type="button" className="btn btn-cyan" disabled={busy} onClick={onDiagnose}>
              <Stethoscope size={14} aria-hidden="true" /> {busy ? '正在实机巡检...' : '一键巡检并生成诊断工单'}
            </button>
            <button type="button" className="btn" disabled={busy} onClick={onRefresh}>
              <RefreshCw size={13} aria-hidden="true" /> 刷新探测
            </button>
            <button type="button" className="btn" disabled={busy} onClick={onSeedSops}>
              <BookOpen size={13} aria-hidden="true" /> 导入 4 篇 Ragent 手册
            </button>
          </div>
        </div>
      </section>

      {/* 最新一次巡检诊断报告 */}
      {diagnosis && (
        <section className="card" style={{ padding: 18, borderColor: 'rgba(34, 211, 238, 0.42)', display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 10 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
              <Radar size={16} color="#22d3ee" aria-hidden="true" />
              <strong style={{ fontSize: 14 }}>最新巡检诊断工单已生成：{diagnosis.ticketNo}</strong>
              <span className="badge badge-ok">{diagnosis.status}</span>
            </div>
            <button
              type="button"
              className="btn btn-cyan btn-sm"
              onClick={() => onOpenTicket(diagnosis.ticketId)}
            >
              去排障演练台查看完整时间线 <ArrowRight size={13} aria-hidden="true" />
            </button>
          </div>

          <div className="timeline-body" style={{ background: 'rgba(9, 13, 20, 0.55)', padding: 12, borderRadius: 10 }}>
            {diagnosis.rcaSummary}
          </div>

          {diagnosis.matchedSops.length > 0 && (
            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', alignItems: 'center' }}>
              <span className="ticket-sub">PG16 知识库命中手册：</span>
              {diagnosis.matchedSops.map((sop) => (
                <span key={sop.docTitle} className="badge badge-info">
                  {sop.docTitle} (RRF {sop.rrfScore})
                </span>
              ))}
            </div>
          )}
        </section>
      )}

      {/* 9 组件实时健康网格 */}
      <section aria-label="Ragent 本地组件健康状态">
        {!snapshot ? (
          <div className="card" style={{ padding: 24, textAlign: 'center', color: '#94a3b8' }}>
            正在探测本地 Ragent 9 个服务端口...
          </div>
        ) : (
          <div className="grid-3">
            {snapshot.components.map((comp) => (
              <article
                key={comp.id}
                className={`card ${comp.up ? '' : 'card-hot'}`}
                style={{ padding: 15, display: 'flex', flexDirection: 'column', gap: 8 }}
              >
                <div className="timeline-head">
                  <span className="timeline-label" style={{ fontSize: 13 }}>
                    <Server size={14} color={comp.up ? '#10b981' : '#f43f5e'} aria-hidden="true" />
                    <span>{comp.name}</span>
                  </span>
                  <span className={`badge ${comp.up ? 'badge-ok' : 'badge-danger'}`}>
                    {comp.up ? '在线' : '离线'}
                  </span>
                </div>

                <div style={{ fontSize: 12.5, color: comp.up ? '#6ee7b7' : '#fda4af' }}>
                  {comp.detail}
                </div>

                <div className="ticket-sub mono" style={{ fontSize: 11.5 }}>
                  地址：{comp.endpoint}
                </div>

                {!comp.up && (
                  <div className="ticket-sub" style={{ fontSize: 11.5, color: '#cbd5e1' }}>
                    恢复提示：<code className="mono">{comp.dockerHint}</code>
                  </div>
                )}
              </article>
            ))}
          </div>
        )}
      </section>

      {/* 折叠的 Ragent 本地日志扫描 */}
      <details className="disclosure">
        <summary>
          <FileText size={13} aria-hidden="true" />
          查看 Ragent 本地日志最近异常记录（{snapshot?.recentLogIssues.length ?? 0} 条 · {snapshot?.rootDir ?? 'ragent-main'}）
        </summary>
        <div className="disclosure-body">
          {!snapshot || snapshot.recentLogIssues.length === 0 ? (
            <div style={{ fontSize: 12.5, color: '#94a3b8' }}>
              未在 backend.log / mcp-server.log 尾部发现 ERROR 或 WARN 记录。
            </div>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
              {snapshot.recentLogIssues.map((issue, idx) => (
                <div
                  key={`${issue.source}-${idx}`}
                  className="code-block"
                  style={{
                    borderLeft: `3px solid ${issue.level === 'ERROR' ? '#f43f5e' : '#f59e0b'}`,
                    padding: '7px 10px',
                  }}
                >
                  [{issue.source} · {issue.level}] {issue.line}
                </div>
              ))}
            </div>
          )}
        </div>
      </details>
    </div>
  );
}
