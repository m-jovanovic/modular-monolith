import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { PassThrough } from "node:stream";
import { after, describe, it } from "node:test";
import { fileURLToPath } from "node:url";
import {
  CHECK_HELP,
  ManifestError,
  discoverRoots,
  findManifest,
  initManifest,
  loadManifest,
  looksLikeSql,
  parseCheckArgs,
  runCheck,
  runCheckCommand,
} from "../src/check.mjs";
import { createPalette } from "../src/banner.mjs";
import { runCli } from "../src/cli.mjs";
import { expandRustUseTree, extractReferences, lexSource } from "../src/source-scan.mjs";

const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const CLI_ROOT = path.resolve(THIS_DIR, "..");
const BIN_PATH = path.join(CLI_ROOT, "bin", "create-modular-monolith.mjs");
const REPO_ROOT = path.resolve(CLI_ROOT, "..", "..");
const TMP_ROOT = fs.mkdtempSync(path.join(os.tmpdir(), "cmm-check-test-"));
const plain = createPalette(false);

after(() => fs.rmSync(TMP_ROOT, { recursive: true, force: true }));

let fixtureCount = 0;
function writeTree(files) {
  fixtureCount += 1;
  const root = path.join(TMP_ROOT, `repo-${fixtureCount}`);
  for (const [rel, content] of Object.entries(files)) {
    const abs = path.join(root, rel);
    fs.mkdirSync(path.dirname(abs), { recursive: true });
    fs.writeFileSync(abs, typeof content === "string" ? content : JSON.stringify(content, null, 2));
  }
  return root;
}

const PARTS = ["contracts", "domain", "features", "database"];
function moduleSkeleton(root, names, ext, { capitalize = false } = {}) {
  const files = {};
  for (const name of names) {
    const dir = capitalize ? name[0].toUpperCase() + name.slice(1) : name;
    for (const part of PARTS) {
      const p = capitalize ? part[0].toUpperCase() + part.slice(1) : part;
      files[`${root}/${dir}/${p}/keep${ext}`] = "";
    }
  }
  return files;
}

const manifest = (roots, extra = {}) => ({
  version: 1,
  roots,
  modules: [
    { name: "orders", schema: "orders", dependsOn: ["catalog"] },
    { name: "catalog", schema: "catalog", dependsOn: [] },
    { name: "billing", schema: "billing", dependsOn: [] },
  ],
  ...extra,
});

function rulesOf(result) {
  return result.violations.map((v) => `${v.rule} ${v.file}${v.line ? `:${v.line}` : ""}`);
}

async function runCommand(argv, cwd) {
  const output = new PassThrough();
  let text = "";
  output.on("data", (chunk) => {
    text += chunk;
  });
  const code = await runCheckCommand(argv, { output, c: plain, cwd });
  return { code, text };
}

describe("check: the template repository", () => {
  it("has a manifest and no violations in any of the seven runtimes", () => {
    const result = runCheck({ manifestPath: path.join(REPO_ROOT, "modular-monolith.json") });
    assert.deepEqual(rulesOf(result), []);
    const config = loadManifest(path.join(REPO_ROOT, "modular-monolith.json"));
    assert.equal(config.requireAllRoots, true);
    assert.equal(result.modules.length, config.modules.length);
    for (const mod of result.modules) {
      assert.equal(mod.folders.length, config.roots.length, `${mod.name} should have one folder per runtime`);
    }
    assert.ok(result.filesScanned > 500);
  });
});

describe("check: module boundaries", () => {
  it("flags C# usings of another module's internals and undeclared dependencies", () => {
    const root = writeTree({
      "modular-monolith.json": manifest(["src/Modules"], { hostParts: ["Features"] }),
      ...moduleSkeleton("src/Modules", ["orders", "catalog", "billing"], ".cs", { capitalize: true }),
      "src/Modules/Orders/Features/PlaceOrder.cs": [
        "using App.Modules.Catalog.Contracts;", // allowed
        "/* the next line is still a comment",
        "   using App.Modules.Billing.Domain; */",
        "using App.Modules.Catalog.Domain;", // MM001
        "using App.Modules.Billing.Contracts;", // MM002
        "// using App.Modules.Billing.Domain; is only a comment",
        'var s = "App.Modules.Billing.Domain is only a string";',
        "namespace App.Modules.Orders.Features;",
      ].join("\n"),
      "src/Program.cs": [
        "using App.Modules.Orders;", // root: allowed for host
        "using App.Modules.Orders.Contracts;", // allowed
        "using App.Modules.Orders.Database;", // MM003
      ].join("\n"),
      "tests/ArchTests.cs": "using App.Modules.Orders.Domain;",
      "src/Endpoints.cs": "using App.Modules.Orders.Features.PlaceOrder;",
      "src/Modules/Orders/Features/PlaceOrderTests.cs": "using App.Modules.Catalog.Domain;",
    });
    const result = runCheck({ manifestPath: path.join(root, "modular-monolith.json") });
    assert.deepEqual(rulesOf(result), [
      "MM001 src/Modules/Orders/Features/PlaceOrder.cs:4",
      "MM002 src/Modules/Orders/Features/PlaceOrder.cs:5",
      "MM003 src/Program.cs:3",
    ]);
  });

  it("flags Java, Go, Rust, Python and TypeScript references", () => {
    const root = writeTree({
      "modular-monolith.json": manifest([
        "java/src/main/java/app/modules",
        "go/internal/modules",
        "rust/crates/modules/src",
        "py/app/modules",
        "ts/src/modules",
      ]),
      ...moduleSkeleton("java/src/main/java/app/modules", ["orders", "catalog", "billing"], ".java"),
      ...moduleSkeleton("go/internal/modules", ["orders", "catalog", "billing"], ".go"),
      ...moduleSkeleton("rust/crates/modules/src", ["orders", "catalog", "billing"], ".rs"),
      ...moduleSkeleton("py/app/modules", ["orders", "catalog", "billing"], ".py"),
      ...moduleSkeleton("ts/src/modules", ["orders", "catalog", "billing"], ".ts"),
      "rust/crates/modules/Cargo.toml": '[package]\nname = "app-modules"\n',
      "java/src/main/java/app/modules/orders/features/Place.java": [
        "package app.modules.orders.features;",
        "import app.modules.catalog.contracts.CatalogApi;",
        "import app.modules.catalog.domain.Product;",
        "class Place { char c = 'x'; String s = \"\"\"\n  text block app.modules.billing.domain\n\"\"\"; }",
      ].join("\n"),
      "go/internal/modules/orders/features/place.go": [
        "package features",
        'import "example.com/app/internal/modules/catalog/contracts"',
        "import (",
        '  "fmt"',
        '  billing "example.com/app/internal/modules/billing/domain"',
        ")",
        "var r = 'x'",
      ].join("\n"),
      "rust/crates/modules/src/orders/features/place.rs": [
        "use crate::{catalog::contracts::Api, billing::{domain::Invoice, contracts::Event}};",
        "use crate::orders::domain::Order;",
        "fn f<'a>(x: &'a str) -> char { let _ = r#\"crate::billing::domain\"#; 'y' }",
      ].join("\n"),
      "rust/crates/api/src/main.rs": "use app_modules::orders::database::OrdersDb;\nuse app_modules::orders::migrate;\n",
      "py/app/modules/orders/features/place.py": [
        "from app.modules.catalog.contracts import Api",
        "from ...catalog.domain import Product",
        "import app.modules.billing.contracts",
        "from .. import domain",
        "# from app.modules.billing.domain import X",
        "x = r'app.modules.billing.domain'",
        'y = """',
        "from app.modules.billing.domain import X",
        '"""',
      ].join("\n"),
      "ts/src/modules/orders/features/place.ts": [
        'import { Api } from "../../catalog/contracts/index.js";',
        'import type { Product } from "../../catalog/domain/product.js";',
        'export { X } from "../../billing/contracts/index.js";',
        "const m = await import('../../billing/domain/x.js');",
        "const s = `../../billing/domain/${m}`;",
        "/* import x from '../../billing/domain/y.js' */",
      ].join("\n"),
      "ts/src/api/app.ts": 'import { ordersModule } from "../modules/orders/index.js";\nimport "../modules/orders/domain/order.js";\n',
    });
    const result = runCheck({ manifestPath: path.join(root, "modular-monolith.json") });
    assert.deepEqual(rulesOf(result), [
      "MM001 go/internal/modules/orders/features/place.go:5",
      "MM001 java/src/main/java/app/modules/orders/features/Place.java:3",
      "MM001 py/app/modules/orders/features/place.py:2",
      "MM001 rust/crates/modules/src/orders/features/place.rs:1",
      "MM001 ts/src/modules/orders/features/place.ts:2",
      "MM001 ts/src/modules/orders/features/place.ts:4",
      "MM002 py/app/modules/orders/features/place.py:3",
      "MM002 rust/crates/modules/src/orders/features/place.rs:1",
      "MM002 ts/src/modules/orders/features/place.ts:3",
      "MM003 rust/crates/api/src/main.rs:1",
      "MM003 ts/src/api/app.ts:2",
    ]);
  });

  it("reports structural problems: missing parts, unknown folders, missing modules and roots", () => {
    const root = writeTree({
      "modular-monolith.json": manifest(["src/modules", "missing/root"], { exclude: ["src/modules/legacy/**"] }),
      ...moduleSkeleton("src/modules", ["orders", "catalog"], ".ts"),
      "src/modules/orders/contracts/keep.ts": "",
      ...Object.fromEntries(Array.from({ length: 2000 }, (_, i) => ["src/modules/shipping/" + i + ".txt", ""])),
      "src/modules/shipping/nested/index.ts": "export {};",
      "src/modules/docs-only/README.md": "",
      "src/modules/legacy/old.ts": 'import "../catalog/domain/x.js";',
    });
    fs.rmSync(path.join(root, "src/modules/catalog/database"), { recursive: true });
    const result = runCheck({ manifestPath: path.join(root, "modular-monolith.json") });
    assert.deepEqual(rulesOf(result), [
      "MM004 src/modules/catalog",
      "MM005 modular-monolith.json",
      "MM006 src/modules/legacy",
      "MM006 src/modules/shipping",
      "MM007 missing/root",
    ]);
  });
});

describe("check: schema-per-module SQL", () => {
  it("flags foreign schemas, the public schema and unqualified tables", () => {
    const root = writeTree({
      "modular-monolith.json": manifest(["modules"], { sql: { allowUnqualified: ["dual"] } }),
      ...moduleSkeleton("modules", ["orders", "catalog", "billing"], ".py"),
      "modules/orders/database/orders_db.py": [
        'A = "SELECT id FROM orders.orders o JOIN catalog.products p ON p.id = o.product_id"',
        'B = "INSERT INTO public.audit (id) VALUES (1)"',
        'C = """',
        "  WITH recent AS (SELECT id FROM orders.orders)",
        "  SELECT r.id FROM recent r",
        "  JOIN LATERAL (SELECT 1) x ON true",
        "  CROSS JOIN unnest(%s) AS ids",
        "  WHERE EXTRACT(EPOCH FROM o.created_at) > 0 AND a IS DISTINCT FROM b",
        "  FOR UPDATE OF o SKIP LOCKED",
        '"""',
        'D = "UPDATE order_lines SET qty = 1 WHERE id = %s"',
        'E = "DELETE FROM orders.outbox_messages WHERE note = \'from billing.invoices\'"',
        'F = "SELECT 1 FROM dual"',
        'G = "CREATE SCHEMA IF NOT EXISTS billing"',
        'H = "Pick a product from the list."',
        'I = "INSERT INTO orders.inbox (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET id = 1"',
        "J = f\"SELECT * FROM {schema}.orders\"",
        'K = "SELECT c.id FROM orders.x c WHERE c.id IN (SELECT id FROM billing.invoices)"',
        'L = "SELECT 1 FROM orders.\\"__history\\" WHERE 1 = 1"',
      ].join("\n"),
      "app/host.py": 'Q = "SELECT * FROM billing.invoices"',
    });
    const result = runCheck({ manifestPath: path.join(root, "modular-monolith.json") });
    assert.deepEqual(rulesOf(result), [
      "MM010 modules/orders/database/orders_db.py:1",
      "MM010 modules/orders/database/orders_db.py:14",
      "MM010 modules/orders/database/orders_db.py:18",
      "MM011 modules/orders/database/orders_db.py:2",
      "MM012 modules/orders/database/orders_db.py:11",
    ]);
  });

  it("can be turned off", () => {
    const root = writeTree({
      "modular-monolith.json": manifest(["modules"], { sql: { enabled: false } }),
      ...moduleSkeleton("modules", ["orders", "catalog", "billing"], ".go"),
      "modules/orders/database/db.go": "package database\nconst q = `SELECT * FROM billing.invoices`\n",
    });
    assert.deepEqual(rulesOf(runCheck({ manifestPath: path.join(root, "modular-monolith.json") })), []);
  });

  it("recognises SQL statements", () => {
    assert.equal(looksLikeSql("SELECT a FROM b"), true);
    assert.equal(looksLikeSql("update orders.orders o set x = 1"), true);
    assert.equal(looksLikeSql("ALTER TABLE x ADD y int"), true);
    assert.equal(looksLikeSql("Please update your profile"), false);
  });
});

describe("check: SQL split over several strings", () => {
  const cases = {
    java: ["orders/database/Reads.java", [
      "class Reads {",
      "  String one = \"SELECT \" + HEAD + \", i.* FROM orders.orders o LEFT JOIN catalog.products p ON true\" + ITEMS + filters.where();",
      "  String two = \"SELECT o.id FROM orders.orders o \"",
      "      + where(a, b[0])",
      "      + \" JOIN \"",
      "      + \"billing.invoices i ON true\";",
      "  String fine = \"SELECT \" + HEAD + \" FROM orders.\" + table + \" WHERE \" + \"id = ?\";",
      "  String dynamic = \"SELECT 1 FROM \" + table + \" WHERE id = 1\";",
      "  String log = \"Read \" + n + \" rows from catalog.csv\";",
      "}",
    ], ["MM010:2", "MM010:5"]],
    csharp: ["orders/database/Reads.cs", [
      "var a = \"SELECT o.id \" +",
      "    $\"FROM orders.orders o \" +",
      "    \"JOIN order_items i ON true\";",
    ], ["MM012:3"]],
    go: ["orders/database/reads.go", [
      "package database",
      "var a = `SELECT o.id",
      "  FROM orders.orders o ` + columns + ` JOIN",
      "  catalog.products p ON true`",
    ], ["MM010:3"]],
    typescript: ["orders/database/reads.ts", [
      "const a = 'SELECT o.id ' + `FROM orders.orders o ` + \"JOIN public.audit a ON true\";",
      "const b = ['SELECT 1', 'FROM somewhere'];",
    ], ["MM011:1"]],
    python: ["orders/database/reads.py", [
      "a = (",
      "    'SELECT o.id '",
      "    f'FROM orders.orders o '",
      "    'JOIN catalog.products p ON true'",
      ")",
      "b = 'SELECT 1 ' 'FROM audit'",
      "'SELECT 1'",
      "'FROM elsewhere'",
    ], ["MM010:4", "MM012:6"]],
    rust: ["orders/database/reads.rs", [
      "const A: &str = concat!(",
      "    \"SELECT o.id FROM orders.orders o \",",
      "    items!(\"o.id\"),",
      "    \" JOIN \", \"catalog.products p ON true\"",
      ");",
      "fn f() { g(\"SELECT 1\", \"FROM nowhere\"); }",
    ], ["MM010:4"]],
  };
  for (const [language, [file, lines, expected]] of Object.entries(cases)) {
    it(`reads a joined query whole in ${language}`, () => {
      const root = writeTree({
        "modular-monolith.json": manifest(["modules"]),
        ...moduleSkeleton("modules", ["orders", "catalog", "billing"], path.extname(file)),
        [`modules/${file}`]: lines.join("\n"),
      });
      const result = runCheck({ manifestPath: path.join(root, "modular-monolith.json") });
      assert.deepEqual(result.violations.map((v) => `${v.rule}:${v.line}`), expected);
    });
  }

  it("reads parts of a query that it can't join, and escaped line breaks", () => {
    const root = writeTree({
      "modular-monolith.json": manifest(["modules"]),
      ...moduleSkeleton("modules", ["orders", "catalog", "billing"], ".java"),
      "modules/orders/database/Reads.java": [
        "sql.append(\", i.* FROM catalog.products i\");",
        "sql.append(\"SELECT 1 -- note\\nFROM billing.invoices\");",
        "log.info(\"Copied FROM somewhere.else\");",
      ].join("\n"),
    });
    const result = runCheck({ manifestPath: path.join(root, "modular-monolith.json") });
    assert.deepEqual(result.violations.map((v) => `${v.rule}:${v.line}`), ["MM010:1", "MM010:2"]);
  });
});

describe("check: source scanning", () => {
  it("expands Rust use trees", () => {
    assert.deepEqual(expandRustUseTree("crate::{a::b, c::{self, d as e}}"), [
      ["crate", "a", "b"],
      ["crate", "c"],
      ["crate", "c", "d"],
    ]);
  });

  it("separates strings and comments in C# and keeps line numbers", () => {
    const text = 'var a = @"x ""y"" z";\nvar b = $"""\n  raw {a}\n  """;\nvar c = $@"p";\n/* block\n */ var d = \'q\';';
    const { strings, code } = lexSource(text, "csharp");
    assert.deepEqual(
      strings.map((s) => s.value),
      ['x "y" z', "\n  raw {a}\n  ", "p"],
    );
    assert.equal(code.split("\n").length, text.split("\n").length);
  });

  it("reads Go raw strings, Rust byte strings and unterminated input", () => {
    assert.deepEqual(
      lexSource("x := `a\nb` + \"c\\\"d\"", "go").strings.map((s) => s.value),
      ["a\nb", 'c\\"d'],
    );
    assert.deepEqual(
      lexSource('let a = br#"x"#; let b = "y', "rust").strings.map((s) => s.value),
      ["x", "y"],
    );
    assert.deepEqual(lexSource("s = '''abc", "python").strings.map((s) => s.value), ["abc"]);
    assert.deepEqual(lexSource('var s = """abc', "java").strings.map((s) => s.value), ["abc"]);
    assert.deepEqual(lexSource('var s = $"""abc', "csharp").strings.map((s) => s.value), ["abc"]);
    assert.deepEqual(lexSource("let s = r#\"abc", "rust").strings.map((s) => s.value), ["abc"]);
    assert.deepEqual(lexSource("/* open", "typescript").strings, []);
  });

  it("reads the code around JavaScript regular expressions that hold quotes", () => {
    const values = (text) => lexSource(text, "typescript").strings.map((s) => s.value);
    assert.deepEqual(values('const s = v.replace(/`/g, "");\nconst q = `SELECT 1`;'), ["", "SELECT 1"]);
    assert.deepEqual(values("return /[/'\"]\\/`/.test(v) ? `a` : 'b';"), ["a", "b"]);
    assert.deepEqual(values('const n = (a + b) / 2, r = i++ / c / "d".length;'), ["d"]);
    assert.deepEqual(values('<a b="x" /> <p>{y}</p> "z" / 2'), ["x", "z"]);
  });

  it("flags Kotlin references across module internals", () => {
    const modules = "kt/src/main/kotlin/app/modules";
    const root = writeTree({
      "modular-monolith.json": manifest([modules]),
      ...moduleSkeleton(modules, ["orders", "catalog", "billing"], ".kt"),
      [`${modules}/orders/features/Place.kt`]: [
        "package app.modules.orders.features",
        "import app.modules.catalog.contracts.CatalogApi",
        "import app.modules.catalog.domain.Product as Item",
        "/* outer /* nested */ app.modules.billing.domain */",
        'val note = """raw app.modules.billing.domain "quoted""""',
        'val hint = "see ${label("app.modules.billing.domain")} app.modules.billing.domain"',
      ].join("\n"),
    });
    const result = runCheck({ manifestPath: path.join(root, "modular-monolith.json") });
    assert.deepEqual(rulesOf(result), [`MM001 ${modules}/orders/features/Place.kt:3`]);
  });

  it("reads Kotlin templates, raw strings and nested comments", () => {
    const values = (text) => lexSource(text, "kotlin").strings.map((s) => s.value);
    assert.deepEqual(values('val a = "x ${f("}") + g { 1 }} y"; val b = "z"'), ['x ${f("}") + g { 1 }} y', "z"]);
    assert.deepEqual(values('val a = """SELECT "Id" FROM users.users""""'), ['SELECT "Id" FROM users.users"']);
    assert.deepEqual(values('val a = "a\\"b"'), ['a\\"b']);
    assert.deepEqual(values('val a = "open ${x'), ["open ${x"]);
    assert.deepEqual(values('val a = """open'), ["open"]);
    assert.equal(values('val a = "line\nval b = 1').length, 1);
    assert.equal(lexSource("/* a /* b */ c */ d", "kotlin").code.trim(), "d");
    assert.equal(lexSource("/* open /* b */", "kotlin").code.trim(), "");
  });

  it("finds Python plain imports, including several on one line", () => {
    const { refs } = extractReferences({
      text: "import a.b, c.d as e\n",
      language: "python",
      filePath: "/x/y.py",
    });
    assert.deepEqual(
      refs.map((r) => r.segments.join(".")),
      ["a.b", "c.d"],
    );
  });

  it("treats non-relative TypeScript specifiers as segments", () => {
    const { refs } = extractReferences({
      text: 'import x from "@app/modules/orders/domain";\nconst y = require("z");',
      language: "typescript",
      filePath: "/x/y.ts",
    });
    assert.deepEqual(
      refs.map((r) => r.segments.join("/")),
      ["@app/modules/orders/domain", "z"],
    );
  });
});

describe("check: manifest", () => {
  it("rejects invalid manifests with every problem listed", () => {
    const root = writeTree({
      "modular-monolith.json": {
        version: 2,
        roots: [],
        modules: [
          { name: "a", schema: "Bad-Schema", dependsOn: "b" },
          { name: "A" },
          { schema: "x" },
          { name: "c", dependsOn: ["ghost"] },
        ],
      },
    });
    assert.throws(
      () => loadManifest(path.join(root, "modular-monolith.json")),
      (error) =>
        error instanceof ManifestError &&
        /version/.test(error.message) &&
        /roots/.test(error.message) &&
        /schema must be/.test(error.message) &&
        /dependsOn must be/.test(error.message) &&
        /declared twice/.test(error.message) &&
        /name is required/.test(error.message) &&
        /unknown module 'ghost'/.test(error.message),
    );
    const broken = writeTree({ "modular-monolith.json": "{ not json" });
    assert.throws(() => loadManifest(path.join(broken, "modular-monolith.json")), /Could not read/);
    const empty = writeTree({ "modular-monolith.json": { version: 1, roots: ["x"] } });
    assert.throws(() => loadManifest(path.join(empty, "modular-monolith.json")), /modules/);
  });

  it("is written by --init with schema names that check accepts", async () => {
    const root = writeTree(moduleSkeleton("src/Modules", ["Acme.Orders", "2Orders", "Order Lines"], ".cs"));
    await runCommand(["--init"], root);
    const written = loadManifest(path.join(root, "modular-monolith.json"));
    assert.deepEqual(written.modules.map((m) => m.schema).sort(), ["_2_orders", "acme_orders", "order_lines"]);
  });

  it("is found in a parent folder", () => {
    const root = writeTree({ "modular-monolith.json": manifest(["m"]), "a/b/c.txt": "" });
    assert.equal(findManifest(path.join(root, "a", "b")), path.join(root, "modular-monolith.json"));
    assert.equal(findManifest(path.parse(TMP_ROOT).root), null);
  });

  it("is written by --init from the module folders it discovers", async () => {
    const root = writeTree({
      ...moduleSkeleton("src/Modules", ["Orders", "OrderLines"], ".cs"),
      ...moduleSkeleton("go/internal/modules", ["orders"], ".go"),
      ...moduleSkeleton("rust/crates/modules/src", ["orders"], ".rs"),
      "src/Modules/Docs/readme.md": "",
      "node_modules/pkg/modules/x/index.js": "",
    });
    assert.deepEqual(
      discoverRoots(root).map((r) => r.root).sort(),
      ["go/internal/modules", "rust/crates/modules/src", "src/Modules"],
    );
    const { code, text } = await runCommand(["--init"], root);
    assert.equal(code, 0);
    assert.match(text, /Wrote modular-monolith\.json with 2 modules/);
    const written = JSON.parse(fs.readFileSync(path.join(root, "modular-monolith.json"), "utf8"));
    assert.deepEqual(
      written.modules.map((m) => m.schema).sort(),
      ["order_lines", "orders"],
    );
    assert.throws(() => initManifest(root), /already exists/);
    const bare = writeTree({ "src/app.ts": "" });
    assert.throws(() => initManifest(bare), /No 'modules' folder/);
  });
});

describe("check: command line", () => {
  it("parses its options", () => {
    assert.deepEqual(parseCheckArgs(["dir", "--json", "--manifest=m.json"]), {
      dir: "dir",
      manifest: "m.json",
      json: true,
      init: false,
      help: false,
    });
    assert.equal(parseCheckArgs(["--manifest", "x"]).manifest, "x");
    assert.throws(() => parseCheckArgs(["--manifest"]), /Missing value/);
    assert.throws(() => parseCheckArgs(["--nope"]), /Unknown option/);
    assert.throws(() => parseCheckArgs(["a", "b"]), /Unexpected argument/);
  });

  it("prints help, human and JSON reports and returns an exit code", async () => {
    const root = writeTree({
      "modular-monolith.json": manifest(["m"]),
      ...moduleSkeleton("m", ["orders", "catalog", "billing"], ".ts"),
      "m/orders/features/x.ts": 'import "../../billing/domain/y.js";',
    });
    const help = await runCommand(["--help"], root);
    assert.equal(help.code, 0);
    assert.equal(help.text, CHECK_HELP);

    const human = await runCommand([], root);
    assert.equal(human.code, 1);
    assert.match(human.text, /MM001 Cross-module reference to internals \(1\)/);
    assert.match(human.text, /m\/orders\/features\/x\.ts:1/);
    assert.match(human.text, /1 violation\(s\)/);

    const json = await runCommand(["--json", "--manifest", "modular-monolith.json"], root);
    assert.equal(json.code, 1);
    assert.equal(JSON.parse(json.text).violations[0].rule, "MM001");

    fs.writeFileSync(path.join(root, "m/orders/features/x.ts"), 'import "../../catalog/contracts/y.js";');
    const clean = await runCommand([root], TMP_ROOT);
    assert.equal(clean.code, 0);
    assert.match(clean.text, /No boundary or schema violations/);

    await assert.rejects(runCommand([], path.parse(TMP_ROOT).root), /No modular-monolith\.json found/);
  });

  it("is routed from the main CLI and sets the process exit code", async () => {
    const output = new PassThrough();
    let text = "";
    output.on("data", (chunk) => {
      text += chunk;
    });
    const code = await runCli(["check", "--help"], { output, env: { NO_COLOR: "1" } });
    assert.equal(code, 0);
    assert.match(text, /Checks module boundaries/);

    const root = writeTree({
      "modular-monolith.json": manifest(["m"]),
      ...moduleSkeleton("m", ["orders", "catalog", "billing"], ".py"),
      "m/orders/features/x.py": "from m.billing.domain import X\n",
    });
    const run = spawnSync(process.execPath, [BIN_PATH, "check", root], { encoding: "utf8" });
    assert.equal(run.status, 1, run.stderr);
    assert.match(run.stdout, /MM001/);
  });
});

describe("check: regression cases from existing repositories", () => {
  function check(files, extra = {}) {
    const root = writeTree({
      "modular-monolith.json": manifest(["modules"], extra),
      ...moduleSkeleton("modules", ["catalog", "orders", "billing"], ".cs"),
      ...files,
    });
    return rulesOf(runCheck({ manifestPath: path.join(root, "modular-monolith.json") }));
  }

  it("tracks SQL targets independently of aliases, column lists, functions and quotes", () => {
    assert.deepEqual(check({
      "modules/orders/database/db.cs": [
        'var a = "INSERT INTO customers (id) VALUES (1)";',
        'var b = "SELECT * FROM legacy.orders";',
        'var c = @"SELECT * FROM ""catalog"".""products""";',
        'var d = "SELECT catalog.id FROM orders.orders AS catalog";',
        'var e = "Select an item from the list";',
        'var f = "SELECT * FROM generate_series(1,2)";',
        'var g = "CREATE TABLE audit(id int)";',
        'var h = "SELECT * FROM orders.orders /* JOIN catalog.products */";',
        'var i = "SELECT o.id, o.name FROM orders.orders o, catalog.products p";',
        'var j = "JOIN catalog.products ON true";',
      ].join("\n"),
    }), [
      "MM010 modules/orders/database/db.cs:2",
      "MM010 modules/orders/database/db.cs:3",
      "MM010 modules/orders/database/db.cs:9",
      "MM010 modules/orders/database/db.cs:10",
      "MM012 modules/orders/database/db.cs:1",
      "MM012 modules/orders/database/db.cs:7",
    ]);
  });

  it("reads USING and TRUNCATE lists as relations", () => {
    assert.deepEqual(check({
      "modules/orders/database/db.cs": [
        'var a = "DELETE FROM orders.lines l USING catalog.products p WHERE p.id = l.id";',
        'var b = "MERGE INTO orders.o t USING catalog.products p ON p.id = t.id WHEN MATCHED THEN UPDATE SET a = 1, b = 2";',
        'var c = "TRUNCATE orders.a, catalog.b";',
        'var d = "TRUNCATE TABLE orders.a, orders.b CASCADE";',
        'var e = "SELECT * FROM orders.a JOIN orders.b USING (id)";',
        'var f = "CREATE INDEX ix ON orders.a USING gin (tags)";',
        'var g = "ALTER TABLE orders.a ALTER COLUMN x TYPE int USING x::int";',
        'var h = "INSERT INTO orders.a (id) SELECT id FROM orders.b ON CONFLICT (id) DO UPDATE SET x = 1, y = 2";',
      ].join("\n"),
    }), [1, 2, 3].map((line) => `MM010 modules/orders/database/db.cs:${line}`));
  });

  it("does not take a function's FROM or a CTE with a column list for a table", () => {
    assert.deepEqual(check({
      "modules/orders/database/db.cs": [
        'var a = "SELECT extract(epoch FROM o.created_at - now()) FROM orders.orders o";',
        'var b = "SELECT trim(both from lower(o.name)), substring(o.name from 2) FROM orders.orders o";',
        'var c = "WITH totals(id, n) AS (SELECT id, 1 FROM orders.orders) SELECT * FROM totals";',
        'var d = "SELECT trim((SELECT p.name FROM catalog.products p)) FROM orders.orders";',
      ].join("\n"),
    }), ["MM010 modules/orders/database/db.cs:4"]);
  });

  it("keeps scanning after quoted comment markers and ends comments at escaped newlines", () => {
    assert.deepEqual(check({
      "modules/orders/database/db.sql": [
        "SELECT '--' FROM catalog.products;",
        "SELECT 'it''s /*' FROM orders.orders; -- FROM catalog.products",
        'SELECT "part--name" FROM catalog.products;',
        "/* '--' FROM catalog.products */ SELECT * FROM orders.orders;",
      ].join("\n"),
      "modules/orders/database/source.cs":
        'var q = "SELECT 1 -- FROM public.skip\\n FROM catalog.products";',
    }), [
      "MM010 modules/orders/database/db.sql:1",
      "MM010 modules/orders/database/db.sql:3",
      "MM010 modules/orders/database/source.cs:1",
    ]);
  });

  it("checks SQL inside modules and mapped resources with exclusions and accurate lines", () => {
    const files = {
      "modules/orders/database/db.sql": "-- FROM public.test\nSELECT *\nFROM catalog.products;",
      "modules/orders/database/generated.sql": "SELECT * FROM public.skip;",
      "resources/orders.sql": "SELECT 1;\nINSERT INTO public.audit(id) VALUES(1);",
      "other.sql": "SELECT * FROM public.unowned;",
    };
    const sql = { files: { "resources/**/*.sql": "orders" } };
    assert.deepEqual(check(files, { sql, exclude: ["**/generated.sql"] }), [
      "MM010 modules/orders/database/db.sql:3", "MM011 resources/orders.sql:2",
    ]);
    assert.deepEqual(check(files, { sql: { ...sql, enabled: false } }), []);
    assert.throws(() => check(files, { sql: { files: { "**/*.sql": "orders", "resources/*": "catalog" } } }), /Ambiguous/);
  });

  it("resolves grouped and relative Rust imports without mistaking prefixes for roots", () => {
    assert.deepEqual(check({
      "modules/orders/features/order.rs": [
        "use crate::catalog::{contracts::Product};",
        "use super::super::super::catalog::domain::Product;",
        "use super::super::super::catalog::contracts::Api;",
      ].join("\n"),
      "modules/orders/features/mod.rs": "use super::super::billing::contracts::Event;",
    }), ["MM001 modules/orders/features/order.rs:2", "MM002 modules/orders/features/mod.rs:1"]);
  });

  it("tracks Python names imported from packages, aliases and multiline groups", () => {
    assert.deepEqual(check({
      "modules/orders/features/order.py": [
        "from app.modules.catalog import contracts",
        "from ...catalog import contracts as api",
        "from app.modules import billing",
        "from app.modules.catalog import (contracts,\n domain as model)",
      ].join("\n"),
      "app.py": "from app.modules.catalog import domain",
    }), [
      "MM001 modules/orders/features/order.py:3",
      "MM001 modules/orders/features/order.py:4",
      "MM003 app.py:1",
    ]);
  });

  it("checks long imports and distinct nested targets on the same line", () => {
    assert.deepEqual(check({
      "modules/orders/order.ts": "import {\n" + Array.from({ length: 70 }, (_, i) => "Product" + i + ",\n").join("") + '} from "../catalog/domain/index.js";',
      "modules/catalog/application/contracts/Api.cs": "",
      "modules/catalog/application/internal/Handler.cs": "",
      "modules/orders/order.cs": "using App.Modules.Catalog.Application.Contracts; using App.Modules.Catalog.Application.Internal;",
    }, { publicParts: ["application/contracts"] }), ["MM001 modules/orders/order.cs:1", "MM001 modules/orders/order.ts:72"]);
  });

  it("enforces module parity only when requested", () => {
    const roots = ["modules", "other"];
    const files = moduleSkeleton("other", ["catalog", "orders"], ".ts");
    assert.deepEqual(check(files, { roots }), []);
    assert.deepEqual(check(files, { roots, requireAllRoots: true }), ["MM005 other"]);
  });

  it("rejects duplicate or public schemas and malformed configuration", () => {
    assert.throws(() => check({}, { modules: [{ name: "orders", schema: "orders" }, { name: "catalog", schema: "orders" }] }), /Duplicate schema/);
    assert.throws(() => check({}, { modules: [{ name: "orders", schema: "public" }] }), /public schema/);
    for (const bad of [{ requireAllRoots: 1 }, { sql: null }, { sql: { enabled: 1 } },
      { sql: { allowUnqualified: [2] } }, { sql: { files: [] } }, { sql: { files: { "*.sql": "missing" } } },
      { anchors: true }, { exclude: [""] }, { requiredParts: "domain" }, { publicParts: [null] }]) {
      assert.throws(() => check({}, bad), ManifestError);
    }
  });
});
