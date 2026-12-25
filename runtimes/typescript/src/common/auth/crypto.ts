import { availableParallelism } from "node:os";
import { promisify } from "node:util";
import { argon2, type Argon2Parameters, randomBytes, timingSafeEqual } from "node:crypto";

const runArgon2 = promisify(argon2);

// Node runs a hash on a libuv pool thread (4 by default), for tens of milliseconds. The WebCrypto calls that sign and
// verify every JWT, DNS lookups and file access need the same threads. In libuv's queue they would wait behind every hash
// of a burst, so only as many hashes as there are threads go there and the rest wait here: a JWT waits for one at most.
// A thread kept free of hashes would spare it that wait too, but makes sign-ins about 20% slower.
const LIBUV_THREADS = process.env["UV_THREADPOOL_SIZE"] === undefined ? 4 : Number(process.env["UV_THREADPOOL_SIZE"]) || 1;
const MAX_RUNNING_HASHES = Math.max(1, Math.min(availableParallelism(), LIBUV_THREADS));
let runningHashes = 0;
const waitingHashes: (() => void)[] = [];

async function deriveArgon2id(parameters: Argon2Parameters, signal?: AbortSignal): Promise<Buffer> {
  if (runningHashes < MAX_RUNNING_HASHES) {
    runningHashes++;
  } else {
    await new Promise<void>((resolve) => waitingHashes.push(resolve));
  }
  try {
    // A client that went away while its hash waited must not hold up the ones behind it.
    signal?.throwIfAborted();
    return await runArgon2("argon2id", parameters);
  } finally {
    // The slot goes straight to the next hash in line.
    const next = waitingHashes.shift();
    if (next) {
      next();
    } else {
      runningHashes--;
    }
  }
}

const SALT_SIZE_BYTES = 16;
const HASH_SIZE_BYTES = 32;
const ARGON2_MEMORY_KIB = 19_456;
const ARGON2_PASSES = 2;
const ARGON2_PARALLELISM = 1;

const BASE64_UNPADDED_REGEX = /^[A-Za-z0-9+/]+$/;

/** Argon2id PHC hashing; Argon2id is the only accepted password hash format. */
export class Argon2idPasswordHasher {
  public hash(password: string, signal?: AbortSignal): Promise<string> {
    const salt = randomBytes(SALT_SIZE_BYTES);
    return this.hashWithSalt(password, salt, signal);
  }

  public async hashWithSalt(password: string, salt: Buffer, signal?: AbortSignal): Promise<string> {
    if (salt.length < 8) {
      throw new Error("Argon2id salt must be at least 8 bytes.");
    }
    const derived = await deriveArgon2id({
      message: Buffer.from(password, "utf8"),
      nonce: salt,
      memory: ARGON2_MEMORY_KIB,
      passes: ARGON2_PASSES,
      parallelism: ARGON2_PARALLELISM,
      tagLength: HASH_SIZE_BYTES,
    }, signal);
    const saltB64 = salt.toString("base64").replace(/=+$/, "");
    const hashB64 = derived.toString("base64").replace(/=+$/, "");
    return `$argon2id$v=19$m=${ARGON2_MEMORY_KIB},t=${ARGON2_PASSES},p=${ARGON2_PARALLELISM}$${saltB64}$${hashB64}`;
  }

  public async verify(password: string, passwordHash: string, signal?: AbortSignal): Promise<boolean> {
    if (!passwordHash) {
      return false;
    }
    return verifyArgon2idPhc(password, passwordHash, signal);
  }
}

async function verifyArgon2idPhc(password: string, phcHash: string, signal?: AbortSignal): Promise<boolean> {
  const parts = phcHash.split("$");
  if (parts.length !== 6 || parts[1] !== "argon2id" || parts[2] !== "v=19") {
    return false;
  }

  let memory = 0;
  let passes = 0;
  let parallelism = 0;
  for (const token of (parts[3] ?? "").split(",")) {
    const [k, v] = token.split("=");
    if (!k || !v || !/^\d+$/.test(v)) {
      return false;
    }
    const parsed = Number.parseInt(v, 10);
    if (k === "m") {
      memory = parsed;
    } else if (k === "t") {
      passes = parsed;
    } else if (k === "p") {
      parallelism = parsed;
    } else {
      return false;
    }
  }

  if (
    memory < 8 ||
    memory > 524_288 ||
    passes < 1 ||
    passes > 32 ||
    parallelism < 1 ||
    parallelism > 16
  ) {
    return false;
  }

  const saltB64 = parts[4] ?? "";
  const hashB64 = parts[5] ?? "";
  if (!BASE64_UNPADDED_REGEX.test(saltB64) || !BASE64_UNPADDED_REGEX.test(hashB64)) {
    return false;
  }

  const salt = Buffer.from(saltB64, "base64");
  const expectedHash = Buffer.from(hashB64, "base64");
  if (salt.length < 8 || expectedHash.length < 16) {
    return false;
  }

  const actualHash = await deriveArgon2id({
    message: Buffer.from(password, "utf8"),
    nonce: salt,
    memory,
    passes,
    parallelism,
    tagLength: expectedHash.length,
  }, signal);

  return expectedHash.length === actualHash.length && timingSafeEqual(expectedHash, actualHash);
}
