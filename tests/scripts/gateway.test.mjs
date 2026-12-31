import assert from "node:assert/strict";
import { test } from "node:test";
import { waitForRoutes } from "../../infra/gateway/probes.mjs";

function upstream(body, name = "System") {
  return new Response(body, { headers: { "X-ModularMonolith-Module": name } });
}

test("ping can be live while the dynamic routes still return 404", async () => {
  let probes = 0;
  await waitForRoutes(async path => {
    if (path === "/ping") return new Response("OK");
    return ++probes === 1 ? new Response(null, { status: 404 }) : upstream("System" + path);
  });
  assert.equal(probes, 2);
});

test("an incorrect router or backend is a failure even if the next probe would pass", async () => {
  for (const wrong of [upstream("wrong upstream"), upstream("System/gateway-ready", "Users")]) {
    let probes = 0;
    await assert.rejects(waitForRoutes(async path => {
      if (path === "/ping") return new Response("OK");
      return ++probes === 1 ? wrong : upstream("System" + path);
    }), assert.AssertionError);
    assert.equal(probes, 1);
  }
});

test("a missing fallback cannot wait beyond the startup deadline", async () => {
  const controller = new AbortController();
  await assert.rejects(waitForRoutes(async path => {
    if (path === "/ping") return new Response("OK");
    controller.abort();
    return new Response(null, { status: 404 });
  }, controller.signal), { name: "AbortError" });
});
