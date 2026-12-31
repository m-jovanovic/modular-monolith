import { createContext, useContext, useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { PagedList, PurchaseOrder } from './api';

export type ReadPage<T> = (page: number, signal: AbortSignal) => Promise<PagedList<T>>;

/** The first `pages` pages of a list on the server. */
export interface Loaded<T> {
  key: string;
  rows: T[];
  pages: number;
  total: number;
  hasMore: boolean;
}

/**
 * The first page of the lists this session has read, so that a screen opens with rows while it reads them again.
 * Each session has its own, or the next account would see the last one's rows.
 */
export const FirstPages = createContext(new Map<string, Loaded<never>>());

export interface List<T> {
  name: string;
  loaded?: Loaded<T>;
  /** The rows still belong to the previous filter or search. */
  stale: boolean;
  loading: boolean;
  failed?: 'list' | 'page';
  more: () => void;
  retry: () => void;
}

/** How long a search waits for the next key before it asks the server. */
export const typingPause = 250;
const pagesAtOnce = 4;
const pagesKeptOnRefresh = 10;

/**
 * Reads the next few pages together, up to `last`. `total` is the count that the pages before them came with. When
 * it went down, rows left the list and the others moved up, so this reads again from where they may be now.
 */
async function readPages<T>(
  read: ReadPage<T>,
  next: number,
  last: number,
  signal: AbortSignal,
  total = 0
) {
  const to = Math.min(next + pagesAtOnce - 1, last);
  const from = (first: number) =>
    Promise.all(Array.from({ length: to - first + 1 }, (_, i) => read(first + i, signal)));
  let pages = await from(next);
  const gone = total - Math.min(...pages.map((page) => page.totalCount));
  if (gone > 0) pages = await from(Math.max(1, next - Math.ceil(gone / pages[0].pageSize)));
  return { to, end: pages[pages.length - 1], rows: pages.flatMap((page) => page.items) };
}

/** Rows move between pages while someone adds records, so a later page can repeat a row. */
export function append<T extends { id: string }>(rows: T[], added: T[]) {
  const known = new Set(rows.map((row) => row.id));
  const fresh = added.filter((row) => {
    if (known.has(row.id)) return false;
    known.add(row.id);
    return true;
  });
  return fresh.length ? [...rows, ...fresh] : rows;
}

/** The newest copy of a row that is open in a dialog, which a refresh may have changed. */
export const latest = <T extends { id: string }>(list: List<T>, row: T) =>
  list.loaded?.rows.find((other) => other.id === row.id) ?? row;

/** The rows to show. Those of the previous filter stay while the next answer loads, but only if they match it. */
export function shown<T>({ loaded, stale }: List<T>, match: (row: T) => boolean) {
  const rows = loaded?.rows ?? [];
  return stale ? rows.filter(match) : rows;
}

/** Every page of a list that is short in practice. */
export async function everyPage<T extends { id: string }>(read: (page: number) => Promise<PagedList<T>>) {
  let rows: T[] = [];
  for (let page = 1; ; page++) {
    const { items, hasNextPage } = await read(page);
    rows = append(rows, items);
    if (!hasNextPage) return rows;
  }
}

/** An unpaged endpoint, read as a list of one page. */
export async function onePage<T>(request: Promise<T[]>): Promise<PagedList<T>> {
  const items = await request;
  const size = items.length;
  return {
    items,
    page: 1,
    pageSize: size,
    totalCount: size,
    hasNextPage: false,
    hasPreviousPage: false
  };
}

/**
 * Loads the first page of a list, and one more for each call of `more`. A new `key` (the filter sent to the
 * server) starts again at page 1, and a new `version` reads the loaded pages again. The rows on screen stay
 * until the answer arrives, and only the last request started can replace them.
 */
export function useList<T extends { id: string }>(
  name: string,
  version: number,
  read: ReadPage<T>,
  { key = '', delay = 0, enabled = true } = {}
): List<T> {
  const firstPages = useContext(FirstPages) as unknown as Map<string, Loaded<T>>;
  const place = name + key;
  const [loaded, setLoaded] = useState(() => (enabled ? firstPages.get(place) : undefined));
  const [loading, setLoading] = useState(enabled);
  const [failed, setFailed] = useState<'list' | 'page'>();
  const request = useRef<AbortController>(undefined);
  const wanted = useRef({ key, pages: 1 });

  function begin() {
    request.current?.abort();
    request.current = new AbortController();
    setLoading(true);
    setFailed(undefined);
    return request.current.signal;
  }
  async function load(from: number, signal: AbortSignal) {
    let { rows, total }: { rows: T[]; total?: number } = from === 1 || !loaded ? { rows: [] } : loaded;
    const last = wanted.current.pages;
    try {
      for (let next = from; next <= last;) {
        const pages = await readPages(read, next, last, signal, total);
        if (signal.aborted) return;
        rows = append(rows, pages.rows);
        next = pages.to + 1;
        const { pageSize, totalCount, hasNextPage: hasMore } = pages.end;
        total = totalCount;
        if (next <= last && hasMore) continue;
        const pageCount = Math.ceil(total / pageSize) || 1;
        wanted.current.pages = Math.min(next - 1, pageCount);
        const now = { key, rows, pages: wanted.current.pages, total, hasMore };
        setLoaded(now);
        // Searches are not kept: there is no end to them.
        if (now.pages === 1 && !delay) firstPages.set(place, now);
        break;
      }
    } catch {
      if (signal.aborted) return;
      setFailed(from === 1 ? 'list' : 'page');
    }
    setLoading(false);
  }
  function reload(wait = 0) {
    const pages =
      wanted.current.key === key ? Math.min(wanted.current.pages, pagesKeptOnRefresh) : 1;
    wanted.current = { key, pages };
    const signal = begin();
    if (!wait) void load(1, signal);
    else window.setTimeout(() => !signal.aborted && void load(1, signal), wait);
  }
  function more() {
    if (!loaded || loading) return;
    wanted.current.pages = loaded.pages + 1;
    void load(loaded.pages + 1, begin());
  }

  useEffect(() => {
    if (!enabled) return;
    reload(delay);
    return () => request.current?.abort();
    // `read` is new on every render. The key and the version say when its answer changes.
  }, [key, version, enabled]);

  // A reconnect can arrive as soon as the error is visible, before passive effects run.
  useLayoutEffect(() => {
    if (!failed) return;
    const retry = () => (failed === 'page' ? more() : reload());
    window.addEventListener('online', retry);
    return () => window.removeEventListener('online', retry);
  }, [failed]);

  return {
    name,
    loaded,
    stale: loaded?.key !== key,
    loading,
    failed,
    more,
    retry: () => (failed === 'page' ? more() : reload())
  };
}

export function isOutstanding(order: PurchaseOrder) {
  return order.status === 'Open' || order.status === 'PartiallyReceived';
}
