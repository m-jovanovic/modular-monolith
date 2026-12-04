import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { OIDC_PROVIDER_IDS, getOidcProviderDescriptor, getRuntimeDescriptor } from "./banner.mjs";
import { applySkeletonMode } from "./skeletons.mjs";
import { copyCleanDirectory, extractTarGzBuffer, fetchBuffer } from "./tarball.mjs";
import {
  buildAgentsMd,
  buildCiWorkflow,
  buildDockerCompose,
  buildDomainBriefMd,
  buildDotnetRootVerifyPs1,
  buildDotnetRootVerifySh,
  buildEnvExample,
  buildKeycloakRealmJson,
  buildProjectReadme,
  buildSkeletonTraefikRoutes,
} from "./templates.mjs";

const DEFAULT_REPO = "m-jovanovic/modular-monolith";
function templateCommit() {
  const stamp = new URL("./template-revision.txt", import.meta.url);
  const revision = fs.existsSync(stamp)
    ? fs.readFileSync(stamp, "utf8").trim()
    : execFileSync("git", ["rev-parse", "HEAD"], { cwd: new URL(".", import.meta.url), encoding: "utf8" }).trim();
  if (!/^[a-f0-9]{40}$/.test(revision)) throw new Error("Invalid template revision");
  return revision;
}

const CORE_SKILLS = [
  "domain-adaptation",
  "scaffold-module",
  "add-vertical-slice",
  "cross-module-messaging",
  "configure-auth-idp",
  "database-migrations",
  "verify-architecture",
  "observe-telemetry",
];

function promoteSingleRuntimeDockerfile(rawDockerfile, runtime) {
  switch (runtime) {
    case "rust":
      return rawDockerfile
        .replaceAll("/src/runtimes/rust", "/src")
        .replaceAll("COPY runtimes/rust/", "COPY ");
    case "go":
      return rawDockerfile
        .replace("COPY runtimes/go/go.mod runtimes/go/go.sum* ./runtimes/go/", "COPY go.mod go.sum* ./")
        .replace("WORKDIR /src/runtimes/go\n", "")
        .replace("WORKDIR /src/runtimes/go\r\n", "")
        .replace("COPY runtimes/go/ ./", "COPY . ./");
    case "typescript":
      return rawDockerfile
        .split(/\r?\n/)
        .filter((line) => !line.includes("runtimes/typescript/Dockerfile") && !line.startsWith("# Build context"))
        .join("\n")
        .replaceAll("runtimes/typescript/", "");
    case "python":
      return rawDockerfile.replaceAll("COPY runtimes/python/", "COPY ");
    case "java":
      return rawDockerfile.replaceAll("COPY runtimes/java/", "COPY ");
    default:
      return rawDockerfile;
  }
}

function buildDotnetReferenceSlnx() {
  return `<Solution>
  <Folder Name="/Api/">
    <Project Path="src/Api/Orbit.Api.csproj" />
  </Folder>
  <Folder Name="/Common/">
    <Project Path="src/Common/Orbit.Common.Domain/Orbit.Common.Domain.csproj" />
    <Project Path="src/Common/Orbit.Common.Application/Orbit.Common.Application.csproj" />
    <Project Path="src/Common/Orbit.Common.Presentation/Orbit.Common.Presentation.csproj" />
    <Project Path="src/Common/Orbit.Common.EventBus/Orbit.Common.EventBus.csproj" />
    <Project Path="src/Common/Orbit.Common.Infrastructure/Orbit.Common.Infrastructure.csproj" />
  </Folder>
  <Folder Name="/Modules/Users/">
    <Project Path="src/Modules/Users/Orbit.Modules.Users.Domain/Orbit.Modules.Users.Domain.csproj" />
    <Project Path="src/Modules/Users/Orbit.Modules.Users.IntegrationEvents/Orbit.Modules.Users.IntegrationEvents.csproj" />
    <Project Path="src/Modules/Users/Orbit.Modules.Users.Application/Orbit.Modules.Users.Application.csproj" />
    <Project Path="src/Modules/Users/Orbit.Modules.Users.Presentation/Orbit.Modules.Users.Presentation.csproj" />
    <Project Path="src/Modules/Users/Orbit.Modules.Users.Infrastructure/Orbit.Modules.Users.Infrastructure.csproj" />
  </Folder>
  <Folder Name="/Modules/Catalog/">
    <Project Path="src/Modules/Catalog/Orbit.Modules.Catalog.Domain/Orbit.Modules.Catalog.Domain.csproj" />
    <Project Path="src/Modules/Catalog/Orbit.Modules.Catalog.PublicApi/Orbit.Modules.Catalog.PublicApi.csproj" />
    <Project Path="src/Modules/Catalog/Orbit.Modules.Catalog.IntegrationEvents/Orbit.Modules.Catalog.IntegrationEvents.csproj" />
    <Project Path="src/Modules/Catalog/Orbit.Modules.Catalog.Application/Orbit.Modules.Catalog.Application.csproj" />
    <Project Path="src/Modules/Catalog/Orbit.Modules.Catalog.Presentation/Orbit.Modules.Catalog.Presentation.csproj" />
    <Project Path="src/Modules/Catalog/Orbit.Modules.Catalog.Infrastructure/Orbit.Modules.Catalog.Infrastructure.csproj" />
  </Folder>
  <Folder Name="/Modules/Inventory/">
    <Project Path="src/Modules/Inventory/Orbit.Modules.Inventory.Domain/Orbit.Modules.Inventory.Domain.csproj" />
    <Project Path="src/Modules/Inventory/Orbit.Modules.Inventory.IntegrationEvents/Orbit.Modules.Inventory.IntegrationEvents.csproj" />
    <Project Path="src/Modules/Inventory/Orbit.Modules.Inventory.Application/Orbit.Modules.Inventory.Application.csproj" />
    <Project Path="src/Modules/Inventory/Orbit.Modules.Inventory.Presentation/Orbit.Modules.Inventory.Presentation.csproj" />
    <Project Path="src/Modules/Inventory/Orbit.Modules.Inventory.Infrastructure/Orbit.Modules.Inventory.Infrastructure.csproj" />
  </Folder>
  <Folder Name="/Modules/Orders/">
    <Project Path="src/Modules/Orders/Orbit.Modules.Orders.Domain/Orbit.Modules.Orders.Domain.csproj" />
    <Project Path="src/Modules/Orders/Orbit.Modules.Orders.IntegrationEvents/Orbit.Modules.Orders.IntegrationEvents.csproj" />
    <Project Path="src/Modules/Orders/Orbit.Modules.Orders.Application/Orbit.Modules.Orders.Application.csproj" />
    <Project Path="src/Modules/Orders/Orbit.Modules.Orders.Presentation/Orbit.Modules.Orders.Presentation.csproj" />
    <Project Path="src/Modules/Orders/Orbit.Modules.Orders.Infrastructure/Orbit.Modules.Orders.Infrastructure.csproj" />
  </Folder>
  <Folder Name="/Modules/Shipments/">
    <Project Path="src/Modules/Shipments/Orbit.Modules.Shipments.Domain/Orbit.Modules.Shipments.Domain.csproj" />
    <Project Path="src/Modules/Shipments/Orbit.Modules.Shipments.IntegrationEvents/Orbit.Modules.Shipments.IntegrationEvents.csproj" />
    <Project Path="src/Modules/Shipments/Orbit.Modules.Shipments.Application/Orbit.Modules.Shipments.Application.csproj" />
    <Project Path="src/Modules/Shipments/Orbit.Modules.Shipments.Presentation/Orbit.Modules.Shipments.Presentation.csproj" />
    <Project Path="src/Modules/Shipments/Orbit.Modules.Shipments.Infrastructure/Orbit.Modules.Shipments.Infrastructure.csproj" />
  </Folder>
  <Folder Name="/Tests/">
    <Project Path="tests/Orbit.ArchitectureTests/Orbit.ArchitectureTests.csproj" />
    <Project Path="tests/Orbit.UnitTests/Orbit.UnitTests.csproj" />
    <Project Path="tests/Orbit.IntegrationTests/Orbit.IntegrationTests.csproj" />
  </Folder>
</Solution>
`;
}

function buildDockerignore(runtime) {
  const lines = [
    "**/.git",
    "**/.github",
    "**/.vs",
    "**/.vscode",
    "**/.idea",
    "**/bin",
    "**/obj",
    "**/target",
    "**/node_modules",
    "**/dist",
    "**/__pycache__",
    "**/.venv",
    "**/.pytest_cache",
    "**/TestResults",
    ".env",
    ".env.*",
    "!.env.example",
    "docs/",
    "web/",
    ".agents/",
    ".mcp.json",
    "*.md",
  ];
  if (runtime === "dotnet") {
    lines.push("tests/", "src/Web/");
  }
  return `${lines.join("\n")}\n`;
}

function buildGitignore() {
  return `# Build & Package Artifacts
bin/
obj/
target/
dist/
node_modules/
__pycache__/
.venv/
.pytest_cache/
TestResults/

# Secrets & Local Overrides
.env
.env.*
!.env.example

# IDE / OS
.vs/
.vscode/
.idea/
.DS_Store
Thumbs.db
`;
}

function writeExecutable(filePath, content) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true });
  fs.writeFileSync(filePath, content, "utf8");
  if (process.platform !== "win32") {
    fs.chmodSync(filePath, 0o755);
  }
}

export async function scaffoldProject({
  targetDir,
  projectName,
  runtime,
  mode = "reference",
  authMode = "local-jwt",
  oidcProvider = null,
  includeUi = true,
  initGit = true,
  fromLocal = null,
  repo = DEFAULT_REPO,
  ref,
  onStep = () => {},
}) {
  const runtimeDescriptor = getRuntimeDescriptor(runtime);
  if (!runtimeDescriptor) {
    throw new Error(`Unknown runtime '${runtime}'. Expected dotnet, rust, go, typescript, python, or java.`);
  }
  if (mode !== "reference" && mode !== "skeleton") {
    throw new Error(`Unknown mode '${mode}'. Expected 'reference' or 'skeleton'.`);
  }
  if (authMode !== "local-jwt" && authMode !== "oidc") {
    throw new Error(`Unknown auth mode '${authMode}'. Expected 'local-jwt' or 'oidc'.`);
  }
  let oidcProviderDescriptor = null;
  if (authMode === "oidc") {
    oidcProviderDescriptor = getOidcProviderDescriptor(oidcProvider ?? "keycloak");
    if (!oidcProviderDescriptor) {
      throw new Error(
        `Unknown OIDC provider '${oidcProvider}'. Expected one of: ${OIDC_PROVIDER_IDS.join(", ")}.`,
      );
    }
  } else if (oidcProvider) {
    throw new Error("oidcProvider can only be specified when authMode is 'oidc'.");
  }

  const absTarget = path.resolve(targetDir);
  if (fs.existsSync(absTarget)) {
    const existing = fs.readdirSync(absTarget);
    if (existing.length > 0) {
      throw new Error(`Target directory '${absTarget}' already exists and is not empty.`);
    }
  }

  let tempStageDir = null;
  let sourceRoot = null;

  try {
    if (fromLocal) {
      sourceRoot = path.resolve(fromLocal);
      if (!fs.existsSync(path.join(sourceRoot, "runtimes"))) {
        throw new Error(`Invalid --from-local repository root: '${sourceRoot}'`);
      }
      onStep(`Using local template repository (${sourceRoot})`);
    } else {
      const revision = ref ?? templateCommit();
      const archiveUrl = `https://codeload.github.com/${repo}/tar.gz/${encodeURIComponent(revision)}`;
      onStep(`Downloading Orbit Modular Monolith template (${repo}@${revision})...`);
      const gzBuf = await fetchBuffer(archiveUrl);
      tempStageDir = fs.mkdtempSync(path.join(os.tmpdir(), "create-modular-monolith-"));
      extractTarGzBuffer(gzBuf, tempStageDir, { stripComponents: 1 });
      sourceRoot = tempStageDir;
    }

    fs.mkdirSync(absTarget, { recursive: true });

    onStep(`Promoting ${runtimeDescriptor.label} runtime to project root...`);
    if (runtimeDescriptor.id === "dotnet") {
      for (const topFile of ["global.json", "Directory.Build.props", "Directory.Packages.props", ".editorconfig"]) {
        const src = path.join(sourceRoot, topFile);
        if (fs.existsSync(src)) {
          fs.copyFileSync(src, path.join(absTarget, topFile));
        }
      }
      copyCleanDirectory(path.join(sourceRoot, "src", "Api"), path.join(absTarget, "src", "Api"));
      copyCleanDirectory(path.join(sourceRoot, "src", "Common"), path.join(absTarget, "src", "Common"));
      copyCleanDirectory(path.join(sourceRoot, "src", "Modules"), path.join(absTarget, "src", "Modules"));
      copyCleanDirectory(
        path.join(sourceRoot, "tests", "Orbit.ArchitectureTests"),
        path.join(absTarget, "tests", "Orbit.ArchitectureTests"),
      );
      copyCleanDirectory(
        path.join(sourceRoot, "tests", "Orbit.UnitTests"),
        path.join(absTarget, "tests", "Orbit.UnitTests"),
      );
      copyCleanDirectory(
        path.join(sourceRoot, "tests", "Orbit.IntegrationTests"),
        path.join(absTarget, "tests", "Orbit.IntegrationTests"),
      );

      fs.copyFileSync(
        path.join(sourceRoot, "runtimes", "dotnet", "Dockerfile"),
        path.join(absTarget, "Dockerfile"),
      );
      fs.writeFileSync(path.join(absTarget, "Orbit.slnx"), buildDotnetReferenceSlnx(), "utf8");

      for (const scriptName of ["new-module.ps1", "new-module.sh"]) {
        const srcScript = path.join(sourceRoot, "scripts", scriptName);
        if (fs.existsSync(srcScript)) {
          writeExecutable(path.join(absTarget, "scripts", scriptName), fs.readFileSync(srcScript, "utf8"));
        }
      }

      const verifyPs1 = buildDotnetRootVerifyPs1({ includeUi });
      const verifySh = buildDotnetRootVerifySh({ includeUi });
      writeExecutable(path.join(absTarget, "verify.ps1"), verifyPs1);
      writeExecutable(path.join(absTarget, "verify.sh"), verifySh);
      writeExecutable(
        path.join(absTarget, "scripts", "verify.ps1"),
        '#!/usr/bin/env pwsh\n& "$PSScriptRoot/../verify.ps1" @args\nexit $LASTEXITCODE\n',
      );
      writeExecutable(
        path.join(absTarget, "scripts", "verify.sh"),
        '#!/usr/bin/env bash\nexec "$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/verify.sh" "$@"\n',
      );

      if (includeUi) {
        copyCleanDirectory(path.join(sourceRoot, "src", "Web"), path.join(absTarget, "src", "Web"));
      }
    } else {
      const rtSource = path.join(sourceRoot, "runtimes", runtimeDescriptor.id);
      copyCleanDirectory(rtSource, absTarget);

      const dockerfilePath = path.join(absTarget, "Dockerfile");
      const rawDockerfile = fs.readFileSync(dockerfilePath, "utf8");
      fs.writeFileSync(
        dockerfilePath,
        promoteSingleRuntimeDockerfile(rawDockerfile, runtimeDescriptor.id),
        "utf8",
      );

      if (process.platform !== "win32" && fs.existsSync(path.join(absTarget, "verify.sh"))) {
        fs.chmodSync(path.join(absTarget, "verify.sh"), 0o755);
      }

      writeExecutable(
        path.join(absTarget, "scripts", "verify.ps1"),
        '#!/usr/bin/env pwsh\n& "$PSScriptRoot/../verify.ps1" @args\nexit $LASTEXITCODE\n',
      );
      writeExecutable(
        path.join(absTarget, "scripts", "verify.sh"),
        '#!/usr/bin/env bash\nexec "$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/verify.sh" "$@"\n',
      );

      if (includeUi) {
        copyCleanDirectory(path.join(sourceRoot, "src", "Web"), path.join(absTarget, "web"));
      }
    }

    if (mode === "skeleton") {
      onStep("Stripping sample commerce modules for clean greenfield skeleton...");
      applySkeletonMode(absTarget, runtimeDescriptor.id);
    }

    onStep("Configuring Traefik v3 gateway, Grafana OpenTelemetry LGTM, and universal AI agent files...");
    copyCleanDirectory(
      path.join(sourceRoot, "infra", "gateway"),
      path.join(absTarget, "infra", "gateway"),
    );
    if (mode === "skeleton") {
      fs.writeFileSync(
        path.join(absTarget, "infra", "gateway", "dynamic", "routes.yml"),
        buildSkeletonTraefikRoutes(),
        "utf8",
      );
    }

    if (oidcProviderDescriptor?.localDocker) {
      const srcKeycloak = path.join(sourceRoot, "infra", "keycloak");
      const dstKeycloak = path.join(absTarget, "infra", "keycloak");
      if (fs.existsSync(path.join(srcKeycloak, "orbit-realm.json"))) {
        copyCleanDirectory(srcKeycloak, dstKeycloak);
      } else {
        fs.mkdirSync(dstKeycloak, { recursive: true });
        fs.writeFileSync(
          path.join(dstKeycloak, "orbit-realm.json"),
          buildKeycloakRealmJson(),
          "utf8",
        );
      }
    }

    // Copy docs assets + architectural guides
    for (const docRel of [
      ["docs", "assets", "logo.svg"],
      ["docs", "assets", "banner.svg"],
      ["docs", "service-extraction-gateway.md"],
      ["docs", "pluggable-event-bus.md"],
      ["LICENSE"],
      [".mcp.json"],
    ]) {
      const srcFile = path.join(sourceRoot, ...docRel);
      if (fs.existsSync(srcFile)) {
        const dstFile = path.join(absTarget, ...docRel);
        fs.mkdirSync(path.dirname(dstFile), { recursive: true });
        fs.copyFileSync(srcFile, dstFile);
      }
    }

    // Copy composable Agent Skills
    const skillsToCopy = includeUi ? [...CORE_SKILLS, "frontend-feature"] : CORE_SKILLS;
    for (const skillName of skillsToCopy) {
      const srcSkill = path.join(sourceRoot, ".agents", "skills", skillName);
      if (fs.existsSync(srcSkill)) {
        copyCleanDirectory(srcSkill, path.join(absTarget, ".agents", "skills", skillName));
      }
    }
    if (runtimeDescriptor.id !== "dotnet") {
      const polyAdapter = path.join(sourceRoot, ".agents", "skills", "polyglot-adapters.md");
      if (fs.existsSync(polyAdapter)) {
        fs.mkdirSync(path.join(absTarget, ".agents", "skills"), { recursive: true });
        fs.copyFileSync(polyAdapter, path.join(absTarget, ".agents", "skills", "polyglot-adapters.md"));
      }
    }

    // Write tailored single-language Compose, .env.example, CI, AGENTS.md, CLAUDE.md, README.md
    fs.writeFileSync(
      path.join(absTarget, "docker-compose.yml"),
      buildDockerCompose({
        projectName,
        runtime: runtimeDescriptor.id,
        includeUi,
        authMode,
        oidcProvider: oidcProviderDescriptor?.id ?? null,
      }),
      "utf8",
    );
    fs.writeFileSync(
      path.join(absTarget, ".env.example"),
      buildEnvExample({
        projectName,
        mode,
        authMode,
        oidcProvider: oidcProviderDescriptor?.id ?? null,
        includeUi,
      }),
      "utf8",
    );
    fs.writeFileSync(path.join(absTarget, ".dockerignore"), buildDockerignore(runtimeDescriptor.id), "utf8");
    fs.writeFileSync(path.join(absTarget, ".gitignore"), buildGitignore(), "utf8");

    fs.mkdirSync(path.join(absTarget, ".github", "workflows"), { recursive: true });
    fs.writeFileSync(
      path.join(absTarget, ".github", "workflows", "ci.yml"),
      buildCiWorkflow({ runtime: runtimeDescriptor.id, includeUi }),
      "utf8",
    );

    fs.writeFileSync(
      path.join(absTarget, "AGENTS.md"),
      buildAgentsMd({ projectName, runtimeDescriptor, mode, includeUi }),
      "utf8",
    );
    fs.writeFileSync(path.join(absTarget, "CLAUDE.md"), "@AGENTS.md\n", "utf8");
    fs.writeFileSync(
      path.join(absTarget, "README.md"),
      buildProjectReadme({
        projectName,
        runtimeDescriptor,
        mode,
        includeUi,
        authMode,
        oidcProvider: oidcProviderDescriptor?.id ?? null,
      }),
      "utf8",
    );

    if (mode === "skeleton") {
      fs.writeFileSync(
        path.join(absTarget, "DOMAIN_BRIEF.md"),
        buildDomainBriefMd({ projectName, runtimeDescriptor }),
        "utf8",
      );
    }

    let gitInitialized = false;
    if (initGit) {
      try {
        execFileSync("git", ["init", "-b", "main"], { cwd: absTarget, stdio: "ignore" });
        gitInitialized = true;
      } catch {
        // Ignore if git is not installed in container/minimal environment
      }
    }

    return {
      targetDir: absTarget,
      projectName,
      runtime: runtimeDescriptor,
      mode,
      authMode,
      oidcProvider: oidcProviderDescriptor?.id ?? null,
      includeUi,
      gitInitialized,
    };
  } finally {
    if (tempStageDir && fs.existsSync(tempStageDir)) {
      fs.rmSync(tempStageDir, { recursive: true, force: true });
    }
  }
}
