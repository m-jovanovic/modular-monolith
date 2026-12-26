import type { ServerType } from "@hono/node-server";

/**
 * Stops accepting connections and waits for in-flight requests, for at most `deadlineMs`.
 *
 * `server.close()` waits for every connection that is not idle at that moment, and a busy client or a gateway keeps
 * sending requests on the ones it has. So each request from now on is answered with `Connection: close`, and a
 * connection that falls idle is closed.
 */
export function closeServer(server: ServerType, deadlineMs: number): Promise<void> {
  return new Promise((resolve) => {
    server.prependListener("request", (_request, response) => {
      response.setHeader("Connection", "close");
    });
    const closeIdle = setInterval(() => {
      if ("closeIdleConnections" in server) {
        server.closeIdleConnections();
      }
    }, 100);
    const deadline = setTimeout(() => {
      if ("closeAllConnections" in server) {
        server.closeAllConnections();
      }
      finish();
    }, deadlineMs);
    const finish = (): void => {
      clearInterval(closeIdle);
      clearTimeout(deadline);
      resolve();
    };
    server.close(finish);
  });
}
