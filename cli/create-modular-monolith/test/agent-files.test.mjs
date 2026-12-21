import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { after, describe, it } from "node:test";
import { fileURLToPath } from "node:url";
import { RUNTIME_IDS } from "../src/banner.mjs";
import { scaffoldProject } from "../src/scaffold.mjs";

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..", "..");
const TMP_ROOT = fs.mkdtempSync(path.join(os.tmpdir(), "cmm-agent-files-"));
after(() => fs.rmSync(TMP_ROOT, { recursive: true, force: true }));

const frontmatter = (file) => fs.readFileSync(file, "utf8").split(/^---\r?$/m)[1];

function markdownFiles(dir) {
  return fs.readdirSync(dir, { withFileTypes: true, recursive: true })
    .filter((entry) => entry.isFile() && entry.name.endsWith(".md"))
    .map((entry) => path.join(entry.parentPath ?? entry.path, entry.name));
}

/** Repository paths named in the text, without the ones that hold a <placeholder>. */
function namedPaths(text) {
  return [...text.matchAll(/(?<![\w/.<>-])(?:\.\/)?((?:runtimes|scripts|src|tests|docs|web|infra|internal|crates|\.agents)\/[\w./<>-]+)/g)]
    .map((match) => match[1].replace(/[./]+$/, ""))
    .filter((name) => !name.includes("<"));
}

describe("Agent instruction files", () => {
  it("gives Claude Code an entry with the same name and description for every skill", () => {
    const skills = fs.readdirSync(path.join(REPO_ROOT, ".agents", "skills"));
    assert.deepEqual(fs.readdirSync(path.join(REPO_ROOT, ".claude", "skills")), skills);
    for (const skill of skills) {
      const pointer = path.join(REPO_ROOT, ".claude", "skills", skill, "SKILL.md");
      assert.equal(frontmatter(pointer), frontmatter(path.join(REPO_ROOT, ".agents", "skills", skill, "SKILL.md")));
      assert.ok(fs.readFileSync(pointer, "utf8").includes(`.agents/skills/${skill}/SKILL.md`));
    }
  });

  for (const runtime of RUNTIME_IDS) {
    it(`names only files that exist in a generated ${runtime} project`, async () => {
      const targetDir = path.join(TMP_ROOT, runtime);
      await scaffoldProject({ targetDir, projectName: "acme", runtime, initGit: false, fromLocal: REPO_ROOT });

      const optional = new Set(["scripts/new-module.sh", "scripts/SyncRuntimeSchemas.cs"]);
      const files = [path.join(targetDir, "AGENTS.md"), ...markdownFiles(path.join(targetDir, ".agents"))];
      const missing = files.flatMap((file) =>
        namedPaths(fs.readFileSync(file, "utf8"))
          .filter((name) => !optional.has(name) && !fs.existsSync(path.join(targetDir, name)))
          .map((name) => `${path.relative(targetDir, file)}: ${name}`));
      assert.deepEqual(missing, []);

      const readOnlySchemas = fs.readdirSync(targetDir, { withFileTypes: true, recursive: true })
        .filter((entry) => entry.isFile() && /\.sql$|schema-sql\.ts$/.test(entry.name))
        .filter((entry) => fs.readFileSync(path.join(entry.parentPath ?? entry.path, entry.name), "utf8").includes("Do not edit"));
      assert.deepEqual(readOnlySchemas.map((entry) => entry.name), []);
    });
  }
});
