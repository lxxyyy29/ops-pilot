import { Check, ClipboardList, Pencil, Plus, Sparkles, X } from 'lucide-react';
import { useCallback, useEffect, useState, type FormEvent } from 'react';
import { liveApi, type UserRole } from '../api/opspilotApi';
import type { ActionItemStatus, ActionItemView, OpsTicket } from '../types/opspilot';

interface ActionItemsPanelProps {
  ticket: OpsTicket;
  mode: 'live' | 'demo';
  isLiveTicket?: boolean;
  userRole?: UserRole | null;
}

const MAX_TITLE_LEN = 200;
const MAX_OWNER_LEN = 64;

function buildDemoSeedItems(ticket: OpsTicket): ActionItemView[] {
  if (ticket.ticketNo === 'OPS-20261216-9A4F2C') {
    return [
      {
        id: 1,
        ticketNo: ticket.ticketNo,
        title: '给订单查询补上合适索引，避免再次拖满数据库连接',
        owner: '值班同学',
        dueDate: '2026-12-31',
        status: 'OPEN',
        source: 'POSTMORTEM',
        createdAt: ticket.createTime,
        updatedAt: ticket.createTime,
        doneAt: null,
      },
      {
        id: 2,
        ticketNo: ticket.ticketNo,
        title: '把这次慢查询的排查步骤写进经验手册',
        owner: null,
        dueDate: null,
        status: 'DONE',
        source: 'MANUAL',
        createdAt: ticket.createTime,
        updatedAt: ticket.createTime,
        doneAt: ticket.lastFiredAt,
      },
    ];
  }
  if (ticket.ticketNo === 'OPS-20261216-3F003A') {
    return [
      {
        id: 3,
        ticketNo: ticket.ticketNo,
        title: '补上计价规则的空值保护和单元测试',
        owner: '订单组',
        dueDate: '2027-01-05',
        status: 'OPEN',
        source: 'POSTMORTEM',
        createdAt: ticket.createTime,
        updatedAt: ticket.createTime,
        doneAt: null,
      },
    ];
  }
  return [];
}

function buildDemoPostmortemSuggestions(ticket: OpsTicket): string[] {
  const items: string[] = [];
  if (ticket.faultDomain === 'DB') {
    items.push('复核导致连接紧张的慢查询并评估索引优化');
  } else if (ticket.faultDomain === 'REDIS') {
    items.push('给热点大对象补上拆分或过期清理规则');
  } else if (ticket.faultDomain === 'MQ') {
    items.push('检查异常消息重放策略和消费堆积告警');
  } else {
    items.push('为本次报错接口补充空值保护与回归测试');
  }
  items.push('将本次根因与处理步骤整理到团队经验手册');
  return items;
}

function isOverdue(item: ActionItemView): boolean {
  if (item.status === 'DONE' || !item.dueDate) return false;
  const today = new Date();
  const y = today.getFullYear();
  const m = String(today.getMonth() + 1).padStart(2, '0');
  const d = String(today.getDate()).padStart(2, '0');
  return item.dueDate < `${y}-${m}-${d}`;
}

export function ActionItemsPanel({
  ticket,
  mode,
  isLiveTicket,
  userRole,
}: ActionItemsPanelProps) {
  const readOnly = mode === 'live' && userRole !== 'ONCALL_SRE' && userRole !== 'ADMIN';
  const [items, setItems] = useState<ActionItemView[]>([]);
  const [demoStore, setDemoStore] = useState<Record<string, ActionItemView[]>>({});
  const [loading, setLoading] = useState(false);
  const [busy, setBusy] = useState(false);
  const [loadError, setLoadError] = useState(false);
  const [feedback, setFeedback] = useState<{ kind: 'ok' | 'err'; text: string } | null>(null);
  const [showAddForm, setShowAddForm] = useState(false);
  const [newTitle, setNewTitle] = useState('');
  const [newOwner, setNewOwner] = useState('');
  const [newDueDate, setNewDueDate] = useState('');
  const [editingId, setEditingId] = useState<number | null>(null);
  const [editOwner, setEditOwner] = useState('');
  const [editDueDate, setEditDueDate] = useState('');

  const updateDemoItems = useCallback((ticketNo: string, next: ActionItemView[]) => {
    setDemoStore((prev) => ({ ...prev, [ticketNo]: next }));
    setItems(next);
  }, []);

  useEffect(() => {
    setFeedback(null);
    setShowAddForm(false);
    setEditingId(null);
    setNewTitle('');
    setNewOwner('');
    setNewDueDate('');

    if (mode !== 'live') {
      setLoading(false);
      setLoadError(false);
      const seeded = demoStore[ticket.ticketNo] ?? buildDemoSeedItems(ticket);
      setItems(seeded);
      return;
    }
    setItems([]);
    if (!(isLiveTicket ?? true)) {
      setLoading(false);
      setLoadError(false);
      return;
    }
    let cancelled = false;
    setLoading(true);
    setLoadError(false);
    liveApi
      .listActionItems(ticket.ticketNo)
      .then((list) => {
        if (!cancelled) {
          setItems(Array.isArray(list) ? list : []);
        }
      })
      .catch(() => {
        if (!cancelled) {
          setItems([]);
          setLoadError(true);
        }
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [mode, isLiveTicket, ticket.ticketNo]);

  const handleToggleStatus = async (item: ActionItemView) => {
    if (readOnly || busy) return;
    const nextStatus: ActionItemStatus = item.status === 'DONE' ? 'OPEN' : 'DONE';
    const now = new Date().toISOString();
    setFeedback(null);

    if (mode !== 'live') {
      const next = items.map((row) =>
        row.id === item.id
          ? { ...row, status: nextStatus, updatedAt: now, doneAt: nextStatus === 'DONE' ? now : null }
          : row,
      );
      updateDemoItems(ticket.ticketNo, next);
      return;
    }

    setBusy(true);
    try {
      const updated = await liveApi.updateActionItem(item.id, { status: nextStatus });
      setItems((prev) => prev.map((row) => (row.id === updated.id ? updated : row)));
    } catch (e) {
      setFeedback({ kind: 'err', text: e instanceof Error ? e.message : '更新状态失败' });
    } finally {
      setBusy(false);
    }
  };

  const handleGenerate = async () => {
    if (readOnly || busy) return;
    setFeedback(null);

    if (mode !== 'live') {
      const seen = new Set(items.map((x) => x.title.trim().toLowerCase()));
      const suggestions = buildDemoPostmortemSuggestions(ticket);
      const now = new Date().toISOString();
      let nextId = items.reduce((max, row) => Math.max(max, row.id), 100) + 1;
      const added: ActionItemView[] = [];
      let skipped = 0;
      for (const title of suggestions) {
        if (seen.has(title.trim().toLowerCase())) {
          skipped++;
          continue;
        }
        seen.add(title.trim().toLowerCase());
        added.push({
          id: nextId++,
          ticketNo: ticket.ticketNo,
          title,
          owner: null,
          dueDate: null,
          status: 'OPEN',
          source: 'POSTMORTEM',
          createdAt: now,
          updatedAt: now,
          doneAt: null,
        });
      }
      updateDemoItems(ticket.ticketNo, [...items, ...added]);
      setFeedback({ kind: 'ok', text: `已从复盘补充 ${added.length} 条，跳过重复 ${skipped} 条（演示本地）` });
      return;
    }

    setBusy(true);
    try {
      const res = await liveApi.generateActionItemsFromPostmortem(ticket.ticketNo);
      setItems(Array.isArray(res.items) ? res.items : []);
      setFeedback({ kind: 'ok', text: `已新增 ${res.createdCount} 条，跳过重复 ${res.skippedCount} 条` });
    } catch (e) {
      setFeedback({ kind: 'err', text: e instanceof Error ? e.message : '从复盘生成失败' });
    } finally {
      setBusy(false);
    }
  };

  const handleCreate = async (e: FormEvent) => {
    e.preventDefault();
    if (readOnly || busy) return;
    const cleanTitle = newTitle.replace(/[\r\n\t]+/g, ' ').replace(/\s{2,}/g, ' ').trim();
    const cleanOwner = newOwner.replace(/[\r\n\t]+/g, ' ').trim();
    const cleanDue = newDueDate.trim();
    if (!cleanTitle) {
      setFeedback({ kind: 'err', text: '请先填写要做的一件事' });
      return;
    }
    if (Array.from(cleanTitle).length > MAX_TITLE_LEN) {
      setFeedback({ kind: 'err', text: `事项标题不能超过 ${MAX_TITLE_LEN} 字` });
      return;
    }
    if (Array.from(cleanOwner).length > MAX_OWNER_LEN) {
      setFeedback({ kind: 'err', text: `负责人不能超过 ${MAX_OWNER_LEN} 字` });
      return;
    }
    setFeedback(null);

    if (mode !== 'live') {
      if (items.some((row) => row.title.trim().toLowerCase() === cleanTitle.toLowerCase())) {
        setFeedback({ kind: 'err', text: '这张单里已经有相同标题的事项了' });
        return;
      }
      const now = new Date().toISOString();
      const nextId = items.reduce((max, row) => Math.max(max, row.id), 100) + 1;
      const created: ActionItemView = {
        id: nextId,
        ticketNo: ticket.ticketNo,
        title: cleanTitle,
        owner: cleanOwner || null,
        dueDate: cleanDue || null,
        status: 'OPEN',
        source: 'MANUAL',
        createdAt: now,
        updatedAt: now,
        doneAt: null,
      };
      updateDemoItems(ticket.ticketNo, [...items, created]);
      setNewTitle('');
      setNewOwner('');
      setNewDueDate('');
      setShowAddForm(false);
      setFeedback({ kind: 'ok', text: '已新增 1 条待办（演示本地）' });
      return;
    }

    setBusy(true);
    try {
      const created = await liveApi.createActionItem(ticket.ticketNo, {
        title: cleanTitle,
        owner: cleanOwner || null,
        dueDate: cleanDue || null,
      });
      setItems((prev) => [...prev, created]);
      setNewTitle('');
      setNewOwner('');
      setNewDueDate('');
      setShowAddForm(false);
      setFeedback({ kind: 'ok', text: '已新增 1 条待办' });
    } catch (err) {
      setFeedback({ kind: 'err', text: err instanceof Error ? err.message : '新增失败' });
    } finally {
      setBusy(false);
    }
  };

  const handleSaveMeta = async (item: ActionItemView) => {
    if (readOnly || busy) return;
    const cleanOwner = editOwner.replace(/[\r\n\t]+/g, ' ').trim();
    const cleanDue = editDueDate.trim();
    if (Array.from(cleanOwner).length > MAX_OWNER_LEN) {
      setFeedback({ kind: 'err', text: `负责人不能超过 ${MAX_OWNER_LEN} 字` });
      return;
    }
    setFeedback(null);

    if (mode !== 'live') {
      const now = new Date().toISOString();
      const next = items.map((row) =>
        row.id === item.id
          ? { ...row, owner: cleanOwner || null, dueDate: cleanDue || null, updatedAt: now }
          : row,
      );
      updateDemoItems(ticket.ticketNo, next);
      setEditingId(null);
      setFeedback({ kind: 'ok', text: '已更新负责人和期限（演示本地）' });
      return;
    }

    setBusy(true);
    try {
      const updated = await liveApi.updateActionItem(item.id, {
        owner: cleanOwner || null,
        dueDate: cleanDue || null,
      });
      setItems((prev) => prev.map((row) => (row.id === updated.id ? updated : row)));
      setEditingId(null);
      setFeedback({ kind: 'ok', text: '已更新负责人和期限' });
    } catch (err) {
      setFeedback({ kind: 'err', text: err instanceof Error ? err.message : '更新失败' });
    } finally {
      setBusy(false);
    }
  };

  const doneCount = items.filter((i) => i.status === 'DONE').length;
  const openCount = items.length - doneCount;

  return (
    <section className="ops-evidence-card" aria-label="复盘后要做的事">
      <div className="flex items-center justify-between gap-2 flex-wrap">
        <div className="flex items-center gap-2 min-w-0">
          <ClipboardList size={14} className="text-volt shrink-0" aria-hidden="true" />
          <h3 className="m-0 text-[13.5px] font-semibold text-ink-1">复盘后要做的事</h3>
          {items.length > 0 && (
            <span className={`ops-badge ${openCount === 0 ? 'ops-badge-ok' : 'ops-badge-neutral'}`}>
              {openCount === 0 ? `全部完成 (${doneCount})` : `待办 ${openCount} · 已完成 ${doneCount}`}
            </span>
          )}
        </div>

        {!readOnly && (
          <div className="flex items-center gap-2 flex-wrap">
            <button
              type="button"
              className="ops-btn-ghost !min-h-[30px] !px-2.5 !text-[12px]"
              disabled={busy}
              onClick={() => void handleGenerate()}
            >
              <Sparkles size={12} aria-hidden="true" />
              <span>从复盘生成</span>
            </button>
            <button
              type="button"
              className="ops-btn-ghost !min-h-[30px] !px-2.5 !text-[12px]"
              disabled={busy}
              onClick={() => {
                setShowAddForm((prev) => !prev);
                setFeedback(null);
              }}
            >
              {showAddForm ? <X size={12} aria-hidden="true" /> : <Plus size={12} aria-hidden="true" />}
              <span>{showAddForm ? '收起' : '新增一条'}</span>
            </button>
          </div>
        )}
      </div>

      {feedback && (
        <div
          className={`text-[12px] px-2.5 py-1.5 rounded-[6px] border ${
            feedback.kind === 'ok'
              ? 'border-mint/30 bg-mint/10 text-mint'
              : 'border-flame/40 bg-flame/10 text-flame'
          }`}
          role={feedback.kind === 'err' ? 'alert' : 'status'}
        >
          {feedback.text}
        </div>
      )}

      {!readOnly && showAddForm && (
        <form
          onSubmit={(e) => void handleCreate(e)}
          className="rounded-[8px] border border-line-1 bg-surface-2 p-3 flex flex-col gap-2.5"
        >
          <div className="flex flex-col gap-1">
            <label htmlFor={`action-title-${ticket.ticketNo}`} className="text-[11px] text-ink-3">
              要做的事（必填，最多 200 字）
            </label>
            <input
              id={`action-title-${ticket.ticketNo}`}
              type="text"
              maxLength={MAX_TITLE_LEN}
              value={newTitle}
              onChange={(e) => setNewTitle(e.target.value)}
              placeholder="例如：给订单表查询字段补上索引"
              className="w-full rounded-[6px] border border-line-1 bg-surface px-2.5 py-1.5 text-[12.5px] text-ink-1 placeholder:text-ink-4 focus:outline-none focus:border-volt"
            />
          </div>
          <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
            <div className="flex flex-col gap-1">
              <label htmlFor={`action-owner-${ticket.ticketNo}`} className="text-[11px] text-ink-3">
                负责人（选填）
              </label>
              <input
                id={`action-owner-${ticket.ticketNo}`}
                type="text"
                maxLength={MAX_OWNER_LEN}
                value={newOwner}
                onChange={(e) => setNewOwner(e.target.value)}
                placeholder="例如：张三"
                className="w-full rounded-[6px] border border-line-1 bg-surface px-2.5 py-1.5 text-[12.5px] text-ink-1 placeholder:text-ink-4 focus:outline-none focus:border-volt"
              />
            </div>
            <div className="flex flex-col gap-1">
              <label htmlFor={`action-due-${ticket.ticketNo}`} className="text-[11px] text-ink-3">
                期限（选填）
              </label>
              <input
                id={`action-due-${ticket.ticketNo}`}
                type="date"
                value={newDueDate}
                onChange={(e) => setNewDueDate(e.target.value)}
                className="w-full rounded-[6px] border border-line-1 bg-surface px-2.5 py-1.5 text-[12.5px] text-ink-1 focus:outline-none focus:border-volt [color-scheme:dark]"
              />
            </div>
          </div>
          <div className="flex items-center justify-end gap-2">
            <button
              type="button"
              className="ops-btn-text !min-h-[28px] !text-[12px]"
              onClick={() => setShowAddForm(false)}
            >
              取消
            </button>
            <button
              type="submit"
              className="ops-btn-volt !min-h-[30px] !px-3 !text-[12px]"
              disabled={busy}
            >
              {busy ? '保存中...' : '添加'}
            </button>
          </div>
        </form>
      )}

      {loading ? (
        <div className="text-xs text-ink-3">正在读取复盘待办...</div>
      ) : loadError ? (
        <div className="text-xs text-ink-3">暂时没取到复盘待办</div>
      ) : items.length === 0 ? (
        <div className="text-xs text-ink-3">
          {readOnly
            ? '暂时还没有复盘后要做的事'
            : '暂时还没有复盘后要做的事，可以点「从复盘生成」或「新增一条」'}
        </div>
      ) : (
        <ul className="m-0 p-0 list-none flex flex-col gap-2">
          {items.map((item) => {
            const done = item.status === 'DONE';
            const overdue = isOverdue(item);
            const editing = !readOnly && editingId === item.id;
            return (
              <li
                key={item.id}
                className={`rounded-[8px] border bg-surface-2 px-3 py-2.5 flex flex-col gap-2 ${
                  done ? 'border-line-1 opacity-75' : 'border-line-1'
                }`}
              >
                <div className="flex items-start gap-2.5">
                  {readOnly ? (
                    <span
                      className={`mt-0.5 w-4 h-4 rounded-[4px] border shrink-0 flex items-center justify-center ${
                        done ? 'border-mint bg-mint/15 text-mint' : 'border-line-2'
                      }`}
                      aria-hidden="true"
                    >
                      {done && <Check size={11} strokeWidth={2.5} />}
                    </span>
                  ) : (
                    <button
                      type="button"
                      disabled={busy}
                      onClick={() => void handleToggleStatus(item)}
                      aria-label={done ? `重开事项：${item.title}` : `完成事项：${item.title}`}
                      className={`mt-0.5 w-4 h-4 rounded-[4px] border shrink-0 flex items-center justify-center cursor-pointer transition-colors ${
                        done
                          ? 'border-mint bg-mint/20 text-mint hover:bg-mint/30'
                          : 'border-line-2 bg-transparent hover:border-volt'
                      }`}
                    >
                      {done && <Check size={11} strokeWidth={2.5} />}
                    </button>
                  )}

                  <div className="flex-1 min-w-0 flex flex-col gap-1">
                    <div
                      className={`text-[12.5px] leading-snug break-words ${
                        done ? 'text-ink-3 line-through' : 'text-ink-1'
                      }`}
                    >
                      {item.title}
                    </div>
                    <div className="flex items-center gap-2 flex-wrap text-[11px] text-ink-3">
                      <span className={`ops-badge ${done ? 'ops-badge-ok' : 'ops-badge-warn'}`}>
                        {done ? '已完成' : '待办'}
                      </span>
                      <span className="ops-mono-chip">
                        {item.source === 'POSTMORTEM' ? '来自复盘' : '手动添加'}
                      </span>
                      <span>负责人：{item.owner || '未指定'}</span>
                      <span className={overdue ? 'text-amber font-medium' : ''}>
                        期限：{item.dueDate || '未设置'}{overdue ? '（已过期）' : ''}
                      </span>
                      {!readOnly && !editing && (
                        <button
                          type="button"
                          className="ops-btn-text !min-h-[20px] !p-0 !text-[11px] inline-flex items-center gap-1"
                          onClick={() => {
                            setEditingId(item.id);
                            setEditOwner(item.owner ?? '');
                            setEditDueDate(item.dueDate ?? '');
                            setFeedback(null);
                          }}
                        >
                          <Pencil size={11} aria-hidden="true" />
                          <span>改负责人/期限</span>
                        </button>
                      )}
                    </div>
                  </div>
                </div>

                {editing && (
                  <div className="pt-2 border-t border-line-1 flex items-end gap-2 flex-wrap">
                    <div className="flex flex-col gap-1 flex-1 min-w-[140px]">
                      <label htmlFor={`action-edit-owner-${item.id}`} className="text-[11px] text-ink-4">负责人</label>
                      <input
                        id={`action-edit-owner-${item.id}`}
                        type="text"
                        maxLength={MAX_OWNER_LEN}
                        value={editOwner}
                        onChange={(e) => setEditOwner(e.target.value)}
                        placeholder="留空则清空"
                        className="w-full rounded-[6px] border border-line-1 bg-surface px-2 py-1 text-[12px] text-ink-1 focus:outline-none focus:border-volt"
                      />
                    </div>
                    <div className="flex flex-col gap-1 flex-1 min-w-[140px]">
                      <label htmlFor={`action-edit-due-${item.id}`} className="text-[11px] text-ink-4">期限</label>
                      <input
                        id={`action-edit-due-${item.id}`}
                        type="date"
                        value={editDueDate}
                        onChange={(e) => setEditDueDate(e.target.value)}
                        className="w-full rounded-[6px] border border-line-1 bg-surface px-2 py-1 text-[12px] text-ink-1 focus:outline-none focus:border-volt [color-scheme:dark]"
                      />
                    </div>
                    <div className="flex items-center gap-1.5">
                      <button
                        type="button"
                        className="ops-btn-text !min-h-[28px] !text-[12px]"
                        onClick={() => setEditingId(null)}
                      >
                        取消
                      </button>
                      <button
                        type="button"
                        className="ops-btn-volt !min-h-[28px] !px-2.5 !text-[12px]"
                        disabled={busy}
                        onClick={() => void handleSaveMeta(item)}
                      >
                        保存
                      </button>
                    </div>
                  </div>
                )}
              </li>
            );
          })}
        </ul>
      )}
    </section>
  );
}
