import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { after, describe, it } from "node:test";
import { fileURLToPath } from "node:url";
import { assertMigrationOrder, type SchemaMigration } from "../src/common/migration.js";
import * as ts from "typescript/ast";
import { API, type Checker, ModuleKind, SymbolFlags } from "typescript/sync";

const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const PROJECT_ROOT = path.resolve(THIS_DIR, "..");

it("fast verification isolates tests from inherited service URLs and broker settings", (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "fast-gate-"));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const windows = process.platform === "win32";
  const script = windows ? "verify.ps1" : "verify.sh";
  fs.copyFileSync(path.join(PROJECT_ROOT, script), path.join(dir, script));
  fs.mkdirSync(path.join(dir, "node_modules"));
  const probe = windows
    ? '@if "%1"=="test" echo test:%APP_TEST_DATABASE_URL%:%APP_TEST_RABBITMQ_URL%:%APP_TEST_EVENT_BUS%>probe.txt\r\n'
    : '#!/bin/sh\nif [ "$1" = test ]; then echo "test:$APP_TEST_DATABASE_URL:$APP_TEST_RABBITMQ_URL:$APP_TEST_EVENT_BUS" >probe.txt; fi\n';
  fs.writeFileSync(path.join(dir, windows ? "npm.cmd" : "npm"), probe, { mode: 0o755 });
  const args = windows ? ["-NoProfile", "-File", script, "-Fast"] : [script, "--fast"];
  const result = spawnSync(windows ? "pwsh" : "bash", args, {
    cwd: dir,
    encoding: "utf8",
    env: {
      ...process.env, PATH: dir + path.delimiter + process.env["PATH"],
      APP_TEST_DATABASE_URL: "postgresql://test.invalid/db", APP_TEST_RABBITMQ_URL: "amqp://test.invalid", APP_TEST_EVENT_BUS: "RabbitMq",
    },
  });
  assert.equal(result.status, 0, result.stderr);
  assert.equal(fs.readFileSync(path.join(dir, "probe.txt"), "utf8").trim(), "test:::");
});

interface ModuleDescriptor {
  readonly folder: string;
  readonly schema: string;
}

/**
 * The modules on disk: every folder in src/modules, with the schema its database/schema.ts exports
 * (`ORDERS_SCHEMA = "orders"` or `SCHEMA_NAME = "orders"`). Nothing registers a module here, so a new
 * folder is under every rule at once.
 */
const TS_SOURCE = /\.[cm]?tsx?$/;

function discoverModules(root: string): readonly ModuleDescriptor[] {
  const modules: ModuleDescriptor[] = [];
  for (const entry of fs.readdirSync(path.join(root, "src/modules"), { withFileTypes: true })) {
    const folder = entry.name;
    if (!entry.isDirectory()) {
      assert.ok(!TS_SOURCE.test(folder), `src/modules/${folder} is outside every module: move it into a module folder.`);
      continue;
    }
    const schemaFile = path.join(root, "src/modules", folder, "database/schema.ts");
    const source = fs.existsSync(schemaFile) ? fs.readFileSync(schemaFile, "utf8") : "";
    const found = [...source.matchAll(/^export const (?:\w+_SCHEMA|SCHEMA_NAME)\b[^=\n]*=\s*["']([^"']*)["']/gm)].map((m) => m[1]!);
    const schema = found[0] ?? "";
    assert.ok(
      found.length === 1 && /^[a-z][a-z0-9_]*$/.test(schema) && schema !== "public",
      `Module '${folder}' declares schemas ${JSON.stringify(found)}: declare exactly one snake_case schema, never 'public', by adding 'export const ${folder.toUpperCase()}_SCHEMA = "<schema>";' to src/modules/${folder}/database/schema.ts.`,
    );
    const owner = modules.find((m) => m.schema === schema);
    assert.ok(!owner, `Modules '${owner?.folder}' and '${folder}' both declare schema '${schema}'. Every module owns its own.`);
    modules.push({ folder, schema });
  }
  assert.ok(modules.length > 0, "No modules found under src/modules.");
  return modules;
}

const MODULES = discoverModules(PROJECT_ROOT);

// Schema SQL (the baseline and the numbered migrations) is scanned as text, with comments, string literals and the uses
// of FROM and UPDATE that name no table removed first.
function identifier(name: string): string {
  return name.startsWith('"') ? name.slice(1, -1).replaceAll('""', '"') : name.toLowerCase();
}

function schemaSqlReferences(rawSql: string): string[] {
  return referencedTables(rawSql).map(({ schema, table }) => schema !== null ? schema + "." + table : table.includes(".") ? `"${table}"` : table);
}

function normalizeRelPath(root: string, absPath: string): string {
  return path.relative(root, absPath).split(path.sep).join("/");
}

function collectTsFiles(dir: string): string[] {
  return fs
    .readdirSync(dir, { recursive: true, encoding: "utf8" })
    .filter((name) => TS_SOURCE.test(name))
    .map((name) => path.join(dir, name))
    .sort();
}

interface ParsedSource {
  readonly absPath: string;
  readonly relPath: string;
  readonly rawImports: readonly string[];
  readonly resolvedInternalImports: readonly string[];
  readonly stringLiterals: readonly string[];
}

function resolveInternalImport(root: string, importerAbsPath: string, specifier: string): string | null {
  let candidateBase = path.resolve(path.dirname(importerAbsPath), specifier);
  if (!specifier.startsWith(".")) {
    // An alias, a package import or an absolute path: `#modules/orders/domain/index.js`.
    const inModules = /(?:^#?|\/)modules\/(([^/]+).*)$/.exec(specifier);
    if (!inModules || !fs.existsSync(path.join(root, "src/modules", inModules[2]!))) {
      return null;
    }
    candidateBase = path.join(root, "src/modules", inModules[1]!);
  }

  const candidates: string[] = [];
  if (candidateBase.endsWith(".js")) {
    candidates.push(`${candidateBase.slice(0, -3)}.ts`);
  }
  candidates.push(candidateBase);
  candidates.push(`${candidateBase}.ts`);
  candidates.push(path.join(candidateBase, "index.ts"));

  for (const c of candidates) {
    if (fs.existsSync(c) && fs.statSync(c).isFile()) {
      return normalizeRelPath(root, c);
    }
  }

  return normalizeRelPath(root, candidateBase);
}

function scanTypeScriptSource(api: API, fileName: string, content: string): {
  readonly rawImports: readonly string[];
  readonly stringLiterals: readonly string[];
} {
  using parsed = api.createSourceFile(fileName, content);
  const rawImports: string[] = [];
  const stringLiterals: string[] = [];

  // Keep the text around interpolations together.
  const templateText = (node: ts.TemplateExpression): string =>
    [node.head.text, ...node.templateSpans.map((span) => span.literal.text)].join("__EXPR__");

  function addImport(node: ts.Node | undefined): void {
    if (node && (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node))) {
      rawImports.push(node.text);
    } else if (node && ts.isTemplateExpression(node)) {
      rawImports.push(templateText(node));
    }
  }

  function visit(node: ts.Node): void {
    if (ts.isImportDeclaration(node) || ts.isExportDeclaration(node)) {
      addImport(node.moduleSpecifier);
    } else if (ts.isImportTypeNode(node) && ts.isLiteralTypeNode(node.argument)) {
      addImport(node.argument.literal);
    } else if (ts.isExternalModuleReference(node)) {
      addImport(node.expression);
    } else if (ts.isCallExpression(node)) {
      const target = node.expression;
      if (target.kind === ts.SyntaxKind.ImportKeyword || (ts.isIdentifier(target) && target.text === "require")) {
        addImport(node.arguments[0]);
      }
    }

    if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) {
      stringLiterals.push(node.text);
    } else if (ts.isTemplateExpression(node)) {
      // The visit below still reaches the literals inside the expressions.
      stringLiterals.push(templateText(node));
    }
    node.forEachChild(visit);
  }

  visit(parsed.sourceFile);
  return { rawImports, stringLiterals };
}

function parseAllSrcFiles(root: string): readonly ParsedSource[] {
  using api = new API();
  const tsFiles = collectTsFiles(path.join(root, "src"));
  return tsFiles.map((absPath) => {
    const content = fs.readFileSync(absPath, "utf8");
    const { rawImports, stringLiterals } = scanTypeScriptSource(api, absPath, content);

    const resolvedInternalImports = rawImports
      .map((spec) => resolveInternalImport(root, absPath, spec))
      .filter((v): v is string => v !== null);

    return {
      absPath,
      relPath: normalizeRelPath(root, absPath),
      rawImports,
      resolvedInternalImports,
      stringLiterals,
    };
  });
}

const ALL_PARSED = parseAllSrcFiles(PROJECT_ROOT);
const QUERY_FILES = ALL_PARSED.filter((f) => !f.relPath.endsWith("/database/migrations.ts"));

function moduleOf(relPath: string): { module: string; area: string } | null {
  const parts = relPath.split("/");
  if (parts[0] !== "src" || parts[1] !== "modules" || parts.length < 4) {
    return null;
  }
  return { module: parts[2]!, area: parts.length > 4 ? parts[3]! : parts[3] === "index.ts" ? "root" : "unexpected" };
}

function layoutViolations(root: string, files: readonly ParsedSource[], mod: ModuleDescriptor): readonly string[] {
  const violations: string[] = [];
  const base = `src/modules/${mod.folder}`;
  for (const required of ["index.ts", "contracts/index.ts", "domain/index.ts"]) {
    if (!files.some((f) => f.relPath === `${base}/${required}`)) {
      violations.push(`Module '${mod.folder}' is incomplete: add ${base}/${required}.`);
    }
  }
  for (const folder of ["features", "database"]) {
    if (!fs.existsSync(path.join(root, base, folder))) {
      violations.push(`Module '${mod.folder}' is incomplete: add the folder ${base}/${folder}/.`);
    }
  }
  const allowedAreas = new Set(["root", "contracts", "domain", "features", "database"]);
  for (const file of files) {
    const owner = moduleOf(file.relPath);
    if (owner?.module === mod.folder && !allowedAreas.has(owner.area)) {
      violations.push(
        `Unexpected module folder in ${file.relPath}. Modules contain only index.ts, contracts/, domain/, features/ and database/.`,
      );
    }
  }
  return violations;
}

function isolationViolations(files: readonly ParsedSource[], mod: ModuleDescriptor): readonly string[] {
  const violations: string[] = [];
  for (const file of files) {
    if (moduleOf(file.relPath)?.module !== mod.folder) {
      continue;
    }
    for (const target of file.resolvedInternalImports) {
      const owner = moduleOf(target);
      if (owner && owner.module !== mod.folder && owner.area !== "contracts") {
        violations.push(
          `Illegal cross-module import in ${file.relPath} -> ${target}. Only another module's contracts/ is permitted.`,
        );
      }
    }
  }
  return violations;
}

const RELATION_DDL = String.raw`(?:CREATE(?:\s+OR\s+REPLACE)?|ALTER|DROP|LOCK)\s+(?:(?:UNLOGGED|TEMP(?:ORARY)?|MATERIALIZED)\s+)?(?:TABLE|VIEW|SEQUENCE)`;
const SQL_STATEMENT = new RegExp(
  String.raw`(?<!\.)\b(?:SELECT\b[\s\S]*\bFROM\b|(?:INSERT|MERGE)\s+INTO\s|TRUNCATE\s|UPDATE\b[\s\S]*\bSET\b|DELETE\s+FROM\s|${RELATION_DDL}\s)`, "i",
);

const IDENT = `(?:"[^"]+"|[a-zA-Z_]\\w*)`;
const sqlRegex = (pattern: string, flags = "gi"): RegExp => new RegExp(pattern.replaceAll("IDENT", IDENT), flags);
const SQL_NOISE = sqlRegex(String.raw`'(?:''|[^'])*'|--[^\n]*|/\*[\s\S]*?\*/`);
const DISTINCT_FROM = sqlRegex(String.raw`\bIS\s+(?:NOT\s+)?DISTINCT\s+FROM\b`);
const GROUP = sqlRegex(String.raw`(\b(?:FROM|JOIN|EXTRACT|SUBSTRING|TRIM|OVERLAY)\s*)?\(([^()]*)\)`, "i");
const SUBQUERY = sqlRegex(String.raw`^\s*(?:SELECT|WITH|VALUES)\b`, "i");
const CTE = sqlRegex(
  String.raw`(?:\bWITH\s+(?:RECURSIVE\s+)?|,\s*)(IDENT)\s*(?:\[\]\s*)?AS\s+(?:(?:NOT\s+)?MATERIALIZED\s+)?\[\]`,
);
const CLAUSE_END = sqlRegex(
  String.raw`[\s\]'](?:WHERE|GROUP|HAVING|ORDER|LIMIT|OFFSET|FETCH|FOR|UNION|INTERSECT|EXCEPT|RETURNING|WINDOW|SET|VALUES|SELECT)\b|;`,
);
const CLAUSE_START = sqlRegex(String.raw`\b(?:FROM|JOIN|MERGE\s+INTO)\b`, "i");
const SOURCE = sqlRegex(
  String.raw`(?:,|\b(?:FROM|JOIN|USING)\b)\s*(?:(?:ONLY|LATERAL)\s+)?(IDENT)(?:\s*\.\s*(IDENT))?(\s*\[\])?`,
);
const TARGET = sqlRegex(
  String.raw`(\b(?:FOR|KEY|DO|ON)\s+)?\b(?:INTO|UPDATE|REFERENCES|TRUNCATE(?:\s+TABLE)?|(?:${RELATION_DDL}|(?:ALTER|DROP)\s+INDEX)(?:\s+IF(?:\s+NOT)?\s+EXISTS)?(?:\s+ONLY)?|INDEX\s+(?:CONCURRENTLY\s+)?(?:IF\s+NOT\s+EXISTS\s+)?IDENT\s+ON)\s+(?:ONLY\s+)?(IDENT)(?:\s*\.\s*(IDENT))?`,
);
const NOT_A_TABLE = /^(?:SET|ON|OR|OF|ONLY|LATERAL)$/i;

interface TableReference {
  /** Null when the table is unqualified. */
  readonly schema: string | null;
  readonly table: string;
}

/**
 * Every table the SQL names. Commas only separate tables inside a FROM list, so each parenthesised group is read on
 * its own, innermost first, and then replaced by `[]`: what is left is flat clauses. CTE names and unqualified
 * function calls are not tables.
 */
function referencedTables(sql: string): readonly TableReference[] {
  return sql.replace(SQL_NOISE, (noise) => noise.startsWith("'") ? "''" : " ").split(";").flatMap(statementTables);
}

function statementTables(sql: string): readonly TableReference[] {
  const refs: TableReference[] = [];
  const ctes = new Set<string>();
  const add = (first: string, table: string | undefined): void => {
    if (table !== undefined) {
      refs.push({ schema: identifier(first), table: identifier(table) });
    } else if (!NOT_A_TABLE.test(first)) {
      refs.push({ schema: null, table: identifier(first) });
    }
  };
  const readClauses = (text: string): void => {
    for (const match of text.matchAll(CTE)) {
      ctes.add(identifier(match[1]!));
    }
    for (const clause of text.split(CLAUSE_END)) {
      const start = clause.search(CLAUSE_START);
      if (start === -1) {
        continue;
      }
      for (const [, first, table, call] of clause.slice(start).matchAll(SOURCE)) {
        if (table !== undefined || call === undefined) {
          add(first!, table);
        }
      }
    }
    for (const [, rowLock, first, table] of text.matchAll(TARGET)) {
      if (rowLock === undefined) {
        add(first!, table);
      }
    }
  };

  let text = sql
    .replace(DISTINCT_FROM, "=")
    .replaceAll("[", "(")
    .replaceAll("]", ")");
  for (let group = GROUP.exec(text); group; group = GROUP.exec(text)) {
    const before = group[1] ?? "";
    const body = group[2]!;
    const lead = before.trim().toUpperCase();
    if ((lead === "FROM" || lead === "JOIN") && !SUBQUERY.test(body)) {
      readClauses(`FROM ${body}`); // FROM (a JOIN b ON ...) is a list of tables, not a subquery.
    } else if (lead === "" || lead === "FROM" || lead === "JOIN") {
      readClauses(body); // A subquery, a CTE, a column list or call arguments.
    } // EXTRACT(field FROM source) and its kind name no table.
    text = `${text.slice(0, group.index)}${before} [] ${text.slice(group.index + group[0].length)}`;
  }
  // A parenthesis without its pair comes from SQL split over several strings.
  readClauses(text.replaceAll("(", " [] ;").replaceAll(")", ";"));

  return refs.filter((ref) => ref.schema !== null || !ctes.has(ref.table));
}

function scanSql(
  files: readonly ParsedSource[],
  mod: ModuleDescriptor,
  all: readonly ModuleDescriptor[],
): { readonly statements: number; readonly violations: readonly string[] } {
  // A piece of a statement, as in "SELECT id " + "FROM orders.orders", counts when it names a module's table.
  const fragment = sqlRegex(String.raw`\b(?:FROM|JOIN|USING|INTO|UPDATE)\s+"?(?:${all.map((m) => m.schema).join("|")})"?\s*\.`, "i");
  let statements = 0;
  const violations: string[] = [];
  for (const file of files) {
    if (moduleOf(file.relPath)?.module !== mod.folder) {
      continue;
    }
    for (const literal of file.stringLiterals) {
      if (!SQL_STATEMENT.test(literal) && !fragment.test(literal)) {
        continue;
      }
      statements += 1;
      for (const { schema, table } of referencedTables(literal)) {
        if (schema === null) {
          violations.push(`Unqualified SQL table '${table}' in ${file.relPath}. Every table must be prefixed with '${mod.schema}.'.`);
        } else if (schema === "public") {
          violations.push(`Forbidden 'public.${table}' SQL table reference in ${file.relPath}.`);
        } else if (schema !== mod.schema) {
          violations.push(
            `Cross-schema SQL violation in ${file.relPath}: referenced '${schema}.${table}', but module '${mod.folder}' owns only '${mod.schema}'.`,
          );
        }
      }
    }
  }
  return { statements, violations };
}

function registersRoute(call: ts.CallExpression, checker: Checker): boolean {
  const target = call.expression;
  if (!ts.isPropertyAccessExpression(target) || !/^(get|post|put|patch|delete|all|on|route)$/.test(target.name.text)) return false;

  // Resolve the method, so computed Hono paths count but calls such as Reflect.get(record, key) do not.
  const method = checker.getSymbolAtLocation(target.name);
  if (method) return method.getParent()?.name === "Hono";

  // Untyped routers still expose literal routes.
  const path = call.arguments[target.name.text === "on" ? 1 : 0];
  if (!path || call.arguments.length < 2) return false;
  const prefix = ts.isTemplateExpression(path) ? path.head.text
    : ts.isStringLiteral(path) || ts.isNoSubstitutionTemplateLiteral(path) ? path.text : "";
  return prefix.startsWith("/") || prefix.startsWith("*");
}

function semanticViolations(root: string, files: readonly ParsedSource[]) {
  using api = new API();
  using snapshot = api.createSnapshot({
    createPrograms: [{ rootFiles: files.map((f) => f.absPath), compilerOptions: { module: ModuleKind.NodeNext } }],
  });
  const program = snapshot.operation.createdPrograms[0];
  const checker = snapshot.getProject(program.id)!.checker;
  const services: string[] = [];
  const routes: string[] = [];
  for (const file of files) {
    const owner = moduleOf(file.relPath);
    if (!owner) continue;
    const implementation = owner.area === "features" || owner.area === "database";
    const visit = (node: ts.Node): void => {
      if (owner.area !== "features" && ts.isCallExpression(node) && registersRoute(node, checker)) {
        routes.push(file.relPath);
      }
      if (implementation && ts.isHeritageClause(node) && node.token === ts.SyntaxKind.ImplementsKeyword) {
        for (const type of node.types) {
          const symbol = checker.getSymbolAtLocation(ts.isTypeReferenceNode(type) ? type.typeName : type.expression);
          if (!symbol) continue;
          const binding = symbol.flags & SymbolFlags.Alias ? checker.getAliasedSymbol(symbol) : symbol;
          for (const handle of binding.declarations) {
            const declaration = handle.resolve();
            if (!declaration || !ts.isInterfaceDeclaration(declaration)) continue;
            const area = moduleOf(normalizeRelPath(root, declaration.getSourceFile().fileName))?.area;
            if (area === "features" || area === "database") services.push(file.relPath + " implements " + binding.name);
          }
        }
      }
      node.forEachChild(visit);
    };
    visit(program.getSourceFile(file.absPath)!);
  }
  return { services, routes };
}

describe("TypeScript Architecture & Schema-per-Module Guardrails", () => {
  it("reads real dependencies and interpolated SQL without treating comments and strings as imports", () => {
    using api = new API();
    const source = [
      'import "./side-effect.js";',
      'export { value } from "./public.js";',
      'type T = import("./model.js").T;',
      'const load = () => import(`./lazy.js`);',
      'const legacy = require("./legacy.js");',
      '// import "./ignored.js";',
      'const comment = "import fake from \'ignored\'";',
      'const query = `SELECT ${field} FROM users.users ${enabled ? "WHERE is_active" : ""}`;',
    ].join("\n");
    const result = scanTypeScriptSource(api, "example.ts", source);
    assert.deepEqual(result.rawImports, ["./side-effect.js", "./public.js", "./model.js", "./lazy.js", "./legacy.js"]);
    assert.ok(result.stringLiterals.includes("SELECT __EXPR__ FROM users.users __EXPR__"));
    assert.ok(result.stringLiterals.includes("WHERE is_active"));
  });

  const FRAMEWORK_PACKAGES = ["hono", "@hono/node-server", "pg", "postgres"];
  const SQL_DRIVERS = ["pg", "postgres"];
  const importsPackage = (raw: string, pkgs: readonly string[]): boolean =>
    pkgs.some((pkg) => raw === pkg || raw.startsWith(`${pkg}/`));

  it("discovers every module, each with a root plus contracts, domain, features and database folders", () => {
    assert.ok(ALL_PARSED.length >= 25, "Expected all production TypeScript source files in src/");

    assert.deepEqual(MODULES.flatMap((mod) => layoutViolations(PROJECT_ROOT, ALL_PARSED, mod)), []);

    assert.ok(
      !MODULES.some((mod) => mod.folder === "catalog") ||
        ALL_PARSED.some((f) => f.relPath === "src/modules/catalog/contracts/catalog-public-api.ts"),
      "Catalog module must expose its synchronous read-only public API in contracts/",
    );
  });

  for (const mod of MODULES) {
    it(`Module Isolation: '${mod.folder}' only imports other modules' contracts`, () => {
      assert.deepEqual(isolationViolations(ALL_PARSED, mod), []);
    });
  }

  it("Host Boundary: src/api and src/common only use a module's root index.ts or its contracts", () => {
    for (const file of ALL_PARSED) {
      if (moduleOf(file.relPath)) {
        continue;
      }
      for (const target of file.resolvedInternalImports) {
        const owner = moduleOf(target);
        if (!owner) {
          continue;
        }
        assert.ok(
          owner.area === "root" || owner.area === "contracts",
          `Host boundary violation: ${file.relPath} imports ${target}. Use the module's index.ts or contracts/.`,
        );
        assert.ok(
          !file.relPath.startsWith("src/common/"),
          `src/common must not depend on modules: ${file.relPath} -> ${target}`,
        );
      }
    }
  });

  it("Contracts: contracts/ has zero dependencies on module internals, frameworks or drivers", () => {
    const contractFiles = ALL_PARSED.filter((f) => moduleOf(f.relPath)?.area === "contracts");
    assert.ok(contractFiles.length >= MODULES.length);

    for (const file of contractFiles) {
      for (const raw of file.rawImports) {
        assert.ok(!importsPackage(raw, FRAMEWORK_PACKAGES), `Contract file ${file.relPath} must not import '${raw}'`);
      }
      for (const resolved of file.resolvedInternalImports) {
        const owner = moduleOf(resolved);
        assert.ok(
          owner === null ? resolved.startsWith("src/common/domain/") || resolved === "src/common/event-bus/events.ts" : owner.area === "contracts",
          `Contract file ${file.relPath} must not depend on '${resolved}'`,
        );
      }
    }
  });

  for (const mod of MODULES) {
    it(`Domain Purity: '${mod.folder}/domain' has zero outward or framework/SQL/HTTP imports`, () => {
      const domainFiles = ALL_PARSED.filter((f) => f.relPath.startsWith(`src/modules/${mod.folder}/domain/`));

      for (const file of domainFiles) {
        for (const raw of file.rawImports) {
          assert.ok(!importsPackage(raw, FRAMEWORK_PACKAGES), `Domain file ${file.relPath} illegally imports '${raw}'`);
        }
        for (const target of file.resolvedInternalImports) {
          assert.ok(
            target.startsWith(`src/modules/${mod.folder}/domain/`) || target.startsWith("src/common/domain/"),
            `Domain purity violation in ${file.relPath} -> ${target}`,
          );
        }
      }
    });

    it(`Features: '${mod.folder}/features' never imports the module root, the host, or the SQL driver`, () => {
      const featureFiles = ALL_PARSED.filter((f) => f.relPath.startsWith(`src/modules/${mod.folder}/features/`));

      for (const file of featureFiles) {
        for (const raw of file.rawImports) {
          assert.ok(!importsPackage(raw, SQL_DRIVERS), `Feature file ${file.relPath} illegally imports SQL driver '${raw}'`);
        }
        for (const target of file.resolvedInternalImports) {
          assert.ok(
            target !== `src/modules/${mod.folder}/index.ts` && !target.startsWith("src/api/") && (!target.startsWith("src/common/event-bus/") || target === "src/common/event-bus/events.ts"),
            `Feature layer violation in ${file.relPath} -> ${target}`,
          );
        }
      }
    });

    it(`Database: '${mod.folder}/database' never imports features, the module root, HTTP or the host`, () => {
      const dbFiles = ALL_PARSED.filter((f) => f.relPath.startsWith(`src/modules/${mod.folder}/database/`));

      for (const file of dbFiles) {
        for (const raw of file.rawImports) {
          assert.ok(!importsPackage(raw, ["hono", "@hono/node-server"]), `Database file ${file.relPath} illegally imports '${raw}'`);
        }
        for (const target of file.resolvedInternalImports) {
          const owner = moduleOf(target);
          assert.ok(
            !target.startsWith("src/api/") && !target.startsWith("src/common/web/") && (owner === null || (owner.area !== "features" && owner.area !== "root")),
            `Database layer violation in ${file.relPath} -> ${target}`,
          );
        }
      }
    });
  }

  const violations = semanticViolations(PROJECT_ROOT, ALL_PARSED);

  it("No Service Interfaces: features/ and database/ declare no interfaces that their own classes implement", () => {
    assert.deepEqual(violations.services, []);
  });

  it("Endpoints live next to their handlers: only features/ registers HTTP routes", () => {
    assert.deepEqual(violations.routes, [], "HTTP routes belong in features/. Move the registrations from " + violations.routes.join(", "));
  });

  it("SQL lives only in a module's database/ or features/ folders", () => {
    for (const file of ALL_PARSED) {
      const owner = moduleOf(file.relPath);
      if (!owner || owner.area === "database" || owner.area === "features") {
        continue;
      }
      for (const literal of file.stringLiterals) {
        assert.ok(!SQL_STATEMENT.test(literal), `SQL found in ${file.relPath}. Move it to database/ or features/.`);
      }
    }
  });

  it("Acyclic Graph: file and package dependency graphs contain zero cycles", () => {
    const graph = new Map<string, readonly string[]>();
    for (const file of ALL_PARSED) {
      graph.set(file.relPath, file.resolvedInternalImports);
    }

    const color = new Map<string, 0 | 1 | 2>();
    const stack: string[] = [];

    const dfs = (node: string): void => {
      const state = color.get(node) ?? 0;
      if (state === 1) {
        const cycleStart = stack.indexOf(node);
        const cycle = [...stack.slice(cycleStart), node].join(" -> ");
        assert.fail(`Cyclic dependency detected: ${cycle}`);
      }
      if (state === 2) {
        return;
      }

      color.set(node, 1);
      stack.push(node);

      for (const next of graph.get(node) ?? []) {
        dfs(next);
      }

      stack.pop();
      color.set(node, 2);
    };

    for (const node of graph.keys()) {
      dfs(node);
    }
  });

  for (const mod of MODULES) {
    it(`SQL Schema-per-Module Guardrail: '${mod.folder}' SQL queries only target '${mod.schema}.<table>'`, () => {
      // The "Migrations" test below scans database/migrations.ts, whose SQL has comments and more kinds of statements.
      assert.deepEqual(scanSql(QUERY_FILES, mod, MODULES).violations, []);
    });

    it(`Migrations: '${mod.folder}' lists them in order and they only name tables in '${mod.schema}'`, async () => {
      const databaseDir = `../src/modules/${mod.folder}/database`;
      const sqlFiles = fs
        .readdirSync(path.join(PROJECT_ROOT, "src/modules", mod.folder), { recursive: true })
        .filter((name) => String(name).endsWith(".sql"));
      assert.deepEqual(sqlFiles, [], "The build does not copy .sql files. Add the SQL to database/migrations.ts.");

      if (!fs.existsSync(path.join(PROJECT_ROOT, "src/modules", mod.folder, "database/migrations.ts"))) {
        return; // A new module without a schema yet.
      }
      const { MIGRATIONS } = (await import(`${databaseDir}/migrations.js`)) as {
        MIGRATIONS: readonly SchemaMigration[];
      };
      assertMigrationOrder(MIGRATIONS);

      const baseline = Object.values(
        (await import(`${databaseDir}/schema-sql.js`)) as Record<string, string>,
      ).join("\n");
      assert.ok(schemaSqlReferences(baseline).length > 0, "Expected table references in schema-sql.ts");
      for (const { id, sql } of [{ id: "schema-sql.ts", sql: baseline }, ...MIGRATIONS]) {
        const foreign = schemaSqlReferences(sql).filter((reference) => !reference.startsWith(`${mod.schema}.`));
        assert.deepEqual(foreign, [], `${id} names tables outside schema '${mod.schema}' or without a schema`);
      }
    });
  }

  it("the SQL scanner saw the modules' statements", () => {
    // A new module may have no SQL yet, but a scan that finds next to none is broken.
    assert.ok(MODULES.reduce((total, mod) => total + scanSql(QUERY_FILES, mod, MODULES).statements, 0) >= 3);
  });

  it("Migrations: the schema SQL scanner finds foreign and unqualified tables", () => {
    const clean = `
      -- copied from the old notes table
      ALTER TABLE users.users ADD COLUMN note text NOT NULL DEFAULT 'moved from orders';
      ALTER TABLE "users"."user_roles" ADD CONSTRAINT fk FOREIGN KEY (role) REFERENCES users.roles(name) ON UPDATE CASCADE;
      CREATE UNIQUE INDEX IF NOT EXISTS ix_note ON users.users (note) WHERE note IS DISTINCT FROM email;
      WITH recent AS (SELECT id FROM users.users) UPDATE users.users SET note = '' FROM recent;
      INSERT INTO users.roles (name) SELECT * FROM unnest(ARRAY['x']) ON CONFLICT (name) DO UPDATE SET name = 'x';`;
    assert.deepEqual([...new Set(schemaSqlReferences(clean))].sort(), ["users.roles", "users.user_roles", "users.users"]);

    const cases: readonly (readonly [string, readonly string[]])[] = [
      ["ALTER TABLE accounts ADD COLUMN note text;", ["accounts"]],
      ['SELECT * FROM USERS.a u, "Orders".orders o', ["users.a", "Orders.orders"]],
      ["WITH recent AS (SELECT id FROM users.users) SELECT * FROM recent; SELECT * FROM recent", ["users.users", "recent"]],
      ["ALTER TABLE IF EXISTS ONLY billing.accounts DROP COLUMN note;", ["billing.accounts"]],
      ['CREATE TABLE public."notes" (id uuid);', ["public.notes"]],
      ["CREATE UNLOGGED TABLE orders.audit_log (id int);", ["orders.audit_log"]],
      ['CREATE OR REPLACE VIEW "Orders".active AS SELECT 1;', ["Orders.active"]],
      ["CREATE MATERIALIZED VIEW orders.totals AS SELECT * FROM users.users;", ["orders.totals", "users.users"]],
      ["CREATE TABLE users.notes (id uuid REFERENCES accounts (id));", ["users.notes", "accounts"]],
      ["CREATE INDEX ix_note ON accounts (note);", ["accounts"]],
      ["DROP INDEX IF EXISTS ix_note;", ["ix_note"]],
      ["UPDATE users.users u SET note = a.note FROM accounts a;", ["users.users", "accounts"]],
      ["DELETE FROM accounts;", ["accounts"]],
      ["TRUNCATE billing.accounts;", ["billing.accounts"]],
    ];
    for (const [sql, expected] of cases) {
      assert.deepEqual(schemaSqlReferences(sql).sort(), [...expected].sort(), sql);
    }
  });
});

// The rules above prove nothing about a module they never look at. These trees hold modules no test names.
describe("Unregistered modules are under every rule", () => {
  const roots: string[] = [];
  after(() => roots.forEach((root) => fs.rmSync(root, { recursive: true, force: true })));

  const write = (root: string, file: string, source: string): void => {
    const target = path.join(root, "src/modules", file);
    fs.mkdirSync(path.dirname(target), { recursive: true });
    fs.writeFileSync(target, source);
  };
  const writeModule = (root: string, name: string, schema: string, imports: string, sql: string): void => {
    for (const file of ["index.ts", "contracts/index.ts", "domain/index.ts"]) {
      write(root, `${name}/${file}`, "export {};\n");
    }
    write(root, `${name}/database/schema.ts`, `export const ${name.toUpperCase()}_SCHEMA = "${schema}";\n`);
    write(root, `${name}/features/list.ts`, `${imports}\nexport const query = \`${sql}\`;\n`);
  };
  const newRoot = (): string => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), "architecture-"));
    roots.push(root);
    writeModule(root, "purchase_orders", "purchase_orders", "", "SELECT id FROM purchase_orders.lines");
    return root;
  };
  const violationsIn = (root: string): readonly string[] => {
    const files = parseAllSrcFiles(root);
    const modules = discoverModules(root);
    return modules.flatMap((mod) => [
      ...layoutViolations(root, files, mod),
      ...isolationViolations(files, mod),
      ...scanSql(files, mod, modules).violations,
    ]);
  };

  it("rejects additional root files and case-sensitive foreign SQL", () => {
    const root = newRoot();
    writeModule(root, "billing", "billing", "", 'SELECT 1 FROM "Billing".invoices');
    write(root, "billing/helper.ts", "export {};");
    assert.notEqual(moduleOf("src/modules/billing/helper.ts")?.area, "root");
    assert.equal(violationsIn(root).length, 2);
  });

  it("uses each implemented interface binding, even behind an import alias", () => {
    const root = newRoot();
    write(root, "purchase_orders/features/service.ts", "export interface Service<T> {}");
    write(root, "purchase_orders/contracts/service.ts", "export interface Service {}");
    write(root, "purchase_orders/features/use.ts", [
      'import type { Service as Local } from "./service.js";',
      'import type { Service } from "../contracts/service.js";',
      'class Example implements Service, Local<number> {}',
    ].join("\n"));
    assert.deepEqual(semanticViolations(root, parseAllSrcFiles(root)).services, ["src/modules/purchase_orders/features/use.ts implements Service"]);
  });

  it("detects actual route registrations independently of the receiver name", () => {
    const root = newRoot();
    write(root, "purchase_orders/index.ts", 'http.post("/route", fn)');
    write(root, "purchase_orders/contracts/index.ts", 'router.get("*", handler)');
    write(root, "purchase_orders/domain/index.ts", '// router.post("/ignored", fn)\nlookup.get(key); Reflect.get(record, key);');
    write(root, "purchase_orders/database/routes.ts", [
      "declare class Hono { get(path: string, handler: Function): void }",
      "const renamed = new Hono();",
      "renamed.get(path, handler);",
    ].join("\n"));
    const { routes } = semanticViolations(root, parseAllSrcFiles(root));
    assert.deepEqual(routes.sort(), [
      "src/modules/purchase_orders/contracts/index.ts",
      "src/modules/purchase_orders/database/routes.ts",
      "src/modules/purchase_orders/index.ts",
    ]);
  });

  it("passes a clean module", () => {
    const root = newRoot();
    writeModule(
      root,
      "billing",
      "billing",
      'import type { PurchaseOrderPlaced } from "../../purchase_orders/contracts/index.js";',
      "SELECT id FROM billing.invoices",
    );
    assert.deepEqual(violationsIn(root), []);
  });

  it("reports a foreign join and a foreign internal import", () => {
    const root = newRoot();
    writeModule(
      root,
      "billing",
      "billing",
      'import { PurchaseOrder } from "../../purchase_orders/domain/index.js";',
      "SELECT i.id FROM billing.invoices i JOIN purchase_orders.lines l ON l.id = i.line_id",
    );
    const violations = violationsIn(root);
    assert.equal(violations.length, 2, violations.join("\n"));
    assert.match(violations[0]!, /features\/list\.ts -> src\/modules\/purchase_orders\/domain\/index\.ts/);
    assert.match(violations[1]!, /referenced 'purchase_orders\.lines'/);
  });

  it("passes a module without SQL or use cases", () => {
    const root = newRoot();
    writeModule(root, "billing", "billing", "", "");
    fs.rmSync(path.join(root, "src/modules/billing/features/list.ts"));
    assert.deepEqual(violationsIn(root), []);
  });

  it("reports every way to import another module's internals", () => {
    for (const imports of [
      'import{PurchaseOrder}from"../../purchase_orders/domain/index.js";',
      'import * as orders from "../../purchase_orders/index.js";',
      'export * from "../../purchase_orders/domain/index.js";',
      'export { PurchaseOrder } from "../../purchase_orders/domain";',
      'export const load = () => import("../../purchase_orders/domain/index.js");\nexport { x } from "./x.js";',
      "const load = () => import(`../../purchase_orders/domain/index.js`);",
      "const load = (name: string) => import(`../../${name}/domain/index.js`);",
      'type Order = import("../../purchase_orders/domain/index.js").PurchaseOrder;',
      'const quote = /["]/;\nimport { PurchaseOrder } from "../../purchase_orders/domain/index.js";',
      'import { PurchaseOrder } from "#modules/purchase_orders/domain/index.js";',
      'import { PurchaseOrder } from "@/modules/purchase_orders/domain/index.js";',
    ]) {
      const root = newRoot();
      writeModule(root, "billing", "billing", imports, "");
      const violations = violationsIn(root);
      assert.equal(violations.length, 1, `${imports}\n${violations.join("\n")}`);
      assert.match(violations[0]!, /Illegal cross-module import in src\/modules\/billing\/features\/list\.ts/);
    }

    const root = newRoot();
    writeModule(
      root,
      "billing",
      "billing",
      [
        'const placed = () => import("../../purchase_orders/contracts/index.js");',
        '// import { PurchaseOrder } from "../../purchase_orders/domain/index.js";',
        "const text = 'import x from \"../../purchase_orders/domain/index.js\"';",
        'import fp from "some-library/modules/purchase/domain";',
      ].join("\n"),
      "",
    );
    assert.deepEqual(violationsIn(root), []);
  });

  it("reads every table in a FROM list", () => {
    const outsideBilling = (sql: string): readonly string[] =>
      referencedTables(sql)
        .filter((ref) => ref.schema !== "billing")
        .map((ref) => (ref.schema === null ? ref.table : `${ref.schema}.${ref.table}`));
    for (const sql of [
      "SELECT 1 FROM billing.a x, purchase_orders.lines y",
      "SELECT x.id,\n y.id\nFROM billing.a AS x,\n     purchase_orders.lines AS y\nWHERE x.id = y.id",
      "SELECT 1 FROM billing.a x JOIN billing.b y ON y.id = x.id, purchase_orders.lines l",
      "SELECT 1 FROM billing.a x, LATERAL (SELECT 1, 2 FROM billing.b) y, purchase_orders.lines l",
      "SELECT 1 FROM billing.a x, unnest($1::int[], $2::int[]) u, purchase_orders.lines",
      "SELECT (SELECT count(*) FROM billing.a x, purchase_orders.lines y), 2",
      "SELECT 1 FROM (billing.a x CROSS JOIN purchase_orders.lines y)",
      "DELETE FROM billing.a USING billing.b, purchase_orders.lines l",
      "UPDATE billing.a AS x SET n = 1 FROM billing.b, purchase_orders.lines l",
      'SELECT 1 FROM billing.a, "purchase_orders"."lines"',
      "SELECT 1 FROM billing.a, -- it's here\n purchase_orders.lines",
    ]) {
      assert.deepEqual(outsideBilling(sql), ["purchase_orders.lines"], sql);
    }
    assert.deepEqual(outsideBilling("SELECT 1 FROM billing.a x, lines y"), ["lines"]);
    assert.deepEqual(outsideBilling("INSERT INTO lines (id, n) VALUES ($1, $2)"), ["lines"]);

    for (const sql of [
      "SELECT x.id, lower(x.m), y.n FROM billing.a x ORDER BY x.id, y.n",
      "SELECT x.id FROM billing.a x JOIN billing.b y ON coalesce(x.m, y.m) = y.m WHERE x.id IN ($1, $2) GROUP BY x.id, y.n",
      "SELECT t.id FROM unnest($1::uuid[], $2::int[]) AS t(id, n), billing.a",
      "WITH a AS (SELECT 1 FROM billing.a), b (m, n) AS (SELECT 1, 2 FROM a) SELECT 1 FROM a, b",
      "SELECT EXTRACT(EPOCH FROM x.created_at), x.id FROM billing.a x",
      "UPDATE billing.a SET m = 1, n = 2 WHERE o IS DISTINCT FROM p RETURNING m, n",
      "INSERT INTO billing.a (m, n) SELECT x.m, x.n FROM billing.b x ON CONFLICT (m) DO UPDATE SET n = 1, o = 2",
      "SELECT 'FROM b, c', x.n FROM billing.a x FOR UPDATE OF x SKIP LOCKED",
    ]) {
      assert.deepEqual(outsideBilling(sql), [], sql);
    }
  });

  it("reports a table named in the second half of a split statement", () => {
    const root = newRoot();
    writeModule(root, "billing", "billing", "", '`; export const split = "SELECT id " + " FROM purchase_orders.lines"; `');
    const violations = violationsIn(root);
    assert.equal(violations.length, 1, violations.join("\n"));
    assert.match(violations[0]!, /referenced 'purchase_orders\.lines'/);
  });

  it("reports a missing part", () => {
    const root = newRoot();
    fs.rmSync(path.join(root, "src/modules/purchase_orders/domain"), { recursive: true });
    assert.deepEqual(violationsIn(root), ["Module 'purchase_orders' is incomplete: add src/modules/purchase_orders/domain/index.ts."]);
  });

  it("never skips a module it cannot check", () => {
    const root = newRoot();
    write(root, "billing/index.ts", "export {};\n");
    assert.throws(() => discoverModules(root), /by adding 'export const BILLING_SCHEMA = /);

    writeModule(root, "billing", "purchase_orders", "", "");
    assert.throws(() => discoverModules(root), /both declare schema 'purchase_orders'/);

    fs.rmSync(path.join(root, "src/modules"), { recursive: true });
    fs.mkdirSync(path.join(root, "src/modules"));
    assert.throws(() => discoverModules(root), /No modules found/);

    for (const name of ["billing.ts", "billing.mts", "billing.cts", "billing.tsx"]) {
      write(root, name, "export {};\n");
      assert.throws(() => discoverModules(root), /outside every module/);
      fs.unlinkSync(path.join(root, "src/modules", name));
    }
  });
});
