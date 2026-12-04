import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { describe, it } from "node:test";
import { fileURLToPath } from "node:url";

import { CATALOG_SCHEMA } from "../src/modules/catalog/infrastructure/index.js";
import { INVENTORY_SCHEMA } from "../src/modules/inventory/infrastructure/index.js";
import { ORDERS_SCHEMA } from "../src/modules/orders/infrastructure/index.js";
import { SHIPMENTS_SCHEMA } from "../src/modules/shipments/infrastructure/index.js";
import { USERS_SCHEMA } from "../src/modules/users/infrastructure/index.js";

const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const PROJECT_ROOT = path.resolve(THIS_DIR, "..");
const SRC_ROOT = path.join(PROJECT_ROOT, "src");

interface ModuleDescriptor {
  readonly folder: string;
  readonly schema: string;
}

const MODULES: readonly ModuleDescriptor[] = [
  { folder: "users", schema: USERS_SCHEMA },
  { folder: "catalog", schema: CATALOG_SCHEMA },
  { folder: "inventory", schema: INVENTORY_SCHEMA },
  { folder: "orders", schema: ORDERS_SCHEMA },
  { folder: "shipments", schema: SHIPMENTS_SCHEMA },
];

function normalizeRelPath(absPath: string): string {
  return path.relative(PROJECT_ROOT, absPath).split(path.sep).join("/");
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

function resolveInternalImport(importerAbsPath: string, specifier: string): string | null {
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
      return normalizeRelPath(c);
    }
  }

  return normalizeRelPath(candidateBase);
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

function parseAllSrcFiles(): readonly ParsedSource[] {
  const tsFiles = collectTsFiles(SRC_ROOT);
  return tsFiles.map((absPath) => {
    const content = fs.readFileSync(absPath, "utf8");
    const { rawImports, stringLiterals } = scanTypeScriptSource(content);

    const resolvedInternalImports = rawImports
      .map((spec) => resolveInternalImport(absPath, spec))
      .filter((v): v is string => v !== null);

    return {
      absPath,
      relPath: normalizeRelPath(absPath),
      rawImports,
      resolvedInternalImports,
      stringLiterals,
    };
  });
}

const ALL_PARSED = parseAllSrcFiles();

describe("Orbit TypeScript Architecture & Schema-per-Module Guardrails", () => {
  it("discovers all 5 bounded context modules with required Clean Architecture folders", () => {
    assert.ok(ALL_PARSED.length >= 25, "Expected all production TypeScript source files in src/");

    for (const mod of MODULES) {
      for (const layer of [
        "domain",
        "integration-events",
        "application",
        "presentation",
        "infrastructure",
      ]) {
        const expected = `src/modules/${mod.folder}/${layer}/index.ts`;
        assert.ok(
          ALL_PARSED.some((f) => f.relPath === expected),
          `Missing required Clean Architecture layer file: ${expected}`,
        );
      }
    }

    if (MODULES.some((m) => m.folder === "catalog")) {
      assert.ok(
        ALL_PARSED.some((f) => f.relPath === "src/modules/catalog/public-api/index.ts"),
        "Catalog module must expose synchronous read-only PublicApi contract",
      );
    }
  });

  for (const mod of MODULES) {
    it(`Module Isolation: '${mod.folder}' never imports another module's internal layers`, () => {
      const moduleFiles = ALL_PARSED.filter((f) =>
        f.relPath.startsWith(`src/modules/${mod.folder}/`),
      );
      assert.ok(moduleFiles.length > 0);

      for (const file of moduleFiles) {
        for (const target of file.resolvedInternalImports) {
          if (!target.startsWith("src/modules/")) {
            continue;
          }
          const parts = target.split("/");
          const targetModule = parts[2];
          const targetLayer = parts[3];

          if (targetModule === mod.folder) {
            continue;
          }

          const allowedCrossModule =
            targetLayer === "integration-events" ||
            (targetModule === "catalog" && targetLayer === "public-api");

          assert.ok(
            allowedCrossModule,
            `Illegal cross-module import in ${file.relPath} -> ${target}. Only integration-events and catalog/public-api are permitted.`,
          );
        }
      }
    });
  }

  it("Public Contracts: integration-events and public-api have zero dependencies on internal module layers or drivers", () => {
    const contractFiles = ALL_PARSED.filter(
      (f) =>
        f.relPath.startsWith("src/modules/") &&
        (f.relPath.includes("/integration-events/") || f.relPath.includes("/public-api/")),
    );
    assert.ok(contractFiles.length >= 6);

    for (const file of contractFiles) {
      for (const raw of file.rawImports) {
        assert.ok(
          !["hono", "pg", "postgres"].some((pkg) => raw === pkg || raw.startsWith(`${pkg}/`)),
          `Contract file ${file.relPath} must not import framework/driver '${raw}'`,
        );
      }
      for (const resolved of file.resolvedInternalImports) {
        assert.ok(
          !resolved.startsWith("src/modules/") ||
            resolved.includes("/integration-events/") ||
            resolved.includes("/public-api/"),
          `Contract file ${file.relPath} must not depend on internal module layer '${resolved}'`,
        );
      }
    }
  });

  for (const mod of MODULES) {
    it(`Layer Purity: '${mod.folder}/domain' is pure with zero outward or framework/SQL/HTTP imports`, () => {
      const domainFiles = ALL_PARSED.filter((f) =>
        f.relPath.startsWith(`src/modules/${mod.folder}/domain/`),
      );
      assert.ok(domainFiles.length > 0);

      for (const file of domainFiles) {
        for (const raw of file.rawImports) {
          assert.ok(
            !["hono", "@hono/node-server", "pg", "postgres"].some(
              (pkg) => raw === pkg || raw.startsWith(`${pkg}/`),
            ),
            `Domain file ${file.relPath} illegally imports external package '${raw}'`,
          );
        }
        for (const target of file.resolvedInternalImports) {
          const allowed =
            target.startsWith(`src/modules/${mod.folder}/domain/`) ||
            target.startsWith("src/common/domain/");
          assert.ok(
            allowed,
            `Domain purity violation in ${file.relPath} -> ${target}`,
          );
        }
      }
    });

    it(`Layer Purity: '${mod.folder}/application' never imports presentation, infrastructure, hono, or pg`, () => {
      const appFiles = ALL_PARSED.filter((f) =>
        f.relPath.startsWith(`src/modules/${mod.folder}/application/`),
      );
      assert.ok(appFiles.length > 0);

      for (const file of appFiles) {
        for (const raw of file.rawImports) {
          assert.ok(
            !["hono", "@hono/node-server", "pg", "postgres"].some(
              (pkg) => raw === pkg || raw.startsWith(`${pkg}/`),
            ),
            `Application file ${file.relPath} illegally imports framework/driver '${raw}'`,
          );
        }
        for (const target of file.resolvedInternalImports) {
          const forbidden =
            target.includes("/presentation/") ||
            target.includes("/infrastructure/") ||
            target.startsWith("src/common/event-bus/") ||
            target.startsWith("src/api/");
          assert.ok(
            !forbidden,
            `Application layer violation in ${file.relPath} -> ${target}`,
          );
        }
      }
    });

    it(`Layer Purity: '${mod.folder}/presentation' never imports infrastructure or SQL drivers`, () => {
      const presFiles = ALL_PARSED.filter((f) =>
        f.relPath.startsWith(`src/modules/${mod.folder}/presentation/`),
      );
      assert.ok(presFiles.length > 0);

      for (const file of presFiles) {
        for (const raw of file.rawImports) {
          assert.ok(
            !["pg", "postgres"].some((pkg) => raw === pkg || raw.startsWith(`${pkg}/`)),
            `Presentation file ${file.relPath} illegally imports SQL driver '${raw}'`,
          );
        }
        for (const target of file.resolvedInternalImports) {
          const forbidden =
            target.includes("/infrastructure/") ||
            target.startsWith("src/common/event-bus/") ||
            target.startsWith("src/api/");
          assert.ok(
            !forbidden,
            `Presentation layer violation in ${file.relPath} -> ${target}`,
          );
        }
      }
    });
  }

  it("Composition Root: ONLY src/api/* imports src/modules/*/infrastructure", () => {
    for (const file of ALL_PARSED) {
      if (file.relPath.startsWith("src/api/")) {
        continue;
      }

      for (const target of file.resolvedInternalImports) {
        const isModuleInfra = /^src\/modules\/[^/]+\/infrastructure\//.test(target);
        if (isModuleInfra) {
          const ownModuleInfra = file.relPath.slice(0, file.relPath.lastIndexOf("/"));
          assert.ok(
            target.startsWith(ownModuleInfra),
            `Composition root violation: ${file.relPath} imports module infrastructure ${target}. Only src/api may wire module infrastructure.`,
          );
        }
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

  it("Schema Ownership: all 5 modules own unique snake_case schemas and never 'public'", () => {
    const seen = new Set<string>();
    for (const mod of MODULES) {
      assert.match(mod.schema, /^[a-z][a-z0-9_]*$/);
      assert.notEqual(mod.schema.toLowerCase(), "public");
      assert.ok(!seen.has(mod.schema), `Duplicate schema '${mod.schema}'`);
      seen.add(mod.schema);
    }
    assert.equal(seen.size, 5);
  });

  for (const mod of MODULES) {
    it(`SQL Schema-per-Module Guardrail: '${mod.folder}' SQL queries only target '${mod.schema}.<table>'`, () => {
      const moduleFiles = ALL_PARSED.filter((f) =>
        f.relPath.startsWith(`src/modules/${mod.folder}/`),
      );

      const sqlKeywordCheck =
        /(?<!\.)\b(?:SELECT\b[\s\S]*\bFROM\b|INSERT\s+INTO\s|UPDATE\b[\s\S]*\bSET\b|DELETE\s+FROM\s|CREATE\s+TABLE\s)/i;
      const fromJoinIntoRegex =
        /\b(?:FROM|JOIN|INTO)\s+(?:([a-zA-Z_][a-zA-Z0-9_]*)\.)?([a-zA-Z_][a-zA-Z0-9_]*)\b/gi;
      const updateClauseRegex =
        /(?<!\.)(?<!\bDO\s+)(?<!\bFOR\s+)\bUPDATE\s+(?:([a-zA-Z_][a-zA-Z0-9_]*)\.)?([a-zA-Z_][a-zA-Z0-9_]*)\b/gi;

      let checkedStatements = 0;

      for (const file of moduleFiles) {
        for (const literal of file.stringLiterals) {
          if (!sqlKeywordCheck.test(literal)) {
            continue;
          }
          checkedStatements += 1;

          for (const regex of [fromJoinIntoRegex, updateClauseRegex]) {
            regex.lastIndex = 0;
            let match: RegExpExecArray | null = regex.exec(literal);
            while (match !== null) {
              const schemaToken = match[1] ?? "";
              const tableToken = match[2] ?? "";

              // Ignore SQL keyword 'OF' if FOR UPDATE OF ever appears, or 'SET'
              if (tableToken.toUpperCase() === "SET") {
                match = regex.exec(literal);
                continue;
              }

              assert.ok(
                schemaToken.length > 0,
                `Unqualified SQL table '${tableToken}' in ${file.relPath}. Every table must be prefixed with '${mod.schema}.'.`,
              );
              assert.notEqual(
                schemaToken.toLowerCase(),
                "public",
                `Forbidden 'public.${tableToken}' SQL table reference in ${file.relPath}.`,
              );
              assert.equal(
                schemaToken,
                mod.schema,
                `Cross-schema SQL violation in ${file.relPath}: referenced '${schemaToken}.${tableToken}', but module '${mod.folder}' owns only '${mod.schema}'.`,
              );

              match = regex.exec(literal);
            }
          }
        }
      }

      assert.ok(
        checkedStatements >= 3,
        `Expected SQL statements to be scanned and verified in module '${mod.folder}'`,
      );
    });
  }
});
