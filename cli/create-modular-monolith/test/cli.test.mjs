import assert from "node:assert/strict";
import { execFile, spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { PassThrough } from "node:stream";
import { after, describe, it } from "node:test";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import { RUNTIME_IDS, renderBanner } from "../src/banner.mjs";
import { renderHelp, runCli } from "../src/cli.mjs";
import { scaffoldProject } from "../src/scaffold.mjs";

const execFileAsync = promisify(execFile);
const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const PKG_VERSION = JSON.parse(fs.readFileSync(path.resolve(THIS_DIR, "..", "package.json"), "utf8")).version;
const REPO_ROOT = path.resolve(THIS_DIR, "..", "..", "..");
const TMP_ROOT = fs.mkdtempSync(path.join(os.tmpdir(), "cmm-test-"));

function collectText(dir, filePattern) {
  let text = "";
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, entry.name);
    if (entry.isDirectory()) text += collectText(p, filePattern);
    else if (filePattern.test(entry.name)) text += fs.readFileSync(p, "utf8");
  }
  return text;
}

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

function checkProjectInstructions(targetDir) {
  const optional = new Set(["scripts/new-module.sh"]);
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
}

// On Windows these tools normally ship as mvn.cmd and gradle.bat. Only pass fixed test arguments.
function toolCommand(cmd, args, platform = process.platform) {
  return platform === "win32" && (cmd === "mvn" || cmd === "gradle")
    ? ["cmd.exe", ["/d", "/s", "/c", cmd, ...args]]
    : [cmd, args];
}

function toolMajorVersion(cmd, args, pattern, env = process.env) {
  const { stdout, stderr, status } = spawnSync(...toolCommand(cmd, args), { encoding: "utf8", env });
  if (status !== 0) return 0;
  const match = pattern.exec(stdout + stderr);
  return match ? Number(match[1]) : 0;
}

it("reads the version a successful JDK probe writes to stderr", () => {
  const args = ["-e", "console.error('openjdk version \"27\"')"];
  assert.equal(toolMajorVersion(process.execPath, args, /version "(\d+)/), 27);
});

it("detects and launches Maven and Gradle through Windows command shims", async () => {
  for (const [tool, ext, version, pattern, major] of [
    ["mvn", "cmd", "Apache Maven 3.10.2", /Apache Maven (\d+)/, 3],
    ["gradle", "bat", "Gradle 9.8.1", /Gradle (\d+)/, 9],
  ]) {
    const args = ["-v"];
    assert.deepEqual(toolCommand(tool, args, "win32"), ["cmd.exe", ["/d", "/s", "/c", tool, "-v"]]);
    assert.deepEqual(toolCommand(tool, args, "linux"), [tool, args]);
    if (process.platform !== "win32") continue;
    fs.writeFileSync(path.join(TMP_ROOT, tool + "." + ext), "@echo off\r\nif %1==-v (echo " + version + ") else (echo %*)\r\n");
    const env = { ...process.env, PATH: TMP_ROOT + path.delimiter + process.env.PATH };
    assert.equal(toolMajorVersion(tool, args, pattern, env), major);
    const { stdout } = await execFileAsync(...toolCommand(tool, ["-q", "test"]), { cwd: TMP_ROOT, env });
    assert.equal(stdout.trim(), "-q test");
  }
});

const HAS_CARGO = toolMajorVersion("cargo", ["--version"], /cargo (\d+)/) > 0;
// The Java runtime compiles with --release 25, so only a JDK 25+ with Maven can build it.
const HAS_JDK25_MAVEN =
  toolMajorVersion("java", ["-version"], /version "(\d+)/) >= 25 && toolMajorVersion("mvn", ["-v"], /Apache Maven (\d+)/) > 0;
// The Kotlin runtime targets JVM 27 and has no Gradle wrapper, so it needs both installed.
const HAS_JDK27_GRADLE =
  toolMajorVersion("java", ["--version"], /^\S+ (\d+)/) >= 27 && toolMajorVersion("gradle", ["-v"], /Gradle (\d+)/) > 0;

// The Python verify script uses a local interpreter with the packages, or else a container.
const HAS_PYTHON_ENV =
  toolMajorVersion("python3", ["-c", "import psycopg; print(psycopg.__version__)"], /^(\d+)/) > 0 ||
  toolMajorVersion("docker", ["version", "--format", "{{.Server.Version}}"], /^(\d+)/) > 0;

async function runVerifyScriptAsync(dir, extraArgs = []) {
  const opts = { cwd: dir, maxBuffer: 10 * 1024 * 1024 };
  if (process.platform === "win32") {
    await execFileAsync("pwsh", ["-NoProfile", "-File", path.join(dir, "verify.ps1"), ...extraArgs], opts);
  } else {
    await execFileAsync("bash", [path.join(dir, "verify.sh"), ...extraArgs], opts);
  }
}

after(() => fs.rmSync(TMP_ROOT, { recursive: true, force: true }));

async function scaffoldSkeleton(runtime, prefix = "skel") {
  const targetDir = path.join(TMP_ROOT, `${prefix}-${runtime}`);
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
  return targetDir;
}

describe("create-modular-monolith CLI", () => {
  it("renders ASCII art banner with and without ANSI colors", () => {
    const plain = renderBanner({ color: false });
    assert.ok(plain.includes("SOFTWARE FACTORY · .NET · RUST · GO · TS · PYTHON · JAVA · KOTLIN"));
    assert.equal(plain.includes("\x1b["), false);

    const colored = renderBanner({ color: true });
    assert.ok(colored.includes("\x1b["));
    assert.equal(colored.replace(/\x1b\[[\d;]*m/g, ""), plain);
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
    const plain = renderHelp();
    const colored = renderHelp({ color: true });
    assert.equal(plain.includes("\x1b["), false);
    assert.ok(colored.includes("\x1b["));
    assert.equal(colored.replace(/\x1b\[[\d;]*m/g, ""), plain);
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

      checkProjectInstructions(targetDir);
      if (runtime === "dotnet") {
        const ps = fs.readFileSync(path.join(targetDir, "scripts/new-module.ps1"), "utf8");
        assert.match(ps, /\[ValidateSet\("dotnet"\)\]/);
        if (process.platform !== "win32") {
          const script = path.join(targetDir, "scripts/new-module.sh");
          await assert.rejects(execFileAsync("bash", [script]), (err) =>
            err.stdout.includes("--runtime <dotnet>") && !err.stdout.includes("rust"));
          await assert.rejects(execFileAsync("bash", [script, "Invoices", "--runtime", "go"]), /Only --runtime dotnet/);
        }
      }
      if (runtime === "python") {
        const lock = fs.readFileSync(path.join(targetDir, "uv.lock"), "utf8");
        assert.match(lock, /name = "ref-python"\r?\nversion = "[^"]+"\r?\nsource = \{ editable = "\." \}/);
        assert.doesNotMatch(lock, /name = "modular-monolith-python"/);
      }

      // Must NOT leak multi-runtime folder
      assert.equal(fs.existsSync(path.join(targetDir, "runtimes")), false);
      assert.equal(fs.existsSync(path.join(targetDir, "cli")), false);

      // Must contain single-language root artifacts + Traefik v3 + Grafana LGTM + Universal Agent files
      assert.equal(fs.existsSync(path.join(targetDir, "Dockerfile")), true);
      assert.equal(fs.existsSync(path.join(targetDir, "verify.ps1")), true);
      assert.equal(fs.existsSync(path.join(targetDir, "verify.sh")), true);
      for (const file of ["traefik.yml", "dynamic/routes.yml", "verify.mjs", "probes.mjs"]) {
        assert.ok(fs.existsSync(path.join(targetDir, "infra", "gateway", file)), file);
      }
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
      const targetDir = await scaffoldSkeleton(runtime);

      assert.equal(fs.existsSync(path.join(targetDir, "DOMAIN_BRIEF.md")), true);
      assert.equal(fs.existsSync(path.join(targetDir, "infra", "keycloak", "modular-monolith-realm.json")), true);
      const envExample = fs.readFileSync(path.join(targetDir, ".env.example"), "utf8");
      assert.ok(envExample.includes("AUTH_MODE=Oidc"));
      assert.ok(envExample.includes("AUTH_OIDC_AUTHORITY=http://localhost:8081/realms/modular-monolith"));
      assert.ok(envExample.includes("DATABASE_SEED_DEMO_DATA=false"));

      const compose = fs.readFileSync(path.join(targetDir, "docker-compose.yml"), "utf8");
      assert.ok(compose.includes("quay.io/keycloak/keycloak:26.8"));
      assert.equal(compose.includes("  web:"), false);

      if (runtime === "rust") {
        assert.match(fs.readFileSync(path.join(targetDir, "verify.sh"), "utf8"), /^MIN_LINE_COVERAGE=60$/m);
        assert.match(fs.readFileSync(path.join(targetDir, "verify.ps1"), "utf8"), /^\$MinLineCoverage = 60$/m);
        const seed = fs.readFileSync(path.join(targetDir, "crates/modular-monolith-api/src/seed.rs"), "utf8");
        assert.match(seed, /users\.seed_demo_users\(/);
        assert.equal(fs.existsSync(path.join(targetDir, "crates/modules/src/catalog")), false);
        const manifest = fs.readFileSync(path.join(targetDir, "Cargo.toml"), "utf8");
        assert.match(manifest, /^sqlx = /m);
        assert.match(
          fs.readFileSync(path.join(targetDir, "crates/modular-monolith-api/src/lib.rs"), "utf8"),
          /^const OUTBOX_MODULE_COUNT: usize = 1;$/m,
        );
      } else if (runtime === "java") {
        const guards = fs.readFileSync(
          path.join(targetDir, "src/test/java/io/modularmonolith/architecture/ArchitectureAndSchemaTests.java"), "utf8",
        );
        assert.match(guards, /resideInAPackage\("io\.modularmonolith\.modules\.\.contracts\.\."\)/);
        assert.equal(fs.existsSync(path.join(targetDir, "src/main/java/io/modularmonolith/modules/catalog")), false);
        const pom = fs.readFileSync(path.join(targetDir, "pom.xml"), "utf8");
        assert.match(pom, new RegExp(`<artifactId>skel-java</artifactId>`));
        const tests = collectText(path.join(targetDir, "src/test"), /\.java$/);
        assert.doesNotMatch(tests, /^import io\.modularmonolith\.modules\.(?:catalog|inventory|orders|shipments)\./m);
      } else if (runtime === "kotlin") {
        const guards = fs.readFileSync(
          path.join(targetDir, "src/test/kotlin/io/modularmonolith/architecture/ArchitectureTests.kt"), "utf8",
        );
        assert.match(guards, /Rules\.contractsOnlyAcrossModules\(project\)/);
        for (const mod of ["catalog", "inventory", "orders", "shipments"]) {
          assert.equal(fs.existsSync(path.join(targetDir, "src/main/kotlin/io/modularmonolith/modules", mod)), false);
          assert.equal(fs.existsSync(path.join(targetDir, "src/main/resources/db", `${mod}.sql`)), false);
        }
        assert.match(fs.readFileSync(path.join(targetDir, "settings.gradle.kts"), "utf8"), /^rootProject\.name = "skel-kotlin"$/m);
        const tests = collectText(path.join(targetDir, "src/test"), /\.kt$/);
        assert.doesNotMatch(tests, /^import io\.modularmonolith\.modules\.(?:catalog|inventory|orders|shipments)\./m);
        const manifest = JSON.parse(fs.readFileSync(path.join(targetDir, "modular-monolith.json"), "utf8"));
        assert.deepEqual(manifest.roots, ["src/main/kotlin/io/modularmonolith/modules"]);
        assert.deepEqual(manifest.modules.map((m) => m.name), ["users"]);
        assert.deepEqual(manifest.sql.files, { "src/main/resources/db/users.sql": "users" });
        const production = collectText(path.join(targetDir, "src/main"), /\.(?:kt|sql)$/);
        assert.doesNotMatch(production, /CatalogManager|WarehouseOperator|(?:catalog|inventory|orders|shipments):(?:read|modify|create|manage)/);
      } else if (runtime === "python") {
        const unit = fs.readFileSync(path.join(targetDir, "tests/test_unit.py"), "utf8");
        assert.match(unit, /^from decimal import Decimal$/m);
        assert.match(unit, /^class DomainInvariantsTests\(/m);
        assert.doesNotMatch(unit, /_pending_order|\bdef _order\b|build_catalog_module/);
        assert.match(fs.readFileSync(path.join(targetDir, "modular_monolith/common/config.py"), "utf8"), /^OUTBOX_MODULE_COUNT = 1$/m);
        assert.match(fs.readFileSync(path.join(targetDir, "pyproject.toml"), "utf8"), /^name = "skel-python"$/m);
      } else if (runtime === "go") {
        for (const suite of ["integration_test.go", "fault_test.go", "edge_cases_test.go", "hardening_test.go"]) {
          assert.equal(fs.existsSync(path.join(targetDir, "cmd/modular-monolith-api", suite)), false);
        }
        assert.match(fs.readFileSync(path.join(targetDir, "go.mod"), "utf8"), /^module skel-go$/m);
        const main = fs.readFileSync(path.join(targetDir, "cmd/modular-monolith-api/main.go"), "utf8");
        assert.equal(main.includes("github.com/m-jovanovic/modular-monolith"), false);
        assert.match(main, /^const outboxModuleCount = 1$/m);
      } else if (runtime === "dotnet") {
        // `dotnet ef` needs the tool manifest.
        assert.equal(fs.existsSync(path.join(targetDir, ".config", "dotnet-tools.json")), true);
      } else if (runtime === "typescript") {
        const pkg = JSON.parse(fs.readFileSync(path.join(targetDir, "package.json"), "utf8"));
        assert.equal(pkg.name, "skel-typescript");
      }

      // OpenAPI is generated from the registered routes, so check the route table itself:
      // the Users endpoints stay and no commerce endpoint survives in production code.
      const sourceRoots = { dotnet: "src", rust: "crates", go: "internal", typescript: "src", python: "modular_monolith", java: "src/main", kotlin: "src/main" };
      const routes = collectText(path.join(targetDir, sourceRoots[runtime]), /\.(cs|rs|go|ts|py|java|kt)$/);
      assert.ok(routes.includes("api/users/login"), `${runtime} lost the login route`);
      assert.doesNotMatch(routes, /\bapi\/(?:inventory|orders|catalog|shipments)\b/i, runtime);
    });
  }

  it("gives a Go project named 'go' a module path that Go accepts", async () => {
    const targetDir = path.join(TMP_ROOT, "go");
    await scaffoldProject({ targetDir, projectName: "go", runtime: "go", includeUi: false, initGit: false, fromLocal: REPO_ROOT });
    assert.match(fs.readFileSync(path.join(targetDir, "go.mod"), "utf8"), /^module go-app$/m);
  });

  it("keeps Go imports in gofmt order when the module path sorts before the other imports", async () => {
    const targetDir = path.join(TMP_ROOT, "acme");
    await scaffoldProject({ targetDir, projectName: "acme", runtime: "go", mode: "reference", includeUi: false, initGit: false, fromLocal: REPO_ROOT });
    const user = fs.readFileSync(path.join(targetDir, "internal/modules/users/domain/user.go"), "utf8");
    const paths = [.../^import \(\n([\s\S]*?)^\)/m.exec(user)[1].matchAll(/"([^"]+)"/g)].map((m) => m[1]);
    assert.ok(paths.some((p) => p.startsWith("acme/")) && paths.some((p) => p.startsWith("github.com/")), paths.join());
    assert.ok(paths.findIndex((p) => p.startsWith("acme/")) < paths.findIndex((p) => p.startsWith("github.com/")), paths.join());
  });

  // CI sets SKIP_SKELETON_BUILDS: its "Verify Generated <runtime> Skeleton" jobs run the complete verify script of
  // the same seven projects.
  describe("skeleton runtime verification", { concurrency: true, skip: !!process.env.SKIP_SKELETON_BUILDS }, () => {
    it("compiles and passes Architecture & Unit Guardrails on scaffolded .NET 11 skeleton project", async () => {
      const skelDotnet = await scaffoldSkeleton("dotnet", "verify");
      await runVerifyScriptAsync(
        skelDotnet,
        process.platform === "win32" ? ["-Fast", "-SkipWeb"] : ["--fast", "--skip-web"],
      );
    });

    it("typechecks, builds and tests the generated TypeScript skeleton", async () => {
      const skelTs = await scaffoldSkeleton("typescript", "verify");
      await runVerifyScriptAsync(skelTs, process.platform === "win32" ? ["-Fast"] : ["--fast"]);
    });

    it("passes Go vet, AST Architecture/SQL Guardrails & Unit Tests on scaffolded Go skeleton project", async () => {
      const skelGo = await scaffoldSkeleton("go", "verify");
      await runVerifyScriptAsync(skelGo, process.platform === "win32" ? ["-Fast"] : ["--fast"]);
    });

    it("passes clippy and tests on the scaffolded Rust skeleton", { skip: !HAS_CARGO && "cargo not installed" }, async () => {
      const skelRust = await scaffoldSkeleton("rust", "verify");
      const opts = { cwd: skelRust, maxBuffer: 50 * 1024 * 1024 };
      await execFileAsync("cargo", ["clippy", "--workspace", "--all-targets", "--", "-D", "warnings"], opts);
      await execFileAsync("cargo", ["test", "--workspace"], opts);
    });

    it("compiles and passes ArchUnit and unit tests on the scaffolded Java skeleton", { skip: !HAS_JDK25_MAVEN && "JDK 25+ and Maven not installed" }, async () => {
      const skelJava = await scaffoldSkeleton("java", "verify");
      await execFileAsync(...toolCommand("mvn", ["-B", "-q", "test"]), { cwd: skelJava, maxBuffer: 50 * 1024 * 1024 });
    });

    it("compiles and passes Konsist and unit tests on the scaffolded Kotlin skeleton", { skip: !HAS_JDK27_GRADLE && "JDK 27+ and Gradle not installed" }, async () => {
      const skelKotlin = await scaffoldSkeleton("kotlin", "verify");
      await execFileAsync(...toolCommand("gradle", ["--no-daemon", "-q", "test"]), {
        cwd: skelKotlin,
        maxBuffer: 50 * 1024 * 1024,
      });
    });

    it("passes Python AST Architecture/SQL Guardrails & Unit Tests on scaffolded Python skeleton project", { skip: !HAS_PYTHON_ENV && "neither psycopg nor a Docker daemon available" }, async () => {
      await runVerifyScriptAsync(await scaffoldSkeleton("python", "verify"), process.platform === "win32" ? ["-Fast"] : ["--fast"]);
    });
  });
});
