import { serve } from "@hono/node-server";
import { loadOrbitConfig } from "../common/infrastructure/index.js";
import { bootstrapOrbitApp } from "./app.js";

async function main(): Promise<void> {
  const config = loadOrbitConfig(process.env);
  const runtime = await bootstrapOrbitApp(config);

  const server = serve(
    {
      fetch: runtime.app.fetch,
      hostname: "0.0.0.0",
      port: config.port,
    },
    (info) => {
      console.log(
        `Orbit TypeScript (Node 24 + Hono) runtime listening on http://0.0.0.0:${info.port}`,
      );
    },
  );

  let shuttingDown = false;
  const handleSignal = async (signal: string): Promise<void> => {
    if (shuttingDown) {
      return;
    }
    shuttingDown = true;
    console.log(`Received ${signal}, shutting down Orbit TypeScript runtime...`);
    server.close();
    await runtime.shutdown();
    process.exit(0);
  };

  process.on("SIGINT", () => void handleSignal("SIGINT"));
  process.on("SIGTERM", () => void handleSignal("SIGTERM"));
}

main().catch((err) => {
  console.error("Fatal error starting Orbit TypeScript runtime:", err);
  process.exit(1);
});
