import { useEffect, useRef, useState } from 'react';
import { readPages, type List, type Loaded } from './workspace';

// The API cannot search orders, shipments, stock, purchase orders or users, and cannot add up stock. Until it
// can, this reads the pages after the loaded ones. A longer list is only read when the user asks for it.
const pagesReadUnasked = 20;
const typingPause = 250;
const matchesPerRun = 200;

export interface Scan<R> {
  /** Covers only the first `covered` rows until `complete`. */
  result?: R;
  covered: number;
  complete: boolean;
  running: boolean;
  failed: boolean;
  start: () => void;
  stop: () => void;
}

interface Progress<T, R> {
  base: Loaded<T>;
  question: string;
  result: R;
  /** The rows in the result, because a row that moves to a later page is read twice. */
  seen: Set<string>;
  total: number;
  next: number;
  state: 'paused' | 'running' | 'failed';
}

/**
 * Folds every row of a list into one result, a few pages at a time. It starts again when the list or the
 * `question` changes, and pauses when a run has found `enough`. A null question reads nothing more.
 */
export function useScan<T extends { id: string }, R>(
  list: List<T>,
  question: string | null,
  add: (result: R | undefined, rows: T[]) => R,
  enough: (before: R, now: R) => boolean = () => false
): Scan<R> {
  const base = list.loaded;
  const [progress, setProgress] = useState<Progress<T, R>>();
  const request = useRef<AbortController>(undefined);
  const asked = useRef<string>(undefined);
  const reached: Progress<T, R> | undefined =
    progress && !list.stale && progress.base === base && progress.question === question
      ? progress
      : base && {
          base,
          question: question ?? '',
          result: add(undefined, base.rows),
          seen: new Set(base.rows.map((row) => row.id)),
          total: base.total,
          next: base.pages + 1,
          state: 'paused'
        };
  const complete = Boolean(reached && !list.stale && reached.next > reached.base.pageCount);

  async function run() {
    if (!reached || question === null) return;
    request.current?.abort();
    const { signal } = (request.current = new AbortController());
    let now: Progress<T, R> = { ...reached, state: 'running' };
    setProgress(now);
    try {
      while (now.next <= now.base.pageCount && !enough(reached.result, now.result)) {
        const pages = await readPages(list.read, now.next, now.base.pageCount, signal, now.total);
        if (signal.aborted) return;
        const { seen } = now;
        const fresh = pages.rows.filter((row) => !seen.has(row.id) && seen.add(row.id));
        const result = add(now.result, fresh);
        now = { ...now, result, total: pages.end.totalCount, next: pages.to + 1 };
        setProgress(now);
      }
      setProgress({ ...now, state: 'paused' });
    } catch {
      if (!signal.aborted) setProgress({ ...now, state: 'failed' });
    }
  }

  useEffect(() => {
    if (!base || list.stale || question === null || base.pages >= base.pageCount) return;
    const unasked = base.pageCount <= pagesReadUnasked || asked.current === question;
    const timer = unasked ? window.setTimeout(() => void run(), typingPause) : undefined;
    return () => {
      window.clearTimeout(timer);
      request.current?.abort();
    };
  }, [base, list.stale, question]);

  return {
    result: reached?.result,
    covered: reached ? Math.min((reached.next - 1) * reached.base.pageSize, reached.base.total) : 0,
    complete,
    running: reached?.state === 'running',
    failed: reached?.state === 'failed',
    start: () => {
      asked.current = question ?? undefined;
      void run();
    },
    stop: () => {
      asked.current = undefined;
      request.current?.abort();
      if (reached) setProgress({ ...reached, state: 'paused' });
    }
  };
}

/** One control for several scans. */
export const together = (scans: Scan<unknown>[]): Scan<unknown> => ({
  covered: scans.reduce((rows, scan) => rows + scan.covered, 0),
  complete: scans.every((scan) => scan.complete),
  running: scans.some((scan) => scan.running),
  failed: scans.some((scan) => scan.failed),
  start: () => scans.filter((scan) => !scan.complete).forEach((scan) => scan.start()),
  stop: () => scans.forEach((scan) => scan.stop())
});

export interface Search<T> extends Scan<T[]> {
  rows: T[];
  /** Something is asked that the server did not filter on. */
  active: boolean;
}

/** The rows that match. `local` names the part of the question that the server cannot answer. */
export function useSearch<T extends { id: string }>(
  list: List<T>,
  local: string,
  match: (row: T) => boolean
): Search<T> {
  const filter = local || list.stale ? match : () => true;
  const scan = useScan<T, T[]>(
    list,
    local || null,
    (found = [], rows) => [...found, ...rows.filter(filter)],
    (before, now) => now.length - before.length >= matchesPerRun
  );
  return { ...scan, rows: scan.result ?? [], active: local !== '' };
}
