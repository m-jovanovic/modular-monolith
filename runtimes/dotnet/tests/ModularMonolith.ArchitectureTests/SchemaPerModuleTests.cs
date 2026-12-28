using System.Text.RegularExpressions;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Infrastructure;
using Microsoft.EntityFrameworkCore.Metadata;
using Microsoft.EntityFrameworkCore.Migrations;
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

        // A module that is missing here would never be checked.
        Assert.Equal(ModuleDescriptorCatalog.All.Select(m => m.Name), contexts.Select(c => c.Module));

        foreach ((string module, string expectedSchema, DbContext context) in contexts)
        {
            using (context)
            {
                Assert.Equal(expectedSchema, context.Model.GetDefaultSchema());
                var migrations = context.GetService<IMigrationsAssembly>();
                string expectedNamespace = $"{context.GetType().Namespace}.Migrations";
                // A project built from the template adds a migration for each schema change. That the template itself
                // ships one per module is checked by scripts/SyncRuntimeSchemas.cs and the conformance suite.
                Assert.NotEmpty(migrations.Migrations);
                Assert.All(migrations.Migrations.Values, migration => Assert.Equal(expectedNamespace, migration.Namespace));
                Assert.Equal(expectedNamespace, migrations.ModelSnapshot?.GetType().Namespace);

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

        string[] csFiles = Directory.GetFiles(moduleFolder, "*.cs", SearchOption.AllDirectories)
            .Where(path => !path.Contains($"{Path.DirectorySeparatorChar}Migrations{Path.DirectorySeparatorChar}", StringComparison.OrdinalIgnoreCase) &&
                           !path.Contains($"{Path.DirectorySeparatorChar}obj{Path.DirectorySeparatorChar}", StringComparison.OrdinalIgnoreCase))
            .ToArray();

        Regex sqlLiteralRegex = SqlStringLiteralRegex();
        Regex sqlTableClauseRegex = SqlTableClauseRegex();
        Regex sqlUpdateStatementRegex = SqlUpdateStatementRegex();

        foreach (string file in csFiles)
        {
            string source = File.ReadAllText(file);
            foreach (Match literalMatch in sqlLiteralRegex.Matches(source))
            {
                string literal = literalMatch.Value.Replace("\\\"", "\"", StringComparison.Ordinal);
                if (!SqlStatementRegex().IsMatch(literal) && !sqlUpdateStatementRegex.IsMatch(literal))
                {
                    continue;
                }

                IEnumerable<Match> tableReferences = sqlTableClauseRegex.Matches(literal)
                    .Concat(SqlCommaTableRegex().Matches(literal))
                    .Concat(sqlUpdateStatementRegex.Matches(literal));
                foreach (Match match in tableReferences)
                {
                    string schemaToken = match.Groups["schema"].Value;
                    string tableToken = match.Groups["table"].Value;

                    Assert.False(
                        string.IsNullOrWhiteSpace(schemaToken),
                        $"Unqualified SQL table reference '{tableToken}' found in {Path.GetRelativePath(root, file)}. Always prefix tables with '{current.Schema}.'.");

                    Assert.True(
                        string.Equals(schemaToken, current.Schema, StringComparison.OrdinalIgnoreCase),
                        $"Cross-schema SQL violation in module '{moduleName}' ({Path.GetRelativePath(root, file)}): referenced '{schemaToken}.{tableToken}', but module owns only '{current.Schema}'.");
                }
            }
        }
    }

    [Theory]
    [InlineData("SELECT\tid FROM \"orders\" . \"orders\"")]
    [InlineData("DELETE\nFROM orders.\"orders\"")]
    [InlineData("INSERT\nINTO \"orders\".orders (id) VALUES (@Id)")]
    public void SqlTableScanner_FindsQuotedTablesAndMultilineClauses(string sql)
    {
        Assert.Matches(SqlStatementRegex(), sql);
        Match match = Assert.Single(SqlTableClauseRegex().Matches(sql));
        Assert.Equal("orders", match.Groups["schema"].Value);
        Assert.Equal("orders", match.Groups["table"].Value);
    }

    [Theory]
    [InlineData("UPDATE orders.orders SET status = @Status WHERE id = @Id", "orders", "orders")]
    [InlineData("UPDATE inventory.stock_items AS s\n    SET quantity_on_hand = v.quantity_on_hand", "inventory", "stock_items")]
    [InlineData("update shipments.shipments s set status = @Status", "shipments", "shipments")]
    [InlineData("UPDATE \"unknown\" . \"items\" AS i SET name = @Name", "unknown", "items")]
    [InlineData("UPDATE orders SET status = @Status", "", "orders")]
    public void SqlUpdateScanner_FindsTheUpdatedTable(string sql, string expectedSchema, string expectedTable)
    {
        Match match = Assert.Single(SqlUpdateStatementRegex().Matches(sql));

        Assert.Equal(expectedSchema, match.Groups["schema"].Value);
        Assert.Equal(expectedTable, match.Groups["table"].Value);
    }

    [Theory]
    [InlineData("SELECT id FROM orders.orders WHERE id = @Id FOR UPDATE")]
    [InlineData("SELECT id FROM users.users u WHERE u.id = @Id FOR NO KEY UPDATE OF u")]
    [InlineData("INSERT INTO orders.customers (id, first_name) VALUES (@Id, @FirstName)\nON CONFLICT (id) DO UPDATE\nSET first_name = EXCLUDED.first_name")]
    public void SqlUpdateScanner_IgnoresRowLocksAndUpserts(string sql)
    {
        Assert.Empty(SqlUpdateStatementRegex().Matches(sql));
    }

    [Theory]
    [InlineData("SELECT 1 FROM orders.orders o, users.users u WHERE u.id = o.customer_id", "users", "users")]
    [InlineData("SELECT 1 FROM orders.orders,\n    customers", "", "customers")]
    [InlineData("SELECT 1 FROM orders.orders o, \"users\" . \"users\" u", "users", "users")]
    [InlineData("SELECT 1 FROM \"orders\".\"orders\" AS \"o\", \"users\" u", "", "users")]
    public void SqlCommaScanner_FindsTheLaterTablesOfAFromList(string sql, string expectedSchema, string expectedTable)
    {
        Match match = Assert.Single(SqlCommaTableRegex().Matches(sql));

        Assert.Equal(expectedSchema, match.Groups["schema"].Value);
        Assert.Equal(expectedTable, match.Groups["table"].Value);
    }

    [Theory]
    [InlineData("SELECT o.id, o.status FROM orders.orders o WHERE o.id IN (1, 2) ORDER BY o.id, o.status")]
    [InlineData("SELECT 1 FROM orders.orders o, unnest(@Ids) AS ids")]
    public void SqlCommaScanner_IgnoresColumnListsAndFunctions(string sql)
    {
        Assert.Empty(SqlCommaTableRegex().Matches(sql));
    }

    [GeneratedRegex("\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\r\\n])*\"", RegexOptions.Compiled)]
    private static partial Regex SqlStringLiteralRegex();

    [GeneratedRegex(@"\b(?:SELECT|INSERT\s+INTO|DELETE\s+FROM)\b", RegexOptions.IgnoreCase)]
    private static partial Regex SqlStatementRegex();

    private const string TableReference = @"(?:""?(?<schema>[a-zA-Z_][a-zA-Z0-9_]*)""?\s*\.\s*)?""?(?<table>[a-zA-Z_][a-zA-Z0-9_]*)\b""?";

    [GeneratedRegex(@"\b(?:FROM|JOIN|INTO)\s+" + TableReference, RegexOptions.IgnoreCase)]
    private static partial Regex SqlTableClauseRegex();

    /// <summary>The second and later tables of <c>FROM a, b</c>.</summary>
    private const string FromSource = @"""?\w+""?(?:\s*\.\s*""?\w+""?)?(?:\s+(?:AS\s+)?""?\w+""?)?";

    [GeneratedRegex(@"(?<=\bFROM\s+" + FromSource + @"(?:\s*,\s*" + FromSource + @")*\s*,\s*)(?!LATERAL\b)" + TableReference + @"(?!\s*\()", RegexOptions.IgnoreCase)]
    private static partial Regex SqlCommaTableRegex();

    /// <summary>
    /// <c>UPDATE [schema.]table [[AS] alias] SET</c>. Row locks (<c>FOR UPDATE</c>, <c>FOR NO KEY UPDATE</c>) and
    /// upserts (<c>ON CONFLICT ... DO UPDATE SET</c>) are not table references and never match.
    /// </summary>
    [GeneratedRegex(@"(?<!\b(?:FOR|KEY|DO)\s+)\bUPDATE\s+" + TableReference + @"(?:\s+(?:AS\s+)?[a-zA-Z_][a-zA-Z0-9_]*)?\s+SET\b", RegexOptions.IgnoreCase)]
    private static partial Regex SqlUpdateStatementRegex();
}
