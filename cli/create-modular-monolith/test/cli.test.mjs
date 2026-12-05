import assert from "node:assert/strict";
import { execFile, execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { PassThrough } from "node:stream";
import { after, describe, it } from "node:test";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import { RUNTIME_IDS, renderBanner } from "../src/banner.mjs";
import { parseCliArgs, runCli } from "../src/cli.mjs";
import { scaffoldProject } from "../src/scaffold.mjs";

const execFileAsync = promisify(execFile);
const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const PKG_VERSION = JSON.parse(
  fs.readFileSync(path.resolve(THIS_DIR, "..", "package.json"), "utf8"),
).version;
const REPO_ROOT = path.resolve(THIS_DIR, "..", "..", "..");
const TMP_ROOT = fs.mkdtempSync(path.join(os.tmpdir(), "cmm-test-"));

async function runVerifyScriptAsync(dir, extraArgs = []) {
  const opts = { cwd: dir, maxBuffer: 10 * 1024 * 1024 };
  if (process.platform === "win32") {
    await execFileAsync("pwsh", ["-NoProfile", "-File", path.join(dir, "verify.ps1"), ...extraArgs], opts);
  } else {
    await execFileAsync("bash", [path.join(dir, "verify.sh"), ...extraArgs], opts);
  }
}

after(() => {
  if (fs.existsSync(TMP_ROOT)) {
    fs.rmSync(TMP_ROOT, { recursive: true, force: true });
  }
});

describe("create-modular-monolith CLI", () => {
  it("renders ASCII art banner with and without ANSI colors", () => {
    const plain = renderBanner({ color: false });
    assert.ok(plain.includes("SOFTWARE FACTORY · .NET · RUST · GO · TS · PYTHON · JAVA"));
    assert.ok(plain.includes("███▄▄●▄▄███"));
    assert.ok(plain.includes("█▄ ▄█ ▄▀▀▄ █▄ █ ▄▀▀▄ █    ▀█▀ ▀▀█▀▀ █  █"));
    assert.equal(plain.includes("\x1b["), false);

    const colored = renderBanner({ color: true });
    assert.ok(colored.includes("\x1b["));
  });

  it("parses CLI arguments and aliases cleanly", () => {
    const parsed = parseCliArgs([
      "acme-app",
      "--runtime=ts",
      "--skeleton",
      "--auth",
      "oidc",
      "--no-ui",
      "--no-git",
      "--yes",
    ]);
    assert.equal(parsed.targetDir, "acme-app");
    assert.equal(parsed.runtime, "ts");
    assert.equal(parsed.mode, "skeleton");
    assert.equal(parsed.authMode, "oidc");
    assert.equal(parsed.includeUi, false);
    assert.equal(parsed.initGit, false);
    assert.equal(parsed.yes, true);
  });

  it("prints --help and --version via runCli", async () => {
    let out = "";
    const stream = new PassThrough();
    stream.on("data", (chunk) => {
      out += chunk.toString("utf8");
    });

    await runCli(["--help"], { output: stream, env: { NO_COLOR: "1" } });
    assert.ok(out.includes("npx create-modular-monolith@latest"));
    assert.ok(out.includes("--runtime <lang>"));

    out = "";
    await runCli(["--version"], { output: stream, env: { NO_COLOR: "1" } });
    assert.equal(out.trim(), PKG_VERSION);
  });

  for (const runtime of RUNTIME_IDS) {
    it(`scaffolds clean single-language '${runtime}' project in reference mode`, async () => {
      const targetDir = path.join(TMP_ROOT, `ref-${runtime}`);
      await scaffoldProject({
        targetDir,
        projectName: `ref-${runtime}`,
        runtime,
        mode: "reference",
        authMode: "local-jwt",
        includeUi: true,
        initGit: false,
        fromLocal: REPO_ROOT,
      });

      // Must NOT leak multi-runtime folder
      assert.equal(fs.existsSync(path.join(targetDir, "runtimes")), false);
      assert.equal(fs.existsSync(path.join(targetDir, "cli")), false);

      // Must contain single-language root artifacts + Traefik v3 + Grafana LGTM + Universal Agent files
      assert.equal(fs.existsSync(path.join(targetDir, "Dockerfile")), true);
      assert.equal(fs.existsSync(path.join(targetDir, "verify.ps1")), true);
      assert.equal(fs.existsSync(path.join(targetDir, "verify.sh")), true);
      assert.equal(fs.existsSync(path.join(targetDir, "infra", "gateway", "traefik.yml")), true);
      assert.equal(fs.existsSync(path.join(targetDir, "infra", "gateway", "dynamic", "routes.yml")), true);
      assert.equal(fs.existsSync(path.join(targetDir, "AGENTS.md")), true);
      assert.equal(fs.existsSync(path.join(targetDir, "CLAUDE.md")), true);
      assert.equal(fs.existsSync(path.join(targetDir, ".mcp.json")), true);
      assert.equal(
        fs.existsSync(path.join(targetDir, ".agents", "skills", "observe-telemetry", "SKILL.md")),
        true,
      );
      assert.equal(fs.existsSync(path.join(targetDir, "docs", "assets", "logo.svg")), true);

      const dockerfile = fs.readFileSync(path.join(targetDir, "Dockerfile"), "utf8");
      assert.equal(
        dockerfile.includes(`runtimes/${runtime}`),
        false,
        `Dockerfile for ${runtime} still contains runtimes/${runtime} path`,
      );

      const compose = fs.readFileSync(path.join(targetDir, "docker-compose.yml"), "utf8");
      assert.ok(compose.includes("traefik:v3.8"));
      assert.ok(compose.includes("grafana/otel-lgtm:latest"));
      assert.equal(compose.includes("APP_RUNTIME"), false);
      assert.ok(compose.includes("web:"));
    });

    it(`scaffolds clean single-language '${runtime}' project in skeleton mode`, async () => {
      const targetDir = path.join(TMP_ROOT, `skel-${runtime}`);
      await scaffoldProject({
        targetDir,
        projectName: `skel-${runtime}`,
        runtime,
        mode: "skeleton",
        authMode: "oidc",
        includeUi: false,
        initGit: false,
        fromLocal: REPO_ROOT,
      });

      assert.equal(fs.existsSync(path.join(targetDir, "DOMAIN_BRIEF.md")), true);
      assert.equal(fs.existsSync(path.join(targetDir, "infra", "keycloak", "modular-monolith-realm.json")), true);
      const envExample = fs.readFileSync(path.join(targetDir, ".env.example"), "utf8");
      assert.ok(envExample.includes("AUTH_MODE=Oidc"));
      assert.ok(envExample.includes("AUTH_OIDC_AUTHORITY=http://localhost:8081/realms/modular-monolith"));
      assert.ok(envExample.includes("DATABASE_SEED_DEMO_DATA=false"));

      const compose = fs.readFileSync(path.join(targetDir, "docker-compose.yml"), "utf8");
      assert.ok(compose.includes("quay.io/keycloak/keycloak:26.1"));
      assert.equal(compose.includes("  web:"), false);

      if (runtime === "rust") {
        const app = fs.readFileSync(path.join(targetDir, "crates/modular-monolith-api/src/lib.rs"), "utf8");
        assert.match(app, /users\.seed_demo_users\(/);
        assert.equal(fs.existsSync(path.join(targetDir, "crates/modules/src/catalog")), false);
        const manifest = fs.readFileSync(path.join(targetDir, "Cargo.toml"), "utf8");
        assert.match(manifest, /^sqlx = /m);
      } else if (runtime === "java") {
        const guards = fs.readFileSync(
          path.join(targetDir, "src/test/java/io/modularmonolith/architecture/ArchitectureAndSchemaTests.java"), "utf8",
        );
        assert.match(guards, /resideInAPackage\("io\.modularmonolith\.modules\.\.contracts\.\."\)/);
        assert.match(guards, /@ValueSource\(strings = \{"users"\}\)/);
        assert.equal(fs.existsSync(path.join(targetDir, "src/main/java/io/modularmonolith/modules/catalog")), false);
      } else if (runtime === "python") {
        const unit = fs.readFileSync(path.join(targetDir, "tests/test_unit.py"), "utf8");
        assert.match(unit, /^from decimal import Decimal$/m);
        assert.match(unit, /^class PasswordConcurrencyTests\(/m);
      }

      if (runtime === "go") {
        assert.equal(fs.existsSync(path.join(targetDir, "cmd/modular-monolith-api/integration_test.go")), false);
      }
      const staticSpecs = {
        go: "cmd/modular-monolith-api/main.go",
        rust: "crates/modular-monolith-api/src/lib.rs",
        typescript: "src/api/openapi.ts",
        java: "src/main/java/io/modularmonolith/api/SystemHttpRouter.java",
      };
      if (staticSpecs[runtime]) {
        const spec = fs.readFileSync(path.join(targetDir, staticSpecs[runtime]), "utf8");
        assert.ok(spec.includes('"/api/users/login"'));
        assert.equal(spec.includes('"/api/inventory/purchase-orders"'), false);
      }
    });
  }

  describe("skeleton runtime verification", { concurrency: true }, () => {
    it("compiles and passes Architecture & Unit Guardrails on scaffolded .NET 11 skeleton project", async () => {
      const skelDotnet = path.join(TMP_ROOT, "skel-dotnet");
      await runVerifyScriptAsync(
        skelDotnet,
        process.platform === "win32" ? ["-Fast", "-SkipWeb"] : ["--fast", "--skip-web"],
      );
    });

    it("typechecks, builds and tests the generated TypeScript skeleton", async () => {
      const skelTs = path.join(TMP_ROOT, "skel-typescript");
      await runVerifyScriptAsync(skelTs, process.platform === "win32" ? ["-Fast"] : ["--fast"]);
    });

    it("passes Go vet, AST Architecture/SQL Guardrails & Unit Tests on scaffolded Go skeleton project", async () => {
      const skelGo = path.join(TMP_ROOT, "skel-go");
      await runVerifyScriptAsync(skelGo, process.platform === "win32" ? ["-Fast"] : ["--fast"]);
    });

    it("passes Python AST Architecture/SQL Guardrails & Unit Tests on scaffolded Python skeleton project", async () => {
      const skelPy = path.join(TMP_ROOT, "skel-python");
      const candidates = process.platform === "win32" ? ["python", "py"] : ["python3", "python"];
      let pyCmd = candidates[0];
      for (const candidate of candidates) {
        try {
          execFileSync(candidate, ["--version"], { cwd: skelPy, stdio: "ignore" });
          pyCmd = candidate;
          break;
        } catch {
          // try next interpreter
        }
      }
      let hasPsycopg = false;
      try {
        execFileSync(pyCmd, ["-c", "import psycopg"], { cwd: skelPy, stdio: "ignore" });
        hasPsycopg = true;
      } catch {
        hasPsycopg = false;
      }
      if (hasPsycopg) {
        await runVerifyScriptAsync(skelPy, process.platform === "win32" ? ["-Fast"] : ["--fast"]);
      } else {
        await execFileAsync(pyCmd, ["-B", "-m", "unittest", "tests/test_architecture.py", "-v"], {
          cwd: skelPy,
          maxBuffer: 10 * 1024 * 1024,
        });
      }
    });
  });
});
