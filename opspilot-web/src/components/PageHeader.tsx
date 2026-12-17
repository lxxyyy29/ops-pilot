import type { ReactNode } from 'react';

interface PageHeaderProps {
  eyebrow: string;
  title: string;
  lead: string;
  action?: ReactNode;
}

export function PageHeader({ eyebrow, title, lead, action }: PageHeaderProps) {
  return (
    <header className="ops-page-header">
      <div className="min-w-0 flex-1">
        <div className="ops-eyebrow">{eyebrow}</div>
        <h1 className="ops-page-title">{title}</h1>
        <p className="ops-page-lead">{lead}</p>
      </div>
      {action && <div className="flex items-center gap-2 shrink-0 flex-wrap">{action}</div>}
    </header>
  );
}
