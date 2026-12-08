import { serve } from "@hono/node-server";
import { loadAppConfig } from "../common/config.js";
import { bootstrapModularMonolithApp } from "./app.js";
import { logger } from "../common/logger.js";

async function main(): Promise<void> {
  const config = loadAppConfig(process.env);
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
    server.close();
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
