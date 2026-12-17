import { Check, Copy } from 'lucide-react';
import { Fragment, useMemo, useState } from 'react';

interface JsonTerminalBlockProps {
  data: unknown;
  maxHeight?: number;
  copyHoverOnly?: boolean;
  label?: string;
}

interface TokenSpan {
  cls: string;
  text: string;
}

const JSON_TOKEN_REGEX =
  /("(?:\\u[a-fA-F0-9]{4}|\\[^u]|[^\\"])*"(?:\s*:)?|\b(?:true|false|null)\b|-?\d+(?:\.\d*)?(?:[eE][+-]?\d+)?)/g;

function tokenizeJson(raw: string): TokenSpan[] {
  const parts: TokenSpan[] = [];
  let lastIndex = 0;
  let match: RegExpExecArray | null;
  JSON_TOKEN_REGEX.lastIndex = 0;

  while ((match = JSON_TOKEN_REGEX.exec(raw)) !== null) {
    if (match.index > lastIndex) {
      parts.push({ cls: '', text: raw.slice(lastIndex, match.index) });
    }
    const token = match[0];
    let cls = 'ops-json-num';
    if (token.startsWith('"')) {
      cls = token.endsWith(':') ? 'ops-json-key' : 'ops-json-str';
    } else if (token === 'true' || token === 'false') {
      cls = 'ops-json-bool';
    } else if (token === 'null') {
      cls = 'ops-json-null';
    }
    parts.push({ cls, text: token });
    lastIndex = JSON_TOKEN_REGEX.lastIndex;
  }

  if (lastIndex < raw.length) {
    parts.push({ cls: '', text: raw.slice(lastIndex) });
  }
  return parts;
}

export function JsonTerminalBlock({
  data,
  maxHeight = 260,
  copyHoverOnly = false,
  label = '复制 JSON',
}: JsonTerminalBlockProps) {
  const [copied, setCopied] = useState(false);

  const formatted = useMemo(() => {
    if (typeof data === 'string') {
      try {
        return JSON.stringify(JSON.parse(data), null, 2);
      } catch {
        return data;
      }
    }
    try {
      return JSON.stringify(data, null, 2);
    } catch {
      return String(data);
    }
  }, [data]);

  const tokens = useMemo(() => tokenizeJson(formatted), [formatted]);

  const handleCopy = async () => {
    try {
      await navigator.clipboard.writeText(formatted);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1800);
    } catch {
      // ignore clipboard errors in restricted contexts
    }
  };

  return (
    <div className="ops-code-vault">
      <button
        type="button"
        onClick={handleCopy}
        aria-label={copied ? '已复制' : label}
        title={copied ? '已复制' : label}
        className={`absolute top-2 right-2 z-[2] inline-flex items-center gap-1 px-2 py-1 rounded-[6px] border border-line-2 bg-surface-2 text-[11px] ops-mono text-ink-2 hover:text-volt hover:border-volt/40 cursor-pointer transition-colors ${
          copyHoverOnly ? 'ops-copy-reveal' : ''
        }`}
      >
        {copied ? <Check size={12} className="text-mint" aria-hidden="true" /> : <Copy size={12} aria-hidden="true" />}
        <span>{copied ? '已复制' : '复制'}</span>
      </button>
      <pre
        className="ops-code-block scroller pr-16"
        style={{ maxBlockSize: `${maxHeight}px` }}
      >
        {tokens.map((t, i) =>
          t.cls ? (
            <span key={i} className={t.cls}>
              {t.text}
            </span>
          ) : (
            <Fragment key={i}>{t.text}</Fragment>
          ),
        )}
      </pre>
    </div>
  );
}
