// `create-modular-monolith check`: enforce module boundaries and
// schema-per-module SQL on any repository, from one manifest file.
//
// The manifest (modular-monolith.json) names the modules, the PostgreSQL schema
// each one owns, and the folders that hold them. The checker then reads the
// source of every supported language and reports the RULES below.

import fs from "node:fs";
import path from "node:path";
import { extractReferences, languageForFile } from "./source-scan.mjs";

export const MANIFEST_FILE = "modular-monolith.json";

export const RULES = {
  MM001: {
    title: "Cross-module reference to internals",
    why: "Other modules may only depend on a module's public parts, so its internals can change without breaking anyone.",
  },
  MM002: {
    title: "Undeclared module dependency",
    why: "`dependsOn` is the module graph agents and reviewers read. A new edge must be added there on purpose.",
  },
  MM003: {
    title: "Host code reaches into module internals",
    why: "Host code composes modules through their root and public parts only.",
  },
  MM004: {
    title: "Module is missing a required part",
    why: "Every module has the same shape, so people and agents always know where code goes.",
  },
  MM005: { title: "Module folder not found", why: "Every module must exist under the configured roots as required by the manifest." },
  MM006: {
    title: "Module folder not in the manifest",
    why: "A module that is not declared is not checked. Add it to `modules` (or delete the folder).",
  },
  MM007: { title: "Root folder not found", why: "Every root in the manifest must exist." },
  MM010: {
    title: "SQL touches another module's schema",
    why: "Each module owns its schema exclusively. Use the other module's public API or an integration event instead.",
  },
  MM011: { title: "SQL uses the public schema", why: "No tables live in `public`; every table belongs to a module's schema." },
  MM012: {
    title: "SQL table without a schema",
    why: "Qualify every table with the owning module's schema (`FROM orders.orders`), so the search path never decides.",
  },
};

const DEFAULT_EXCLUDE_DIRS = new Set([
  "node_modules",
  ".git",
  ".worktrees",
  "bin",
  "obj",
  "target",
  "dist",
  "build",
  "out",
  "vendor",
  "__pycache__",
  ".venv",
  "venv",
  "coverage",
  ".next",
  ".gradle",
  ".idea",
  ".vs",
  "test",
  "tests",
  "__tests__",
]);

const TEST_FILE_RE =
  /(?:_test\.go|\.(?:test|spec)\.[cm]?[jt]sx?|(?:^|[\\/])test_[^\\/]*\.py|_test\.py|Tests?\.(?:cs|java|kt))$/;

export const normalizeName = (name) => String(name).toLowerCase().replace(/[-_\s]/g, "");

function globToRegExp(glob) {
  let re = "";
  for (let k = 0; k < glob.length; k++) {
    const ch = glob[k];
    if (ch === "*" && glob[k + 1] === "*") {
      k += 1;
      if (glob[k + 1] === "/") {
        re += "(?:.*/)?";
        k += 1;
      } else re += ".*";
    } else if (ch === "*") re += "[^/]*";
    else if (ch === "?") re += "[^/]";
    else re += ch.replace(/[.+^${}()|[\]\\]/g, "\\$&");
  }
  return new RegExp(`^${re}$`);
}

export class ManifestError extends Error {}

export function findManifest(startDir) {
  let dir = path.resolve(startDir);
  for (;;) {
    const candidate = path.join(dir, MANIFEST_FILE);
    if (fs.existsSync(candidate)) return candidate;
    const parent = path.dirname(dir);
    if (parent === dir) return null;
    dir = parent;
  }
}

export function loadManifest(manifestPath) {
  let raw;
  try {
    raw = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
  } catch (error) {
    throw new ManifestError(`Could not read ${manifestPath}: ${error.message}`);
  }
  const problems = [];
  const record = (value) => value && typeof value === "object" && !Array.isArray(value);
  const nonEmpty = (value) => typeof value === "string" && value.trim().length > 0;
  const strings = (value) => Array.isArray(value) && value.every(nonEmpty);
  if (!record(raw)) throw new ManifestError("Expected a manifest object");
  for (const key of ["publicParts", "hostParts", "requiredParts", "anchors", "exclude"]) {
    if (raw[key] !== undefined && !strings(raw[key])) problems.push(key + " must be an array of non-empty strings");
  }
  if (raw.requireAllRoots !== undefined && typeof raw.requireAllRoots !== "boolean") {
    problems.push("requireAllRoots must be a boolean");
  }
  if (raw.sql !== undefined && !record(raw.sql)) problems.push("sql must be an object");
  if (raw.sql?.enabled !== undefined && typeof raw.sql.enabled !== "boolean") problems.push("sql.enabled must be a boolean");
  if (raw.sql?.allowUnqualified !== undefined && !strings(raw.sql.allowUnqualified)) {
    problems.push("sql.allowUnqualified must be an array of table names");
  }
  if (raw.version !== 1) problems.push("`version` must be 1");
  if (!Array.isArray(raw.roots) || raw.roots.length === 0 || !strings(raw.roots)) {
    problems.push("`roots` must be a non-empty array of folder paths");
  }
  if (!Array.isArray(raw.modules) || raw.modules.length === 0) {
    problems.push("`modules` must be a non-empty array");
  }
  const names = new Set();
  const schemas = new Set();
  for (const [index, mod] of (Array.isArray(raw.modules) ? raw.modules : []).entries()) {
    if (!mod || !nonEmpty(mod.name) || !normalizeName(mod.name)) {
      problems.push(`modules[${index}].name is required`);
      continue;
    }
    const key = normalizeName(mod.name);
    if (names.has(key)) problems.push(`module '${mod.name}' is declared twice`);
    names.add(key);
    if (mod.schema !== undefined && (typeof mod.schema !== "string" || !/^[a-z_][a-z0-9_]*$/.test(mod.schema))) {
      problems.push(`modules[${index}].schema must be a lowercase PostgreSQL identifier`);
    }
    if (mod.schema) {
      if (mod.schema === "public") problems.push("The public schema cannot belong to a module");
      if (schemas.has(mod.schema)) problems.push("Duplicate schema owner for " + mod.schema);
      schemas.add(mod.schema);
    }
    if (mod.dependsOn !== undefined && !strings(mod.dependsOn)) {
      problems.push(`modules[${index}].dependsOn must be an array of module names`);
    }
  }
  for (const mod of Array.isArray(raw.modules) ? raw.modules : []) {
    for (const dep of Array.isArray(mod?.dependsOn) ? mod.dependsOn : []) {
      if (!names.has(normalizeName(dep))) problems.push(`module '${mod.name}' depends on unknown module '${dep}'`);
    }
  }
  const sqlFiles = [];
  if (raw.sql?.files !== undefined) {
    if (!record(raw.sql.files)) problems.push("sql.files must map glob patterns to module names");
    else for (const [glob, name] of Object.entries(raw.sql.files)) {
      if (!nonEmpty(glob) || !nonEmpty(name) || !names.has(normalizeName(name))) {
        problems.push("Invalid sql.files mapping for " + glob);
      } else sqlFiles.push({ pattern: globToRegExp(glob), key: normalizeName(name) });
    }
  }
  if (problems.length > 0) {
    throw new ManifestError(`Invalid ${path.basename(manifestPath)}:\n  - ${problems.join("\n  - ")}`);
  }

  const publicPartNames = raw.publicParts ?? ["contracts"];
  const partPath = (part) => part.split(/[\\/.]/).map(normalizeName);
  return {
    path: manifestPath,
    rootDir: path.dirname(manifestPath),
    roots: raw.roots,
    requireAllRoots: raw.requireAllRoots ?? false,
    sqlFiles,
    publicParts: publicPartNames.map(partPath),
    publicPartNames,
    hostParts: (raw.hostParts ?? []).map(partPath),
    requiredParts: raw.requiredParts ?? ["contracts", "domain", "features", "database"],
    anchors: raw.anchors ?? null,
    exclude: (raw.exclude ?? []).map(globToRegExp),
    checkSql: raw.sql?.enabled ?? true,
    ignoreUnqualifiedTables: new Set((raw.sql?.allowUnqualified ?? []).map((t) => t.toLowerCase())),
    modules: raw.modules.map((m) => ({
      name: m.name,
      key: normalizeName(m.name),
      schema: m.schema ?? null,
      dependsOn: m.dependsOn ? new Set(m.dependsOn.map(normalizeName)) : null,
    })),
  };
}

function cargoCrateName(dir, stopDir) {
  let current = dir;
  while (current.startsWith(stopDir)) {
    const cargo = path.join(current, "Cargo.toml");
    if (fs.existsSync(cargo)) {
      const m = /^\s*name\s*=\s*"([^"]+)"/m.exec(fs.readFileSync(cargo, "utf8"));
      return m ? m[1].replace(/-/g, "_") : null;
    }
    const parent = path.dirname(current);
    if (parent === current) break;
    current = parent;
  }
  return null;
}

/** Finds every module folder under the manifest's roots. */
export function resolveModuleDirs(manifest, report) {
  const instances = []; // { module, dir, parts: Map<normalized part, name> }
  const anchors = new Set((manifest.anchors ?? []).map(normalizeName));
  const found = new Set();

  for (const root of manifest.roots) {
    const absRoot = path.resolve(manifest.rootDir, root);
    if (!fs.existsSync(absRoot) || !fs.statSync(absRoot).isDirectory()) {
      report({ rule: "MM007", file: root, line: null, message: `Root '${root}' does not exist.` });
      continue;
    }
    if (!manifest.anchors) {
      anchors.add(normalizeName(path.basename(absRoot)));
      anchors.add("crate");
      const crate = cargoCrateName(absRoot, manifest.rootDir);
      if (crate) anchors.add(normalizeName(crate));
    }
    const present = new Set();
    for (const entry of fs.readdirSync(absRoot, { withFileTypes: true })) {
      if (!entry.isDirectory() || entry.name.startsWith(".") || DEFAULT_EXCLUDE_DIRS.has(entry.name)) continue;
      const module = manifest.modules.find((m) => m.key === normalizeName(entry.name));
      const dir = path.join(absRoot, entry.name);
      if (!module) {
        if (isSourceFolder(dir)) {
          report({
            rule: "MM006",
            file: rel(manifest, dir),
            line: null,
            message: `Folder '${entry.name}' under root '${root}' is not declared in ${MANIFEST_FILE}.`,
          });
        }
        continue;
      }
      found.add(module.key);
      present.add(module.key);
      const parts = new Map();
      for (const sub of fs.readdirSync(dir, { withFileTypes: true })) {
        if (sub.isDirectory()) parts.set(normalizeName(sub.name), sub.name);
      }
      for (const required of manifest.requiredParts) {
        if (!parts.has(normalizeName(required))) {
          report({
            rule: "MM004",
            file: rel(manifest, dir),
            line: null,
            message: `Module '${module.name}' has no '${required}' folder.`,
          });
        }
      }
      instances.push({ module, dir, parts });
    }
    if (manifest.requireAllRoots) {
      for (const module of manifest.modules) {
        if (!present.has(module.key)) {
          report({ rule: "MM005", file: root, line: null, message: "Missing module '" + module.name + "' under " + root + "." });
        }
      }
    }
  }

  for (const module of manifest.modules) {
    if (!manifest.requireAllRoots && !found.has(module.key)) {
      report({
        rule: "MM005",
        file: MANIFEST_FILE,
        line: null,
        message: `Module '${module.name}' was not found under any root (${manifest.roots.join(", ")}).`,
      });
    }
  }
  return { instances, anchors };
}

function isSourceFolder(dir) {
  const stack = [dir];
  let seen = 0;
  while (stack.length > 0 && seen < 2000) {
    const current = stack.pop();
    for (const entry of fs.readdirSync(current, { withFileTypes: true })) {
      seen += 1;
      const p = path.join(current, entry.name);
      if (entry.isDirectory()) {
        if (!DEFAULT_EXCLUDE_DIRS.has(entry.name)) stack.push(p);
      } else if (languageForFile(entry.name)) return true;
    }
  }
  return false;
}

function rel(manifest, abs) {
  return path.relative(manifest.rootDir, abs).split(path.sep).join("/") || ".";
}

function* walkSourceFiles(manifest, dir) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (entry.name.startsWith(".")) continue;
    const abs = path.join(dir, entry.name);
    const relPath = rel(manifest, abs);
    if (manifest.exclude.some((re) => re.test(relPath) || re.test(`${relPath}/`))) continue;
    if (entry.isDirectory()) {
      if (DEFAULT_EXCLUDE_DIRS.has(entry.name) || /Tests?$/.test(entry.name)) continue;
      yield* walkSourceFiles(manifest, abs);
    } else if (entry.isFile() && languageForFile(entry.name) && !TEST_FILE_RE.test(entry.name)) {
      yield abs;
    }
  }
}

// A location inside a module: the module, its part ("root" for files directly
// in the module folder) and the normalized path below the module folder.
function locate(instance, partsByKey, restSegments) {
  const parts = partsByKey.get(instance.module.key);
  const rest = restSegments.map(normalizeName);
  if (rest.length === 0 || !parts.has(rest[0])) return { instance, part: "root", rest: [] };
  return { instance, part: rest[0], rest };
}

function ownerOf(instances, partsByKey, absPath) {
  for (const instance of instances) {
    const relative = path.relative(instance.dir, absPath);
    if (relative === "" || (!relative.startsWith("..") && !path.isAbsolute(relative))) {
      const segments = relative ? relative.split(path.sep) : [];
      // The last segment is a file unless it names a part folder.
      const dirs = segments.length > 1 ? segments : segments.filter((s) => partsByKey.get(instance.module.key).has(normalizeName(s)));
      return locate(instance, partsByKey, dirs);
    }
  }
  return null;
}

/** Maps a list of name segments (an import or a qualified name) to a module and part. */
function targetOfSegments(instancesByKey, partsByKey, anchors, segments) {
  for (let k = 0; k < segments.length - 1; k++) {
    if (!anchors.has(normalizeName(segments[k]))) continue;
    const instance = instancesByKey.get(normalizeName(segments[k + 1]));
    if (!instance) continue;
    return locate(instance, partsByKey, segments.slice(k + 2));
  }
  return null;
}

const startsWithAny = (prefixes, rest) => prefixes.some((pp) => pp.every((seg, k) => rest[k] === seg));

function isPublic(manifest, target) {
  return startsWithAny(manifest.publicParts, target.rest);
}

// ---------------------------------------------------------------------------
// SQL rules
// ---------------------------------------------------------------------------

const SQL_STATEMENT_RE =
  /\b(?:select\b[\s\S]*?\bfrom|insert\s+into|update\s+[\w."]+\s+(?:as\s+\w+\s+|\w+\s+)?set|delete\s+from|(?:create|alter|drop)\s+(?:unique\s+)?(?:table|index|schema|view)|truncate|merge\s+into)\b/i;

export function looksLikeSql(value) {
  // Avoid treating ordinary UI copy such as "Select an item from the list" as a query.
  return SQL_STATEMENT_RE.test(value) && !/^\s*select\s+(?:a|an|the|your)\s+\w+\s+from\s+(?:the|your)\s+/i.test(value);
}

// Keep newlines so a multi-statement SQL file points to the offending relation.
function cleanSql(value) {
  const cleaned = value.replace(/\\"/g, '"')
    // An escaped line break ends a comment and separates words, like a real one.
    .replace(/--(?:(?!\\n)[^\n])*/g, (m) => " ".repeat(m.length))
    .replace(/\\[nrt]/g, "  ")
    .replace(/'(?:''|[^'])*'|--[^\n]*|\/\*[\s\S]*?\*\//g, (m) => m.replace(/[^\n]/g, " "))
    .replace(/\b(?:for\s+(?:no\s+key\s+)?(?:update|share)|do\s+update|is\s+(?:not\s+)?distinct\s+from)\b/gi,
      (m) => m.replace(/[^\n]/g, " "));
  return blankFunctionFrom(cleaned)
    // The USING list of a DELETE or MERGE names relations, like FROM.
    .replace(/\b(?:delete\s+from|merge\s+into)\b[^;]*?\busing(?=\s+[\w"])/gi, (m) => `${m.slice(0, -5)} FROM`);
}

/** Blanks the FROM that is an argument keyword, as in `EXTRACT(epoch FROM o.created_at - now())`. */
function blankFunctionFrom(sql) {
  const calls = []; // One entry per open parenthesis: whether it belongs to such a function.
  return sql.replace(/\b(?:extract|substring|trim|overlay)\s*\(|"(?:""|[^"])*"|[()]|\bfrom\b/gi, (token) => {
    if (token === ")") calls.pop();
    else if (token.endsWith("(")) calls.push(token !== "(");
    else if (calls.at(-1) && /^from$/i.test(token)) return "    ";
    return token;
  });
}

const IDENTIFIER = /[A-Za-z_]\w*|"(?:""|[^"\n])+"/;
const RELATION = new RegExp(
  String.raw`\b(from|join|into|update|references|table|truncate(?!\s+table\b)|merge\s+into|create\s+schema|(?:create|alter|drop)\s+view|create\s+(?:unique\s+)?index\s+(?:if\s+not\s+exists\s+)?[\w."]+\s+on)` +
    String.raw`\s+(?:if\s+(?:not\s+)?exists\s+)?(?:only\s+)?(` + IDENTIFIER.source +
    String.raw`)(?:\s*\.\s*(` + IDENTIFIER.source + String.raw`|\?))?(?=(\s*\()?)`,
  "gi",
);
// Part of a query, such as `", i.* FROM orders.orders o"`. Only a name in a declared schema counts here:
// anything else could be ordinary text.
const FRAGMENT_RE = /\b(?:FROM|JOIN|INTO|UPDATE)\s+(?:ONLY\s+)?"?([A-Za-z_]\w*)"?\s*\.\s*["\w?]/g;
const unquote = (id) => id.replace(/"/g, "").toLowerCase();

export function sqlProblems(value, owner, schemas, manifest) {
  const cleaned = cleanSql(value);
  if (!looksLikeSql(cleaned) && !/^\s*(?:from|join)\s+[\w"]+\s*\.\s*[\w"]+(?=\s|$|;)(?!\s+import\b)/i.test(cleaned) &&
      ![...cleaned.matchAll(FRAGMENT_RE)].some((m) => schemas.has(m[1].toLowerCase()))) return [];
  // Commas in a FROM or TRUNCATE list introduce another relation. Commas inside
  // functions, SELECT lists and nested expressions do not.
  const sources = [false];
  const sql = cleaned.replace(/"(?:""|[^"])*"|[(),;]|\btruncate(?=\s+[\w"])|\b(?:from|where|set|group|order|limit|union|having|returning|offset|window)\b/gi, (token) => {
    if (token === "(") sources.push(false);
    else if (token === ")" && sources.length > 1) sources.pop();
    else if (token === ",") return sources.at(-1) ? " JOIN " : token;
    else if (!token.startsWith('"')) sources[sources.length - 1] = /^(?:from|truncate)$/i.test(token);
    return token;
  });
  const problems = [];
  const ctes = new Set([...sql.matchAll(/\b([A-Za-z_]\w*)(?:\s*\([^()]*\))?\s+as\s+(?:not\s+)?(?:materialized\s+)?\(/gi)]
    .map((m) => m[1].toLowerCase()));

  for (const m of sql.matchAll(RELATION)) {
    const keyword = m[1].toLowerCase();
    const name = unquote(m[2]);
    const ref = m[3] ? m[2] + "." + m[3] : m[2];
    const report = (rule, message) => problems.push({
      rule, message, offset: sql.slice(0, m.index).split("\n").length - 1,
    });
    const source = keyword === "from" || keyword === "join";
    // Parentheses after FROM/JOIN introduce a table function. After INTO/TABLE
    // they introduce a column list, and the target still needs a schema.
    if (source && (m[4] || /^(lateral|only)$/i.test(m[2]))) continue;
    if (keyword === "update" && /^(set|of|skip|nowait)$/i.test(m[2])) continue;
    if (m[3] || /^create\s+schema$/.test(keyword)) {
      if (name === "public") {
        report("MM011", "SQL uses '" + ref + "' in the public schema.");
      } else if (name !== owner.schema && name !== "information_schema" && name !== "pg_catalog") {
        const target = schemas.has(name) ? "owned by " + schemas.get(name) : "outside its schema";
        report("MM010", "SQL in '" + owner.name + "' uses '" + ref + "', " + target + ".");
      }
    } else if (!(source && ctes.has(name)) && !manifest.ignoreUnqualifiedTables.has(name)) {
      report("MM012", "SQL in '" + owner.name + "' names table '" + ref + "' without a schema (expected '" +
        owner.schema + "." + ref + "').");
    }
  }
  return problems;
}

// ---------------------------------------------------------------------------
// Entry point
// ---------------------------------------------------------------------------

export function runCheck({ manifestPath }) {
  const manifest = loadManifest(manifestPath);
  const violations = [];
  const report = (v) => violations.push(v);
  const { instances, anchors } = resolveModuleDirs(manifest, report);
  const instancesByKey = new Map();
  for (const instance of instances) {
    if (!instancesByKey.has(instance.module.key)) instancesByKey.set(instance.module.key, instance);
  }
  // Part folders of a module, across all of its folders (one per runtime or project).
  const partsByKey = new Map(manifest.modules.map((m) => [m.key, new Set()]));
  for (const instance of instances) {
    for (const part of instance.parts.keys()) partsByKey.get(instance.module.key).add(part);
  }
  const schemas = new Map(manifest.modules.filter((m) => m.schema).map((m) => [m.schema, m.name]));

  let filesScanned = 0;
  for (const file of walkSourceFiles(manifest, manifest.rootDir)) {
    const language = languageForFile(file);
    const relFile = rel(manifest, file);
    const owner = ownerOf(instances, partsByKey, file);
    let sqlOwner = owner?.instance.module;
    if (language === "sql") {
      const matches = manifest.sqlFiles.filter(({ pattern }) => pattern.test(relFile));
      if (matches.length > 1) throw new ManifestError("Ambiguous SQL ownership for " + relFile);
      if (matches.length) sqlOwner = manifest.modules.find((m) => m.key === matches[0].key);
      if (!manifest.checkSql || !sqlOwner?.schema) continue;
    }
    const text = fs.readFileSync(file, "utf8");
    filesScanned += 1;
    const { refs, strings } = language === "sql"
      ? { refs: [], strings: [{ value: text, line: 1 }] }
      : extractReferences({ text, language, filePath: file });
    const seen = new Set();

    for (const ref of refs) {
      let target = null;
      if (ref.path) {
        target = ownerOf(instances, partsByKey, ref.path);
      } else {
        target = targetOfSegments(instancesByKey, partsByKey, anchors, ref.segments);
      }
      if (!target) continue;
      const from = owner?.instance.module;
      const to = target.instance.module;
      if (from && from.key === to.key) continue;
      const publicTarget = isPublic(manifest, target);
      const key = `${ref.line}:${to.key}:${target.part}:${publicTarget}`;
      if (seen.has(key)) continue;
      seen.add(key);

      if (from) {
        if (!publicTarget) {
          report({
            rule: "MM001",
            file: relFile,
            line: ref.line,
            message: `'${from.name}' uses ${target.part === "root" ? "the root" : `'${target.part}'`} of '${to.name}'. Only ${manifest.publicPartNames.join(", ")} may be used from another module.`,
          });
        } else if (from.dependsOn && !from.dependsOn.has(to.key)) {
          report({
            rule: "MM002",
            file: relFile,
            line: ref.line,
            message: `'${from.name}' uses '${to.name}', which is not in its dependsOn.`,
          });
        }
      } else if (!publicTarget && target.part !== "root" && !startsWithAny(manifest.hostParts, target.rest)) {
        report({
          rule: "MM003",
          file: relFile,
          line: ref.line,
          message: `Host code uses '${target.part}' of '${to.name}'. Use the module root or its public parts.`,
        });
      }
    }

    if (manifest.checkSql && sqlOwner?.schema) {
      for (const s of strings) {
        for (const { offset, ...problem } of sqlProblems(s.value, sqlOwner, schemas, manifest)) {
          report({ ...problem, file: relFile, line: s.line + offset });
        }
      }
    }
  }

  violations.sort(
    (a, b) => a.rule.localeCompare(b.rule) || a.file.localeCompare(b.file) || (a.line ?? 0) - (b.line ?? 0),
  );
  return {
    manifest: rel(manifest, manifest.path),
    modules: manifest.modules.map((m) => ({
      name: m.name,
      schema: m.schema,
      folders: instances.filter((i) => i.module.key === m.key).map((i) => rel(manifest, i.dir)),
    })),
    filesScanned,
    violations,
  };
}

// ---------------------------------------------------------------------------
// `check --init`: write a starter manifest for an existing repository
// ---------------------------------------------------------------------------

const ROOT_FOLDER_NAMES = new Set(["modules", "boundedcontexts", "contexts"]);

export function discoverRoots(rootDir, maxDepth = 8) {
  const roots = [];
  const visit = (dir, depth) => {
    if (depth > maxDepth) return;
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      if (!entry.isDirectory() || entry.name.startsWith(".") || DEFAULT_EXCLUDE_DIRS.has(entry.name)) continue;
      const abs = path.join(dir, entry.name);
      if (ROOT_FOLDER_NAMES.has(normalizeName(entry.name))) {
        const sourceChildren = (folder) =>
          fs
            .readdirSync(folder, { withFileTypes: true })
            .filter((c) => c.isDirectory() && !c.name.startsWith(".") && isSourceFolder(path.join(folder, c.name)))
            .map((c) => c.name);
        let rootAbs = abs;
        let children = sourceChildren(abs);
        // A package folder such as a Cargo crate keeps its modules one level down, in src/.
        if (children.length === 1 && children[0] === "src") {
          rootAbs = path.join(abs, "src");
          children = sourceChildren(rootAbs);
        }
        if (children.length > 0) {
          roots.push({ root: path.relative(rootDir, rootAbs).split(path.sep).join("/"), modules: children });
          continue;
        }
      }
      visit(abs, depth + 1);
    }
  };
  visit(rootDir, 0);
  return roots;
}

const toSnake = (name) =>
  name
    .replace(/([a-z0-9])([A-Z])/g, "$1_$2")
    .toLowerCase()
    .replace(/[^a-z0-9_]+/g, "_")
    .replace(/^(?=\d)/, "_");

export function initManifest(rootDir) {
  const target = path.join(rootDir, MANIFEST_FILE);
  if (fs.existsSync(target)) {
    throw new ManifestError(`${MANIFEST_FILE} already exists in ${rootDir}.`);
  }
  const roots = discoverRoots(rootDir);
  if (roots.length === 0) {
    throw new ManifestError(
      `No 'modules' folder with source code was found under ${rootDir}. Write ${MANIFEST_FILE} by hand: see the CLI README.`,
    );
  }
  const names = new Map();
  for (const { modules } of roots) {
    for (const name of modules) {
      if (!names.has(normalizeName(name))) names.set(normalizeName(name), name);
    }
  }
  const manifest = {
    version: 1,
    roots: roots.map((r) => r.root),
    publicParts: ["contracts"],
    requiredParts: ["contracts", "domain", "features", "database"],
    modules: [...names.values()].map((name) => ({ name, schema: toSnake(name) })),
  };
  fs.writeFileSync(target, `${JSON.stringify(manifest, null, 2)}\n`, "utf8");
  return { path: target, manifest };
}

// ---------------------------------------------------------------------------
// Command line
// ---------------------------------------------------------------------------

export function parseCheckArgs(argv) {
  const opts = { dir: null, manifest: null, json: false, init: false, help: false };
  for (let k = 0; k < argv.length; k++) {
    const arg = argv[k];
    if (arg === "--json") opts.json = true;
    else if (arg === "--init") opts.init = true;
    else if (arg === "-h" || arg === "--help") opts.help = true;
    else if (arg === "--manifest" || arg.startsWith("--manifest=")) {
      opts.manifest = arg.includes("=") ? arg.slice(arg.indexOf("=") + 1) : argv[++k];
      if (!opts.manifest) throw new Error("Missing value for --manifest");
    } else if (arg.startsWith("-")) throw new Error(`Unknown option '${arg}' for check. Run 'check --help'.`);
    else if (!opts.dir) opts.dir = arg;
    else throw new Error(`Unexpected argument '${arg}'.`);
  }
  return opts;
}

export const CHECK_HELP = `Usage:
  npx create-modular-monolith@latest check [directory] [options]

Checks module boundaries and schema-per-module SQL from ${MANIFEST_FILE}.
Exits with code 1 when there are violations.

Options:
      --init               Write a starter ${MANIFEST_FILE} for this repository
      --manifest <path>    Use this manifest instead of searching upward from the directory
      --json               Print the result as JSON (for CI and coding agents)
  -h, --help               Show this help message

Rules:
${Object.entries(RULES)
  .map(([id, r]) => `  ${id}  ${r.title}`)
  .join("\n")}
`;

export function formatReport(result, c) {
  const lines = [];
  const byRule = new Map();
  for (const v of result.violations) {
    if (!byRule.has(v.rule)) byRule.set(v.rule, []);
    byRule.get(v.rule).push(v);
  }
  lines.push(
    `  ${c.dim(`${result.manifest} · ${result.modules.length} modules · ${result.filesScanned} files scanned`)}`,
    "",
  );
  for (const [rule, items] of byRule) {
    lines.push(`  ${c.amber(rule)} ${c.bold(RULES[rule].title)} ${c.dim(`(${items.length})`)}`);
    lines.push(`  ${c.dim(RULES[rule].why)}`);
    for (const v of items) {
      lines.push(`    ${c.cream(v.line ? `${v.file}:${v.line}` : v.file)}  ${v.message}`);
    }
    lines.push("");
  }
  if (result.violations.length === 0) {
    lines.push(`  ${c.green("✔")} ${c.bold("No boundary or schema violations.")}`, "");
  } else {
    lines.push(`  ${c.amber("✖")} ${c.bold(`${result.violations.length} violation(s).`)}`, "");
  }
  return `${lines.join("\n")}\n`;
}

export async function runCheckCommand(argv, { output, c, cwd = process.cwd() }) {
  const opts = parseCheckArgs(argv);
  if (opts.help) {
    output.write(CHECK_HELP);
    return 0;
  }
  const dir = path.resolve(cwd, opts.dir ?? ".");
  if (opts.init) {
    const { path: written, manifest } = initManifest(dir);
    output.write(
      `  ${c.green("✔")} Wrote ${path.relative(cwd, written) || MANIFEST_FILE} with ${manifest.modules.length} modules under ${manifest.roots.join(", ")}.\n` +
        `    Review the schema names and add each module's dependsOn, then run 'check' again.\n`,
    );
    return 0;
  }
  const manifestPath = opts.manifest ? path.resolve(cwd, opts.manifest) : findManifest(dir);
  if (!manifestPath) {
    throw new ManifestError(`No ${MANIFEST_FILE} found in ${dir} or its parents. Run 'check --init' to write one.`);
  }
  const result = runCheck({ manifestPath });
  output.write(opts.json ? `${JSON.stringify(result, null, 2)}\n` : formatReport(result, c));
  return result.violations.length === 0 ? 0 : 1;
}
