import { randomFillSync } from "node:crypto";

const POOL_SIZE = 8192;
const pool = Buffer.allocUnsafeSlow(POOL_SIZE);
let offset = POOL_SIZE;

/**
 * `size` cryptographically random bytes, copied out of a block filled in one call. Every request needs several small
 * ids, and asking the operating system for each one separately costs far more than the bytes themselves.
 */
export function pooledRandomBytes(size: number): Buffer {
  if (size > POOL_SIZE) {
    return randomFillSync(Buffer.allocUnsafe(size));
  }
  if (offset + size > POOL_SIZE) {
    randomFillSync(pool);
    offset = 0;
  }
  const bytes = Buffer.allocUnsafe(size);
  pool.copy(bytes, 0, offset, offset + size);
  // A byte that was handed out is never kept in memory for another caller to receive.
  pool.fill(0, offset, offset + size);
  offset += size;
  return bytes;
}
