import assert from "node:assert/strict";
import { setTimeout as delay } from "node:timers/promises";

export async function checkRoute(response, path, expected) {
  assert.equal(response.status, 200, path);
  assert.equal(response.headers.get("X-ModularMonolith-Module"), expected, path);
  assert.equal(await response.text(), expected + path, path);
}

// Traefik serves the static ping before the file provider installs the dynamic routers.
export async function waitForRoutes(get, signal = AbortSignal.timeout(10_000)) {
  const path = "/gateway-ready";
  for (;;) {
    signal.throwIfAborted();
    const ping = await get("/ping", signal).catch(() => null);
    if (ping) await ping.body?.cancel();
    if (ping?.status === 200) {
      const response = await get(path, signal);
      if (response.status !== 404) return checkRoute(response, path, "System");
      await response.body?.cancel();
    }
    await delay(100, undefined, { signal });
  }
}
