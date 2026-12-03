using System.Reflection;
using System.Xml.Linq;
using NetArchTest.Rules;
using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Modules.Catalog.Domain.Products;
using Orbit.Modules.Catalog.Infrastructure;
using Orbit.Modules.Catalog.IntegrationEvents;
using Orbit.Modules.Catalog.PublicApi;
using Orbit.Modules.Inventory.Domain.Stock;
using Orbit.Modules.Inventory.Infrastructure;
using Orbit.Modules.Inventory.IntegrationEvents;
using Orbit.Modules.Orders.Domain.Orders;
using Orbit.Modules.Orders.Infrastructure;
using Orbit.Modules.Orders.IntegrationEvents;
using Orbit.Modules.Shipments.Domain.Shipments;
using Orbit.Modules.Shipments.Infrastructure;
using Orbit.Modules.Shipments.IntegrationEvents;
using Orbit.Modules.Users.Domain.Users;
using Orbit.Modules.Users.Infrastructure;
using Orbit.Modules.Users.IntegrationEvents;
using Xunit;

namespace Orbit.ArchitectureTests;

internal static class ModuleDescriptorCatalog
{
    public sealed record ModuleAssemblies(
        string Name,
        string Schema,
        Assembly Domain,
        Assembly Application,
        Assembly Presentation,
        Assembly Infrastructure,
        Assembly[] PublicContracts);

    public static readonly ModuleAssemblies[] All =
    [
        new(
            "Users",
            Orbit.Modules.Users.Infrastructure.Schemas.Users,
            typeof(User).Assembly,
            Orbit.Modules.Users.Application.AssemblyReference.Assembly,
            Orbit.Modules.Users.Presentation.AssemblyReference.Assembly,
            typeof(UsersModule).Assembly,
            [typeof(UserRegisteredIntegrationEvent).Assembly]),
        new(
            "Catalog",
            Orbit.Modules.Catalog.Infrastructure.Schemas.Catalog,
            typeof(Product).Assembly,
            Orbit.Modules.Catalog.Application.AssemblyReference.Assembly,
            Orbit.Modules.Catalog.Presentation.AssemblyReference.Assembly,
            typeof(CatalogModule).Assembly,
            [typeof(ProductPublishedIntegrationEvent).Assembly, typeof(ICatalogPublicApi).Assembly]),
        new(
            "Inventory",
            Orbit.Modules.Inventory.Infrastructure.Schemas.Inventory,
            typeof(StockItem).Assembly,
            Orbit.Modules.Inventory.Application.AssemblyReference.Assembly,
            Orbit.Modules.Inventory.Presentation.AssemblyReference.Assembly,
            typeof(InventoryModule).Assembly,
            [typeof(OrderStockReservedIntegrationEvent).Assembly]),
        new(
            "Orders",
            Orbit.Modules.Orders.Infrastructure.Schemas.Orders,
            typeof(Order).Assembly,
            Orbit.Modules.Orders.Application.AssemblyReference.Assembly,
            Orbit.Modules.Orders.Presentation.AssemblyReference.Assembly,
            typeof(OrdersModule).Assembly,
            [typeof(OrderPlacedIntegrationEvent).Assembly]),
        new(
            "Shipments",
            Orbit.Modules.Shipments.Infrastructure.Schemas.Shipments,
            typeof(Shipment).Assembly,
            Orbit.Modules.Shipments.Application.AssemblyReference.Assembly,
            Orbit.Modules.Shipments.Presentation.AssemblyReference.Assembly,
            typeof(ShipmentsModule).Assembly,
            [typeof(ShipmentDispatchedIntegrationEvent).Assembly])
    ];

    public static string FindRepositoryRoot()
    {
        DirectoryInfo? current = new(AppContext.BaseDirectory);
        while (current is not null)
        {
            if (File.Exists(Path.Combine(current.FullName, "Orbit.slnx")))
            {
                return current.FullName;
            }

            current = current.Parent;
        }

        throw new InvalidOperationException("Could not locate repository root containing Orbit.slnx.");
    }
}

public sealed class ModuleIsolationTests
{
    public static TheoryData<string> ModuleNames()
    {
        TheoryData<string> data = new();
        foreach (ModuleDescriptorCatalog.ModuleAssemblies module in ModuleDescriptorCatalog.All)
        {
            data.Add(module.Name);
        }

        return data;
    }

    [Theory]
    [MemberData(nameof(ModuleNames))]
    public void Module_ShouldNotDependOn_AnyOtherModulesInternalLayers(string moduleName)
    {
        ModuleDescriptorCatalog.ModuleAssemblies current =
            ModuleDescriptorCatalog.All.Single(m => m.Name == moduleName);

        string[] forbiddenOtherModuleNamespaces = ModuleDescriptorCatalog.All
            .Where(m => m.Name != moduleName)
            .SelectMany(other => new[]
            {
                other.Domain.GetName().Name!,
                other.Application.GetName().Name!,
                other.Presentation.GetName().Name!,
                other.Infrastructure.GetName().Name!
            })
            .ToArray();

        if (forbiddenOtherModuleNamespaces.Length == 0)
        {
            return;
        }

        Assembly[] currentAssemblies =
        [
            current.Domain,
            current.Application,
            current.Presentation,
            current.Infrastructure,
            .. current.PublicContracts
        ];

        TestResult result = Types
            .InAssemblies(currentAssemblies)
            .Should()
            .NotHaveDependencyOnAny(forbiddenOtherModuleNamespaces)
            .GetResult();

        Assert.True(
            result.IsSuccessful,
            $"Module '{moduleName}' illegally references internal types of another module: " +
            string.Join(", ", result.FailingTypeNames ?? []));

        // Also check compiled assembly-level metadata references (catches unused ProjectReferences)
        foreach (Assembly assembly in currentAssemblies)
        {
            string[] referencedNames = assembly.GetReferencedAssemblies().Select(a => a.Name!).ToArray();
            string[] illegalRefs = referencedNames.Intersect(forbiddenOtherModuleNamespaces, StringComparer.Ordinal).ToArray();

            Assert.True(
                illegalRefs.Length == 0,
                $"Assembly '{assembly.GetName().Name}' has forbidden assembly reference(s): {string.Join(", ", illegalRefs)}");
        }
    }

    [Fact]
    public void PublicContractAssemblies_ShouldNotDependOn_InternalModuleLayers()
    {
        Assembly[] contractAssemblies = ModuleDescriptorCatalog.All
            .SelectMany(m => m.PublicContracts)
            .ToArray();

        string[] forbiddenLayerFragments =
        [
            ".Domain",
            ".Application",
            ".Presentation",
            ".Infrastructure"
        ];

        foreach (Assembly contractAssembly in contractAssemblies)
        {
            string[] badRefs = contractAssembly
                .GetReferencedAssemblies()
                .Select(r => r.Name ?? string.Empty)
                .Where(name => name.StartsWith("Orbit.Modules.", StringComparison.Ordinal) &&
                               forbiddenLayerFragments.Any(f => name.Contains(f, StringComparison.Ordinal)))
                .ToArray();

            Assert.Empty(badRefs);
        }
    }

    [Fact]
    public void ProductionProjectReferenceGraph_ShouldBeStrictlyAcyclic_AndEnforceCompositionRoot()
    {
        string root = ModuleDescriptorCatalog.FindRepositoryRoot();
        string srcDir = Path.Combine(root, "src");

        string[] csprojFiles = Directory.GetFiles(srcDir, "*.csproj", SearchOption.AllDirectories);
        Assert.NotEmpty(csprojFiles);

        Dictionary<string, string[]> edges = new(StringComparer.OrdinalIgnoreCase);

        foreach (string csproj in csprojFiles)
        {
            string fullPath = Path.GetFullPath(csproj);
            XDocument doc = XDocument.Load(fullPath);
            string projectDir = Path.GetDirectoryName(fullPath)!;

            string[] refs = doc
                .Descendants("ProjectReference")
                .Select(el => el.Attribute("Include")?.Value)
                .Where(v => !string.IsNullOrWhiteSpace(v))
                .Select(v => Path.GetFullPath(Path.Combine(projectDir, v!.Replace('\\', Path.DirectorySeparatorChar))))
                .ToArray();

            edges[fullPath] = refs;

            string projectName = Path.GetFileNameWithoutExtension(fullPath);
            if (!string.Equals(projectName, "Orbit.Api", StringComparison.Ordinal))
            {
                string[] infraModuleRefs = refs
                    .Select(Path.GetFileNameWithoutExtension)
                    .Where(n => n is not null &&
                                n.StartsWith("Orbit.Modules.", StringComparison.Ordinal) &&
                                n.EndsWith(".Infrastructure", StringComparison.Ordinal))
                    .ToArray()!;

                Assert.True(
                    infraModuleRefs.Length == 0,
                    $"Only Orbit.Api may reference module Infrastructure projects, but '{projectName}' references: {string.Join(", ", infraModuleRefs)}");
            }
        }

        // Cycle check via DFS coloring (0 = unvisited, 1 = visiting, 2 = visited)
        Dictionary<string, int> state = new(StringComparer.OrdinalIgnoreCase);
        foreach (string node in edges.Keys)
        {
            AssertNoCycle(node, edges, state, []);
        }

        static void AssertNoCycle(
            string node,
            Dictionary<string, string[]> graph,
            Dictionary<string, int> color,
            List<string> stack)
        {
            if (color.TryGetValue(node, out int s))
            {
                if (s == 1)
                {
                    string cycle = string.Join(" -> ", stack.Select(Path.GetFileNameWithoutExtension)) +
                                   " -> " + Path.GetFileNameWithoutExtension(node);
                    Assert.Fail($"Cyclic project dependency detected: {cycle}");
                }

                return;
            }

            color[node] = 1;
            stack.Add(node);

            if (graph.TryGetValue(node, out string[]? targets))
            {
                foreach (string next in targets)
                {
                    AssertNoCycle(next, graph, color, stack);
                }
            }

            stack.RemoveAt(stack.Count - 1);
            color[node] = 2;
        }
    }
}

public sealed class LayerDependencyTests
{
    [Theory]
    [MemberData(nameof(ModuleIsolationTests.ModuleNames), MemberType = typeof(ModuleIsolationTests))]
    public void DomainLayer_ShouldBePure_WithNoOutwardOrFrameworkDependencies(string moduleName)
    {
        ModuleDescriptorCatalog.ModuleAssemblies m =
            ModuleDescriptorCatalog.All.Single(x => x.Name == moduleName);

        string[] forbidden =
        [
            m.Application.GetName().Name!,
            m.Presentation.GetName().Name!,
            m.Infrastructure.GetName().Name!,
            .. m.PublicContracts.Select(c => c.GetName().Name!),
            "Orbit.Common.Application",
            "Orbit.Common.Presentation",
            "Orbit.Common.EventBus",
            "Orbit.Common.Infrastructure",
            "Microsoft.EntityFrameworkCore",
            "Npgsql",
            "Dapper",
            "Microsoft.AspNetCore"
        ];

        TestResult result = Types
            .InAssembly(m.Domain)
            .Should()
            .NotHaveDependencyOnAny(forbidden)
            .GetResult();

        Assert.True(
            result.IsSuccessful,
            $"{m.Domain.GetName().Name} violated Domain purity: {string.Join(", ", result.FailingTypeNames ?? [])}");
    }

    [Theory]
    [MemberData(nameof(ModuleIsolationTests.ModuleNames), MemberType = typeof(ModuleIsolationTests))]
    public void ApplicationLayer_ShouldNotDependOn_PresentationOrInfrastructure(string moduleName)
    {
        ModuleDescriptorCatalog.ModuleAssemblies m =
            ModuleDescriptorCatalog.All.Single(x => x.Name == moduleName);

        string[] forbidden =
        [
            m.Presentation.GetName().Name!,
            m.Infrastructure.GetName().Name!,
            "Orbit.Common.Presentation",
            "Orbit.Common.EventBus",
            "Orbit.Common.Infrastructure",
            "Microsoft.EntityFrameworkCore",
            "Npgsql",
            "Microsoft.AspNetCore"
        ];

        TestResult result = Types
            .InAssembly(m.Application)
            .Should()
            .NotHaveDependencyOnAny(forbidden)
            .GetResult();

        Assert.True(
            result.IsSuccessful,
            $"{m.Application.GetName().Name} violated Application layer boundary: {string.Join(", ", result.FailingTypeNames ?? [])}");
    }

    [Theory]
    [MemberData(nameof(ModuleIsolationTests.ModuleNames), MemberType = typeof(ModuleIsolationTests))]
    public void PresentationLayer_ShouldNotDependOn_InfrastructureOrPersistence(string moduleName)
    {
        ModuleDescriptorCatalog.ModuleAssemblies m =
            ModuleDescriptorCatalog.All.Single(x => x.Name == moduleName);

        string[] forbidden =
        [
            m.Infrastructure.GetName().Name!,
            "Orbit.Common.EventBus",
            "Orbit.Common.Infrastructure",
            "Microsoft.EntityFrameworkCore",
            "Npgsql",
            "Dapper"
        ];

        TestResult result = Types
            .InAssembly(m.Presentation)
            .Should()
            .NotHaveDependencyOnAny(forbidden)
            .GetResult();

        Assert.True(
            result.IsSuccessful,
            $"{m.Presentation.GetName().Name} violated Presentation boundary: {string.Join(", ", result.FailingTypeNames ?? [])}");
    }
}

public sealed class CodingConventionsAndDddTests
{
    [Theory]
    [MemberData(nameof(ModuleIsolationTests.ModuleNames), MemberType = typeof(ModuleIsolationTests))]
    public void DomainEntities_ShouldBeSealed_AndHavePrivateParameterlessConstructor(string moduleName)
    {
        ModuleDescriptorCatalog.ModuleAssemblies m =
            ModuleDescriptorCatalog.All.Single(x => x.Name == moduleName);

        IEnumerable<Type> entityTypes = Types
            .InAssembly(m.Domain)
            .That()
            .Inherit(typeof(Entity))
            .And()
            .AreNotAbstract()
            .GetTypes();

        Assert.NotEmpty(entityTypes);

        foreach (Type entityType in entityTypes)
        {
            Assert.True(entityType.IsSealed, $"Entity '{entityType.FullName}' must be sealed.");

            ConstructorInfo[] constructors = entityType.GetConstructors(
                BindingFlags.NonPublic | BindingFlags.Instance);

            bool hasPrivateParameterless = constructors.Any(c => c.IsPrivate && c.GetParameters().Length == 0);
            Assert.True(
                hasPrivateParameterless,
                $"Entity '{entityType.FullName}' must define a private parameterless constructor for EF Core hydration.");
        }
    }

    [Theory]
    [MemberData(nameof(ModuleIsolationTests.ModuleNames), MemberType = typeof(ModuleIsolationTests))]
    public void DomainEvents_And_IntegrationEvents_ShouldBeSealedAndFollowNamingConvention(string moduleName)
    {
        ModuleDescriptorCatalog.ModuleAssemblies m =
            ModuleDescriptorCatalog.All.Single(x => x.Name == moduleName);

        TestResult domainEventResult = Types
            .InAssembly(m.Domain)
            .That()
            .ImplementInterface(typeof(IDomainEvent))
            .And()
            .AreNotAbstract()
            .Should()
            .BeSealed()
            .And()
            .HaveNameEndingWith("DomainEvent", StringComparison.Ordinal)
            .GetResult();

        Assert.True(
            domainEventResult.IsSuccessful,
            $"DomainEvent convention failed in {moduleName}: {string.Join(", ", domainEventResult.FailingTypeNames ?? [])}");

        TestResult integrationEventResult = Types
            .InAssemblies(m.PublicContracts)
            .That()
            .ImplementInterface(typeof(IIntegrationEvent))
            .And()
            .AreNotAbstract()
            .Should()
            .BeSealed()
            .And()
            .HaveNameEndingWith("IntegrationEvent", StringComparison.Ordinal)
            .GetResult();

        Assert.True(
            integrationEventResult.IsSuccessful,
            $"IntegrationEvent convention failed in {moduleName}: {string.Join(", ", integrationEventResult.FailingTypeNames ?? [])}");
    }

    [Theory]
    [MemberData(nameof(ModuleIsolationTests.ModuleNames), MemberType = typeof(ModuleIsolationTests))]
    public void ApplicationHandlersAndValidators_ShouldBeInternalAndSealed(string moduleName)
    {
        ModuleDescriptorCatalog.ModuleAssemblies m =
            ModuleDescriptorCatalog.All.Single(x => x.Name == moduleName);

        TestResult commandHandlers = Types
            .InAssembly(m.Application)
            .That()
            .ImplementInterface(typeof(ICommandHandler<>))
            .Or()
            .ImplementInterface(typeof(ICommandHandler<,>))
            .Should()
            .BeSealed()
            .And()
            .NotBePublic()
            .And()
            .HaveNameEndingWith("CommandHandler", StringComparison.Ordinal)
            .GetResult();

        Assert.True(
            commandHandlers.IsSuccessful,
            $"CommandHandlers must be internal sealed *CommandHandler in {moduleName}: {string.Join(", ", commandHandlers.FailingTypeNames ?? [])}");

        TestResult queryHandlers = Types
            .InAssembly(m.Application)
            .That()
            .ImplementInterface(typeof(IQueryHandler<,>))
            .Should()
            .BeSealed()
            .And()
            .NotBePublic()
            .And()
            .HaveNameEndingWith("QueryHandler", StringComparison.Ordinal)
            .GetResult();

        Assert.True(
            queryHandlers.IsSuccessful,
            $"QueryHandlers must be internal sealed *QueryHandler in {moduleName}: {string.Join(", ", queryHandlers.FailingTypeNames ?? [])}");
    }

    [Theory]
    [MemberData(nameof(ModuleIsolationTests.ModuleNames), MemberType = typeof(ModuleIsolationTests))]
    public void Endpoints_ShouldBeInternalSealed_AndEndWithEndpoint(string moduleName)
    {
        ModuleDescriptorCatalog.ModuleAssemblies m =
            ModuleDescriptorCatalog.All.Single(x => x.Name == moduleName);

        TestResult endpointResult = Types
            .InAssembly(m.Presentation)
            .That()
            .ImplementInterface(typeof(IEndpoint))
            .Should()
            .BeSealed()
            .And()
            .NotBePublic()
            .And()
            .HaveNameEndingWith("Endpoint", StringComparison.Ordinal)
            .GetResult();

        Assert.True(
            endpointResult.IsSuccessful,
            $"Endpoints in {moduleName} must be internal sealed *Endpoint: {string.Join(", ", endpointResult.FailingTypeNames ?? [])}");
    }
}
