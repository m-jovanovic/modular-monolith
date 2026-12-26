interface PendingWriter<T> {
  readonly item: T;
  readonly resolve: () => void;
  readonly reject: (reason?: unknown) => void;
}

type PendingReader<T> = (result: IteratorResult<T, undefined>) => void;

/**
 * Genuine bounded async FIFO channel (1:1 behavioral equivalent of .NET BoundedChannel<T> with FullMode.Wait & SingleReader=true).
 * - Capacity is clamped to at least 16.
 * - Writers suspend (backpressure) when buffer reaches capacity until the consumer drains a slot.
 * - Single dedicated consumer reads items in strict FIFO order via AsyncIterable.
 */
export class BoundedAsyncChannel<T> implements AsyncIterable<T> {
  public readonly capacity: number;
  private readonly buffer: T[] = [];
  private bufferHead = 0;
  private readonly waitingWriters: PendingWriter<T>[] = [];
  private waitingReader: PendingReader<T> | null = null;
  private isClosed = false;

  public constructor(capacity: number) {
    if (!Number.isFinite(capacity)) throw new RangeError("Capacity must be finite.");
    this.capacity = Math.max(16, Math.floor(capacity));
  }

  public get pendingCount(): number {
    return this.buffer.length - this.bufferHead + this.waitingWriters.length;
  }

  public get bufferedCount(): number {
    return this.buffer.length - this.bufferHead;
  }

  public async write(item: T): Promise<void> {
    if (this.isClosed) {
      throw new Error("Cannot write to a closed BoundedAsyncChannel.");
    }

    if (this.waitingReader !== null) {
      const reader = this.waitingReader;
      this.waitingReader = null;
      reader({ value: item, done: false });
      return;
    }

    if (this.bufferedCount < this.capacity) {
      this.buffer.push(item);
      return;
    }

    return new Promise<void>((resolve, reject) => {
      this.waitingWriters.push({ item, resolve, reject });
    });
  }

  public async read(): Promise<IteratorResult<T, undefined>> {
    if (this.bufferedCount > 0) {
      const item = this.buffer[this.bufferHead] as T;
      this.bufferHead += 1;
      this.compactIfNeeded();

      const nextWriter = this.waitingWriters.shift();
      if (nextWriter) {
        this.buffer.push(nextWriter.item);
        nextWriter.resolve();
      }

      return { value: item, done: false };
    }

    if (this.isClosed) {
      return { value: undefined, done: true };
    }

    if (this.waitingReader !== null) {
      throw new Error("BoundedAsyncChannel is configured for a single reader.");
    }

    return new Promise<IteratorResult<T, undefined>>((resolve) => {
      this.waitingReader = resolve;
    });
  }

  public close(): void {
    if (this.isClosed) {
      return;
    }
    this.isClosed = true;

    if (this.waitingReader !== null) {
      const reader = this.waitingReader;
      this.waitingReader = null;
      reader({ value: undefined, done: true });
    }

    while (this.waitingWriters.length > 0) {
      const writer = this.waitingWriters.shift();
      writer?.reject(new Error("BoundedAsyncChannel closed while writer was waiting."));
    }
  }

  public [Symbol.asyncIterator](): AsyncIterator<T, undefined> {
    return {
      next: () => this.read(),
    };
  }

  private compactIfNeeded(): void {
    if (this.bufferHead > 64 && this.bufferHead * 2 >= this.buffer.length) {
      this.buffer.splice(0, this.bufferHead);
      this.bufferHead = 0;
    } else if (this.bufferHead === this.buffer.length) {
      this.buffer.length = 0;
      this.bufferHead = 0;
    }
  }
}
