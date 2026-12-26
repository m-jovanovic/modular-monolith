import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { describe, it } from "node:test";
import { fileURLToPath } from "node:url";

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..", "..");
const frontmatter = (file) => fs.readFileSync(file, "utf8").split(/^---\r?$/m)[1];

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
