#:property PublishAot=false
#:property ImplicitUsings=enable
#:property Nullable=enable

using System.Text;
using System.Text.RegularExpressions;

string repoRoot = FindRepoRoot();

if (args.Length == 0 || args[0] is "help" or "--help" or "-h")
{
    PrintHelp();
    return 0;
}

return args[0].ToLowerInvariant() switch
{
    "list" => ListRuntimes(repoRoot),
    "audit-sql" => AuditSqlAcrossRuntimes(repoRoot, ParseOption(args, "--runtime") ?? "all"),
    "scaffold" => ScaffoldPolyglotModule(repoRoot, args),
    _ => UnknownCommand(args[0])
};

static int ListRuntimes(string root)
{
    (string Id, string Platform, string ChannelPrimitive, string Dockerfile)[] descriptors =
    [
        ("dotnet", ".NET 11 (C# 15)", "System.Threading.Channels", "runtimes/dotnet/Dockerfile"),
        ("rust", "Rust (Cargo Workspace)", "tokio::sync::mpsc::channel", "runtimes/rust/Dockerfile"),
        ("go", "Go 1.27", "Buffered chan Envelope", "runtimes/go/Dockerfile"),
        ("typescript", "TypeScript 7 (Node 26 LTS)", "BoundedAsyncChannel<Envelope>", "runtimes/typescript/Dockerfile"),
        ("python", "Python 3.15", "asyncio.Queue(maxsize)", "runtimes/python/Dockerfile"),
        ("java", "Java 27 (Virtual Threads)", "LinkedBlockingQueue<Envelope>", "runtimes/java/Dockerfile"),
        ("kotlin", "Kotlin 2.5 (Coroutines)", "Channel<Envelope>(capacity)", "runtimes/kotlin/Dockerfile")
    ];

    Console.WriteLine("Polyglot Modular Monolith Runtimes");
    Console.WriteLine(new string('=', 116));
    Console.WriteLine($"{"Runtime",-12} {"Language / Platform",-28} {"Bounded Channel",-28} {"Status",-10} {"Dockerfile"}");
    Console.WriteLine(new string('-', 116));

    foreach ((string id, string platform, string channel, string dockerfile) in descriptors)
    {
        bool ready = File.Exists(Path.Combine(root, dockerfile.Replace('/', Path.DirectorySeparatorChar)));
        Console.WriteLine($"{id,-12} {platform,-28} {channel,-28} {(ready ? "READY" : "MISSING"),-10} {dockerfile}");
    }

    Console.WriteLine();
    Console.WriteLine("Boot any runtime against shared PostgreSQL 18 + Traefik v3 + Grafana OTel + React 19 UI:");
    Console.WriteLine("  APP_RUNTIME=<dotnet|rust|go|typescript|python|java|kotlin> docker compose up -d --build");
    return 0;
}

static int AuditSqlAcrossRuntimes(string root, string runtimeFilter)
{
    HashSet<string> knownSchemas = new(StringComparer.OrdinalIgnoreCase)
    {
        "users", "catalog", "inventory", "orders", "shipments", "public"
    };

    // Dynamically include any scaffolded module directories too
    string dotnetModulesDir = Path.Combine(root, "runtimes", "dotnet", "src", "Api", "Modules");
    if (Directory.Exists(dotnetModulesDir))
    {
        foreach (string dir in Directory.GetDirectories(dotnetModulesDir))
        {
            knownSchemas.Add(ToSnakeCase(Path.GetFileName(dir)));
        }
    }

    List<(string Runtime, string ModuleDir, string Ext)> targets = [];
    void AddTarget(string rt, string path, string ext)
    {
        if (runtimeFilter.Equals("all", StringComparison.OrdinalIgnoreCase) ||
            runtimeFilter.Equals(rt, StringComparison.OrdinalIgnoreCase))
        {
            string full = Path.Combine(root, path.Replace('/', Path.DirectorySeparatorChar));
            if (Directory.Exists(full))
            {
                targets.Add((rt, full, ext));
            }
        }
    }

    AddTarget("dotnet", "runtimes/dotnet/src/Api/Modules", "*.cs");
    AddTarget("rust", "runtimes/rust/crates/modules/src", "*.rs");
    AddTarget("go", "runtimes/go/internal/modules", "*.go");
    AddTarget("typescript", "runtimes/typescript/src/modules", "*.ts");
    AddTarget("python", "runtimes/python/modular_monolith/modules", "*.py");
    AddTarget("java", "runtimes/java/src/main/java/io/modularmonolith/modules", "*.java");
    AddTarget("kotlin", "runtimes/kotlin/src/main/kotlin/io/modularmonolith/modules", "*.kt");
    if (targets.Count == 0)
    {
        Console.Error.WriteLine($"No module sources found for runtime '{runtimeFilter}'. Choose all, dotnet, rust, go, typescript, python, java or kotlin.");
        return 1;
    }

    Regex literalRegex = new("\"\"\"[\\s\\S]*?\"\"\"|`[\\s\\S]*?`|r#*\"[\\s\\S]*?\"#*|\"(?:\\\\.|[^\"\\\\\\r\\n])*\"|'(?:\\\\.|[^'\\\\\\r\\n])*'", RegexOptions.Compiled, TimeSpan.FromSeconds(2));
    const string TableReference = @"(?:""?(?<schema>[a-zA-Z_][a-zA-Z0-9_]*)""?\s*\.\s*)?""?(?<table>[a-zA-Z_][a-zA-Z0-9_]*)\b""?";
    Regex sqlClauseRegex = new(@"\b(?:FROM|JOIN|INTO)\s+" + TableReference, RegexOptions.IgnoreCase | RegexOptions.Compiled, TimeSpan.FromSeconds(2));
    // UPDATE [schema.]table [[AS] alias] SET, but not FOR UPDATE or ON CONFLICT DO UPDATE SET.
    Regex sqlUpdateRegex = new(@"(?<!\b(?:FOR|KEY|DO)\s+)\bUPDATE\s+" + TableReference + @"(?:\s+(?:AS\s+)?[a-zA-Z_][a-zA-Z0-9_]*)?\s+SET\b", RegexOptions.IgnoreCase | RegexOptions.Compiled, TimeSpan.FromSeconds(2));
    // The second and later tables of "FROM a, b".
    const string FromSource = @"""?\w+""?(?:\s*\.\s*""?\w+""?)?(?:\s+(?:AS\s+)?""?\w+""?)?";
    Regex sqlCommaTableRegex = new(@"(?<=\bFROM\s+" + FromSource + @"(?:\s*,\s*" + FromSource + @")*\s*,\s*)(?!LATERAL\b)" + TableReference + @"(?!\s*\()", RegexOptions.IgnoreCase | RegexOptions.Compiled, TimeSpan.FromSeconds(2));
    HashSet<string> ignoredTokens = new(StringComparer.OrdinalIgnoreCase)
    {
        "UNNEST", "VALUES", "LATERAL", "JSONB_ARRAY_ELEMENTS", "GENERATE_SERIES", "STDIN"
    };

    int scannedFiles = 0;
    List<string> violations = [];

    foreach ((string rt, string modulesRoot, string pattern) in targets)
    {
        foreach (string moduleDir in Directory.GetDirectories(modulesRoot))
        {
            string moduleName = Path.GetFileName(moduleDir);
            // A Java package has no underscores: customersupport owns the schema customer_support.
            string ownedSchema = knownSchemas.FirstOrDefault(s => s.Replace("_", "", StringComparison.Ordinal) == moduleName) ?? ToSnakeCase(moduleName);
            knownSchemas.Add(ownedSchema);

            string[] files = Directory.GetFiles(moduleDir, pattern, SearchOption.AllDirectories)
                .Where(f => !f.Contains($"{Path.DirectorySeparatorChar}Migrations{Path.DirectorySeparatorChar}", StringComparison.OrdinalIgnoreCase) &&
                            !f.Contains($"{Path.DirectorySeparatorChar}obj{Path.DirectorySeparatorChar}", StringComparison.OrdinalIgnoreCase) &&
                            !f.Contains($"{Path.DirectorySeparatorChar}target{Path.DirectorySeparatorChar}", StringComparison.OrdinalIgnoreCase) &&
                            !f.Contains($"{Path.DirectorySeparatorChar}dist{Path.DirectorySeparatorChar}", StringComparison.OrdinalIgnoreCase) &&
                            !f.EndsWith("_test.go", StringComparison.OrdinalIgnoreCase))
                .ToArray();

            foreach (string file in files)
            {
                string content = File.ReadAllText(file);
                if (content.StartsWith("// Generated by scripts/SyncRuntimeSchemas.cs", StringComparison.Ordinal))
                {
                    // Generated DDL from the module's EF Core migration, like the Migrations folders skipped above.
                    continue;
                }

                scannedFiles++;
                foreach (Match lit in literalRegex.Matches(content))
                {
                    string val = lit.Value.Replace("\\\"", "\"", StringComparison.Ordinal);
                    IEnumerable<Match> clauses = sqlUpdateRegex.Matches(val);
                    if (LooksLikeSql(val))
                    {
                        clauses = clauses.Concat(sqlClauseRegex.Matches(val)).Concat(sqlCommaTableRegex.Matches(val));
                    }

                    foreach (Match clause in clauses)
                    {
                        string schema = clause.Groups["schema"].Value;
                        string table = clause.Groups["table"].Value;
                        if (ignoredTokens.Contains(table))
                        {
                            continue;
                        }

                        string rel = Path.GetRelativePath(root, file);
                        if (string.IsNullOrWhiteSpace(schema))
                        {
                            violations.Add($"[{rt}] Unqualified SQL table '{table}' in {rel} (must prefix '{ownedSchema}.{table}').");
                        }
                        else if (knownSchemas.Contains(schema) && !schema.Equals(ownedSchema, StringComparison.OrdinalIgnoreCase))
                        {
                            violations.Add($"[{rt}] Cross-schema SQL leak in {rel}: module '{moduleName}' referenced '{schema}.{table}' (owns only '{ownedSchema}').");
                        }
                    }
                }
            }
        }
    }

    violations.AddRange(FindSchemaCopyDrift(root));

    if (violations.Count > 0)
    {
        Console.Error.WriteLine($"SQL Schema-per-Module Audit FAILED ({violations.Count} violation(s) across {scannedFiles} files):");
        foreach (string v in violations)
        {
            Console.Error.WriteLine("  - " + v);
        }

        return 1;
    }

    Console.WriteLine($"SQL Schema-per-Module Audit PASSED: 0 cross-schema or unqualified SQL references across {scannedFiles} module source files ({targets.Count} runtime(s)).");
    return 0;
}

// The schema files of the other runtimes are generated from the module's EF Core migration, so they must name that
// migration and hold the same SQL. This catches a hand edit in milliseconds, without building .NET; CI also runs
// SyncRuntimeSchemas.cs --check, which compares them with the migration itself.
static IEnumerable<string> FindSchemaCopyDrift(string root)
{
    const string Fix =
        "Never edit this file: change the .NET entities, then run 'dotnet run scripts/SyncRuntimeSchemas.cs -- --regenerate <Module>' (AGENTS.md, 'Schema changes').";

    string modulesDir = Path.Combine(root, "runtimes", "dotnet", "src", "Api", "Modules");
    foreach (string moduleDir in Directory.Exists(modulesDir) ? Directory.GetDirectories(modulesDir) : [])
    {
        string migrationsDir = Path.Combine(moduleDir, "Database", "Migrations");
        string? migrationId = Directory.Exists(migrationsDir)
            ? Directory.GetFiles(migrationsDir, "*_InitialCreate.cs").Select(Path.GetFileNameWithoutExtension).SingleOrDefault()
            : null;
        string schemasFile = Path.Combine(moduleDir, "Database", "Schemas.cs");
        if (migrationId is null || !File.Exists(schemasFile))
        {
            continue;
        }

        string schema = Regex.Match(File.ReadAllText(schemasFile), @"const string \w+ = ""([a-z][a-z0-9_]*)""", RegexOptions.None, TimeSpan.FromSeconds(1)).Groups[1].Value;
        string[] copies =
        [
            $"runtimes/go/internal/modules/{schema}/database/schema.sql",
            $"runtimes/rust/crates/modules/src/{schema}/database/schema.sql",
            $"runtimes/python/modular_monolith/modules/{schema}/database/schema.sql",
            $"runtimes/java/src/main/resources/db/{schema}.sql",
            $"runtimes/kotlin/src/main/resources/db/{schema}.sql",
            $"runtimes/typescript/src/modules/{schema}/database/schema-sql.ts",
        ];

        (string Path, string Sql)[] found = copies
            .Where(copy => File.Exists(Path.Combine(root, copy)))
            .Select(copy => (copy, ReadSchemaSql(Path.Combine(root, copy))))
            .ToArray();
        string? agreed = found.GroupBy(f => f.Sql).OrderByDescending(g => g.Count()).FirstOrDefault()?.Key;

        foreach ((string path, string sql) in found)
        {
            if (!sql.Contains($"EF Core migration {migrationId}.", StringComparison.Ordinal))
            {
                yield return $"[schema] {path} was not generated from {migrationId}. {Fix}";
            }
            else if (sql != agreed)
            {
                yield return $"[schema] {path} differs from the same module's schema in the other runtimes. {Fix}";
            }
        }
    }

    static string ReadSchemaSql(string path)
    {
        string text = File.ReadAllText(path).Replace("\r\n", "\n", StringComparison.Ordinal);
        const string TypeScriptStart = "String.raw`\n";
        int start = path.EndsWith(".ts", StringComparison.Ordinal) ? text.IndexOf(TypeScriptStart, StringComparison.Ordinal) : -1;
        return start < 0 ? text : text[(start + TypeScriptStart.Length)..text.LastIndexOf('`')];
    }
}

static int ScaffoldPolyglotModule(string root, string[] cmdArgs)
{
    if (cmdArgs.Length < 2)
    {
        Console.Error.WriteLine("Usage: dotnet run scripts/PolyglotCli.cs -- scaffold <ModuleName> [schema_name] [--runtime <rust|go|typescript|python|java|kotlin>]");
        return 1;
    }

    string moduleName = cmdArgs[1];
    if (!Regex.IsMatch(moduleName, "^[A-Z][a-zA-Z0-9]+$", RegexOptions.None, TimeSpan.FromSeconds(1)))
    {
        Console.Error.WriteLine("ModuleName must be PascalCase (e.g., Billing).");
        return 1;
    }

    string? positionalSchema = cmdArgs.Length >= 3 && !cmdArgs[2].StartsWith("--", StringComparison.Ordinal)
        ? cmdArgs[2]
        : null;
    string schemaName = string.IsNullOrWhiteSpace(positionalSchema) ? ToSnakeCase(moduleName) : positionalSchema.ToLowerInvariant();
    string runtime = (ParseOption(cmdArgs, "--runtime") ?? "typescript").ToLowerInvariant();
    if (!Regex.IsMatch(schemaName, @"^[a-z][a-z0-9_]*\z", RegexOptions.None, TimeSpan.FromSeconds(1)) || schemaName == "public")
    {
        Console.Error.WriteLine("Use a module-specific schema name with letters, digits and underscores, starting with a letter.");
        return 1;
    }

    string? modulePath = runtime switch
    {
        "rust" => $"runtimes/rust/crates/modules/src/{schemaName}",
        "go" => $"runtimes/go/internal/modules/{schemaName}",
        "typescript" => $"runtimes/typescript/src/modules/{schemaName}",
        "python" => $"runtimes/python/modular_monolith/modules/{schemaName}",
        "java" => $"runtimes/java/src/main/java/io/modularmonolith/modules/{schemaName.Replace("_", "")}",
        "kotlin" => $"runtimes/kotlin/src/main/kotlin/io/modularmonolith/modules/{schemaName.Replace("_", "")}",
        _ => null
    };
    if (modulePath is null)
    {
        Console.Error.WriteLine($"Unsupported runtime '{runtime}'. Choose rust, go, typescript, python, java, or kotlin (use new-module.ps1/sh default for dotnet).");
        return 1;
    }

    string modDir = Path.Combine(root, modulePath);
    if (Path.Exists(modDir))
    {
        Console.Error.WriteLine($"Error: Module directory already exists at {modulePath}");
        return 1;
    }

    // Two scaffolders may both pass the existence check. Only publish a complete directory into a free path.
    string staging = Path.Combine(Path.GetDirectoryName(modDir)!, $".scaffold-{Guid.NewGuid():N}");
    Directory.CreateDirectory(staging);
    string language;
    try
    {
        language = WriteModuleFiles(staging, runtime, moduleName, schemaName);
        Directory.Move(staging, modDir);
    }
    catch (IOException) when (Path.Exists(modDir))
    {
        Console.Error.WriteLine($"Error: Module directory already exists at {modulePath}");
        return 1;
    }
    finally
    {
        if (Directory.Exists(staging))
        {
            Directory.Delete(staging, recursive: true);
        }
    }

    if (runtime == "rust")
    {
        string libRs = Path.Combine(root, "runtimes", "rust", "crates", "modules", "src", "lib.rs");
        if (File.Exists(libRs) && !File.ReadAllText(libRs).Contains($"pub mod {schemaName};", StringComparison.Ordinal))
        {
            File.AppendAllText(libRs, $"pub mod {schemaName};\n", new UTF8Encoding(false));
        }
    }

    Console.WriteLine($"Scaffolded {language} module '{moduleName}' (schema '{schemaName}') at {Path.GetRelativePath(root, modDir)}");
    PrintSchemaNextSteps(moduleName);
    return 0;
}

static string WriteModuleFiles(string modDir, string runtime, string moduleName, string schemaName)
{
    UTF8Encoding utf8 = new(false);
    switch (runtime)
    {
        case "rust":
            {
                // One modular-monolith-modules crate; a module is a folder with contracts/, domain/, features/, database/ and a mod.rs root.
                foreach (string part in new[] { "contracts", "domain", "features", "database" })
                {
                    Directory.CreateDirectory(Path.Combine(modDir, part));
                    File.WriteAllText(Path.Combine(modDir, part, "mod.rs"), $"//! {moduleName} {part}.\n", utf8);
                }
                File.WriteAllText(
                    Path.Combine(modDir, "mod.rs"),
                    $"//! {moduleName} module root. Other modules may only use `contracts`.\n\npub mod contracts;\npub mod database;\npub mod domain;\npub mod features;\n\npub const SCHEMA_NAME: &str = \"{schemaName}\";\n",
                    utf8);
                return "Rust";
            }
        case "go":
            {
                // A module is contracts/domain/features/database packages plus module.go at the module root.
                string pkg = schemaName.Replace("_", "");
                foreach (string part in new[] { "contracts", "domain", "features", "database" })
                {
                    string pkgDir = Path.Combine(modDir, part);
                    Directory.CreateDirectory(pkgDir);
                    File.WriteAllText(Path.Combine(pkgDir, $"{part}.go"), $"// Package {part} holds the {moduleName} module's {part}.\npackage {part}\n", utf8);
                }
                File.WriteAllText(
                    Path.Combine(modDir, "module.go"),
                    $"// Package {pkg} is the {moduleName} module root. Other modules may only import its contracts package.\npackage {pkg}\n\n// SchemaName is the PostgreSQL schema owned by this module.\nconst SchemaName = \"{schemaName}\"\n",
                    utf8);
                return "Go";
            }
        case "typescript":
            {
                foreach (string folder in new[] { "contracts", "domain", "features", "database" })
                {
                    Directory.CreateDirectory(Path.Combine(modDir, folder));
                }
                File.WriteAllText(Path.Combine(modDir, "contracts", "index.ts"), "// Integration events and read-only APIs other modules may import.\nexport {};\n", utf8);
                File.WriteAllText(Path.Combine(modDir, "domain", "index.ts"), "// Aggregates, value objects, domain events and errors. No SQL, HTTP or framework imports.\nexport {};\n", utf8);
                File.WriteAllText(Path.Combine(modDir, "database", "schema.ts"), $"export const SCHEMA_NAME = \"{schemaName}\" as const;\n", utf8);
                File.WriteAllText(
                    Path.Combine(modDir, "index.ts"),
                    $"// {moduleName} module root: the only file (with contracts/) the host may import.\nexport {{ SCHEMA_NAME }} from \"./database/schema.js\";\n",
                    utf8);
                return "TypeScript";
            }
        case "python":
            {
                Directory.CreateDirectory(modDir);
                foreach (string folder in new[] { "contracts", "domain", "features", "database" })
                {
                    Directory.CreateDirectory(Path.Combine(modDir, folder));
                    File.WriteAllText(Path.Combine(modDir, folder, "__init__.py"), "", utf8);
                }
                File.WriteAllText(Path.Combine(modDir, "database", "schema.py"), $"SCHEMA_NAME = \"{schemaName}\"\n", utf8);
                File.WriteAllText(
                    Path.Combine(modDir, "__init__.py"),
                    $"\"\"\"{moduleName} module root: the only package (with contracts) the host may import.\"\"\"\n\nfrom modular_monolith.modules.{schemaName}.database.schema import SCHEMA_NAME\n\n__all__ = [\"SCHEMA_NAME\"]\n",
                    utf8);
                return "Python";
            }
        case "kotlin":
            {
                string pkgSlug = schemaName.Replace("_", "");
                var parts = new (string Name, string Purpose)[]
                {
                ("contracts", "Integration events and read-only APIs other modules may depend on."),
                ("domain", "Aggregates, value objects, domain events and errors. No Ktor, SQL or HTTP."),
                ("features", "One file per use case holding its command, handler, route and event handlers."),
                ("database", "Concrete repositories, the module database (transactions) and schema migrations."),
                };
                foreach (var (name, purpose) in parts)
                {
                    string partDir = Path.Combine(modDir, name);
                    Directory.CreateDirectory(partDir);
                    File.WriteAllText(
                        Path.Combine(partDir, $"{char.ToUpperInvariant(name[0])}{name[1..]}.kt"),
                        $"// {moduleName} {name}: {purpose}\npackage io.modularmonolith.modules.{pkgSlug}.{name}\n",
                        utf8);
                }
                File.WriteAllText(
                    Path.Combine(modDir, $"{moduleName}Module.kt"),
                    $"package io.modularmonolith.modules.{pkgSlug}\n\n/** {moduleName} module root: the only declarations (with contracts) the host may use. */\nobject {moduleName}Module {{\n    const val SCHEMA = \"{schemaName}\"\n}}\n",
                    utf8);
                return "Kotlin";
            }
        default: // java
            {
                string pkgSlug = schemaName.Replace("_", "");
                var folders = new (string Name, string Purpose)[]
                {
                ("contracts", "Integration events and read-only APIs other modules may depend on."),
                ("domain", "Aggregates, value objects, domain events and errors. No Spring, SQL or HTTP."),
                ("features", "One class per use case holding its command, handler, endpoint and event handlers."),
                ("database", "Concrete repositories, the module database (transactions) and schema migrations."),
                };
                foreach (var (name, purpose) in folders)
                {
                    string folderDir = Path.Combine(modDir, name);
                    Directory.CreateDirectory(folderDir);
                    File.WriteAllText(
                        Path.Combine(folderDir, "package-info.java"),
                        $"/** {moduleName} {name}: {purpose} */\npackage io.modularmonolith.modules.{pkgSlug}.{name};\n",
                        utf8);
                }
                File.WriteAllText(
                    Path.Combine(modDir, $"{moduleName}Module.java"),
                    $"package io.modularmonolith.modules.{pkgSlug};\n\n/** {moduleName} module root: the only class (with contracts) the host may use. */\npublic final class {moduleName}Module {{\n    public static final String SCHEMA = \"{schemaName}\";\n\n    private {moduleName}Module() {{\n    }}\n}}\n",
                    utf8);
                return "Java";
            }
    }
}

// The schema is not written by hand per runtime: the .NET module's single cumulative EF Core migration is the
// source of truth, and scripts/SyncRuntimeSchemas.cs turns it into the SQL file every runtime applies.
static void PrintSchemaNextSteps(string moduleName)
{
    Console.WriteLine("Next steps for the schema (one cumulative migration per module):");
    Console.WriteLine($"  1. Model {moduleName} in .NET with a {moduleName}DbContext.");
    Console.WriteLine($"  2. Generate its migration and every runtime's schema file: dotnet run scripts/SyncRuntimeSchemas.cs -- --regenerate {moduleName}");
    Console.WriteLine("  3. Apply the schema at startup as the Orders module does, in its database folder.");
    Console.WriteLine("  Repeat step 2 after every schema change. Never add a second migration.");
}

static bool LooksLikeSql(string text) =>
    text.Contains("SELECT ", StringComparison.OrdinalIgnoreCase) ||
    text.Contains("SELECT\n", StringComparison.OrdinalIgnoreCase) ||
    text.Contains("SELECT\r", StringComparison.OrdinalIgnoreCase) ||
    text.Contains("INSERT INTO", StringComparison.OrdinalIgnoreCase) ||
    text.Contains("DELETE FROM", StringComparison.OrdinalIgnoreCase);

static string ToSnakeCase(string input) =>
    Regex.Replace(input, "([a-z0-9])([A-Z])", "$1_$2", RegexOptions.None, TimeSpan.FromSeconds(1)).ToLowerInvariant();

static string? ParseOption(string[] args, string flag)
{
    for (int i = 0; i < args.Length; i++)
    {
        if (args[i].Equals(flag, StringComparison.OrdinalIgnoreCase) && i + 1 < args.Length)
        {
            return args[i + 1];
        }

        if (args[i].StartsWith(flag + "=", StringComparison.OrdinalIgnoreCase))
        {
            return args[i][(flag.Length + 1)..];
        }
    }

    return null;
}

static int UnknownCommand(string cmd)
{
    Console.Error.WriteLine($"Unknown command '{cmd}'.");
    PrintHelp();
    return 1;
}

static void PrintHelp()
{
    Console.WriteLine("Usage: dotnet run scripts/PolyglotCli.cs -- <command> [options]");
    Console.WriteLine();
    Console.WriteLine("Commands:");
    Console.WriteLine("  list                                                List all 7 Modular Monolith runtimes and status");
    Console.WriteLine("  audit-sql [--runtime <all|dotnet|rust|go|...>]      Static SQL schema-per-module check across runtimes");
    Console.WriteLine("  scaffold <ModuleName> [schema] --runtime <lang>     Scaffold a module (Contracts, Domain, Features, Database) for a runtime");
}

static string FindRepoRoot()
{
    DirectoryInfo? dir = new(Directory.GetCurrentDirectory());
    while (dir is not null)
    {
        if (File.Exists(Path.Combine(dir.FullName, "runtimes", "dotnet", "ModularMonolith.slnx")))
        {
            return dir.FullName;
        }

        dir = dir.Parent;
    }

    return Directory.GetCurrentDirectory();
}
