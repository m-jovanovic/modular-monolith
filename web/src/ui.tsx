import { useEffect, useRef, useState, type ReactNode } from 'react';
import {
  Box,
  Check,
  ChevronRight,
  CircuitBoard,
  Cpu,
  Layers3,
  Network,
  PackageSearch,
  Search,
  X
} from 'lucide-react';
import { api, type Product } from './api';
import type { Scan, Search as SearchResult } from './scan';
import { useList, type List } from './workspace';

export type Page =
  'overview' | 'inventory' | 'purchasing' | 'orders' | 'shipments' | 'catalog' | 'users' | 'system';
export type Route = { page: Page; filter: string };
export interface ScreenProps {
  /** Goes up when the lists on screen should be read again. */
  version: number;
  token: string;
  can: (permission: string) => boolean;
  done: (message: string) => void;
  filter: string;
}

export const number = (value: number) => value.toLocaleString();
export const money = (amount: number, currency: string) =>
  new Intl.NumberFormat(undefined, { style: 'currency', currency }).format(amount);
export const date = (value: string) =>
  new Date(value).toLocaleDateString(undefined, {
    month: 'short',
    day: 'numeric',
    year: 'numeric'
  });
export const words = (value: string) => value.replace(/([a-z])([A-Z])/g, '$1 $2');
export const poNumber = (id: string) => 'PO-' + id.slice(0, 8).toUpperCase();
export const field = (form: FormData, name: string) => String(form.get(name) ?? '').trim();
export const matches = (query: string, ...values: string[]) =>
  values.join(' ').toLowerCase().includes(query.toLowerCase().trim());

export function Badge({ status }: { status: string }) {
  const tones: Record<string, string> = {
    Active: 'green',
    Received: 'green',
    Delivered: 'green',
    Confirmed: 'green',
    'In stock': 'green',
    Healthy: 'green',
    Open: 'blue',
    Shipped: 'blue',
    Packed: 'blue',
    Dispatched: 'blue',
    Picking: 'amber',
    Pending: 'amber',
    PendingStock: 'amber',
    CancellationPending: 'amber',
    PartiallyReceived: 'amber',
    'Low stock': 'amber',
    StockRejected: 'red',
    'Out of stock': 'red',
    Unhealthy: 'red'
  };
  return (
    <span className={'badge ' + (tones[status] || 'neutral')}>
      <i />
      {words(status)}
    </span>
  );
}

export function ProductMark({ sku }: { sku: string }) {
  const Icon = /GPU|NPU/i.test(sku)
    ? Cpu
    : /SRV|RACK/i.test(sku)
      ? Layers3
      : /SW-|NET|OPT/i.test(sku)
        ? Network
        : /EDG/i.test(sku)
          ? CircuitBoard
          : Box;
  return (
    <span className="product-mark">
      <Icon size={18} strokeWidth={1.6} />
    </span>
  );
}

export function Title({
  title,
  description,
  children
}: {
  title: string;
  description: string;
  children?: ReactNode;
}) {
  return (
    <div className="page-heading">
      <div>
        <h1>{title}</h1>
        <p>{description}</p>
      </div>
      {children}
    </div>
  );
}

export function Empty({ children }: { children: ReactNode }) {
  return (
    <div className="empty">
      <PackageSearch size={25} strokeWidth={1.5} />
      <span>{children}</span>
    </div>
  );
}

export function SearchBox({
  value,
  change,
  label
}: {
  value: string;
  change: (s: string) => void;
  label: string;
}) {
  return (
    <label className="search">
      <Search size={16} />
      <input
        aria-label={label}
        placeholder={label}
        value={value}
        onChange={(e) => change(e.target.value)}
      />
    </label>
  );
}

export function Filter({
  label,
  value,
  change,
  options
}: {
  label: string;
  value: string;
  change: (s: string) => void;
  options: string[];
}) {
  return (
    <select aria-label={label} value={value} onChange={(e) => change(e.target.value)}>
      <option value="">{label}</option>
      {options.map((s) => (
        <option key={s} value={s}>
          {words(s)}
        </option>
      ))}
    </select>
  );
}

export function RowLink({ children, onClick }: { children: ReactNode; onClick: () => void }) {
  return (
    <button className="row-link" onClick={onClick}>
      {children}
      <ChevronRight size={14} />
    </button>
  );
}

export function Modal({
  title,
  close,
  children
}: {
  title: string;
  close: () => void;
  children: ReactNode;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const el = ref.current!;
    el.showModal();
    return () => {
      el.close();
    };
  }, []);
  return (
    <dialog ref={ref} aria-label={title} onCancel={close} className="modal">
      <div className="modal-heading">
        <h2>{title}</h2>
        <button className="icon-button" aria-label="Close dialog" onClick={close}>
          <X size={18} />
        </button>
      </div>
      {children}
    </dialog>
  );
}

export function ActionForm({
  children,
  submit,
  save,
  done,
  danger
}: {
  children?: ReactNode;
  submit: string;
  save: (data: FormData) => Promise<string>;
  done: (s: string) => void;
  danger?: boolean;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  return (
    <form
      className="action-form"
      onSubmit={async (event) => {
        event.preventDefault();
        if (busy) return;
        const values = new FormData(event.currentTarget);
        setBusy(true);
        setError('');
        try {
          done(await save(values));
        } catch (cause) {
          setError(cause instanceof Error ? cause.message : 'Could not save changes.');
        } finally {
          setBusy(false);
        }
      }}
    >
      <fieldset disabled={busy}>{children}</fieldset>
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
      <div className="form-footer">
        <button disabled={busy} className={danger ? 'danger-button' : 'primary'}>
          {busy ? 'Saving…' : submit}
        </button>
      </div>
    </form>
  );
}

export function LoadError({ lists }: { lists: List<unknown>[] }) {
  const failed = lists.filter((list) => list.failed === 'list');
  if (!failed.length) return null;
  return (
    <div className="load-error" role="alert">
      Could not load {failed.map((list) => list.name).join(', ')}.{' '}
      {failed.some((list) => list.loaded) && 'Showing the last loaded data.'}
      <button onClick={() => failed.forEach((list) => list.retry())}>Retry</button>
    </div>
  );
}

/** Starts, follows and stops reading the rest of a long list. */
export function ScanControl({
  scan,
  label,
  total
}: {
  scan: Scan<unknown>;
  label: string;
  total: number;
}) {
  if (scan.complete) return null;
  if (scan.running)
    return (
      <>
        <progress aria-label={label} value={scan.covered} max={total} />
        <button className="secondary" onClick={scan.stop}>
          Stop
        </button>
      </>
    );
  return (
    <>
      {scan.failed && <span role="alert">Could not load the next page.</span>}
      <button className="secondary" onClick={scan.start}>
        {scan.failed ? 'Retry' : label}
      </button>
    </>
  );
}

/** A table with its loading, empty and failed states, and the way to its other rows. */
export function Listing<T>({
  list,
  search,
  empty,
  children
}: {
  list: List<T>;
  search: SearchResult<T>;
  empty: string;
  children: ReactNode;
}) {
  const { rows, active, complete, covered } = search;
  const { name, loaded, stale, failed } = list;
  const total = number(loaded?.total ?? 0);
  const partial = active && !complete;
  const summary = useRef<HTMLSpanElement>(null);
  const asked = useRef(false);
  // The button goes away with the last page. Focus then moves to the count, or a keyboard user would start again
  // at the top of the page.
  useEffect(() => {
    if (asked.current && document.activeElement === document.body) summary.current?.focus();
    asked.current = false;
  }, [loaded]);
  return (
    <>
      <LoadError lists={[list]} />
      {rows.length ? (
        <div className="scroll-table">{children}</div>
      ) : stale ? (
        !failed && (
          <div className="loading" role="status">
            Loading {name}…
          </div>
        )
      ) : (
        <Empty>{partial ? 'No match so far.' : empty}</Empty>
      )}
      {loaded && !stale && (
        <div className="table-foot">
          <span role="status" tabIndex={-1} ref={summary}>
            {!partial
              ? `${number(rows.length)} of ${total} ${name}`
              : search.running
                ? `${number(rows.length)} found so far, searching ${total} ${name}`
                : `${number(rows.length)} found in the first ${number(covered)} of ${total} ${name}`}
          </span>
          {active ? (
            <ScanControl
              scan={search}
              total={loaded.total}
              label={
                covered > loaded.pages * loaded.pageSize ? 'Keep searching' : `Search all ${total}`
              }
            />
          ) : (
            loaded.hasMore && (
              <>
                {failed === 'page' && <span role="alert">Could not load the next page.</span>}
                <button
                  className="secondary"
                  aria-busy={list.loading}
                  onClick={() => {
                    asked.current = true;
                    list.more();
                  }}
                >
                  {list.loading ? 'Loading…' : failed === 'page' ? 'Retry' : 'Load more'}
                </button>
              </>
            )
          )}
        </div>
      )}
    </>
  );
}

/** Chooses an active product. A catalog that does not fit in one page gets a search box. */
export function ProductPicker({
  name,
  initial,
  change
}: {
  name?: string;
  initial?: { id: string; label: string };
  change?: (product: Product) => void;
}) {
  const [term, setTerm] = useState('');
  const [picked, setPicked] = useState(initial);
  const list = useList(
    'products',
    0,
    (page, signal) => api.getProducts({ search: term.trim(), status: 'Active', page }, signal),
    { key: term.trim(), delay: term ? 250 : 0 }
  );
  const found = (list.loaded?.rows ?? []).filter(
    (p) => !list.stale || matches(term, p.name, p.sku)
  );
  const label = (p: Product) => `${p.name} · ${p.sku} · ${money(p.unitPrice, p.currency)}`;
  return (
    <div className="picker">
      {(term || list.loaded?.hasMore) && (
        <label>
          Find product
          <input
            type="search"
            placeholder="Name or SKU"
            value={term}
            onChange={(e) => setTerm(e.target.value)}
            // Enter would submit the form around the picker.
            onKeyDown={(e) => e.key === 'Enter' && e.preventDefault()}
          />
          <small role="status">
            {list.stale
              ? 'Searching…'
              : `${number(found.length)} of ${number(list.loaded!.total)} products listed`}
          </small>
        </label>
      )}
      <label>
        Product
        <select
          name={name}
          required
          value={picked?.id ?? ''}
          onChange={(e) => {
            const product = found.find((p) => p.id === e.target.value);
            if (!product) return;
            setPicked({ id: product.id, label: label(product) });
            change?.(product);
          }}
        >
          <option value="" disabled>
            {list.stale ? 'Loading products…' : 'Select product'}
          </option>
          {picked && !found.some((p) => p.id === picked.id) && (
            <option value={picked.id}>{picked.label}</option>
          )}
          {found.map((p) => (
            <option key={p.id} value={p.id}>
              {label(p)}
            </option>
          ))}
        </select>
      </label>
      <LoadError lists={[list]} />
    </div>
  );
}

export function Fact({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="fact">
      <dt>{label}</dt>
      <dd>{children}</dd>
    </div>
  );
}

export function Notice({ message, dismiss }: { message: string; dismiss: () => void }) {
  return (
    <div role="status" className="notice">
      <Check size={17} />
      {message}
      <button aria-label="Dismiss notification" onClick={dismiss}>
        <X size={15} />
      </button>
    </div>
  );
}
