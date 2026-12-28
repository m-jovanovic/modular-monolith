import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { PassThrough } from "node:stream";
import { after, describe, it, mock } from "node:test";
import { fileURLToPath } from "node:url";
import { parseCliArgs, runCli } from "../src/cli.mjs";
import { scaffoldProject } from "../src/scaffold.mjs";
import { commerceReferences, createEditor } from "../src/skeleton-edits.mjs";
import { applySkeletonMode, SkeletonRewriteError } from "../src/skeletons.mjs";
import { extractTarGzBuffer } from "../src/tarball.mjs";
import { buildTarGz, mockGet } from "./helpers.mjs";

const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const CLI_ROOT = path.resolve(THIS_DIR, "..");
const BIN_PATH = path.join(CLI_ROOT, "bin", "create-modular-monolith.mjs");
const PKG_VERSION = JSON.parse(fs.readFileSync(path.join(CLI_ROOT, "package.json"), "utf8")).version;
const REPO_ROOT = path.resolve(CLI_ROOT, "..", "..");
const TMP_ROOT = fs.mkdtempSync(path.join(os.tmpdir(), "cmm-scaffold-test-"));

after(() => fs.rmSync(TMP_ROOT, { recursive: true, force: true }));

function buildMinimalRemoteArchive() {
  const files = {
    "runtimes/go/Dockerfile":
      "FROM golang:1.24\nWORKDIR /src/runtimes/go\nCOPY runtimes/go/go.mod runtimes/go/go.sum* ./runtimes/go/\nCOPY runtimes/go/ ./\n",
    "runtimes/go/go.mod": "module github.com/m-jovanovic/modular-monolith/runtimes/go\n\ngo 1.26.0\n",
    "runtimes/go/verify.sh": "#!/usr/bin/env bash\necho ok\n",
    "runtimes/go/verify.ps1": "Write-Host ok\n",
    "infra/gateway/traefik.yml": "entryPoints:\n  web:\n",
    "infra/gateway/dynamic/routes.yml": "http:\n  routers: {}\n",
    "infra/keycloak/modular-monolith-realm.json": "{}\n",
    ".agents/skills/domain-adaptation/SKILL.md": "# Skill\n",
    ".claude/skills/domain-adaptation/SKILL.md": "# Pointer\n",
    LICENSE: "MIT\n",
  };
  return buildTarGz(Object.entries(files).map(([name, content]) => ({ name: `modular-monolith-main/${name}`, content })));
}

describe("CLI argument parsing, help, and runCli flows", () => {
  it("parses all flags, short flags, equals syntax, and mode aliases", () => {
    const a = parseCliArgs([
      "my-dir",
      "-r",
      "go",
      "--mode=greenfield",
      "--auth=oidc",
      "--oidc-provider=keycloak",
      "--ui",
      "--from-local=/tmp/repo",
      "--repo=org/repo",
      "--ref=v2",
      "-h",
      "-v",
    ]);
    assert.equal(a.targetDir, "my-dir");
    assert.equal(a.runtime, "go");
    assert.equal(a.mode, "skeleton");
    assert.equal(a.authMode, "oidc");
    assert.equal(a.oidcProvider, "keycloak");
    assert.equal(a.includeUi, true);
    assert.equal(a.fromLocal, "/tmp/repo");
    assert.equal(a.repo, "org/repo");
    assert.equal(a.ref, "v2");
    assert.equal(a.help, true);
    assert.equal(a.version, true);

    const b = parseCliArgs([
      "--template",
      "starter",
      "--idp",
      "clerk",
      "--from-local",
      "/local",
      "--repo",
      "a/b",
      "--ref",
      "dev",
    ]);
    assert.equal(b.mode, "skeleton");
    assert.equal(b.oidcProvider, "clerk");
    assert.equal(b.fromLocal, "/local");
    assert.equal(b.repo, "a/b");
    assert.equal(b.ref, "dev");

    const flags = parseCliArgs(["acme-app", "--runtime=ts", "--skeleton", "--auth", "oidc", "--no-ui", "--no-git", "--yes"]);
    assert.equal(flags.targetDir, "acme-app");
    assert.equal(flags.runtime, "ts");
    assert.equal(flags.mode, "skeleton");
    assert.equal(flags.authMode, "oidc");
    assert.equal(flags.includeUi, false);
    assert.equal(flags.initGit, false);
    assert.equal(flags.yes, true);

    const c = parseCliArgs(["-m", "reference"]);
    assert.equal(c.mode, "reference");
  });

  it("throws descriptive errors on invalid CLI arguments", () => {
    assert.throws(() => parseCliArgs(["--runtime"]), /Missing value for --runtime/);
    assert.throws(() => parseCliArgs(["-m"]), /Missing value for -m/);
    assert.throws(() => parseCliArgs(["--bogus"]), /Unknown option '--bogus'/);
    assert.throws(() => parseCliArgs(["dir1", "dir2"]), /Unexpected positional argument 'dir2'/);
  });

  for (const [args, error] of [
    [["--runtime", "cobol"], /Unsupported runtime 'cobol'/],
    [["--auth", "local-jwt", "--oidc-provider", "keycloak"], /--oidc-provider can only be used when --auth is 'oidc'/],
    [["--auth", "oidc", "--oidc-provider", "okta"], /Unsupported OIDC provider 'okta'/],
    [["--event-bus", "kafka"], /Unknown event bus 'kafka'\. Expected one of: in-memory, rabbitmq/],
  ]) {
    it(`rejects ${args.join(" ")}`, async () => {
      await assert.rejects(
        runCli([...args, "--yes"], {
          input: new PassThrough(),
          output: new PassThrough(),
          env: { NO_COLOR: "1" },
        }),
        error,
      );
    });
  }

  it("refuses the operations UI for a skeleton, whose API has no commerce routes", async () => {
    const targetDir = path.join(TMP_ROOT, "cli-skeleton-ui");
    await assert.rejects(
      runCli([targetDir, "--skeleton", "--ui", "--yes", "--from-local", REPO_ROOT], {
        input: new PassThrough(),
        output: new PassThrough().resume(),
        env: { NO_COLOR: "1" },
      }),
      /The operations UI needs mode 'reference'/,
    );
    assert.equal(fs.existsSync(targetDir), false);
  });

  it("uses Keycloak when --auth oidc names no provider and cannot ask", async () => {
    const targetDir = path.join(TMP_ROOT, "cli-oidc-default");
    await runCli([targetDir, "--runtime", "go", "--auth", "oidc", "--yes", "--no-git", "--no-ui", "--from-local", REPO_ROOT], {
      input: new PassThrough(),
      output: new PassThrough().resume(),
      env: { NO_COLOR: "1" },
    });
    assert.match(fs.readFileSync(path.join(targetDir, "docker-compose.yml"), "utf8"), /^  keycloak:$/m);
  });

  it("infers --auth oidc when --oidc-provider is provided and prints provider-specific next steps", async () => {
    const kcDir = path.join(TMP_ROOT, "cli-kc-inferred");
    let kcOut = "";
    const kcStream = new PassThrough();
    kcStream.on("data", (c) => {
      kcOut += c.toString("utf8");
    });

    await runCli([kcDir, "--runtime", "go", "--oidc-provider", "keycloak", "--no-ui", "--no-git", "--yes", "--from-local", REPO_ROOT], {
      input: new PassThrough(),
      output: kcStream,
      env: { NO_COLOR: "1" },
    });
    assert.ok(kcOut.includes("Keycloak OIDC"));
    assert.equal(fs.existsSync(path.join(kcDir, "infra", "keycloak", "modular-monolith-realm.json")), true);

    const clerkDir = path.join(TMP_ROOT, "cli-clerk-manual");
    let clerkOut = "";
    const clerkStream = new PassThrough();
    clerkStream.on("data", (c) => {
      clerkOut += c.toString("utf8");
    });

    await runCli([clerkDir, "--runtime", "go", "--oidc-provider", "clerk", "--no-ui", "--no-git", "--yes", "--from-local", REPO_ROOT], {
      input: new PassThrough(),
      output: clerkStream,
      env: { NO_COLOR: "1" },
    });
    assert.ok(clerkOut.includes("Manual OIDC setup: Configure Clerk"));
    assert.equal(fs.existsSync(path.join(clerkDir, "infra", "keycloak", "modular-monolith-realm.json")), false);
  });

  it("runs non-interactive runCli with defaults and prints reference summary", async () => {
    const targetDir = path.join(TMP_ROOT, "cli-noninteractive-ref");
    let out = "";
    const output = new PassThrough();
    output.on("data", (chunk) => {
      out += chunk.toString("utf8");
    });

    await runCli([targetDir, "--yes", "--no-git", "--from-local", REPO_ROOT], {
      input: new PassThrough(),
      output,
      env: { NO_COLOR: "1" },
    });

    assert.ok(out.includes("Scaffolded cli-noninteractive-ref"));
    assert.ok(out.includes("UI Console"));
    assert.ok(out.includes("re-target this modular monolith to my domain"));
    assert.equal(fs.existsSync(path.join(targetDir, "ModularMonolith.slnx")), true);
  });

  it("runs full interactive TTY flow in runCli (prompts for dir, runtime, mode, auth, oidc provider, event bus)", async () => {
    const targetDir = path.join(TMP_ROOT, "cli-interactive-skel");
    const input = new PassThrough();
    const output = new PassThrough();
    input.isTTY = true;
    output.isTTY = true;

    input.setRawMode = () => input;

    const down = "\x1b[B";
    const answers = [
      ["Where should we create your Modular Monolith?", `${targetDir}\r`],
      ["Choose your implementation runtime", `${down}${down}\r`], // go
      ["Select starting blueprint", `${down}\r`], // skeleton
      ["Authentication mode", `${down}\r`], // oidc
      ["Select OIDC Identity Provider", "\r"], // keycloak
      ["Event bus transport", `${down}\r`], // rabbitmq
    ];
    let out = "";
    output.on("data", (chunk) => {
      out += chunk.toString("utf8");
      if (answers.length > 0 && out.includes(answers[0][0])) {
        const [, keys] = answers.shift();
        setImmediate(() => input.write(keys));
      }
    });

    await runCli(["--no-git", "--from-local", REPO_ROOT], {
      input,
      output,
      env: { NO_COLOR: "1" },
    });

    assert.deepEqual(answers, []);
    assert.ok(out.includes("Scaffolded cli-interactive-skel"));
    assert.ok(out.includes("rabbitmq event bus"));
    const compose = fs.readFileSync(path.join(targetDir, "docker-compose.yml"), "utf8");
    assert.ok(compose.includes("rabbitmq:4.4-management-alpine"));
    assert.ok(out.includes("skeleton mode"));
    assert.ok(out.includes("Keycloak OIDC"));
    assert.ok(out.includes("DOMAIN_BRIEF.md"));
    assert.equal(out.includes("Include React 19"), false);
    assert.equal(out.includes("UI Console"), false);
    assert.equal(fs.existsSync(path.join(targetDir, "go.mod")), true);
    assert.equal(fs.existsSync(path.join(targetDir, "DOMAIN_BRIEF.md")), true);
    assert.equal(fs.existsSync(path.join(targetDir, "infra", "keycloak", "modular-monolith-realm.json")), true);
  });
});

describe("scaffoldProject error handling, git init, and remote download", () => {
  it("validates runtime, mode, authMode, non-empty targetDir, and invalid fromLocal", async () => {
    const emptyTarget = path.join(TMP_ROOT, "err-target");

    await assert.rejects(
      scaffoldProject({ targetDir: emptyTarget, projectName: "x", runtime: "unknown" }),
      /Unknown runtime 'unknown'/,
    );
    await assert.rejects(
      scaffoldProject({ targetDir: emptyTarget, projectName: "x", runtime: "go", mode: "bad" }),
      /Unknown mode 'bad'/,
    );
    await assert.rejects(
      scaffoldProject({ targetDir: emptyTarget, projectName: "x", runtime: "go", authMode: "saml" }),
      /Unknown auth mode 'saml'/,
    );
    await assert.rejects(
      scaffoldProject({
        targetDir: emptyTarget,
        projectName: "x",
        runtime: "go",
        authMode: "oidc",
        oidcProvider: "okta",
      }),
      /Unknown OIDC provider 'okta'/,
    );
    await assert.rejects(
      scaffoldProject({ targetDir: emptyTarget, projectName: "x", runtime: "go", eventBus: "kafka" }),
      /Unknown event bus 'kafka'\. Expected one of: in-memory, rabbitmq\./,
    );
    await assert.rejects(
      scaffoldProject({
        targetDir: emptyTarget,
        projectName: "x",
        runtime: "go",
        authMode: "local-jwt",
        oidcProvider: "keycloak",
      }),
      /oidcProvider can only be specified when authMode is 'oidc'/,
    );

    const nonEmptyDir = path.join(TMP_ROOT, "non-empty");
    fs.mkdirSync(nonEmptyDir, { recursive: true });
    fs.writeFileSync(path.join(nonEmptyDir, "existing.txt"), "hi", "utf8");
    await assert.rejects(
      scaffoldProject({
        targetDir: nonEmptyDir,
        projectName: "non-empty",
        runtime: "go",
        fromLocal: REPO_ROOT,
      }),
      /already exists and is not empty/,
    );

    const badLocal = path.join(TMP_ROOT, "bad-local-repo");
    fs.mkdirSync(badLocal, { recursive: true });
    await assert.rejects(
      scaffoldProject({
        targetDir: path.join(TMP_ROOT, "dest-bad-local"),
        projectName: "dest-bad-local",
        runtime: "go",
        fromLocal: badLocal,
      }),
      /Invalid --from-local repository root/,
    );
  });

  it("encodes project names literally in the POM and Compose service name", async () => {
    const targetDir = path.join(TMP_ROOT, "escaped-name");
    const projectName = '_R&D $& "shop" \\ ${PRICE}';
    await scaffoldProject({ targetDir, projectName, runtime: "java", includeUi: false, initGit: false, fromLocal: REPO_ROOT });
    const pom = fs.readFileSync(path.join(targetDir, "pom.xml"), "utf8");
    assert.ok(pom.includes('<name>_R&amp;D $&amp; "shop" \\ ${PRICE}</name>'));
    const compose = fs.readFileSync(path.join(targetDir, "docker-compose.yml"), "utf8");
    assert.match(compose, /^name: "r-d-shop-price"$/m);
    assert.match(compose, /container_name: r-d-shop-price-api/);
    const value = compose.match(/OTEL_SERVICE_NAME: (.+)/)[1];
    assert.equal(JSON.parse(value), '_R&D $$& "shop" \\ $$' + '{PRICE}.Api');
  });

  it("fails before creating a project if a required gateway, Keycloak or UI file is missing", async () => {
    const fromLocal = path.join(TMP_ROOT, "partial");
    const targetDir = path.join(TMP_ROOT, "incomplete");
    const options = { targetDir, projectName: "test", fromLocal, runtime: "go", initGit: false };
    fs.cpSync(path.join(REPO_ROOT, "runtimes", "go"), path.join(fromLocal, "runtimes", "go"), { recursive: true });
    await assert.rejects(scaffoldProject({ ...options, includeUi: false }), /infra\/gateway\/traefik\.yml/);
    fs.cpSync(path.join(REPO_ROOT, "infra", "gateway"), path.join(fromLocal, "infra", "gateway"), { recursive: true });
    await assert.rejects(scaffoldProject({ ...options, authMode: "oidc", includeUi: false }), /modular-monolith-realm\.json/);
    await assert.rejects(scaffoldProject({ ...options, includeUi: true }), /web\/Dockerfile/);
    fs.cpSync(path.join(REPO_ROOT, "web", "Dockerfile"), path.join(fromLocal, "web", "Dockerfile"));
    await assert.rejects(scaffoldProject({ ...options, includeUi: true }), /nginx\.conf/);
    assert.equal(fs.existsSync(targetDir), false);
  });

  it("allows scaffolding into an existing empty directory and initializes git when initGit is true", async () => {
    const targetDir = path.join(TMP_ROOT, "existing-empty-git");
    fs.mkdirSync(targetDir, { recursive: true });

    const steps = [];
    await scaffoldProject({
      targetDir,
      projectName: "existing-empty-git",
      runtime: "go",
      mode: "reference",
      authMode: "local-jwt",
      includeUi: false,
      initGit: true,
      fromLocal: REPO_ROOT,
      onStep: (msg) => steps.push(msg),
    });

    assert.ok(steps.length >= 3);
    assert.equal(fs.existsSync(path.join(targetDir, ".git")), true);
  });

  it("reports a git repository that could not be created", async () => {
    const steps = [];
    const realPath = process.env.PATH;
    process.env.PATH = "";
    try {
      await scaffoldProject({
        targetDir: path.join(TMP_ROOT, "no-git"), projectName: "no-git", runtime: "go",
        includeUi: false, fromLocal: REPO_ROOT, onStep: (msg) => steps.push(msg),
      });
    } finally {
      process.env.PATH = realPath;
    }
    assert.match(steps.at(-1), /Could not create a git repository/);
  });

  it("downloads and extracts remote tarball archive when fromLocal is omitted and cleans up temp stage dir", async () => {
    const seen = mockGet(() => ({ chunks: [buildMinimalRemoteArchive()] }));

    const stages = mock.method(fs, "mkdtempSync");
    const targetDir = path.join(TMP_ROOT, "remote-go-app");
    try {
      const projectDir = await scaffoldProject({
        targetDir,
        projectName: "remote-go-app",
        runtime: "go",
        mode: "reference",
        authMode: "oidc",
        oidcProvider: "keycloak",
        includeUi: false,
        initGit: false,
        repo: "acme/modular-monolith",
        ref: "release-1",
      });

      assert.equal(
        seen.urls[0],
        "https://codeload.github.com/acme/modular-monolith/tar.gz/release-1",
      );
      assert.equal(fs.readFileSync(path.join(targetDir, "go.mod"), "utf8").split("\n")[0], "module remote-go-app");
      await scaffoldProject({
        targetDir: path.join(TMP_ROOT, "pinned-go-app"), projectName: "pinned",
        runtime: "go", mode: "reference", includeUi: false, initGit: false,
      });
      assert.match(seen.urls[1], /\/tar\.gz\/[a-f0-9]{40}$/);
      const downloads = stages.mock.calls.filter(({ arguments: [prefix] }) =>
        path.basename(prefix) === "create-modular-monolith-");
      assert.equal(downloads.length, 2);
      for (const { result } of downloads) assert.equal(fs.existsSync(result), false, result);
      assert.equal(projectDir, path.resolve(targetDir));
      assert.equal(fs.existsSync(path.join(targetDir, "Dockerfile")), true);
      assert.equal(fs.existsSync(path.join(targetDir, "infra", "keycloak", "modular-monolith-realm.json")), true);
      const dockerfile = fs.readFileSync(path.join(targetDir, "Dockerfile"), "utf8");
      assert.equal(dockerfile.includes("runtimes/go"), false);
      assert.equal(fs.existsSync(path.join(targetDir, ".claude", "skills", "domain-adaptation", "SKILL.md")), true);
    } finally {
      mock.restoreAll();
    }
  });

  it("throws on unsupported runtime in applySkeletonMode", () => {
    assert.throws(
      () => applySkeletonMode(TMP_ROOT, "elixir"),
      /Unsupported skeleton runtime: elixir/,
    );
  });

  it("names the file and the edit when the template no longer matches a skeleton rewrite", () => {
    const root = path.join(TMP_ROOT, "changed-template");
    fs.mkdirSync(root, { recursive: true });
    const missed = (what, rel) => (err) =>
      err instanceof SkeletonRewriteError && err.message.startsWith(`Skeleton rewrite failed: ${what} was not found in '${rel}'.`);

    assert.throws(() => applySkeletonMode(root, "go"), missed("the file", "verify.sh"));
    fs.writeFileSync(path.join(root, "verify.sh"), "#!/usr/bin/env bash\ngo test ./...\n");
    assert.throws(() => applySkeletonMode(root, "go"), missed("the coverage gate", "verify.sh"));

    const editor = createEditor(root);
    assert.throws(() => editor.list("internal"), missed("the folder", "internal"));
    assert.throws(() => editor.remove("internal/modules"), missed("the path", "internal/modules"));
    fs.writeFileSync(path.join(root, "main.go"), "func main() {\n\tregister(\n");
    const edit = (change) => () => editor.edit("main.go", change);
    assert.throws(edit((s) => s.replace("catalog", "")), missed("catalog", "main.go"));
    assert.throws(edit((s) => s.dropLines(/catalog/, "the catalog line")), missed("the catalog line", "main.go"));
    assert.throws(edit((s) => s.dropBlocks(/catalog/, { what: "the catalog block" })), missed("the catalog block", "main.go"));
    assert.throws(edit((s) => s.dropBlocks(/^func main/)), missed("the end of the block starting 'func main() {'", "main.go"));
    assert.equal(fs.readFileSync(path.join(root, "main.go"), "utf8"), "func main() {\n\tregister(\n", "a failed edit writes nothing");
  });
});

describe("commerce references in the template's tests", () => {
  for (const [language, imports, uses, unrelated] of [
    ["TypeScript", 'import { Product, type Money as Price } from "../src/modules/catalog/domain/index.js";', "const p: Price = 1;", "const money = 1;"],
    ["Python", "from modular_monolith.modules.orders.domain import (Order, Customer as Buyer)", "Buyer()", "Customers()"],
    ["Java", "import io.modularmonolith.modules.inventory.domain.stock.StockItem;", "new StockItem();", "new StockItems();"],
    ["Kotlin", "import io.modularmonolith.modules.shipments.domain.Shipment", "Shipment()", "Shipments()"],
    ["Kotlin with an alias", "import io.modularmonolith.modules.catalog.domain.Product as Item", "Item()", "Items()"],
    ["Go with an alias", 'import (\n\tshipdomain "example.com/app/internal/modules/shipments/domain"\n)', "shipdomain.New()", "domain.New()"],
    ["Go without an alias", 'import (\n\t"example.com/app/internal/modules/catalog"\n)', "catalog.New()", "catalogue.New()"],
  ]) {
    it(`finds ${language} names bound by an import`, () => {
      const refs = commerceReferences(imports);
      assert.equal(refs.mentions(uses), true);
      assert.equal(refs.mentions(unrelated), false);
    });
  }

  it("finds a module by its path and its API route when nothing is imported", () => {
    const refs = commerceReferences("import json");
    assert.equal(refs.mentions('client.get("/api/orders")'), true);
    assert.equal(refs.mentions('"modules/catalog/database/schema.sql"'), true);
    assert.equal(refs.mentions('client.get("/api/users")'), false);
  });
});

describe("bin/create-modular-monolith.mjs entrypoint", () => {
  it("prints version and exits 0 on --version", () => {
    const out = execFileSync(process.execPath, [BIN_PATH, "--version"], { encoding: "utf8" });
    assert.equal(out.trim(), PKG_VERSION);
  });

  it("prints error message to stderr and exits 1 on invalid option", () => {
    const res = spawnSync(process.execPath, [BIN_PATH, "--definitely-unknown"], {
      encoding: "utf8",
    });
    assert.equal(res.status, 1);
    assert.ok(res.stderr.includes("Error: Unknown option '--definitely-unknown'"));
  });

  it("includes bin/create-modular-monolith.mjs and excludes test/ in npm pack tarball", () => {
    const npmCacheDir = path.join(TMP_ROOT, "npm-pack-cache");
    const packArgs = ["pack", "--pack-destination", TMP_ROOT, "--json", "--cache", npmCacheDir];
    const res = process.env.npm_execpath
      ? spawnSync(process.execPath, [process.env.npm_execpath, ...packArgs], {
          cwd: CLI_ROOT,
          encoding: "utf8",
        })
      : process.platform === "win32"
        ? spawnSync("cmd.exe", ["/d", "/s", "/c", "npm", ...packArgs], {
            cwd: CLI_ROOT,
            encoding: "utf8",
          })
        : spawnSync("npm", packArgs, {
            cwd: CLI_ROOT,
            encoding: "utf8",
          });
    assert.equal(res.status, 0, `npm pack failed: ${res.stderr}`);
    const parsed = JSON.parse(res.stdout);
    const pkgInfo = Array.isArray(parsed)
      ? parsed[0]
      : Array.isArray(parsed?.files)
        ? parsed
        : Object.values(parsed ?? {}).find((v) => Array.isArray(v?.files));
    assert.ok(Array.isArray(pkgInfo?.files), `Expected files array in npm pack JSON: ${res.stdout}`);
    const paths = new Set(pkgInfo.files.map((f) => f.path));
    assert.equal(paths.has("bin/create-modular-monolith.mjs"), true, "bin entrypoint missing from npm tarball");
    assert.equal(paths.has("package.json"), true);
    assert.equal(paths.has("README.md"), true);
    assert.equal(paths.has("LICENSE"), true);
    assert.equal(paths.has("src/cli.mjs"), true);
    assert.ok(paths.has("src/template-revision.txt"), "published CLI must pin the template revision");
    const unpacked = path.join(TMP_ROOT, "unpacked");
    extractTarGzBuffer(fs.readFileSync(path.join(TMP_ROOT, pkgInfo.filename)), unpacked);
    assert.equal(fs.readFileSync(path.join(unpacked, "src/template-revision.txt"), "utf8").trim(),
      execFileSync("git", ["rev-parse", "HEAD"], { cwd: CLI_ROOT, encoding: "utf8" }).trim());
    for (const filePath of paths) {
      assert.equal(filePath.startsWith("test/"), false, `Unexpected test file packed: ${filePath}`);
    }
  });
});
