import assert from "node:assert/strict";
import { parse } from "yaml";
import { describe, it } from "node:test";
import { OIDC_PROVIDERS, RUNTIMES } from "../src/banner.mjs";
import {
  buildAgentsMd,
  buildCiWorkflow,
  buildDockerCompose,
  buildDomainBriefMd,
  buildDotnetRootVerifyPs1,
  buildDotnetRootVerifySh,
  buildEnvExample,
  buildProjectReadme,
  buildSkeletonTraefikRoutes,
} from "../src/templates.mjs";

describe("templates module", () => {
  it("buildDockerCompose sanitizes slugs, falls back to 'modular-monolith', and toggles web service", () => {
    const withUi = buildDockerCompose({ projectName: "Acme Platform!!", includeUi: true });
    assert.ok(withUi.includes('name: "acme-platform"'));
    assert.ok(withUi.includes("container_name: acme-platform-web"));

    const noUi = buildDockerCompose({ projectName: "!!!", includeUi: false });
    assert.ok(noUi.includes('name: "modular-monolith"'));
    assert.ok(noUi.includes("container_name: modular-monolith-api"));
    assert.equal(noUi.includes("container_name: modular-monolith-web"), false);

    // Compose needs a string name, and a container name starts with a letter or a digit.
    assert.ok(buildDockerCompose({ projectName: "2026", includeUi: false }).includes('name: "2026"'));
    assert.ok(buildDockerCompose({ projectName: "_acme", includeUi: false }).includes("container_name: acme-postgres"));

    const keycloak = buildDockerCompose({ projectName: "acme-oidc", includeUi: true, authMode: "oidc", oidcProvider: "keycloak" });
    assert.ok(keycloak.includes("container_name: acme-oidc-keycloak"));
    const clerk = buildDockerCompose({ projectName: "acme-clerk", includeUi: false, authMode: "oidc", oidcProvider: "clerk" });
    assert.equal(clerk.includes("quay.io/keycloak/keycloak"), false);
  });

  it("buildEnvExample leaves the first administrator blank and pre-fills manual OIDC providers", () => {
    const localRef = buildEnvExample({
      projectName: "demo",
      mode: "reference",
      authMode: "local-jwt",
      includeUi: true,
    });
    // Blank: a project must never start with an administrator whose password is public.
    assert.match(localRef, /^FIRST_ADMIN_EMAIL=\nFIRST_ADMIN_PASSWORD=$/m);

    for (const provider of OIDC_PROVIDERS.filter((p) => !p.localDocker)) {
      const envManual = buildEnvExample({
        projectName: "demo",
        mode: "reference",
        authMode: "oidc",
        oidcProvider: provider.id,
        includeUi: true,
      });
      assert.ok(envManual.includes("AUTH_MODE=Oidc"));
      assert.ok(envManual.includes(`AUTH_OIDC_AUTHORITY=${provider.authority}`));
      assert.ok(envManual.includes(`AUTH_OIDC_AUDIENCE=${provider.audience}`));
      assert.ok(envManual.includes("AUTH_OIDC_REQUIRE_HTTPS=true"));
      assert.equal(envManual.includes("KEYCLOAK_PORT="), false);
    }
  });

  it("buildSkeletonTraefikRoutes exposes users and system routers only", () => {
    const { routers } = parse(buildSkeletonTraefikRoutes()).http;
    assert.deepEqual(Object.keys(routers).sort(), ["system-router", "users-router"]);
  });

  it("buildCiWorkflow generates valid workflows for all 7 runtimes with and without UI", () => {
    for (const rt of RUNTIMES) {
      for (const includeUi of [true, false]) {
        for (const eventBus of ["in-memory", "rabbitmq"]) {
          const { jobs } = parse(buildCiWorkflow({ runtime: rt.id, includeUi, eventBus }));
          const verify = jobs["verify-monolith"];
          assert.equal(verify.name, "Verify Modular Monolith (" + rt.id + ")");
          assert.ok(verify.steps.some(step => step.run?.includes("./verify.sh")));
          assert.equal(!!verify.services.rabbitmq, eventBus === "rabbitmq");
          assert.equal(!!jobs["verify-web"], includeUi);
          if (includeUi) {
            const commands = jobs["verify-web"].steps.map(step => step.run).join("\n");
            assert.match(commands, /npm --prefix web run test:coverage/);
            assert.match(commands, /npm --prefix web run build/);
            assert.match(commands, /node infra\/gateway\/verify\.mjs/);
          }
        }
      }
    }
  });

  it("selects the event bus in CI", () => {
    const ci = buildCiWorkflow({ runtime: "java", includeUi: false, eventBus: "rabbitmq" });
    assert.ok(ci.includes("postgres:18-alpine"));
    assert.ok(ci.includes("APP_TEST_EVENT_BUS"));
    assert.ok(ci.includes("./verify.sh"));
    const ciInMemory = buildCiWorkflow({ runtime: "java", includeUi: false });
    assert.equal(ciInMemory.includes("APP_TEST_EVENT_BUS"), false);
  });

  it("buildAgentsMd, buildDomainBriefMd, and buildProjectReadme tailor output per runtime/mode/UI", () => {
    const dotnetRt = RUNTIMES.find((r) => r.id === "dotnet");
    const rustRt = RUNTIMES.find((r) => r.id === "rust");

    const agentsDotnetRef = buildAgentsMd({
      projectName: "acme",
      runtimeDescriptor: dotnetRt,
      mode: "reference",
      includeUi: true,
    });
    assert.ok(agentsDotnetRef.includes("dotnet ef migrations add"));
    assert.ok(agentsDotnetRef.includes("`web/`"));
    assert.ok(agentsDotnetRef.includes("`catalog`"));

    const agentsRustSkel = buildAgentsMd({
      projectName: "acme",
      runtimeDescriptor: rustRt,
      mode: "skeleton",
      includeUi: false,
    });
    assert.ok(agentsRustSkel.includes("crates/modules/src/<module>/database/schema.sql"));
    assert.equal(agentsRustSkel.includes("dotnet ef"), false);
    assert.equal(agentsRustSkel.includes("`web/`"), false);
    assert.equal(agentsRustSkel.includes("`catalog`"), false);
    assert.ok(agentsRustSkel.includes("DOMAIN_BRIEF.md"));

    const brief = buildDomainBriefMd({ projectName: "acme", runtimeDescriptor: rustRt });
    assert.ok(brief.includes("# acme"));
    assert.ok(brief.includes(rustRt.channel));

    const readmeSkel = buildProjectReadme({
      projectName: "acme",
      runtimeDescriptor: rustRt,
      mode: "skeleton",
      includeUi: false,
    });
    assert.ok(readmeSkel.includes("DOMAIN_BRIEF.md"));
    assert.equal(readmeSkel.includes("Operations Console"), false);

    const readmeRef = buildProjectReadme({
      projectName: "acme",
      runtimeDescriptor: dotnetRt,
      mode: "reference",
      includeUi: true,
    });
    assert.ok(readmeRef.includes("Operations Console"));
    assert.ok(readmeRef.includes("**Sample accounts**"));
    assert.ok(readmeRef.includes("DATABASE_SEED_DEMO_DATA=true"));
    assert.ok(readmeRef.includes("Re-Targeting to Your Own Domain"));

    const readmeKeycloak = buildProjectReadme({
      projectName: "acme",
      runtimeDescriptor: dotnetRt,
      mode: "reference",
      includeUi: true,
      authMode: "oidc",
      oidcProvider: "keycloak",
    });
    assert.ok(readmeKeycloak.includes("Keycloak OIDC Identity Provider"));
    assert.ok(readmeKeycloak.includes("infra/keycloak/modular-monolith-realm.json"));
    assert.equal(readmeKeycloak.includes("**Sample accounts**"), false);
    assert.ok(readmeKeycloak.includes("authorization code and PKCE"));
    assert.ok(readmeKeycloak.includes("starts as a Customer"));

    const readmeClerk = buildProjectReadme({
      projectName: "acme",
      runtimeDescriptor: dotnetRt,
      mode: "reference",
      includeUi: false,
      authMode: "oidc",
      oidcProvider: "clerk",
    });
    assert.ok(readmeClerk.includes("Manual OIDC Setup (Clerk)"));
    assert.equal(readmeClerk.includes("Keycloak OIDC Identity Provider"), false);
  });

  it("buildDotnetRootVerifyPs1 and buildDotnetRootVerifySh toggle web build blocks", () => {
    assert.ok(buildDotnetRootVerifyPs1({ includeUi: true }).includes("web/package.json"));
    assert.equal(buildDotnetRootVerifyPs1({ includeUi: false }).includes("web/package.json"), false);
    assert.ok(buildDotnetRootVerifySh({ includeUi: true }).includes("web/package.json"));
    assert.equal(buildDotnetRootVerifySh({ includeUi: false }).includes("web/package.json"), false);
  });
});
