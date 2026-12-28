import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { describe, it } from "node:test";
import { fileURLToPath } from "node:url";
import { buildCiWorkflow, buildDockerCompose, buildEnvExample } from "../src/templates.mjs";

// The template's own docker-compose.yml and .env.example are the source of truth for the generated ones.
// Every difference must be listed below with its reason: "- " is only in the template, "+ " only in the
// generated file. When one of these tests fails, port the change to src/templates.mjs; extend a list only
// when a generated project really should differ.

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..", "..");
const readTemplate = (name) => fs.readFileSync(path.join(REPO_ROOT, name), "utf8").replace(/\r\n/g, "\n");

/** Flattens compose YAML (block mappings and lists of scalars, all this file uses) to "path = value" lines. */
function flattenCompose(text) {
  const stack = [];
  const flat = new Set();
  for (const line of text.split("\n")) {
    if (line.trim() === "" || line.trim().startsWith("#")) continue;
    const indent = line.search(/\S/);
    while (stack.length > 0 && stack.at(-1).indent >= indent) stack.pop();
    const at = stack.map((s) => s.key).join(".");
    const item = /^\s*- (.*)$/.exec(line);
    if (item) {
      flat.add(`${at}[] = ${item[1]}`);
      continue;
    }
    const entry = /^\s*([\w-]+):(?: (.*))?$/.exec(line);
    assert.ok(entry, `compose line not understood: ${line}`);
    if (entry[2] !== undefined) flat.add(`${at}${at && "."}${entry[1]} = ${entry[2]}`);
    stack.push({ indent, key: entry[1] });
  }
  return flat;
}

const parseEnv = (text) => new Set(text.split("\n").filter((line) => /^\w+=/.test(line)));

function differences(template, generated) {
  return [
    ...[...template].filter((line) => !generated.has(line)).map((line) => `- ${line}`),
    ...[...generated].filter((line) => !template.has(line)).map((line) => `+ ${line}`),
  ].sort();
}

/** Drops whole services a variant leaves out, which are optional profiles in the template. */
const without = (flat, services) =>
  new Set([...flat].filter((line) => !services.some((name) => line.startsWith(`services.${name}.`))));

// The project name decides the compose project, container and volume names, so this one makes them comparable.
const OPTIONS = { projectName: "modular-monolith", mode: "reference", includeUi: true };

const ALWAYS = [
  // Quoted, because a project can be called 2026.
  "- name = modular-monolith",
  '+ name = "modular-monolith"',
  // One runtime, promoted to the project root: nothing to choose.
  "- services.api.build.dockerfile = runtimes/${APP_RUNTIME:-dotnet}/Dockerfile",
  "+ services.api.build.dockerfile = Dockerfile",
  // Shortcuts for working on the template's own images; a generated project keeps the Dockerfile's defaults.
  "- services.api.build.args.CARGO_PROFILE = ${CARGO_PROFILE:-release}",
  "- services.api.build.args.RUN_ANALYZERS = ${RUN_ANALYZERS:-false}",
  // Telemetry carries the project's own name.
  '- services.api.environment.OTEL_SERVICE_NAME = "ModularMonolith.Api"',
  '+ services.api.environment.OTEL_SERVICE_NAME = "modular-monolith.Api"',
];
// The broker is a compose profile in the template; a generated project has the service or it does not.
const NO_BROKER = [
  "- services.api.depends_on.rabbitmq.condition = service_healthy",
  "- services.api.depends_on.rabbitmq.required = false",
];

const COMPOSE_VARIANTS = [
  {
    name: "default",
    options: {},
    leftOut: ["rabbitmq", "keycloak"],
    expected: [...ALWAYS, ...NO_BROKER],
  },
  {
    name: "skeleton without UI",
    options: { mode: "skeleton", includeUi: false },
    leftOut: ["rabbitmq", "keycloak", "web"],
    expected: [
      ...ALWAYS,
      ...NO_BROKER,
      // Only the Users module exists; its routes.yml has no commerce routers either.
      ...["CATALOG", "INVENTORY", "ORDERS", "SHIPMENTS"].map(
        (name) => `- services.gateway.environment.${name}_UPSTREAM = \${${name}_UPSTREAM:-http://api:8080}`,
      ),
    ],
  },
  {
    name: "rabbitmq",
    options: { eventBus: "rabbitmq" },
    leftOut: ["keycloak"],
    expected: [
      ...ALWAYS,
      // The project chose the broker, so it always runs, is required, and is the default transport.
      '- services.rabbitmq.profiles = ["rabbitmq"]',
      "- services.api.depends_on.rabbitmq.required = false",
      "- services.api.environment.EventBus__Transport = ${EVENTBUS_TRANSPORT:-InMemory}",
      "+ services.api.environment.EventBus__Transport = ${EVENTBUS_TRANSPORT:-RabbitMq}",
    ],
  },
  {
    name: "oidc with local Keycloak",
    options: { authMode: "oidc", oidcProvider: "keycloak" },
    leftOut: ["rabbitmq"],
    expected: [
      ...ALWAYS,
      ...NO_BROKER,
      // The project chose Keycloak, so it always runs and the API defaults to its realm over plain HTTP.
      '- services.keycloak.profiles = ["keycloak"]',
      "+ services.api.depends_on.keycloak.condition = service_healthy",
      "- services.api.environment.Authentication__Mode = ${AUTH_MODE:-LocalJwt}",
      "+ services.api.environment.Authentication__Mode = ${AUTH_MODE:-Oidc}",
      "- services.api.environment.Authentication__Oidc__Authority = ${AUTH_OIDC_AUTHORITY:-}",
      "+ services.api.environment.Authentication__Oidc__Authority = ${AUTH_OIDC_AUTHORITY:-http://localhost:8081/realms/modular-monolith}",
      "- services.api.environment.Authentication__Oidc__Audience = ${AUTH_OIDC_AUDIENCE:-}",
      "+ services.api.environment.Authentication__Oidc__Audience = ${AUTH_OIDC_AUDIENCE:-modular-monolith-api}",
      "- services.api.environment.Authentication__Oidc__MetadataAddress = ${AUTH_OIDC_METADATA_ADDRESS:-}",
      "+ services.api.environment.Authentication__Oidc__MetadataAddress = ${AUTH_OIDC_METADATA_ADDRESS:-http://keycloak:8080/realms/modular-monolith/.well-known/openid-configuration}",
      "- services.api.environment.Authentication__Oidc__RequireHttpsMetadata = ${AUTH_OIDC_REQUIRE_HTTPS:-true}",
      "+ services.api.environment.Authentication__Oidc__RequireHttpsMetadata = ${AUTH_OIDC_REQUIRE_HTTPS:-false}",
    ],
  },
];

// Local Keycloak settings are only in the .env.example of a project that runs it.
const NO_KEYCLOAK = ["- KEYCLOAK_PORT=8081", "- KEYCLOAK_ADMIN=admin", "- KEYCLOAK_ADMIN_PASSWORD=admin"];
// The broker's host ports are only in the .env.example of a project that runs it.
const NO_RABBITMQ = ["- RABBITMQ_PORT=5672", "- RABBITMQ_MANAGEMENT_PORT=15672"];
const SINGLE_RUNTIME = "- APP_RUNTIME=dotnet";

const ENV_VARIANTS = [
  { name: "default", options: {}, expected: [SINGLE_RUNTIME, ...NO_KEYCLOAK, ...NO_RABBITMQ] },
  {
    name: "skeleton without UI",
    options: { mode: "skeleton", includeUi: false },
    expected: [
      SINGLE_RUNTIME,
      ...NO_KEYCLOAK,
      ...NO_RABBITMQ,
      ...["CATALOG", "INVENTORY", "ORDERS", "SHIPMENTS"].map((name) => `- ${name}_UPSTREAM=http://api:8080`),
      // Settings of the web console.
      "- WEB_PORT=3000",
      "- OIDC_CLIENT_ID=modular-monolith-web",
      "- OIDC_SCOPE=openid profile email",
      "- OIDC_RESOURCE=",
    ],
  },
  {
    name: "rabbitmq",
    options: { eventBus: "rabbitmq" },
    expected: [SINGLE_RUNTIME, ...NO_KEYCLOAK, "- EVENTBUS_TRANSPORT=InMemory", "+ EVENTBUS_TRANSPORT=RabbitMq"],
  },
  {
    name: "oidc with local Keycloak",
    options: { authMode: "oidc", oidcProvider: "keycloak" },
    expected: [
      SINGLE_RUNTIME,
      ...NO_RABBITMQ,
      "- AUTH_MODE=LocalJwt",
      "+ AUTH_MODE=Oidc",
      "- AUTH_OIDC_AUTHORITY=",
      "+ AUTH_OIDC_AUTHORITY=http://localhost:8081/realms/modular-monolith",
      "- AUTH_OIDC_AUDIENCE=",
      "+ AUTH_OIDC_AUDIENCE=modular-monolith-api",
      "- AUTH_OIDC_REQUIRE_HTTPS=true",
      "+ AUTH_OIDC_REQUIRE_HTTPS=false",
    ],
  },
];

describe("generated compose files match the template's", () => {
  const template = flattenCompose(readTemplate("docker-compose.yml"));

  for (const { name, options, leftOut, expected } of COMPOSE_VARIANTS) {
    it(`docker-compose.yml: ${name}`, () => {
      const generated = flattenCompose(buildDockerCompose({ ...OPTIONS, ...options }));
      assert.deepEqual(differences(without(template, leftOut), generated), [...expected].sort());
    });
  }

  const templateEnv = parseEnv(readTemplate(".env.example"));
  for (const { name, options, expected } of ENV_VARIANTS) {
    it(`.env.example: ${name}`, () => {
      const generated = parseEnv(buildEnvExample({ ...OPTIONS, authMode: "local-jwt", ...options }));
      assert.deepEqual(differences(templateEnv, generated), [...expected].sort());
    });
  }

  it("the generated CI tests against the compose file's PostgreSQL and RabbitMQ versions", () => {
    const ci = buildCiWorkflow({ runtime: "go", includeUi: false, eventBus: "rabbitmq" });
    for (const image of ["postgres", "rabbitmq"]) {
      const version = new RegExp(`image: ${image}:([\\d.]+)`);
      const expected = version.exec(readTemplate("docker-compose.yml"));
      assert.ok(expected, "Missing compose version for " + image);
      assert.equal(version.exec(ci)?.[1], expected[1], image);
    }
  });
});
