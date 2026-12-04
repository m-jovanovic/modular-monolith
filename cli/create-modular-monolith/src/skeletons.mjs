import fs from "node:fs";
import path from "node:path";

const COMMERCE_PASCAL = ["Catalog", "Inventory", "Orders", "Shipments"];
const COMMERCE_LOWER = ["catalog", "inventory", "orders", "shipments"];

function rmDirIfExists(p) {
  if (fs.existsSync(p)) {
    fs.rmSync(p, { recursive: true, force: true });
  }
}

// The Go, Rust and TypeScript specs store each path as an object entry. If an
// entry spans lines, its closing brace has the same indentation as its key.
function stripCommerceOpenApiPaths(source) {
  const kept = [];
  let closingEntry = null;
  for (const line of source.split(/\r?\n/)) {
    if (closingEntry !== null) {
      if (line.trimEnd().replace(/,$/, "") === closingEntry) closingEntry = null;
      continue;
    }
    const entry = /^([ \t]*)"\/api\/(?:catalog|inventory|orders|shipments)(?=\/|")/.exec(line);
    if (entry) {
      if (line.trimEnd().endsWith("{")) closingEntry = entry[1] + "}";
    } else {
      kept.push(line);
    }
  }
  return kept.join("\n");
}

export function applySkeletonMode(targetDir, runtime) {
  switch (runtime) {
    case "dotnet":
      applyDotnetSkeleton(targetDir);
      break;
    case "rust":
      applyRustSkeleton(targetDir);
      break;
    case "go":
      applyGoSkeleton(targetDir);
      break;
    case "typescript":
      applyTypeScriptSkeleton(targetDir);
      break;
    case "python":
      applyPythonSkeleton(targetDir);
      break;
    case "java":
      applyJavaSkeleton(targetDir);
      break;
    default:
      throw new Error(`Unsupported skeleton runtime: ${runtime}`);
  }
}

function applyDotnetSkeleton(root) {
  for (const mod of COMMERCE_PASCAL) {
    rmDirIfExists(path.join(root, "src", "Modules", mod));
  }
  rmDirIfExists(path.join(root, "tests", "Orbit.IntegrationTests"));
  for (const testFile of [
    "CatalogDomainTests.cs",
    "InventoryDomainTests.cs",
    "OrdersAndShipmentsDomainTests.cs",
  ]) {
    rmDirIfExists(path.join(root, "tests", "Orbit.UnitTests", "Domain", testFile));
  }

  fs.writeFileSync(
    path.join(root, "Orbit.slnx"),
    `<Solution>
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
  <Folder Name="/Tests/">
    <Project Path="tests/Orbit.ArchitectureTests/Orbit.ArchitectureTests.csproj" />
    <Project Path="tests/Orbit.UnitTests/Orbit.UnitTests.csproj" />
  </Folder>
</Solution>
`,
    "utf8",
  );

  const filterCommerceLines = (filePath) => {
    const content = fs.readFileSync(filePath, "utf8");
    const filtered = content
      .split(/\r?\n/)
      .filter((line) => !/(Catalog|Inventory|Orders|Shipments)/.test(line))
      .join("\n");
    fs.writeFileSync(filePath, filtered, "utf8");
  };

  filterCommerceLines(path.join(root, "Dockerfile"));
  filterCommerceLines(path.join(root, "src", "Api", "Orbit.Api.csproj"));
  filterCommerceLines(path.join(root, "src", "Api", "Program.cs"));
  filterCommerceLines(path.join(root, "tests", "Orbit.UnitTests", "Orbit.UnitTests.csproj"));

  const sysExtPath = path.join(root, "src", "Api", "Extensions", "SystemAndMigrationExtensions.cs");
  let sysExt = fs.readFileSync(sysExtPath, "utf8");
  sysExt = sysExt
    .split(/\r?\n/)
    .filter((line) => !/^using Orbit\.Modules\.(Catalog|Inventory|Orders|Shipments)/.test(line))
    .filter((line) => !/MigrateContextAsync<(Catalog|Inventory|Orders|Shipments)DbContext>/.test(line))
    .join("\n");
  sysExt = sysExt.replace(
    /public static async Task SeedDemoWorkspaceAsync\(this WebApplication app\)[\s\S]*?\n    \}\n\}/,
    `public static async Task SeedDemoWorkspaceAsync(this WebApplication app)
    {
        using IServiceScope scope = app.Services.CreateScope();
        IServiceProvider services = scope.ServiceProvider;
        ICommandHandler<RegisterUserCommand, Guid> registerUser =
            services.GetRequiredService<ICommandHandler<RegisterUserCommand, Guid>>();

        foreach (DemoPersonaDescriptor persona in SystemEndpoints.DemoPersonas)
        {
            await registerUser.Handle(new RegisterUserCommand(
                persona.Email,
                persona.Password,
                persona.FirstName,
                persona.LastName,
                persona.Role));
        }
    }
}`,
  );
  fs.writeFileSync(sysExtPath, sysExt, "utf8");

  const archPath = path.join(root, "tests", "Orbit.ArchitectureTests", "ArchitectureAndBoundaryTests.cs");
  let arch = fs.readFileSync(archPath, "utf8");
  arch = arch
    .split(/\r?\n/)
    .filter((line) => !/^using Orbit\.Modules\.(Catalog|Inventory|Orders|Shipments)/.test(line))
    .join("\n");
  arch = arch.replace(
    /public static readonly ModuleAssemblies\[\] All =\s*\[[\s\S]*?\];/,
    `public static readonly ModuleAssemblies[] All =
    [
        new(
            "Users",
            Orbit.Modules.Users.Infrastructure.Schemas.Users,
            typeof(User).Assembly,
            Orbit.Modules.Users.Application.AssemblyReference.Assembly,
            Orbit.Modules.Users.Presentation.AssemblyReference.Assembly,
            typeof(UsersModule).Assembly,
            [typeof(UserRegisteredIntegrationEvent).Assembly])
    ];`,
  );
  fs.writeFileSync(archPath, arch, "utf8");

  const schemaTestPath = path.join(root, "tests", "Orbit.ArchitectureTests", "SchemaPerModuleTests.cs");
  let schemaTest = fs.readFileSync(schemaTestPath, "utf8");
  schemaTest = schemaTest
    .split(/\r?\n/)
    .filter((line) => !/^using Orbit\.Modules\.(Catalog|Inventory|Orders|Shipments)/.test(line))
    .filter((line) => !/BuildContext<(Catalog|Inventory|Orders|Shipments)DbContext>/.test(line))
    .join("\n");
  schemaTest = schemaTest.replace(/,\s*\n(\s*\];)/, "\n$1");
  fs.writeFileSync(schemaTestPath, schemaTest, "utf8");

  fs.writeFileSync(
    path.join(root, "tests", "Orbit.UnitTests", "Domain", "DomainInvariantsTests.cs"),
    `using Orbit.Common.Domain;
using Orbit.Modules.Users.Domain.Users;
using Xunit;

namespace Orbit.UnitTests.Domain;

public sealed class DomainInvariantsTests
{
    private static readonly DateTime Now = new(2026, 12, 2, 10, 0, 0, DateTimeKind.Utc);

    [Fact]
    public void User_CreateAndUpdateProfile_NormalizesEmailAndEmitsDomainEvents()
    {
        Result<User> created = User.Create(
            "  Admin@Orbit.IO ",
            " Elena ",
            " Vance ",
            "HASH-SALT",
            Role.Admin,
            Now);

        Assert.True(created.IsSuccess);
        User user = created.ValueOrThrow;
        Assert.Equal("admin@orbit.io", user.Email);
        Assert.Equal("Elena", user.FirstName);
        Assert.Single(user.DomainEvents);

        user.ClearDomainEvents();
        Assert.True(user.UpdateProfile("Elena", "Vance").IsSuccess);
        Assert.Empty(user.DomainEvents);

        Assert.True(user.UpdateProfile("Elena", "Kowalski").IsSuccess);
        Assert.Single(user.DomainEvents);
    }

    [Fact]
    public void Result_CSharp15Union_SupportsExhaustiveSwitchAndIUnionContract()
    {
        Guid entityId = Guid.NewGuid();
        Result<Guid> okResult = entityId;
        Result<Guid> failResult = Error.Conflict("Users.Duplicate", "Duplicate user.");

        Assert.IsAssignableFrom<System.Runtime.CompilerServices.IUnion>(okResult);

        string matchedOk = okResult switch
        {
            Guid id => $"ok:{id}",
            Error err => $"err:{err.Code}"
        };
        string matchedErr = failResult switch
        {
            Guid id => $"ok:{id}",
            Error err => $"err:{err.Code}"
        };

        Assert.Equal($"ok:{entityId}", matchedOk);
        Assert.Equal("err:Users.Duplicate", matchedErr);

        Result unitFromGeneric = failResult;
        string matchedUnit = unitFromGeneric switch
        {
            Ok => "ok",
            Error err => err.Code
        };
        Assert.Equal("Users.Duplicate", matchedUnit);
    }
}
`,
    "utf8",
  );
}

function applyRustSkeleton(root) {
  for (const mod of COMMERCE_LOWER) {
    rmDirIfExists(path.join(root, "crates", "modules", mod));
  }
  rmDirIfExists(path.join(root, "crates", "orbit-api", "tests"));

  const filterCargo = (cargoPath, dropDecimal = false) => {
    const content = fs.readFileSync(cargoPath, "utf8");
    const filtered = content
      .split(/\r?\n/)
      .filter((line) => !/(catalog|inventory|orders|shipments)/.test(line))
      .filter((line) => !(dropDecimal && /rust_decimal/.test(line)))
      .join("\n");
    fs.writeFileSync(cargoPath, filtered, "utf8");
  };

  filterCargo(path.join(root, "Cargo.toml"), false);
  filterCargo(path.join(root, "crates", "orbit-api", "Cargo.toml"), true);

  const archPath = path.join(root, "crates", "architecture-tests", "src", "lib.rs");
  const arch = fs
    .readFileSync(archPath, "utf8")
    .replace(
      'const MODULES: &[&str] = &["users", "catalog", "inventory", "orders", "shipments"];',
      'const MODULES: &[&str] = &["users"];',
    );
  fs.writeFileSync(archPath, arch, "utf8");

  const libRsPath = path.join(root, "crates", "orbit-api", "src", "lib.rs");
  let libRs = fs.readFileSync(libRsPath, "utf8");
  libRs = libRs
    .split(/\r?\n/)
    .filter((line) => !/^use orbit_(catalog|inventory|orders|shipments)_/.test(line))
    .filter((line) => !/^use rust_decimal::Decimal;/.test(line))
    .filter((line) => !/migrate_(catalog|inventory|orders|shipments)_schema/.test(line))
    .filter((line) => !/\.merge\((catalog|inventory|orders|shipments)_router/.test(line))
    .filter((line) => !/(catalog_api|catalog_public_api|inventory_api|orders_api|shipments_api)/.test(line))
    .join("\n");

  libRs = libRs.replace(
    /let catalog_runtime = build_catalog_module[\s\S]*?let mut modules = vec!\[[\s\S]*?\];/,
    `let registrar = SubscriptionRegistrar::new(config.channel_capacity);
    let channel_bus = ChannelEventBus::from_registrar(
        registrar,
        EventBusOptions {
            channel_capacity: config.channel_capacity,
            max_delivery_attempts: config.max_delivery_attempts,
            initial_retry_delay_ms: config.initial_retry_delay_ms,
        },
        span_sink.clone(),
    );
    lazy_bus.bind(Arc::clone(&channel_bus));
    let mut background_handles = channel_bus.start_consumers();
    background_handles.push(users_runtime.outbox_handle);

    if config.seed_demo_data {
        seed_demo_workspace(
            &users_runtime.api,
            channel_bus.as_ref(),
            &outbox_tracker,
        )
        .await;
    }

    let mut modules = vec![users_runtime.schema_descriptor];`,
  );

  libRs = libRs.replace(
    'let schemas = ["users", "catalog", "inventory", "orders", "shipments"];',
    'let schemas = ["users"];',
  );

  libRs = libRs.replace(
    /async fn seed_demo_workspace\([\s\S]*?\nasync fn wait_for_seed_drain/,
    `async fn seed_demo_workspace(
    users_api: &Arc<UsersModuleApi>,
    bus_diagnostics: &dyn EventBusDiagnostics,
    outbox_tracker: &OutboxActivityTracker,
) {
    for persona in DEMO_PERSONAS {
        let _ = users_api
            .register_user(RegisterUserCommand {
                email: persona.email.into(),
                password: persona.password.into(),
                first_name: persona.first_name.into(),
                last_name: persona.last_name.into(),
                role: Some(persona.role.into()),
            })
            .await;
    }

    wait_for_seed_drain(bus_diagnostics, outbox_tracker).await;
}

async fn wait_for_seed_drain`,
  );

  fs.writeFileSync(libRsPath, stripCommerceOpenApiPaths(libRs), "utf8");
}

function applyGoSkeleton(root) {
  for (const mod of COMMERCE_LOWER) {
    rmDirIfExists(path.join(root, "internal", "modules", mod));
  }
  rmDirIfExists(path.join(root, "cmd", "orbit-api", "integration_test.go"));
  rmDirIfExists(path.join(root, "cmd", "orbit-api", "purchase_orders_integration_test.go"));

  const archPath = path.join(root, "tests", "architecture", "architecture_test.go");
  const arch = fs
    .readFileSync(archPath, "utf8")
    .replace(
      'var allModules = []string{"users", "catalog", "inventory", "orders", "shipments"}',
      'var allModules = []string{"users"}',
    );
  fs.writeFileSync(archPath, arch, "utf8");

  fs.writeFileSync(
    path.join(root, "tests", "unit", "domain_invariants_test.go"),
    `package unit_test

import (
\t"testing"
\t"time"

\tusersdomain "github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/users/domain"
)

func TestUsersAggregateInvariants(t *testing.T) {
\tnow := time.Date(2026, 12, 3, 12, 0, 0, 0, time.UTC)
\tres := usersdomain.CreateUser("  Admin@Orbit.IO ", " Elena ", " Vance ", "HASH-SALT", usersdomain.RoleAdmin, now)
\tif res.IsFailure() {
\t\tt.Fatalf("unexpected failure creating user: %v", res.Error())
\t}
\tu := res.Value()
\tif u.Email != "admin@orbit.io" || u.FirstName != "Elena" || len(u.DomainEvents()) != 1 {
\t\tt.Fatalf("unexpected user state: %+v", u)
\t}
\tu.ClearDomainEvents()

\tif r := u.UpdateProfile("Elena", "Vance", now); r.IsFailure() || len(u.DomainEvents()) != 0 {
\t\tt.Fatal("unchanged profile should not emit UserProfileUpdatedDomainEvent")
\t}

\tif r := u.UpdateProfile("Elena", "Kowalski", now); r.IsFailure() || len(u.DomainEvents()) != 1 {
\t\tt.Fatal("expected UserProfileUpdatedDomainEvent when profile changes")
\t}
}
`,
    "utf8",
  );

  const mainGoPath = path.join(root, "cmd", "orbit-api", "main.go");
  let mainGo = fs.readFileSync(mainGoPath, "utf8");
  mainGo = mainGo.replace(
    /if cfg\.SeedDemoData \{[\s\S]*?\n\t\}/,
    `if cfg.SeedDemoData {
\t\tif err := seedDemoWorkspace(ctx, usersMod); err != nil {
\t\t\tlog.Fatalf("demo workspace seed failure: %v", err)
\t\t}
\t}`,
  );
  mainGo = mainGo.replace(
    /func applyMigrations\(ctx context\.Context, pool \*pgxpool\.Pool\) error \{[\s\S]*?\n\}/,
    `func applyMigrations(ctx context.Context, pool *pgxpool.Pool) error {
\tif err := usersinfra.Migrate(ctx, pool); err != nil {
\t\treturn err
\t}
\treturn infrastructure.VerifyZeroPublicSchemaTables(ctx, pool)
}`,
  );
  mainGo = mainGo.replace(
    /func seedDemoWorkspace\([\s\S]*?\ntype readinessCheck struct/,
    `func seedDemoWorkspace(
\tctx context.Context,
\tusersMod *usersinfra.Module,
) error {
\tfor _, p := range demoPersonas {
\t\t_, err := usersMod.Service.RegisterUser(ctx, usersapp.RegisterUserCommand{
\t\t\tEmail:     p.Email,
\t\t\tPassword:  p.Password,
\t\t\tFirstName: p.FirstName,
\t\t\tLastName:  p.LastName,
\t\t\tRoleName:  p.Role,
\t\t})
\t\tif err != nil {
\t\t\treturn err
\t\t}
\t}
\treturn nil
}

type readinessCheck struct`,
  );
  mainGo = mainGo
    .split(/\r?\n/)
    .filter((line) => !/internal\/modules\/(catalog|inventory|orders|shipments)\//.test(line))
    .filter((line) => !/\b(catMod|invMod|ordMod|shpMod|catinfra|invinfra|ordinfra|shpinfra)\b/.test(line))
    .filter((line) => !/ModuleName: "(Catalog|Inventory|Orders|Shipments)"/.test(line))
    .join("\n");

  mainGo = mainGo.replace(
    'schemas := []string{"users", "catalog", "inventory", "orders", "shipments"}',
    'schemas := []string{"users"}',
  );
  fs.writeFileSync(mainGoPath, stripCommerceOpenApiPaths(mainGo), "utf8");
}

function applyTypeScriptSkeleton(root) {
  for (const mod of COMMERCE_LOWER) {
    rmDirIfExists(path.join(root, "src", "modules", mod));
  }
  rmDirIfExists(path.join(root, "tests", "integration.test.ts"));

  const openApiPath = path.join(root, "src", "api", "openapi.ts");
  const openApi = stripCommerceOpenApiPaths(fs.readFileSync(openApiPath, "utf8"))
    .replace(/^      \{ name: "(?:Catalog|Inventory|Orders|Shipments)" \},\r?\n/gm, "");
  fs.writeFileSync(openApiPath, openApi, "utf8");

  const pkgPath = path.join(root, "package.json");
  if (fs.existsSync(pkgPath)) {
    fs.writeFileSync(
      pkgPath,
      fs.readFileSync(pkgPath, "utf8").replaceAll(" tests/integration.test.ts", ""),
      "utf8",
    );
  }

  const sysPath = path.join(root, "src", "api", "system.ts");
  fs.writeFileSync(
    sysPath,
    fs
      .readFileSync(sysPath, "utf8")
      .replace(
        'const READINESS_SCHEMAS = ["users", "catalog", "inventory", "orders", "shipments"] as const;',
        'const READINESS_SCHEMAS = ["users"] as const;',
      ),
    "utf8",
  );

  const appPath = path.join(root, "src", "api", "app.ts");
  let appTs = fs.readFileSync(appPath, "utf8");
  appTs = appTs.replace(
    /import \{\s*type CatalogModuleRegistration,[\s\S]*?from "\.\.\/modules\/shipments\/infrastructure\/index\.js";\n/,
    "",
  );
  appTs = appTs.replace(
    /const catalogModule = registerCatalogModule[\s\S]*?const outboxProcessors: readonly ModuleOutboxProcessor\[\] = \[[\s\S]*?\];/,
    `const outboxProcessors: readonly ModuleOutboxProcessor[] = [usersModule.outboxProcessor];`,
  );
  appTs = appTs
    .split(/\r?\n/)
    .filter((line) => !/migrate(Catalog|Inventory|Orders|Shipments)Module/.test(line))
    .filter((line) => !/app\.route\("\/", (catalog|inventory|orders|shipments)Module\.router\);/.test(line))
    .join("\n");
  appTs = appTs.replace(
    /if \(config\.seedDemoData\) \{[\s\S]*?\n  \}/,
    `if (config.seedDemoData) {
    await seedDemoWorkspace({
      usersModule,
      outboxProcessors,
      eventBus,
      outboxActivityTracker,
    });
  }`,
  );
  appTs = appTs.replace(
    /async function seedDemoWorkspace[\s\S]*$/,
    `async function seedDemoWorkspace(params: {
  usersModule: UsersModuleRegistration;
  outboxProcessors: readonly ModuleOutboxProcessor[];
  eventBus: ChannelEventBus;
  outboxActivityTracker: OutboxActivityTracker;
}): Promise<void> {
  for (const persona of DEMO_PERSONAS) {
    await params.usersModule.commands.registerUser({
      email: persona.email,
      password: persona.password,
      firstName: persona.firstName,
      lastName: persona.lastName,
      role: persona.role,
    });
  }
  const deadline = Date.now() + 3_000;
  while (Date.now() < deadline) {
    if (!params.outboxActivityTracker.isBusy && (await params.eventBus.waitForIdle(50))) {
      break;
    }
    await delay(25);
  }
}
`,
  );
  fs.writeFileSync(appPath, appTs, "utf8");

  const archPath = path.join(root, "tests", "architecture.test.ts");
  let archTs = fs.readFileSync(archPath, "utf8");
  archTs = archTs
    .split(/\r?\n/)
    .filter((line) => !/from "\.\.\/src\/modules\/(catalog|inventory|orders|shipments)\//.test(line))
    .filter((line) => !/folder: "(catalog|inventory|orders|shipments)"/.test(line))
    .join("\n");
  fs.writeFileSync(archPath, archTs, "utf8");

  const unitPath = path.join(root, "tests", "unit.test.ts");
  let unitTs = fs.readFileSync(unitPath, "utf8");
  unitTs = unitTs.replace(
    /import[\s\S]*?from "\.\.\/src\/modules\/(?:catalog|inventory|orders|shipments)\/[^"]+";\r?\n/g,
    "",
  );
  unitTs = unitTs.replace(
    /describe\("Domain Aggregate Invariants[^"]*"[\s\S]*?\n\}\);\r?\n\r?\ndescribe\("BoundedAsyncChannel/,
    `describe("Domain Aggregate Invariants", () => {
  it("User aggregate normalizes email, validates role, and emits domain events", () => {
    const userRes = User.create({
      email: "  Admin@Orbit.IO ",
      firstName: " Elena ",
      lastName: " Vance ",
      passwordHash: "HASH-SALT",
      role: Role.Admin,
      createdAtUtc: FIXED_NOW,
    });
    assert.equal(userRes.isSuccess, true);
    const user = userRes.value;
    assert.equal(user.email, "admin@orbit.io");
    assert.equal(user.domainEvents.length, 1);
  });
});

describe("BoundedAsyncChannel`,
  );
  fs.writeFileSync(unitPath, unitTs, "utf8");
}

function applyPythonSkeleton(root) {
  for (const mod of COMMERCE_LOWER) {
    rmDirIfExists(path.join(root, "orbit", "modules", mod));
  }
  rmDirIfExists(path.join(root, "tests", "test_integration.py"));

  const archPath = path.join(root, "tests", "test_architecture.py");
  fs.writeFileSync(
    archPath,
    fs
      .readFileSync(archPath, "utf8")
      .replace(
        'EXPECTED_MODULES: tuple[str, ...] = ("users", "catalog", "inventory", "orders", "shipments")',
        'EXPECTED_MODULES: tuple[str, ...] = ("users",)',
      ),
    "utf8",
  );

  const unitPath = path.join(root, "tests", "test_unit.py");
  let unitPy = fs.readFileSync(unitPath, "utf8");
  unitPy = unitPy
    .replace(
      /^from orbit\.modules\.(?:catalog|inventory|orders|shipments)\.[^\n]*\([\s\S]*?\)\r?\n/gm,
      "",
    )
    .split(/\r?\n/)
    .filter((line) => !/^from orbit\.modules\.(catalog|inventory|orders|shipments)\./.test(line))
    .filter((line) => !/^from decimal import Decimal/.test(line))
    .join("\n");
  unitPy = unitPy.replace(
    /class DomainInvariantsTests[\s\S]*?class ChannelEventBusPubSubTests/,
    `class DomainInvariantsTests(unittest.TestCase):
    def test_user_aggregate_normalizes_email_and_tracks_profile_events(self) -> None:
        now = utc_now()
        res = User.create("  Admin@Orbit.IO ", " Elena ", " Vance ", "HASH-SALT", Role.ADMIN, now)
        self.assertTrue(res.is_success)
        user = res.value
        self.assertEqual("admin@orbit.io", user.email)
        self.assertEqual(1, len(user.domain_events))
        user.clear_domain_events()
        self.assertTrue(user.update_profile("Elena", "Kowalski").is_success)
        self.assertEqual(1, len(user.domain_events))


class ChannelEventBusPubSubTests`,
  );
  fs.writeFileSync(unitPath, unitPy, "utf8");

  const mainPyPath = path.join(root, "orbit", "api", "main.py");
  let mainPy = fs.readFileSync(mainPyPath, "utf8");
  mainPy = mainPy.replace(/^from decimal import Decimal\n/m, "");
  mainPy = mainPy.replace(
    /from orbit\.modules\.catalog\.application[\s\S]*?from orbit\.modules\.shipments\.presentation import create_shipments_router\n/,
    "",
  );
  mainPy = mainPy.replace(
    'REQUIRED_SCHEMAS: tuple[str, ...] = ("users", "catalog", "inventory", "orders", "shipments")',
    'REQUIRED_SCHEMAS: tuple[str, ...] = ("users",)',
  );
  mainPy = mainPy.replace(
    /async def _seed_demo_workspace\([\s\S]*?def _build_auth_resolver/,
    `async def _seed_demo_workspace(users_app: UsersApplication) -> None:
    for persona in DEMO_PERSONAS:
        await users_app.register_user(
            RegisterUserCommand(
                email=persona.email,
                password=persona.password,
                first_name=persona.first_name,
                last_name=persona.last_name,
                role_name=persona.role,
            )
        )


async def _wait_for_seed_drain(
    query_executor: PostgresQueryExecutor,
    module_dbs: list[ModuleDatabase],
    event_bus: ChannelEventBus,
    timeout_seconds: float = 5.0,
) -> None:
    pending_sql = "SELECT COUNT(*) FROM users.outbox_messages WHERE processed_on_utc IS NULL"
    deadline = time.monotonic() + timeout_seconds
    while time.monotonic() < deadline:
        pending = int(await query_executor.fetch_val(pending_sql) or 0)
        bus_idle = await event_bus.wait_for_idle(0.2)
        if pending == 0 and bus_idle and not any(m.is_outbox_busy for m in module_dbs):
            return
        await asyncio.sleep(0.05)


def _build_auth_resolver`,
  );
  mainPy = mainPy.replace(
    /catalog_app, catalog_db, catalog_public_api = build_catalog_module[\s\S]*?module_dbs: list\[ModuleDatabase\] = \[[^\]]+\]/,
    "module_dbs: list[ModuleDatabase] = [users_db]",
  );
  mainPy = mainPy
    .split(/\r?\n/)
    .filter((line) => !/apply_(catalog|inventory|orders|shipments)_migrations/.test(line))
    .filter((line) => !/include_router\(create_(catalog|inventory|orders|shipments)_router/.test(line))
    .join("\n");
  mainPy = mainPy.replace(
    "await _seed_demo_workspace(users_app, catalog_app)",
    "await _seed_demo_workspace(users_app)",
  );
  fs.writeFileSync(mainPyPath, mainPy, "utf8");
}

function applyJavaSkeleton(root) {
  for (const mod of COMMERCE_LOWER) {
    rmDirIfExists(path.join(root, "src", "main", "java", "io", "orbit", "modules", mod));
  }
  rmDirIfExists(path.join(root, "src", "test", "java", "io", "orbit", "integration"));
  rmDirIfExists(path.join(root, "src", "test", "java", "io", "orbit", "unit", "DomainAndFacadeUnitTests.java"));

  const filterJavaCommerce = (p) => {
    const content = fs.readFileSync(p, "utf8");
    fs.writeFileSync(
      p,
      content
        .split(/\r?\n/)
        .filter((line) => !/\b(catalog|inventory|orders|shipments|Catalog|Inventory|Orders|Shipments)/.test(line))
        .join("\n")
        .replace(/,(\s*[\}\)])/g, "$1"),
      "utf8",
    );
  };

  filterJavaCommerce(path.join(root, "src", "main", "java", "io", "orbit", "api", "OrbitApplication.java"));

  const routerPath = path.join(root, "src", "main", "java", "io", "orbit", "api", "SystemHttpRouter.java");
  fs.writeFileSync(
    routerPath,
    fs
      .readFileSync(routerPath, "utf8")
      .replace(/,\s*"\/api\/(?:catalog|inventory|orders|shipments)(?=\/|")[^"]*"/g, "")
      .replace(
        'List.of("users", "catalog", "inventory", "orders", "shipments")',
        'List.of("users")',
      ),
    "utf8",
  );

  fs.writeFileSync(
    path.join(root, "src", "main", "java", "io", "orbit", "api", "WorkspaceBootstrap.java"),
    `package io.orbit.api;

import io.orbit.common.eventbus.ChannelEventBus;
import io.orbit.common.infrastructure.ModuleOutboxWorker;
import io.orbit.common.infrastructure.ModuleSchemaMigration;
import io.orbit.common.infrastructure.OrbitEnvironmentConfig;
import io.orbit.common.infrastructure.OutboxActivityTracker;
import io.orbit.modules.users.application.UsersApplicationFacade;
import io.orbit.modules.users.application.authentication.registeruser.RegisterUserCommand;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public final class WorkspaceBootstrap implements SmartInitializingSingleton {
    private static final Logger LOG = LoggerFactory.getLogger(WorkspaceBootstrap.class);
    private static final List<String> MIGRATION_ORDER = List.of("users");

    private final OrbitEnvironmentConfig config;
    private final JdbcTemplate jdbcTemplate;
    private final List<ModuleSchemaMigration> migrations;
    private final ChannelEventBus eventBus;
    private final List<ModuleOutboxWorker> outboxWorkers;
    private final OutboxActivityTracker outboxTracker;
    private final UsersApplicationFacade usersFacade;

    public WorkspaceBootstrap(
            OrbitEnvironmentConfig config,
            JdbcTemplate jdbcTemplate,
            List<ModuleSchemaMigration> migrations,
            ChannelEventBus eventBus,
            List<ModuleOutboxWorker> outboxWorkers,
            OutboxActivityTracker outboxTracker,
            UsersApplicationFacade usersFacade) {
        this.config = config;
        this.jdbcTemplate = jdbcTemplate;
        this.migrations = migrations;
        this.eventBus = eventBus;
        this.outboxWorkers = outboxWorkers;
        this.outboxTracker = outboxTracker;
        this.usersFacade = usersFacade;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (config.applyMigrationsOnStartup()) {
            Map<String, ModuleSchemaMigration> bySchema = migrations.stream()
                    .collect(Collectors.toMap(ModuleSchemaMigration::schemaName, Function.identity()));
            for (String schema : MIGRATION_ORDER) {
                ModuleSchemaMigration m = bySchema.get(schema);
                if (m != null) {
                    LOG.info("Applying migrations for {} (schema '{}')...", m.moduleName(), m.schemaName());
                    m.migrate();
                }
            }
            verifyZeroPublicSchemaTables(jdbcTemplate);
        }

        eventBus.start();
        for (ModuleOutboxWorker worker : outboxWorkers) {
            worker.start();
        }

        if (config.seedDemoData()) {
            for (DemoPersonasCatalog.DemoPersona p : DemoPersonasCatalog.ALL) {
                usersFacade.register(new RegisterUserCommand(
                        p.email(), p.password(), p.firstName(), p.lastName(), p.role()));
            }
            awaitInitialOutboxDrain();
        }
    }

    public static void verifyZeroPublicSchemaTables(JdbcTemplate jdbc) {
        List<String> leaked = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables "
                        + "WHERE table_schema = 'public' AND table_type = 'BASE TABLE' ORDER BY table_name",
                String.class);
        if (!leaked.isEmpty()) {
            throw new IllegalStateException(
                    "Schema isolation violation: tables found in 'public' schema: " + String.join(", ", leaked));
        }
    }

    private void awaitInitialOutboxDrain() {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        String sql = "SELECT COUNT(*) FROM users.outbox_messages WHERE processed_on_utc IS NULL";
        while (System.nanoTime() < deadline) {
            Long pending = jdbcTemplate.queryForObject(sql, Long.class);
            if (pending != null && pending == 0L
                    && !outboxTracker.isBusy()
                    && eventBus.waitForIdle(Duration.ofMillis(100))) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
`,
    "utf8",
  );

  const archJavaPath = path.join(
    root,
    "src",
    "test",
    "java",
    "io",
    "orbit",
    "architecture",
    "ArchitectureAndSchemaTests.java",
  );
  let archJava = fs.readFileSync(archJavaPath, "utf8");
  archJava = archJava
    .replace(
      /private static final Map<String, String> MODULE_SCHEMAS = Map\.of\([\s\S]*?\);/,
      'private static final Map<String, String> MODULE_SCHEMAS = Map.of("users", "users");',
    )
    .replaceAll(
      '@ValueSource(strings = {"users", "catalog", "inventory", "orders", "shipments"})',
      '@ValueSource(strings = {"users"})',
    )
    .split(/\r?\n/)
    .filter((line) => !/io\.orbit\.modules\.catalog\.publicapi\.\./.test(line))
    .join("\n")
    .replace(/,(\s*\))/g, "$1");
  fs.writeFileSync(archJavaPath, archJava, "utf8");

  const unitJavaPath = path.join(
    root,
    "src",
    "test",
    "java",
    "io",
    "orbit",
    "unit",
    "DomainAndEventBusTests.java",
  );
  let unitJava = fs.readFileSync(unitJavaPath, "utf8");
  unitJava = unitJava
    .split(/\r?\n/)
    .filter((line) => !/^import io\.orbit\.modules\.(catalog|inventory|orders|shipments)\./.test(line))
    .filter((line) => !/^import io\.orbit\.common\.domain\.(ErrorType|Result);/.test(line))
    .join("\n");
  unitJava = unitJava.replace(
    /ObjectMapper om = OutboxSerializer\.createObjectMapper\(\);[\s\S]*?void channelEventBusIsolatesTopicsRetriesDeadLettersAndReplaysCleanly/,
    `ObjectMapper om = OutboxSerializer.createObjectMapper();
        JsonNode numNode = om.readTree(om.writeValueAsString(Map.of("unitPrice", new BigDecimal("1250.50"))));
        assertTrue(numNode.get("unitPrice").isNumber());
    }

    @Test
    void channelEventBusIsolatesTopicsRetriesDeadLettersAndReplaysCleanly`,
  );
  fs.writeFileSync(unitJavaPath, unitJava, "utf8");
}
