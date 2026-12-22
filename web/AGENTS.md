# Operations console (`web/`)

React 19, TypeScript, Vite and Tailwind CSS v4. `npm run build` type-checks and bundles; `npm run test:coverage` needs 98% line and 94% branch coverage.

- All `fetch` calls and API types live in `src/api.ts`, which also turns `ProblemDetails` into the errors the UI shows.
- Hide an action the user has no permission for. The codes come from the session and match the ones on the backend's endpoints.
- Work in other modules finishes after the response (an order goes from `PendingStock` to `Confirmed`), so refresh again shortly after a command that starts it.
- A new API path outside `/api/`, `/health` and `/ready` needs a proxy entry in both `nginx.conf` and `vite.config.ts`.
