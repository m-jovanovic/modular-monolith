// Give each route a distinct destination so a correct response header cannot hide a wrong service.
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { once } from "node:events";
import { createServer } from "node:http";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";

const docker = (...args) => execFileSync("docker", args, { encoding: "utf8" }).trim();
const gateway = fileURLToPath(new URL(".", import.meta.url));
const modules = ["Users", "Catalog", "Inventory", "Orders", "Shipments", "System"];
const servers = [];
const env = [];
let container;
try {
  for (const name of modules) {
    const server = createServer((req, res) => res.end(name + req.url));
    servers.push(server);
    server.listen(0, "0.0.0.0");
    await once(server, "listening");
    env.push("-e", name.toUpperCase() + "_UPSTREAM=http://host.docker.internal:" + server.address().port);
  }

  container = docker("run", "-d", "--rm", "-p", "127.0.0.1::8080",
    "--add-host=host.docker.internal:host-gateway", ...env,
    "-v", gateway + ":/etc/traefik:ro", "traefik:v3.8");
  const url = "http://" + docker("port", container, "8080/tcp");
  const get = path => fetch(url + path, { signal: AbortSignal.timeout(5000) });
  for (let attempt = 0; attempt < 50; attempt++) {
    if (await get("/ping").then(r => r.ok, () => false)) break;
    await delay(200);
  }
  assert.equal((await get("/ping")).status, 200);
  for (const name of modules) {
    const base = "/api/" + name.toLowerCase();
    for (const path of [base, base + "/probe", base + "-other"]) {
      const expected = path.endsWith("-other") ? "System" : name;
      const response = await get(path);
      assert.equal(response.status, 200, path);
      assert.equal(response.headers.get("X-ModularMonolith-Module"), expected, path);
      assert.equal(await response.text(), expected + path, path);
    }
  }
  console.log("Traefik routed every module and fallback to its expected upstream.");
} finally {
  for (const server of servers) server.close();
  if (container) docker("stop", container);
}
