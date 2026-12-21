import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { after, describe, it } from "node:test";
import { fileURLToPath } from "node:url";

const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const PROJECT_ROOT = path.resolve(THIS_DIR, "..");

interface ModuleDescriptor {
  readonly folder: string;
  readonly schema: string;
}

/**
 * The modules on disk: every folder in src/modules, with the schema its database/schema.ts exports
 * (`ORDERS_SCHEMA = "orders"` or `SCHEMA_NAME = "orders"`). Nothing registers a module here, so a new
 * folder is under every rule at once.
 */
function discoverModules(root: string): readonly ModuleDescriptor[] {
  const modules: ModuleDescriptor[] = [];
  for (const entry of fs.readdirSync(path.join(root, "src/modules"), { withFileTypes: true })) {
    const folder = entry.name;
    if (!entry.isDirectory()) {
      assert.ok(!folder.endsWith(".ts"), `src/modules/${folder} is outside every module: move it into a module folder.`);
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

function normalizeRelPath(root: string, absPath: string): string {
  return path.relative(root, absPath).split(path.sep).join("/");
}

function collectTsFiles(dir: string): string[] {
  const entries = fs.readdirSync(dir, { withFileTypes: true });
  const files: string[] = [];
  for (const entry of entries) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      files.push(...collectTsFiles(full));
    } else if (entry.isFile() && entry.name.endsWith(".ts")) {
      files.push(full);
    }
  }
  return files.sort();
}

interface ParsedSource {
  readonly absPath: string;
  readonly relPath: string;
  readonly rawImports: readonly string[];
  readonly resolvedInternalImports: readonly string[];
  readonly stringLiterals: readonly string[];
}

function resolveInternalImport(root: string, importerAbsPath: string, specifier: string): string | null {
  if (!specifier.startsWith(".")) {
    return null;
  }
  const importerDir = path.dirname(importerAbsPath);
  const candidateBase = path.resolve(importerDir, specifier);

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

function scanTypeScriptSource(content: string): {
  readonly rawImports: readonly string[];
  readonly stringLiterals: readonly string[];
} {
  const stringLiterals: string[] = [];
  let stripped = "";
  let i = 0;

  const readQuoted = (quote: string): { value: string; end: number } => {
    let out = "";
    let idx = i + 1;
    while (idx < content.length) {
      const ch = content[idx]!;
      if (ch === "\\" && idx + 1 < content.length) {
        const next = content[idx + 1]!;
        if (next === "n") out += "\n";
        else if (next === "r") out += "\r";
        else if (next === "t") out += "\t";
        else out += next;
        idx += 2;
        continue;
      }
      if (ch === quote) {
        return { value: out, end: idx + 1 };
      }
      out += ch;
      idx++;
    }
    return { value: out, end: content.length };
  };

  const readTemplate = (startIdx: number): { value: string; end: number } => {
    let out = "";
    let idx = startIdx + 1;
    while (idx < content.length) {
      const ch = content[idx]!;
      if (ch === "\\" && idx + 1 < content.length) {
        out += content[idx + 1]!;
        idx += 2;
        continue;
      }
      if (ch === "$" && content[idx + 1] === "{") {
        out += "__EXPR__";
        idx += 2;
        let depth = 1;
        while (idx < content.length && depth > 0) {
          const inner = content[idx]!;
          if (inner === "{") depth++;
          else if (inner === "}") depth--;
          else if (inner === "'" || inner === '"') {
            i = idx;
            const nested = readQuoted(inner);
            stringLiterals.push(nested.value);
            idx = nested.end;
            continue;
          } else if (inner === "`") {
            const nested = readTemplate(idx);
            stringLiterals.push(nested.value);
            idx = nested.end;
            continue;
          }
          idx++;
        }
        continue;
      }
      if (ch === "`") {
        return { value: out, end: idx + 1 };
      }
      out += ch;
      idx++;
    }
    return { value: out, end: content.length };
  };

  while (i < content.length) {
    const ch = content[i]!;
    const next = content[i + 1];

    if (ch === "/" && next === "/") {
      const nl = content.indexOf("\n", i + 2);
      stripped += " ";
      i = nl === -1 ? content.length : nl + 1;
      continue;
    }
    if (ch === "/" && next === "*") {
      const end = content.indexOf("*/", i + 2);
      stripped += " ";
      i = end === -1 ? content.length : end + 2;
      continue;
    }
    if (ch === "'" || ch === '"') {
      const parsed = readQuoted(ch);
      stringLiterals.push(parsed.value);
      stripped += content.slice(i, parsed.end);
      i = parsed.end;
      continue;
    }
    if (ch === "`") {
      const parsed = readTemplate(i);
      stringLiterals.push(parsed.value);
      stripped += "``";
      i = parsed.end;
      continue;
    }

    stripped += ch;
    i++;
  }

  const rawImports: string[] = [];
  const importRegex =
    /\b(?:import|export)\s+(?:type\s+)?(?:[\s\S]*?\s+from\s+)?["']([^"']+)["']|\b(?:import|require)\s*\(\s*["']([^"']+)["']\s*\)/g;
  for (const match of stripped.matchAll(importRegex)) {
    const spec = match[1] ?? match[2];
    if (spec) {
      rawImports.push(spec);
    }
  }

  return { rawImports, stringLiterals };
}

function parseAllSrcFiles(root: string): readonly ParsedSource[] {
  const tsFiles = collectTsFiles(path.join(root, "src"));
  return tsFiles.map((absPath) => {
    const content = fs.readFileSync(absPath, "utf8");
    const { rawImports, stringLiterals } = scanTypeScriptSource(content);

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

function moduleOf(relPath: string): { module: string; area: string } | null {
  const parts = relPath.split("/");
  if (parts[0] !== "src" || parts[1] !== "modules" || parts.length < 4) {
    return null;
  }
  return { module: parts[2]!, area: parts.length === 4 ? "root" : parts[3]! };
}

function layoutViolations(files: readonly ParsedSource[], mod: ModuleDescriptor): readonly string[] {
  const violations: string[] = [];
  const base = `src/modules/${mod.folder}`;
  for (const required of ["index.ts", "contracts/index.ts", "domain/index.ts"]) {
    if (!files.some((f) => f.relPath === `${base}/${required}`)) {
      violations.push(`Module '${mod.folder}' is incomplete: add ${base}/${required}.`);
    }
  }
  for (const folder of ["features", "database"]) {
    if (!files.some((f) => f.relPath.startsWith(`${base}/${folder}/`))) {
      violations.push(`Module '${mod.folder}' is incomplete: add a source file to ${base}/${folder}/.`);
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

const SQL_STATEMENT =
  /(?<!\.)\b(?:SELECT\b[\s\S]*\bFROM\b|INSERT\s+INTO\s|UPDATE\b[\s\S]*\bSET\b|DELETE\s+FROM\s|CREATE\s+TABLE\s)/i;
// Identifiers may be quoted, as in users."__EFMigrationsHistory"; the quotes are not part of the name.
const FROM_JOIN_INTO = /\b(?:FROM|JOIN|INTO)\s+(?:"?([a-zA-Z_][a-zA-Z0-9_]*)"?\.)?"?([a-zA-Z_][a-zA-Z0-9_]*)\b/gi;
const UPDATE_TABLE =
  /(?<!\.)(?<!\bDO\s+)(?<!\bFOR\s+)\bUPDATE\s+(?:([a-zA-Z_][a-zA-Z0-9_]*)\.)?([a-zA-Z_][a-zA-Z0-9_]*)\b/gi;

function scanSql(
  files: readonly ParsedSource[],
  mod: ModuleDescriptor,
): { readonly statements: number; readonly violations: readonly string[] } {
  let statements = 0;
  const violations: string[] = [];
  for (const file of files) {
    if (moduleOf(file.relPath)?.module !== mod.folder) {
      continue;
    }
    for (const literal of file.stringLiterals) {
      if (!SQL_STATEMENT.test(literal)) {
        continue;
      }
      statements += 1;
      for (const match of [...literal.matchAll(FROM_JOIN_INTO), ...literal.matchAll(UPDATE_TABLE)]) {
        const schema = match[1] ?? "";
        const table = match[2] ?? "";
        // Ignore the SQL keyword 'SET'
        if (table.toUpperCase() === "SET") {
          continue;
        }
        if (schema === "") {
          violations.push(`Unqualified SQL table '${table}' in ${file.relPath}. Every table must be prefixed with '${mod.schema}.'.`);
        } else if (schema.toLowerCase() === "public") {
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

describe("TypeScript Architecture & Schema-per-Module Guardrails", () => {
  const FRAMEWORK_PACKAGES = ["hono", "@hono/node-server", "pg", "postgres"];
  const SQL_DRIVERS = ["pg", "postgres"];
  const importsPackage = (raw: string, pkgs: readonly string[]): boolean =>
    pkgs.some((pkg) => raw === pkg || raw.startsWith(`${pkg}/`));

  it("discovers every module, each with a root plus contracts, domain, features and database folders", () => {
    assert.ok(ALL_PARSED.length >= 25, "Expected all production TypeScript source files in src/");

    assert.deepEqual(MODULES.flatMap((mod) => layoutViolations(ALL_PARSED, mod)), []);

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
      assert.ok(domainFiles.length > 0);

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
      assert.ok(featureFiles.length > 0);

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
      assert.ok(dbFiles.length > 0);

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

  it("No Service Interfaces: features/ and database/ declare no interfaces that their own classes implement", () => {
    for (const file of ALL_PARSED) {
      const area = moduleOf(file.relPath)?.area;
      if (area !== "features" && area !== "database") {
        continue;
      }
      const content = fs.readFileSync(file.absPath, "utf8");
      for (const match of content.matchAll(/\bimplements\s+(\w+)/g)) {
        const name = match[1]!;
        const declaredLocally = ALL_PARSED.some((other) => {
          const otherArea = moduleOf(other.relPath)?.area;
          return (
            (otherArea === "features" || otherArea === "database") &&
            new RegExp(`\\binterface\\s+${name}\\b`).test(fs.readFileSync(other.absPath, "utf8"))
          );
        });
        assert.ok(
          !declaredLocally,
          `${file.relPath} implements '${name}', an interface declared in features/ or database/. Use the concrete class instead.`,
        );
      }
    }
  });

  it("Endpoints live next to their handlers: only features/ registers HTTP routes", () => {
    const routeRegistration = /\brouter\.(?:get|post|put|patch|delete)\(/;
    for (const file of ALL_PARSED) {
      const owner = moduleOf(file.relPath);
      if (!owner || owner.area === "features") {
        continue;
      }
      const content = fs.readFileSync(file.absPath, "utf8");
      assert.ok(!routeRegistration.test(content), `${file.relPath} registers HTTP routes. Endpoints belong in features/.`);
    }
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
      const { statements, violations } = scanSql(ALL_PARSED, mod);
      assert.deepEqual(violations, []);
      assert.ok(
        statements > 0,
        `Found no SQL in module '${mod.folder}'. Its queries and locks belong in src/modules/${mod.folder}/database/ or features/.`,
      );
    });
  }

  it("the SQL scanner saw the modules' statements", () => {
    assert.ok(MODULES.reduce((total, mod) => total + scanSql(ALL_PARSED, mod).statements, 0) >= 3);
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
    return discoverModules(root).flatMap((mod) => [
      ...layoutViolations(files, mod),
      ...isolationViolations(files, mod),
      ...scanSql(files, mod).violations,
    ]);
  };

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

    write(root, "billing.ts", "export {};\n");
    assert.throws(() => discoverModules(root), /outside every module/);
  });
});
