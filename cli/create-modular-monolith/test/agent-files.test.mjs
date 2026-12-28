import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { describe, it } from "node:test";
import { fileURLToPath } from "node:url";

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..", "..");
function frontmatter(file) {
  const header = /^---\r?\n([\s\S]+?)\r?\n---\r?$/m.exec(fs.readFileSync(file, "utf8"))?.[1];
  assert.ok(header, file);
  assert.match(header, /^name:[ \t]+\S/m, file);
  assert.match(header, /^description:[ \t]+\S/m, file);
  return header;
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
});
