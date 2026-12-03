import { pbkdf2Sync, randomBytes, timingSafeEqual } from "node:crypto";
import type { PasswordHasher } from "../application/index.js";

const SALT_SIZE_BYTES = 16;
const HASH_SIZE_BYTES = 32;
const PBKDF2_ITERATIONS = 100_000;
const DIGEST_ALGORITHM = "sha512";
const HEX_REGEX = /^[0-9a-fA-F]+$/;

export class Pbkdf2PasswordHasher implements PasswordHasher {
  public hash(password: string): string {
    const salt = randomBytes(SALT_SIZE_BYTES);
    return this.hashWithSalt(password, salt);
  }

  public hashWithSalt(password: string, salt: Buffer): string {
    if (salt.length !== SALT_SIZE_BYTES) {
      throw new Error(`PBKDF2 salt must be ${SALT_SIZE_BYTES} bytes.`);
    }
    const derived = pbkdf2Sync(
      Buffer.from(password, "utf8"),
      salt,
      PBKDF2_ITERATIONS,
      HASH_SIZE_BYTES,
      DIGEST_ALGORITHM,
    );
    return `${derived.toString("hex").toUpperCase()}-${salt.toString("hex").toUpperCase()}`;
  }

  public verify(password: string, passwordHash: string): boolean {
    const parts = passwordHash.split("-");
    if (parts.length !== 2) {
      return false;
    }
    const [hashHex, saltHex] = parts;
    if (
      !hashHex ||
      !saltHex ||
      hashHex.length !== HASH_SIZE_BYTES * 2 ||
      saltHex.length !== SALT_SIZE_BYTES * 2 ||
      !HEX_REGEX.test(hashHex) ||
      !HEX_REGEX.test(saltHex)
    ) {
      return false;
    }

    const expectedHash = Buffer.from(hashHex, "hex");
    const salt = Buffer.from(saltHex, "hex");
    const actualHash = pbkdf2Sync(
      Buffer.from(password, "utf8"),
      salt,
      PBKDF2_ITERATIONS,
      HASH_SIZE_BYTES,
      DIGEST_ALGORITHM,
    );

    if (expectedHash.length !== actualHash.length) {
      return false;
    }

    return timingSafeEqual(expectedHash, actualHash);
  }
}
