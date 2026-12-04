import assert from "node:assert/strict";
import { describe, it } from "node:test";
import {
  PLAIN_ASCII_LINES,
  RUNTIMES,
  RUNTIME_IDS,
  createPalette,
  getRuntimeDescriptor,
  renderBanner,
  supportsColor,
} from "../src/banner.mjs";

describe("banner module", () => {
  it("exports all 6 runtime descriptors and matching IDs", () => {
    assert.deepEqual(RUNTIME_IDS, ["dotnet", "rust", "go", "typescript", "python", "java"]);
    assert.equal(RUNTIMES.length, 6);
    for (const rt of RUNTIMES) {
      assert.ok(rt.label);
      assert.ok(rt.stack);
      assert.ok(rt.channel);
      assert.ok(rt.guardrail);
      assert.equal(rt.verifyCmd, "./verify.ps1");
      assert.equal(rt.verifySh, "./verify.sh");
    }
  });

  it("resolves canonical runtime IDs, aliases, whitespace, and unknown values", () => {
    const cases = [
      ["dotnet", "dotnet"],
      ["  C#  ", "dotnet"],
      ["csharp", "dotnet"],
      ["net", "dotnet"],
      [".NET", "dotnet"],
      ["rust", "rust"],
      ["go", "go"],
      ["golang", "go"],
      ["typescript", "typescript"],
      ["ts", "typescript"],
      ["node", "typescript"],
      ["python", "python"],
      ["py", "python"],
      ["java", "java"],
      ["jvm", "java"],
    ];
    for (const [input, expected] of cases) {
      const desc = getRuntimeDescriptor(input);
      assert.ok(desc, `Expected descriptor for '${input}'`);
      assert.equal(desc.id, expected);
    }

    assert.equal(getRuntimeDescriptor("ruby"), null);
    assert.equal(getRuntimeDescriptor(""), null);
    assert.equal(getRuntimeDescriptor(null), null);
    assert.equal(getRuntimeDescriptor(undefined), null);
  });

  it("detects color support via NO_COLOR, FORCE_COLOR, and stream TTY", () => {
    assert.equal(supportsColor({ isTTY: true }, { NO_COLOR: "1" }), false);
    assert.equal(supportsColor({ isTTY: true }, { NO_COLOR: "1", FORCE_COLOR: "1" }), false);
    assert.equal(supportsColor({ isTTY: false }, { FORCE_COLOR: "1" }), true);
    assert.equal(supportsColor({ isTTY: false }, { FORCE_COLOR: "true" }), true);
    assert.equal(supportsColor({ isTTY: false }, { FORCE_COLOR: "0" }), false);
    assert.equal(supportsColor({ isTTY: true }, { FORCE_COLOR: "0" }), true);
    assert.equal(supportsColor({ isTTY: true }, { NO_COLOR: "" }), true);
    assert.equal(supportsColor({ isTTY: false }, {}), false);
    assert.equal(supportsColor(null, {}), false);
  });

  it("builds no-op and ANSI palettes", () => {
    const plain = createPalette(false);
    const ansi = createPalette(true);
    for (const key of ["bold", "dim", "amber", "sage", "mint", "cream", "cyan", "green"]) {
      assert.equal(plain[key]("hello"), "hello");
      assert.equal(plain[key](42), "42");
      const styled = ansi[key]("hello");
      assert.ok(styled.startsWith("\x1b["));
      assert.ok(styled.endsWith("\x1b[0m"));
      assert.ok(styled.includes("hello"));
    }
  });

  it("renders banner matching PLAIN_ASCII_LINES when color is disabled", () => {
    const rendered = renderBanner({ color: false });
    assert.equal(rendered, `\n${PLAIN_ASCII_LINES.join("\n")}\n`);
    const defaultRendered = renderBanner();
    assert.ok(defaultRendered.includes("MODULAR MONOLITH · SOFTWARE FACTORY"));
  });
});
