import { CornerDownLeft, Search } from 'lucide-react';
import { useEffect, useMemo, useRef, useState, type KeyboardEvent, type ReactNode } from 'react';

export interface CommandPaletteItem {
  id: string;
  group: string;
  title: string;
  hint?: string;
  keywords?: string;
  icon: ReactNode;
  disabled?: boolean;
  onSelect: () => void;
}

interface CommandPaletteProps {
  open: boolean;
  items: CommandPaletteItem[];
  onClose: () => void;
}

export function CommandPalette({ open, items, onClose }: CommandPaletteProps) {
  const [query, setQuery] = useState('');
  const [activeIndex, setActiveIndex] = useState(0);
  const inputRef = useRef<HTMLInputElement | null>(null);
  const listRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (!open) return;
    setQuery('');
    setActiveIndex(0);
    const timer = window.setTimeout(() => inputRef.current?.focus(), 30);
    return () => window.clearTimeout(timer);
  }, [open]);

  const filtered = useMemo(() => {
    const tokens = query.trim().toLowerCase().split(/\s+/).filter(Boolean);
    if (tokens.length === 0) return items;
    return items.filter((item) => {
      const haystack = `${item.group} ${item.title} ${item.hint ?? ''} ${item.keywords ?? ''}`.toLowerCase();
      return tokens.every((token) => haystack.includes(token));
    });
  }, [items, query]);

  useEffect(() => {
    setActiveIndex(0);
  }, [query]);

  useEffect(() => {
    if (!open) return;
    const el = listRef.current?.querySelector<HTMLElement>('[data-active="true"]');
    el?.scrollIntoView({ block: 'nearest' });
  }, [activeIndex, open, filtered.length]);

  if (!open) return null;

  const grouped: Array<{ group: string; entries: Array<{ item: CommandPaletteItem; index: number }> }> = [];
  filtered.forEach((item, index) => {
    let bucket = grouped.find((g) => g.group === item.group);
    if (!bucket) {
      bucket = { group: item.group, entries: [] };
      grouped.push(bucket);
    }
    bucket.entries.push({ item, index });
  });

  const runItem = (item: CommandPaletteItem | undefined) => {
    if (!item || item.disabled) return;
    item.onSelect();
    onClose();
  };

  const handleKeyDown = (e: KeyboardEvent<HTMLDivElement>) => {
    if (e.key === 'ArrowDown') {
      e.preventDefault();
      setActiveIndex((prev) => (filtered.length > 0 ? (prev + 1) % filtered.length : 0));
    } else if (e.key === 'ArrowUp') {
      e.preventDefault();
      setActiveIndex((prev) =>
        filtered.length > 0 ? (prev - 1 + filtered.length) % filtered.length : 0,
      );
    } else if (e.key === 'Enter') {
      e.preventDefault();
      runItem(filtered[activeIndex]);
    } else if (e.key === 'Escape') {
      e.preventDefault();
      onClose();
    }
  };

  return (
    <div
      className="ops-palette-backdrop"
      role="presentation"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div
        className="ops-palette"
        role="dialog"
        aria-modal="true"
        aria-label="命令面板"
        onKeyDown={handleKeyDown}
      >
        <div className="ops-palette-search">
          <Search size={15} className="text-ink-3 shrink-0" aria-hidden="true" />
          <input
            ref={inputRef}
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            placeholder="搜索页面、工单或操作…（例如：导出 / 设置 / 刷新 / 通知）"
            aria-label="命令搜索"
            spellCheck={false}
            autoComplete="off"
          />
          <kbd className="ops-kbd">ESC</kbd>
        </div>

        <div ref={listRef} className="ops-palette-list scroller">
          {filtered.length === 0 && <div className="ops-palette-empty">没有匹配的命令或工单</div>}
          {grouped.map(({ group, entries }) => (
            <div key={group} className="ops-palette-group">
              <div className="ops-palette-group-title">{group}</div>
              {entries.map(({ item, index }) => {
                const active = index === activeIndex;
                return (
                  <button
                    key={item.id}
                    type="button"
                    data-active={active ? 'true' : undefined}
                    disabled={item.disabled}
                    className={`ops-palette-item ${active ? 'active' : ''}`}
                    onMouseMove={() => {
                      if (!item.disabled) setActiveIndex(index);
                    }}
                    onClick={() => runItem(item)}
                  >
                    <span className="ops-palette-icon" aria-hidden="true">
                      {item.icon}
                    </span>
                    <span className="ops-palette-title">{item.title}</span>
                    {item.hint && <span className="ops-palette-hint">{item.hint}</span>}
                    {active && <CornerDownLeft size={13} className="ops-palette-enter" aria-hidden="true" />}
                  </button>
                );
              })}
            </div>
          ))}
        </div>

        <div className="ops-palette-footer">
          <span>
            <kbd className="ops-kbd">↑</kbd>
            <kbd className="ops-kbd">↓</kbd> 选择
          </span>
          <span>
            <kbd className="ops-kbd">Enter</kbd> 执行
          </span>
          <span>
            <kbd className="ops-kbd">Ctrl / ⌘ K</kbd> 呼出或关闭
          </span>
        </div>
      </div>
    </div>
  );
}