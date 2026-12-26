# `create-modular-monolith`

```text
     ▄▄█▄▄       █▄ ▄█ ▄▀▀▄ █▀▀▄ █  █ █    ▄▀▀▄ █▀▀▄
  ▄▀▀█████▀▀▄    █ ▀ █ █  █ █  █ █  █ █    █▄▄█ █▄▄▀
  ███▄▄●▄▄███    █   █ ▀▄▄▀ █▄▄▀ ▀▄▄▀ █▄▄▄ █  █ █  █
  ▀████ ████▀    █▄ ▄█ ▄▀▀▄ █▄ █ ▄▀▀▄ █    ▀█▀ ▀▀█▀▀ █  █
     ▀▀ ▀▀       █ ▀ █ █  █ █ ▀█ █  █ █     █    █   █▄▄█
                 █   █ ▀▄▄▀ █  █ ▀▄▄▀ █▄▄▄ ▄█▄   █   █  █
                 SOFTWARE FACTORY · .NET · RUST · GO · TS · PYTHON · JAVA · KOTLIN
```

Scaffold a production-grade **Modular Monolith Software Factory** in **`.NET`, `Rust`, `Go`, `TypeScript`, `Python`, `Java`, or `Kotlin`**—promoted cleanly to your project root with **zero unused runtimes**:

- **Strict Bounded Context Isolation**: every module has `Contracts` (integration events + read-only public API), `Domain`, `Features` (one file per use case) and `Database`, and other modules may only use its `Contracts`. Enforced by native architecture tests (NetArchTest, a Rust test crate, `go/ast`, the TypeScript compiler API, Python `ast`, ArchUnit)
- **PostgreSQL 18 Schema-per-Module** (`0` tables in `public`, static `<schema>.<table>` SQL scanner)
- **Topic Pub/Sub Event Bus**: in-memory bounded channels by default (`System.Threading.Channels`, `tokio::sync::mpsc`, Go `chan`, `BoundedAsyncChannel`, `asyncio.Queue`, `LinkedBlockingQueue`) or RabbitMQ with `--event-bus rabbitmq`, fed by a transactional outbox (`FOR UPDATE SKIP LOCKED`) and consumed through a claim-first idempotent inbox
- **Traefik v3 Strangler-Fig Edge Gateway** (`infra/gateway/`) with a route per module, so client URLs stay the same if a module later moves into its own service
- **Grafana OpenTelemetry Stack (`grafana/otel-lgtm`)** on `:3001` (`OTLP :4317/:4318`) with **Grafana MCP (`.mcp.json`)** + zero-auth HTTP query skill
- **Universal AI Agent Compatibility** (`AGENTS.md`, `CLAUDE.md`, `.mcp.json`, and `.agents/skills/*/SKILL.md`) — works out of the box with Claude Code, Cursor, Codex, Antigravity, Windsurf, Zed, and OpenCode

## Quickstart

```sh
# Interactive wizard
npx create-modular-monolith@latest

# Or non-interactive with flags
npx create-modular-monolith@latest my-app --runtime rust
npx create-modular-monolith@latest my-app --runtime dotnet --mode skeleton
npx create-modular-monolith@latest my-app --runtime go --auth oidc --oidc-provider keycloak
npx create-modular-monolith@latest my-app --runtime go --auth oidc --oidc-provider clerk --no-ui
npx create-modular-monolith@latest my-app --runtime java --event-bus rabbitmq
npx create-modular-monolith@latest my-app --runtime kotlin
```

Also works with `npm create modular-monolith@latest`, `pnpm create modular-monolith`, and `bun create modular-monolith`.

## Options

| Flag | Values | Description |
| :--- | :--- | :--- |
| `-r, --runtime <lang>` | `dotnet`, `rust`, `go`, `typescript`, `python`, `java`, `kotlin` | Promotes ONLY the chosen runtime to the project root. |
| `-m, --mode <mode>` | `reference` *(default)*, `skeleton` | `reference` includes all 5 modules (`Users` and four commerce modules); `skeleton` strips down to `Users` + Common Kernel + `DOMAIN_BRIEF.md` for greenfield apps. |
| `--skeleton` | — | Shorthand for `--mode skeleton`. |
| `--auth <mode>` | `local-jwt` *(default)*, `oidc` | Configures built-in `Argon2id` + `HS512` JWT or external OIDC IdP. |
| `--oidc-provider <idp>` | `keycloak` *(local Docker)*, `clerk`, `auth0`, `entra`, `cognito`, `workos`, `supabase`, `zitadel` | When using `--auth oidc`: `keycloak` wires a ready-to-run local Docker Keycloak container + `modular-monolith` realm; all other providers generate pre-filled manual `.env.example` templates. |
| `--event-bus <bus>` | `in-memory` *(default)*, `rabbitmq` | `in-memory` routes integration events through bounded in-process channels. `rabbitmq` adds a RabbitMQ 4.4 container and uses a durable topic exchange with one queue and dead-letter queue per subscription. Either way the outbox (`FOR UPDATE SKIP LOCKED`) and the inbox guarantee at-least-once, idempotent delivery. Switch later with `EVENTBUS_TRANSPORT`. |
| `--ui` / `--no-ui` | — | Include or omit the React 19 + TailwindCSS v4 operations console (`reference` mode only). |
| `-y, --yes` | — | Skip interactive prompts and accept defaults. |

## Check module boundaries in any repository

`check` enforces the modular monolith rules on an existing codebase, in .NET, Rust, Go, TypeScript/JavaScript, Python, Java and Kotlin, from one manifest file. It needs only Node, runs in seconds, and does not build your code.

```sh
npx create-modular-monolith@latest check --init   # writes a starter modular-monolith.json from your modules folders
npx create-modular-monolith@latest check          # report violations, exit code 1 if there are any
npx create-modular-monolith@latest check --json   # the same as JSON, for CI and coding agents
```

`modular-monolith.json`:

```json
{
  "version": 1,
  "roots": ["src/Modules"],
  "publicParts": ["contracts"],
  "requiredParts": ["contracts", "domain", "features", "database"],
  "modules": [
    { "name": "catalog", "schema": "catalog", "dependsOn": [] },
    { "name": "orders", "schema": "orders", "dependsOn": ["catalog"] }
  ]
}
```

- `roots`: folders whose subfolders are modules. A module can live under several roots (one per language, for example).
- `requireAllRoots` (optional) requires each module under every root when true. Leave it off for projects that split modules across roots.
- `publicParts`: the subfolders other modules may use. Everything else in a module is internal.
- `hostParts` (optional): extra parts that host code (outside every module) may use, such as `["Application"]` when controllers send commands. By default host code may use only a module's root and public parts.
- `dependsOn` (optional): the modules whose public parts this module may use. Leave it out to allow any.
- `schema` (optional): the PostgreSQL schema the module owns. Turns on the SQL rules for that module. Schema names must be unique. The public schema is reserved.
- `exclude` (optional): globs to skip, such as `"src/Legacy/**"`. Test folders and test files are skipped by default.
- `sql` (optional): `{ "enabled": false }` turns the SQL rules off; `{ "allowUnqualified": ["dual"] }` allows table names without a schema.
- `anchors` (optional): the name segments that come right before a module name in imports and namespaces. By default these are the root folder names (`Modules`, `modules`), `crate`, and the Cargo crate name.

| Rule | What it reports |
| :--- | :--- |
| `MM001` | A module uses another module's internals instead of its public parts |
| `MM002` | A module uses a module that is not in its `dependsOn` |
| `MM003` | Host code (outside every module) uses a module's internals. The module root and public parts are fine. |
| `MM004` | A module folder is missing a required part |
| `MM005` | A required module folder is missing |
| `MM006` | A folder under a root is not in the manifest |
| `MM007` | A root in the manifest does not exist |
| `MM010` | SQL in a module uses or creates another module's schema |
| `MM011` | SQL uses the `public` schema |
| `MM012` | SQL names a table without a schema |

The SQL rules cover source literals and standalone SQL files under a module. To check scripts in a shared directory, map each path or glob to one module. Use the top-level exclude list to skip generated copies.

~~~json
{
  "sql": { "files": { "db/orders/**/*.sql": "orders", "db/catalog.sql": "catalog" } },
  "exclude": ["**/generated.sql"]
}
~~~

The checker reads imports, `using` directives, qualified names and string literals with a small lexer per language. It does not resolve types, so it cannot see a dependency that only arrives through reflection, dependency injection or a generated file. It reads a query that is concatenated from several strings as one, but it can't follow a table name that is held in a variable. Keep each runtime's native architecture tests for the deeper rules (layer purity, lock order and so on).

## Field Guide & Architecture Docs

Visit **[https://modularmonolith.com](https://modularmonolith.com)** for deep-dive guides, runtime comparisons, and architecture blueprints.
