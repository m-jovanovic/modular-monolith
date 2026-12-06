using System.Text.RegularExpressions;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata;
using ModularMonolith.Common.Inbox;
using ModularMonolith.Common.Outbox;
using ModularMonolith.Modules.Catalog.Database;
using ModularMonolith.Modules.Inventory.Database;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Shipments.Database;
using ModularMonolith.Modules.Users.Database;
using Xunit;

namespace ModularMonolith.ArchitectureTests;

public sealed partial class SchemaPerModuleTests
{
    private const string DummyConnectionString = "Host=localhost;Database=modular_monolith_schema_verification;Username=postgres;Password=postgres";

    [Fact]
    public void EveryModule_MustOwnAUniqueNonPublicSchema()
    {
        string[] schemas = ModuleDescriptorCatalog.All.Select(m => m.Schema).ToArray();

        Assert.All(schemas, schema =>
        {
            Assert.False(string.IsNullOrWhiteSpace(schema));
            Assert.NotEqual("public", schema, StringComparer.OrdinalIgnoreCase);
            Assert.Matches("^[a-z][a-z0-9_]*$", schema);
        });

        Assert.Equal(schemas.Length, schemas.Distinct(StringComparer.OrdinalIgnoreCase).Count());
    }

    [Fact]
    public void EveryModuleDbContext_MustMapAllEntitiesAndOutboxInboxToItsOwnedSchemaInSnakeCase()
    {
        (string Module, string ExpectedSchema, DbContext Context)[] contexts =
        [
            ("Users", ModularMonolith.Modules.Users.Database.Schemas.Users, BuildContext<UsersDbContext>((o) => new UsersDbContext(o))),
            ("Catalog", ModularMonolith.Modules.Catalog.Database.Schemas.Catalog, BuildContext<CatalogDbContext>((o) => new CatalogDbContext(o))),
            ("Inventory", ModularMonolith.Modules.Inventory.Database.Schemas.Inventory, BuildContext<InventoryDbContext>((o) => new InventoryDbContext(o))),
            ("Orders", ModularMonolith.Modules.Orders.Database.Schemas.Orders, BuildContext<OrdersDbContext>((o) => new OrdersDbContext(o))),
            ("Shipments", ModularMonolith.Modules.Shipments.Database.Schemas.Shipments, BuildContext<ShipmentsDbContext>((o) => new ShipmentsDbContext(o)))
        ];

        foreach ((string module, string expectedSchema, DbContext context) in contexts)
        {
            using (context)
            {
                Assert.Equal(expectedSchema, context.Model.GetDefaultSchema());

                IEntityType[] entityTypes = context.Model.GetEntityTypes().ToArray();
                Assert.NotEmpty(entityTypes);

                // Every module MUST include Outbox & Inbox tables in its own schema
                Assert.Contains(entityTypes, e => e.ClrType == typeof(OutboxMessage));
                Assert.Contains(entityTypes, e => e.ClrType == typeof(OutboxMessageConsumer));
                Assert.Contains(entityTypes, e => e.ClrType == typeof(InboxMessage));
                Assert.Contains(entityTypes, e => e.ClrType == typeof(InboxMessageConsumer));

                foreach (IEntityType entityType in entityTypes)
                {
                    string? tableName = entityType.GetTableName();
                    string? schema = entityType.GetSchema();

                    Assert.False(
                        string.IsNullOrWhiteSpace(tableName),
                        $"Entity '{entityType.DisplayName()}' in module '{module}' has no mapped table name.");

                    Assert.Equal(expectedSchema, schema);
                    Assert.Matches("^[a-z][a-z0-9_]*$", tableName);

                    StoreObjectIdentifier tableObject = StoreObjectIdentifier.Table(tableName, schema);
                    foreach (IProperty property in entityType.GetProperties())
                    {
                        string? columnName = property.GetColumnName(tableObject);
                        if (columnName is null || string.Equals(columnName, "xmin", StringComparison.Ordinal))
                        {
                            continue;
                        }

                        Assert.Matches("^[a-z][a-z0-9_]*$", columnName);
                    }
                }
            }
        }

        static TContext BuildContext<TContext>(Func<DbContextOptions<TContext>, TContext> factory)
            where TContext : DbContext
        {
            DbContextOptions<TContext> options = new DbContextOptionsBuilder<TContext>()
                .UseNpgsql(DummyConnectionString)
                .UseSnakeCaseNamingConvention()
                .Options;

            return factory(options);
        }
    }

    [Theory]
    [MemberData(nameof(ModuleIsolationTests.ModuleNames), MemberType = typeof(ModuleIsolationTests))]
    public void ModuleSqlQueries_MustExplicitlyTargetOnlyOwnedSchema_AndNeverTouchPublicOrOtherSchemas(string moduleName)
    {
        ModuleDescriptorCatalog.ModuleDescriptor current =
            ModuleDescriptorCatalog.All.Single(m => m.Name == moduleName);

        string root = ModuleDescriptorCatalog.FindRepositoryRoot();
        string moduleFolder = Path.Combine(root, "src", "Api", "Modules", moduleName);
        Assert.True(Directory.Exists(moduleFolder));

        HashSet<string> allKnownSchemas = ModuleDescriptorCatalog.All
            .Select(m => m.Schema)
            .Append("public")
            .ToHashSet(StringComparer.OrdinalIgnoreCase);

        string[] csFiles = Directory.GetFiles(moduleFolder, "*.cs", SearchOption.AllDirectories)
            .Where(path => !path.Contains($"{Path.DirectorySeparatorChar}Migrations{Path.DirectorySeparatorChar}", StringComparison.OrdinalIgnoreCase) &&
                           !path.Contains($"{Path.DirectorySeparatorChar}obj{Path.DirectorySeparatorChar}", StringComparison.OrdinalIgnoreCase))
            .ToArray();

        Regex sqlLiteralRegex = SqlStringLiteralRegex();
        Regex sqlTableClauseRegex = SqlTableClauseRegex();

        foreach (string file in csFiles)
        {
            string source = File.ReadAllText(file);
            foreach (Match literalMatch in sqlLiteralRegex.Matches(source))
            {
                string literal = literalMatch.Value;
                if (!ContainsSqlStatementKeyword(literal))
                {
                    continue;
                }

                foreach (Match match in sqlTableClauseRegex.Matches(literal))
                {
                    string schemaToken = match.Groups["schema"].Value;
                    string tableToken = match.Groups["table"].Value;

                    Assert.False(
                        string.IsNullOrWhiteSpace(schemaToken),
                        $"Unqualified SQL table reference '{tableToken}' found in {Path.GetRelativePath(root, file)}. Always prefix tables with '{current.Schema}.'.");

                    if (allKnownSchemas.Contains(schemaToken))
                    {
                        Assert.True(
                            string.Equals(schemaToken, current.Schema, StringComparison.OrdinalIgnoreCase),
                            $"Cross-schema SQL violation in module '{moduleName}' ({Path.GetRelativePath(root, file)}): referenced '{schemaToken}.{tableToken}', but module owns only '{current.Schema}'.");
                    }
                }
            }
        }

        static bool ContainsSqlStatementKeyword(string text) =>
            text.Contains("SELECT ", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("SELECT\n", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("SELECT\r", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("INSERT INTO", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("DELETE FROM", StringComparison.OrdinalIgnoreCase);
    }

    [GeneratedRegex("\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\r\\n])*\"", RegexOptions.Compiled)]
    private static partial Regex SqlStringLiteralRegex();

    [GeneratedRegex(@"\b(?:FROM|JOIN|INTO)\s+(?:(?<schema>[a-zA-Z_][a-zA-Z0-9_]*)\.)?(?<table>[a-zA-Z_][a-zA-Z0-9_]*)\b", RegexOptions.IgnoreCase)]
    private static partial Regex SqlTableClauseRegex();
}
