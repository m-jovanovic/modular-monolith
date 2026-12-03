export const RUNTIMES = [
  {
    id: "dotnet",
    label: ".NET 11 (C# 15)",
    stack: "ASP.NET Core Minimal API · EF Core 11 + Dapper · C# 15 union Result",
    channel: "System.Threading.Channels",
    guardrail: "NetArchTest + Roslyn/SonarAnalyzer (0 warnings)",
    verifyCmd: "./verify.ps1",
    verifySh: "./verify.sh",
  },
  {
    id: "rust",
    label: "Rust",
    stack: "Multi-Crate Cargo Workspace · Axum 0.8 · SQLx Postgres",
    channel: "tokio::sync::mpsc::channel",
    guardrail: "crates/architecture-tests + cargo clippy -D warnings",
    verifyCmd: "./verify.ps1",
    verifySh: "./verify.sh",
  },
  {
    id: "go",
    label: "Go 1.24",
    stack: "internal/modules/* · net/http ServeMux · jackc/pgx v5",
    channel: "Buffered chan Envelope",
    guardrail: "go/ast boundary & SQL scanner + go vet",
    verifyCmd: "./verify.ps1",
    verifySh: "./verify.sh",
  },
  {
    id: "typescript",
    label: "TypeScript 5.8 (Node 24)",
    stack: "Node 24 · Hono · pg Pool · strict TypeScript",
    channel: "BoundedAsyncChannel<Envelope>",
    guardrail: "ts.createSourceFile AST/SQL scanner + tsc --strict",
    verifyCmd: "./verify.ps1",
    verifySh: "./verify.sh",
  },
  {
    id: "python",
    label: "Python 3.13",
    stack: "FastAPI + Uvicorn · psycopg v3 AsyncConnectionPool",
    channel: "asyncio.Queue(maxsize)",
    guardrail: "Python ast import/SQL scanner + ruff check",
    verifyCmd: "./verify.ps1",
    verifySh: "./verify.sh",
  },
  {
    id: "java",
    label: "Java 21 LTS",
    stack: "Spring Boot 3.4 · Virtual Threads · JdbcTemplate",
    channel: "LinkedBlockingQueue<Envelope>",
    guardrail: "ArchUnit + SQL scanner + javac -Werror",
    verifyCmd: "./verify.ps1",
    verifySh: "./verify.sh",
  },
];

export const RUNTIME_IDS = RUNTIMES.map((r) => r.id);

export function getRuntimeDescriptor(id) {
  const normalized = String(id ?? "").trim().toLowerCase();
  const aliases = {
    csharp: "dotnet",
    "c#": "dotnet",
    net: "dotnet",
    ".net": "dotnet",
    golang: "go",
    ts: "typescript",
    node: "typescript",
    py: "python",
    jvm: "java",
  };
  const target = aliases[normalized] ?? normalized;
  return RUNTIMES.find((r) => r.id === target) ?? null;
}

export function supportsColor(stream = process.stdout, env = process.env) {
  if (env.NO_COLOR !== undefined && env.NO_COLOR !== "") {
    return false;
  }
  if (env.FORCE_COLOR !== undefined && env.FORCE_COLOR !== "0") {
    return true;
  }
  return Boolean(stream && stream.isTTY);
}

export function createPalette(enabled) {
  if (!enabled) {
    const id = (s) => String(s);
    return {
      bold: id,
      dim: id,
      amber: id,
      sage: id,
      mint: id,
      cream: id,
      cyan: id,
      green: id,
    };
  }
  const wrap = (open, close = "\x1b[0m") => (s) => `${open}${s}${close}`;
  return {
    bold: wrap("\x1b[1m"),
    dim: wrap("\x1b[2m"),
    amber: wrap("\x1b[38;5;222m"),
    sage: wrap("\x1b[38;5;151m"),
    mint: wrap("\x1b[38;5;115m"),
    cream: wrap("\x1b[1;97m"),
    cyan: wrap("\x1b[36m"),
    green: wrap("\x1b[32m"),
  };
}

export const PLAIN_ASCII_LINES = [
  "    ╭───◈───╮     ▄▀▀▄ █▀▀▄ █▀▀▄ ▀█▀ ▀▀█▀▀",
  "  ╭─┤ ██ ██ ├─╮   █  █ █▄▄▀ █▀▀▄  █    █",
  "  ╰─┤ ██ ██ ├─╯   ▀▄▄▀ █  █ █▄▄▀ ▄█▄   █",
  "    ╰───◈───╯     MODULAR MONOLITH · SOFTWARE FACTORY",
];

export function renderBanner({ color = supportsColor() } = {}) {
  const c = createPalette(color);
  const lines = [
    `    ${c.amber("╭───◈───╮")}     ${c.cream("▄▀▀▄ █▀▀▄ █▀▀▄ ▀█▀ ▀▀█▀▀")}`,
    `  ${c.amber("╭─┤")} ${c.sage("██")} ${c.cream("██")} ${c.amber("├─╮")}   ${c.cream("█  █ █▄▄▀ █▀▀▄  █    █")}`,
    `  ${c.amber("╰─┤")} ${c.cream("██")} ${c.mint("██")} ${c.amber("├─╯")}   ${c.cream("▀▄▄▀ █  █ █▄▄▀ ▄█▄   █")}`,
    `    ${c.amber("╰───◈───╯")}     ${c.mint("MODULAR MONOLITH · SOFTWARE FACTORY")}`,
  ];
  return `\n${lines.join("\n")}\n`;
}
