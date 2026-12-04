import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { RUNTIMES } from "../src/banner.mjs";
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
  it("buildDockerCompose sanitizes slugs, falls back to 'orbit', and toggles web service", () => {
    const withUi = buildDockerCompose({
      projectName: "Acme Platform!!",
      runtime: "dotnet",
      includeUi: true,
    });
    assert.ok(withUi.includes("name: acme-platform"));
    assert.ok(withUi.includes("context: ./src/Web"));
    assert.ok(withUi.includes("container_name: acme-platform-web"));

    const nonDotnetNoUi = buildDockerCompose({
      projectName: "!!!",
      runtime: "rust",
      includeUi: false,
    });
    assert.ok(nonDotnetNoUi.includes("name: orbit"));
    assert.ok(nonDotnetNoUi.includes("container_name: orbit-api"));
    assert.equal(nonDotnetNoUi.includes("container_name: orbit-web"), false);

    const nonDotnetWithUi = buildDockerCompose({
      projectName: "go-service",
      runtime: "go",
      includeUi: true,
    });
    assert.ok(nonDotnetWithUi.includes("context: ./web"));
  });

  it("buildEnvExample configures mode, authMode, and includeUi", () => {
    const localRef = buildEnvExample({
      projectName: "demo",
      mode: "reference",
      authMode: "local-jwt",
      includeUi: true,
    });
    assert.ok(localRef.includes("DATABASE_SEED_DEMO_DATA=true"));
    assert.ok(localRef.includes("AUTH_MODE=LocalJwt"));
    assert.ok(localRef.includes("CATALOG_UPSTREAM=http://api:8080"));
    assert.ok(localRef.includes("WEB_PORT=3000"));

    const oidcSkel = buildEnvExample({
      projectName: "demo",
      mode: "skeleton",
      authMode: "oidc",
      includeUi: false,
    });
    assert.ok(oidcSkel.includes("DATABASE_SEED_DEMO_DATA=false"));
    assert.ok(oidcSkel.includes("AUTH_MODE=Oidc"));
    assert.ok(oidcSkel.includes("AUTH_OIDC_AUTHORITY=https://your-tenant.example.com"));
    assert.equal(oidcSkel.includes("CATALOG_UPSTREAM"), false);
    assert.equal(oidcSkel.includes("WEB_PORT="), false);
  });

  it("buildSkeletonTraefikRoutes exposes users and system routers only", () => {
    const routes = buildSkeletonTraefikRoutes();
    assert.ok(routes.includes("users-router:"));
    assert.ok(routes.includes("system-router:"));
    assert.equal(routes.includes("catalog-router:"), false);
  });

  it("buildCiWorkflow generates valid workflows for all 6 runtimes with and without UI", () => {
    for (const rt of RUNTIMES) {
      const ciWithUi = buildCiWorkflow({ runtime: rt.id, includeUi: true });
      assert.ok(ciWithUi.includes(`Verify Modular Monolith (${rt.id})`));
      assert.ok(ciWithUi.includes("verify-web:"));
      assert.ok(ciWithUi.includes(rt.id === "dotnet" ? "src/Web" : "web"));

      const ciNoUi = buildCiWorkflow({ runtime: rt.id, includeUi: false });
      assert.equal(ciNoUi.includes("verify-web:"), false);
    }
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
    assert.equal(agentsDotnetRef.includes("polyglot-adapters.md"), false);
    assert.ok(agentsDotnetRef.includes("frontend-feature/SKILL.md"));
    assert.ok(agentsDotnetRef.includes("**Catalog**"));

    const agentsRustSkel = buildAgentsMd({
      projectName: "acme",
      runtimeDescriptor: rustRt,
      mode: "skeleton",
      includeUi: false,
    });
    assert.ok(agentsRustSkel.includes("polyglot-adapters.md"));
    assert.equal(agentsRustSkel.includes("frontend-feature/SKILL.md"), false);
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
    assert.ok(readmeRef.includes("Re-Targeting to Your Own Domain"));
  });

  it("buildDotnetRootVerifyPs1 and buildDotnetRootVerifySh toggle web build blocks", () => {
    assert.ok(buildDotnetRootVerifyPs1({ includeUi: true }).includes("src/Web/package.json"));
    assert.equal(buildDotnetRootVerifyPs1({ includeUi: false }).includes("src/Web/package.json"), false);
    assert.ok(buildDotnetRootVerifySh({ includeUi: true }).includes("src/Web/package.json"));
    assert.equal(buildDotnetRootVerifySh({ includeUi: false }).includes("src/Web/package.json"), false);
  });
});
