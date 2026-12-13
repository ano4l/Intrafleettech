import { useEffect, useRef, type ReactNode } from 'react';
import { ChevronRight, CircleAlert, Inbox, LoaderCircle, RefreshCw, X } from 'lucide-react';

export function PanelHeader({ eyebrow, title, meta, action }: { eyebrow?: string; title: string; meta?: ReactNode; action?: ReactNode }) {
  return <div className="panel-head">
    <div>{eyebrow && <span className="kicker">{eyebrow}</span>}<h2>{title}</h2>{meta && <small>{meta}</small>}</div>
    {action}
  </div>;
}

export function PageHeader({ eyebrow, title, summary, actions, onRefresh, refreshing }: {
  eyebrow: string; title: ReactNode; summary?: ReactNode; actions?: ReactNode; onRefresh?: () => void; refreshing?: boolean;
}) {
  return <section className="briefing-header">
    <div><p className="eyebrow">{eyebrow}</p><h1>{title}</h1>{summary && <p>{summary}</p>}</div>
    <div className="page-actions">
      {actions}
      {onRefresh && <button className="secondary-button" onClick={onRefresh} disabled={refreshing}>
        <RefreshCw className={refreshing ? 'spinning' : ''}/> Refresh
      </button>}
    </div>
  </section>;
}

export function Segments<T extends string>({ items, value, onChange, label }: {
  items: readonly (T | { value: T; label: string })[]; value: T; onChange: (value: T) => void; label: string;
}) {
  return <div className="range" role="group" aria-label={label}>
    {items.map(item => {
      const option = typeof item === 'string' ? { value: item, label: item } : item;
      return <button key={option.value} className={option.value === value ? 'selected' : ''} aria-pressed={option.value === value}
        onClick={() => onChange(option.value)}>{option.label}</button>;
    })}
  </div>;
}

export function WorkspacePanel({ eyebrow, title, meta, action, children, className = '' }: {
  eyebrow?: string; title: string; meta?: ReactNode; action?: ReactNode; children: ReactNode; className?: string;
}) {
  return <article className={`panel work-panel ${className}`}>
    <PanelHeader eyebrow={eyebrow} title={title} meta={meta} action={action}/>
    {children}
  </article>;
}

export type Row = { id: string | number; cells: ReactNode[]; risk?: boolean };

export function DataTable({ headers, rows, onSelect, selected, label, empty }: {
  headers: string[]; rows: Row[]; onSelect?: (id: string | number) => void; selected?: string | number | null; label: string; empty?: ReactNode;
}) {
  if (!rows.length) return <>{empty ?? <Notice kind="empty" title="Nothing to show"/>}</>;
  return <div className="module-table-scroll">
    <table className="module-table" aria-label={label}>
      <thead><tr>{headers.map(header => <th key={header}>{header}</th>)}</tr></thead>
      <tbody>{rows.map(row => <tr key={row.id} tabIndex={onSelect ? 0 : undefined}
        aria-selected={onSelect ? selected === row.id : undefined}
        className={`${row.risk ? 'risk-row' : ''} ${selected === row.id ? 'selected-row' : ''} ${onSelect ? 'clickable' : ''}`}
        onClick={() => onSelect?.(row.id)}
        onKeyDown={event => { if (onSelect && (event.key === 'Enter' || event.key === ' ')) { event.preventDefault(); onSelect(row.id); } }}>
        {row.cells.map((cell, index) => <td key={index}>{cell}{index === 0 && onSelect && <ChevronRight className="row-chevron"/>}</td>)}
      </tr>)}</tbody>
    </table>
  </div>;
}

export type Tone = 'healthy' | 'warning' | 'critical' | 'blue' | 'neutral';

export function StatusPill({ children, tone = 'neutral' }: { children: ReactNode; tone?: Tone }) {
  return <span className={`module-status ${tone}`}>{children}</span>;
}

/** What a screen says when it has nothing to draw: still loading, the request failed, or there is no data. */
export function Notice({ kind, title, children, action }: {
  kind: 'loading' | 'error' | 'empty'; title: string; children?: ReactNode; action?: ReactNode;
}) {
  const Icon = kind === 'loading' ? LoaderCircle : kind === 'error' ? CircleAlert : Inbox;
  return <div className={`notice notice-${kind}`} role={kind === 'error' ? 'alert' : 'status'}>
    <Icon className={kind === 'loading' ? 'spinning' : ''}/>
    <h3>{title}</h3>
    {children && <p>{children}</p>}
    {action}
  </div>;
}

/** Loading and failure states for a `useLoad` result; renders children once there is data. */
export function Loaded<T>({ state, children, loadingTitle = 'Loading…' }: {
  state: { data: T | undefined; error: string | null; loading: boolean; reload: () => void };
  children: (data: T) => ReactNode;
  loadingTitle?: string;
}) {
  if (state.data !== undefined) return <>{children(state.data)}</>;
  if (state.error) {
    return <Notice kind="error" title="Could not load this" action={<button className="secondary-button" onClick={state.reload}>Try again</button>}>{state.error}</Notice>;
  }
  return <Notice kind="loading" title={loadingTitle}/>;
}

export function Field({ label, hint, children }: { label: string; hint?: string; children: ReactNode }) {
  return <label className="field"><span>{label}</span>{children}{hint && <small>{hint}</small>}</label>;
}

export function ErrorLine({ message }: { message: string | null }) {
  return message ? <p className="form-error" role="alert"><CircleAlert/> {message}</p> : null;
}

export function Dialog({ title, onClose, children, footer }: { title: string; onClose: () => void; children: ReactNode; footer?: ReactNode }) {
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const dialog = ref.current;
    if (dialog && !dialog.open) dialog.showModal();
  }, []);
  return <dialog ref={ref} className="dialog" aria-label={title} onClose={onClose} onClick={event => { if (event.target === ref.current) onClose(); }}>
    <header><h2>{title}</h2><button className="icon-button" onClick={onClose} aria-label="Close"><X/></button></header>
    <div className="dialog-body">{children}</div>
    {footer && <footer>{footer}</footer>}
  </dialog>;
}

export function KeyValues({ items }: { items: [string, ReactNode][] }) {
  return <dl className="key-values">{items.map(([key, value]) => <div key={key}><dt>{key}</dt><dd>{value}</dd></div>)}</dl>;
}
