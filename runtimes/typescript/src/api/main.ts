import cluster from "node:cluster";
import { serve } from "@hono/node-server";
import { loadAppConfig } from "../common/config.js";
import { bootstrapModularMonolithApp } from "./app.js";
import { logger } from "../common/logger.js";
import { closeServer } from "./shutdown.js";

/**
 * With Server__Workers > 1 the primary forks that many workers, as Node services run in production (one
 * process per core). Each worker builds its own app (pool, event bus, outbox processors); outbox claims use
 * FOR UPDATE SKIP LOCKED and migrations take an advisory lock, so the workers share the database safely.
 */
function runPrimary(workers: number): void {
  logger.info(`TypeScript runtime starting ${workers} worker processes`);
  for (let i = 0; i < workers; i++) {
    cluster.fork();
  }
  let shuttingDown = false;
  cluster.on("exit", (worker, code) => {
    if (!shuttingDown) {
      logger.error(`Worker ${worker.process.pid} exited with code ${code}; stopping the runtime`);
      shuttingDown = true;
      for (const other of Object.values(cluster.workers ?? {})) {
        other?.kill("SIGTERM");
      }
      process.exitCode = 1;
    }
  });
  const stop = (): void => {
    shuttingDown = true;
    for (const worker of Object.values(cluster.workers ?? {})) {
      worker?.kill("SIGTERM");
    }
  };
  process.on("SIGINT", stop);
  process.on("SIGTERM", stop);
}

/** How long in-flight requests get to finish on shutdown before their connections are dropped. */
const SHUTDOWN_DRAIN_MS = 10_000;

async function main(): Promise<void> {
  const config = loadAppConfig(process.env);
  if (config.workers > 1 && cluster.isPrimary) {
    runPrimary(config.workers);
    return;
  }
  const runtime = await bootstrapModularMonolithApp(config);

  const server = serve(
    {
      fetch: runtime.app.fetch,
      hostname: "0.0.0.0",
      port: config.port,
    },
    (info) => {
      logger.info(`TypeScript (Node 26 + Hono) runtime listening on http://0.0.0.0:${info.port}`);
    },
  );

  let shuttingDown = false;
  const handleSignal = async (signal: string): Promise<void> => {
    if (shuttingDown) {
      return;
    }
    shuttingDown = true;
    logger.info(`Received ${signal}, shutting down TypeScript runtime...`);
    await closeServer(server, SHUTDOWN_DRAIN_MS);
    await runtime.shutdown();
    process.exit(0);
  };

  process.on("SIGINT", () => void handleSignal("SIGINT"));
  process.on("SIGTERM", () => void handleSignal("SIGTERM"));
}

main().catch((err) => {
  console.error("Fatal error starting TypeScript runtime:", err);
  process.exit(1);
});
