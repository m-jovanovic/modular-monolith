package architecture_test

import (
	"errors"
	"fmt"
	"go/ast"
	"go/parser"
	"go/token"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"testing"
)

const modulePrefix = "github.com/m-jovanovic/modular-monolith/runtimes/go"

const modulesDir = "internal/modules"

// module is a bounded context found on disk: its folder under internal/modules and the PostgreSQL schema it
// declares as SchemaName. Nothing registers a module here, so a new folder is under every rule from its first file.
type module struct{ name, schema string }

func discoverModules(root string) ([]module, error) {
	entries, err := os.ReadDir(filepath.Join(root, modulesDir))
	if err != nil {
		return nil, err
	}
	var modules []module
	var problems []error
	owners := map[string]string{}
	for _, e := range entries {
		if !e.IsDir() {
			if strings.HasSuffix(e.Name(), ".go") {
				problems = append(problems, fmt.Errorf("%s/%s is outside every module: move it into a module folder", modulesDir, e.Name()))
			}
			continue
		}
		schema, err := declaredSchema(filepath.Join(root, modulesDir, e.Name()))
		if err != nil {
			problems = append(problems, fmt.Errorf("module '%s': %w", e.Name(), err))
			continue
		}
		if owner, taken := owners[schema]; taken {
			problems = append(problems, fmt.Errorf("modules '%s' and '%s' both declare schema '%s': every module owns its own", owner, e.Name(), schema))
		}
		owners[schema] = e.Name()
		modules = append(modules, module{name: e.Name(), schema: schema})
	}
	if len(modules) == 0 && len(problems) == 0 {
		problems = append(problems, fmt.Errorf("no modules found under %s", modulesDir))
	}
	return modules, errors.Join(problems...)
}

var schemaNameRe = regexp.MustCompile(`(?m)^\s*(?:const\s+)?SchemaName(?:\s+string)?\s*=\s*"([^"]*)"`)

// declaredSchema reads `const SchemaName = "..."` from the module's root or database package.
func declaredSchema(moduleDir string) (string, error) {
	var found []string
	for _, dir := range []string{moduleDir, filepath.Join(moduleDir, "database")} {
		files, err := filepath.Glob(filepath.Join(dir, "*.go"))
		if err != nil {
			return "", err
		}
		for _, file := range files {
			source, err := os.ReadFile(file)
			if err != nil {
				return "", err
			}
			for _, m := range schemaNameRe.FindAllStringSubmatch(string(source), -1) {
				if !slices.Contains(found, m[1]) {
					found = append(found, m[1])
				}
			}
		}
	}
	if len(found) != 1 || found[0] == "public" || !regexp.MustCompile(`^[a-z][a-z0-9_]*$`).MatchString(found[0]) {
		return "", fmt.Errorf(`found schemas %q: declare exactly one snake_case schema, never 'public', by adding 'const SchemaName = "<schema>"' to its database package`, found)
	}
	return found[0], nil
}

func modulesOf(t *testing.T, root string) []module {
	t.Helper()
	modules, err := discoverModules(root)
	if err != nil {
		t.Fatal(err)
	}
	return modules
}

func report(t *testing.T, violations []string) {
	t.Helper()
	for _, v := range violations {
		t.Error(v)
	}
}

func goRuntimeRoot(t *testing.T) string {
	t.Helper()
	_, thisFile, _, ok := runtime.Caller(0)
	if !ok {
		t.Fatal("unable to resolve test file path")
	}
	return filepath.Clean(filepath.Join(filepath.Dir(thisFile), "..", ".."))
}

type parsedPkg struct {
	relPkg  string // e.g. "internal/modules/orders/application"
	imports []string
	files   []string
}

func loadAllProductionPackages(t *testing.T, root string) map[string]*parsedPkg {
	t.Helper()
	pkgs := make(map[string]*parsedPkg)
	fset := token.NewFileSet()

	for _, top := range []string{"cmd", "internal"} {
		walkRoot := filepath.Join(root, top)
		err := filepath.WalkDir(walkRoot, func(path string, d os.DirEntry, err error) error {
			if err != nil {
				return err
			}
			if d.IsDir() {
				return nil
			}
			if !strings.HasSuffix(path, ".go") || strings.HasSuffix(path, "_test.go") {
				return nil
			}

			relDir, err := filepath.Rel(root, filepath.Dir(path))
			if err != nil {
				return err
			}
			relPkg := filepath.ToSlash(relDir)

			f, err := parser.ParseFile(fset, path, nil, parser.ImportsOnly)
			if err != nil {
				return err
			}

			p, exists := pkgs[relPkg]
			if !exists {
				p = &parsedPkg{relPkg: relPkg}
				pkgs[relPkg] = p
			}
			p.files = append(p.files, path)

			for _, imp := range f.Imports {
				impPath, err := strconv.Unquote(imp.Path.Value)
				if err == nil {
					p.imports = append(p.imports, impPath)
				}
			}
			return nil
		})
		if err != nil {
			t.Fatalf("walk %s failed: %v", top, err)
		}
	}
	return pkgs
}

// modulePackageKinds are the only packages a module may contain. Boundaries are package-based:
//
//	internal/modules/<module>             module.go: wiring, endpoint mapping, migrations (only cmd/modular-monolith-api imports it)
//	internal/modules/<module>/contracts   integration events and public read-only APIs (the only package other modules may import)
//	internal/modules/<module>/domain      aggregates, value objects, domain errors and domain events
//	internal/modules/<module>/features    one file per use case: command/query, handler, endpoint, event handlers
//	internal/modules/<module>/database    aggregate persistence, locks, migrations and outbox/inbox SQL
var modulePackageKinds = map[string]bool{"": true, "contracts": true, "domain": true, "features": true, "database": true}

// modulePackage splits "internal/modules/orders/features" into ("orders", "features").
func modulePackage(relPkg string) (module, kind string, ok bool) {
	rest, found := strings.CutPrefix(relPkg, "internal/modules/")
	if !found {
		return "", "", false
	}
	module, kind, _ = strings.Cut(rest, "/")
	return module, kind, true
}

func layoutViolations(pkgs map[string]*parsedPkg) (violations []string) {
	for relPkg := range pkgs {
		if _, kind, ok := modulePackage(relPkg); ok && !modulePackageKinds[kind] {
			violations = append(violations, fmt.Sprintf("package '%s' is not allowed: a module only has its root, contracts, domain, features and database packages", relPkg))
		}
	}
	return violations
}

func TestModulesOnlyContainTheirFixedPackages(t *testing.T) {
	report(t, layoutViolations(loadAllProductionPackages(t, goRuntimeRoot(t))))
}

func boundaryViolations(pkgs map[string]*parsedPkg) (violations []string) {
	for relPkg, pkg := range pkgs {
		sourceModule, _, isModule := modulePackage(relPkg)
		for _, imp := range pkg.imports {
			targetModule, targetKind, ok := modulePackage(strings.TrimPrefix(imp, modulePrefix+"/"))
			if !ok || !strings.HasPrefix(imp, modulePrefix+"/") {
				continue
			}
			if relPkg == "internal/common" || strings.HasPrefix(relPkg, "internal/common/") {
				violations = append(violations, fmt.Sprintf("shared kernel violation: '%s' imports '%s'; common cannot depend on modules", relPkg, imp))
			}
			if targetKind == "" && relPkg != "cmd/modular-monolith-api" {
				violations = append(violations, fmt.Sprintf("composition root violation: '%s' imports module root '%s' (only cmd/modular-monolith-api may)", relPkg, imp))
			}
			if isModule && targetModule != sourceModule && targetKind != "contracts" {
				violations = append(violations, fmt.Sprintf("module isolation violation: '%s' imports '%s'; other modules may only be used through their contracts package", relPkg, imp))
			}
			if !isModule && targetKind != "" && targetKind != "contracts" {
				violations = append(violations, fmt.Sprintf("host violation: '%s' imports '%s'; code outside the modules only uses a module's root and contracts", relPkg, imp))
			}
		}
	}
	return violations
}

func TestModulesOnlyUseOtherModulesThroughTheirContracts(t *testing.T) {
	report(t, boundaryViolations(loadAllProductionPackages(t, goRuntimeRoot(t))))
}

func TestLayerDependencies(t *testing.T) {
	root := goRuntimeRoot(t)
	pkgs := loadAllProductionPackages(t, root)

	isModuleKind := func(imp, kind string) bool {
		_, k, ok := modulePackage(strings.TrimPrefix(imp, modulePrefix+"/"))
		return ok && strings.HasPrefix(imp, modulePrefix+"/") && k == kind
	}
	// isCommon reports an import of internal/common ("" for its root package) or one of its sub-packages.
	isCommon := func(imp string, names ...string) bool {
		for _, name := range names {
			pkg := modulePrefix + "/internal/common"
			if name != "" {
				pkg += "/" + name
			}
			if imp == pkg {
				return true
			}
		}
		return false
	}
	// Everything in common except the domain shared kernel does I/O: the root package holds the database,
	// configuration and telemetry; web and auth are the HTTP edge; eventbus, outbox and inbox are messaging.
	isFrameworkOrIO := func(imp string) bool {
		return strings.Contains(imp, "jackc/pgx") || imp == "net/http" ||
			isCommon(imp, "", "web", "auth", "eventbus", "outbox", "inbox")
	}

	for relPkg, pkg := range pkgs {
		_, kind, ok := modulePackage(relPkg)
		if !ok {
			continue
		}
		for _, imp := range pkg.imports {
			switch kind {
			case "domain":
				if isFrameworkOrIO(imp) || isModuleKind(imp, "features") || isModuleKind(imp, "database") ||
					isModuleKind(imp, "contracts") {
					t.Errorf("domain purity violation: '%s' imports '%s'", relPkg, imp)
				}
			case "contracts":
				if isFrameworkOrIO(imp) || isModuleKind(imp, "domain") || isModuleKind(imp, "features") || isModuleKind(imp, "database") {
					t.Errorf("contract purity violation: '%s' imports '%s'", relPkg, imp)
				}
			case "database":
				if isModuleKind(imp, "features") || imp == "net/http" || isCommon(imp, "web", "auth") {
					t.Errorf("database layer violation: '%s' imports '%s' (it must not depend on features or HTTP)", relPkg, imp)
				}
			}
		}
	}
}

// Handlers use concrete types: the module DB, the pool for read queries, and other handlers.
// Interfaces belong in contracts (public module APIs) or in common, never in features or database.
// commonSeams are the only interfaces common may declare. Each one earns its place: it has two or
// more implementations, or a module implements it so common never imports a module.
var commonSeams = map[string]string{
	"internal/common/eventbus.Bus":              "InMemoryBus and RabbitMQBus",
	"internal/common/eventbus.IntegrationEvent": "implemented by every module's contracts events",
	"internal/common/domain.DomainEvent":        "implemented by every module's domain events",
	"internal/common/auth.PermissionService":    "implemented by the Users module",
}

// Interfaces live only in module contracts and in the common seams above. Everything else is concrete.
func TestInterfacesOnlyInContractsOrCommonSeams(t *testing.T) {
	root := goRuntimeRoot(t)
	fset := token.NewFileSet()
	for _, top := range []string{"cmd", "internal"} {
		err := filepath.WalkDir(filepath.Join(root, top), func(path string, d os.DirEntry, err error) error {
			if err != nil || d.IsDir() || !strings.HasSuffix(path, ".go") || strings.HasSuffix(path, "_test.go") {
				return err
			}
			relDir, err := filepath.Rel(root, filepath.Dir(path))
			if err != nil {
				return err
			}
			relPkg := filepath.ToSlash(relDir)
			file, err := parser.ParseFile(fset, path, nil, 0)
			if err != nil {
				return err
			}
			ast.Inspect(file, func(n ast.Node) bool {
				ts, ok := n.(*ast.TypeSpec)
				if !ok {
					return true
				}
				if _, isInterface := ts.Type.(*ast.InterfaceType); !isInterface {
					return true
				}
				if _, kind, isModule := modulePackage(relPkg); isModule && kind == "contracts" {
					return true
				}
				if _, seam := commonSeams[relPkg+"."+ts.Name.Name]; seam {
					return true
				}
				t.Errorf("%s declares interface %s; use the concrete type (interfaces belong in contracts or the listed common seams)", relPkg, ts.Name.Name)
				return true
			})
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
	}
}

// Every HTTP endpoint and handler lives next to its use case in features, one file per use case.
func TestFeatureFilesPairHandlersWithTheirEndpoints(t *testing.T) {
	root := goRuntimeRoot(t)
	fset := token.NewFileSet()
	for _, mod := range modulesOf(t, root) {
		dir := filepath.Join(root, modulesDir, mod.name, "features")
		entries, err := os.ReadDir(dir)
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("read %s: %v", dir, err)
		}
		for _, e := range entries {
			if e.IsDir() || !strings.HasSuffix(e.Name(), ".go") || strings.HasSuffix(e.Name(), "_test.go") {
				continue
			}
			file, err := parser.ParseFile(fset, filepath.Join(dir, e.Name()), nil, 0)
			if err != nil {
				t.Fatalf("parse %s: %v", e.Name(), err)
			}
			handlers := map[string]bool{}
			for _, d := range file.Decls {
				if gd, ok := d.(*ast.GenDecl); ok {
					for _, spec := range gd.Specs {
						if ts, ok := spec.(*ast.TypeSpec); ok && strings.HasSuffix(ts.Name.Name, "Handler") &&
							!strings.HasSuffix(ts.Name.Name, "EventHandler") {
							handlers[strings.TrimSuffix(ts.Name.Name, "Handler")] = true
						}
					}
				}
			}
			if len(handlers) > 1 {
				t.Errorf("%s/features/%s: multiple use cases in one file: %v", mod, e.Name(), handlers)
			}
			for _, d := range file.Decls {
				fd, ok := d.(*ast.FuncDecl)
				if !ok || fd.Recv != nil || !strings.HasSuffix(fd.Name.Name, "Endpoint") {
					continue
				}
				useCase := strings.TrimSuffix(fd.Name.Name, "Endpoint")
				if !handlers[useCase] && !handlers[strings.Replace(useCase, "Current", "", 1)] {
					t.Errorf("%s/features/%s: endpoint %s has no %sHandler in the same file", mod.name, e.Name(), fd.Name.Name, useCase)
				}
			}
		}
	}
}

func TestPackageDependencyGraphIsStrictlyAcyclic(t *testing.T) {
	root := goRuntimeRoot(t)
	pkgs := loadAllProductionPackages(t, root)

	const (
		unvisited = 0
		visiting  = 1
		visited   = 2
	)
	state := make(map[string]int, len(pkgs))
	var stack []string

	var dfs func(node string)
	dfs = func(node string) {
		state[node] = visiting
		stack = append(stack, node)

		if pkg, ok := pkgs[node]; ok {
			for _, imp := range pkg.imports {
				if !strings.HasPrefix(imp, modulePrefix+"/") {
					continue
				}
				neighbor := strings.TrimPrefix(imp, modulePrefix+"/")
				switch state[neighbor] {
				case visiting:
					t.Errorf("cyclic dependency detected: %s -> %s", strings.Join(stack, " -> "), neighbor)
				case unvisited:
					dfs(neighbor)
				}
			}
		}

		stack = stack[:len(stack)-1]
		state[node] = visited
	}

	for relPkg := range pkgs {
		if state[relPkg] == unvisited {
			dfs(relPkg)
		}
	}
}

var sqlIndicatorRe = regexp.MustCompile(`(?i)\b(?:SELECT|INSERT\s+INTO|MERGE\s+INTO|UPDATE\s+[\w."]+(?:\s*\.\s*[\w"]+)?(?:\s+(?:AS\s+)?[\w"]+)?\s+SET|DELETE\s+FROM|TRUNCATE|CREATE\s+SCHEMA|CREATE\s+TABLE)\b`)

type sqlStatement struct{ file, text string }

// moduleSQL returns every string literal in the module's production code that looks like SQL, or like a piece of
// it that names a table of any module ("SELECT id " + "FROM orders.orders").
func moduleSQL(t *testing.T, root string, mod module, all []module) []sqlStatement {
	t.Helper()
	schemas := make([]string, len(all))
	for i, m := range all {
		schemas[i] = m.schema
	}
	fragmentRe := regexp.MustCompile(`(?i)\b(?:FROM|JOIN|USING|INTO|UPDATE)\s+"?(?:` + strings.Join(schemas, "|") + `)"?\s*\.`)
	fset := token.NewFileSet()
	var statements []sqlStatement
	err := filepath.WalkDir(filepath.Join(root, modulesDir, mod.name), func(path string, d os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if d.IsDir() || !strings.HasSuffix(path, ".go") || strings.HasSuffix(path, "_test.go") {
			return nil
		}
		fileAST, err := parser.ParseFile(fset, path, nil, 0)
		if err != nil {
			return err
		}
		relFile, err := filepath.Rel(root, path)
		if err != nil {
			return err
		}
		ast.Inspect(fileAST, func(n ast.Node) bool {
			if lit, ok := n.(*ast.BasicLit); ok && lit.Kind == token.STRING {
				if val, err := strconv.Unquote(lit.Value); err == nil && (sqlIndicatorRe.MatchString(val) || fragmentRe.MatchString(val)) {
					statements = append(statements, sqlStatement{file: filepath.ToSlash(relFile), text: val})
				}
			}
			return true
		})
		return nil
	})
	if err != nil {
		t.Fatalf("scanning module %s failed: %v", mod.name, err)
	}
	return statements
}

func sqlViolations(mod module, statements []sqlStatement) (violations []string) {
	for _, stmt := range statements {
		// SQL lives in database (writes, locks, migrations) and in features (read queries), never in domain or contracts.
		if !strings.Contains(stmt.file, "/database/") && !strings.Contains(stmt.file, "/features/") {
			violations = append(violations, fmt.Sprintf("SQL statement found outside the database and features packages in %s: %q", stmt.file, stmt.text))
		}
		for _, ref := range referencedTables(stmt.text) {
			schema, _, qualified := strings.Cut(strings.ToLower(ref), ".")
			switch {
			case schema == "public" && qualified:
				violations = append(violations, fmt.Sprintf("forbidden public schema reference '%s' in %s", ref, stmt.file))
			case !qualified:
				violations = append(violations, fmt.Sprintf("unqualified SQL table reference '%s' in %s (must prefix '%s.<table>')", ref, stmt.file, mod.schema))
			case schema != mod.schema:
				violations = append(violations, fmt.Sprintf(
					"cross-schema SQL violation in %s: module '%s' referenced '%s' (owned schema is '%s')",
					stmt.file, mod.name, ref, mod.schema,
				))
			}
		}
	}
	return violations
}

// Schema files (schema.sql and the numbered migrations) are scanned as text, with comments, string literals and the
// uses of FROM and UPDATE that name no table removed first.
var (
	sqlFileNoiseRe = regexp.MustCompile(`(?is)--[^\n]*|/\*.*?\*/|'(?:[^']|'')*'`)
	sqlFileNoRefRe = regexp.MustCompile(`(?i)\b(?:(?:ON|DO|FOR|KEY|BEFORE|AFTER|OR)\s+UPDATE|DISTINCT\s+FROM|EXTRACT\s*\(\s*\w+\s+FROM)\b`)
	sqlFileCTERe   = regexp.MustCompile(`(?i)\b(\w+)\s+AS\s+(?:(?:NOT\s+)?MATERIALIZED\s+)?\(`)
	sqlFileTableRe = regexp.MustCompile(`(?i)\b(FROM|JOIN|(?:INSERT|MERGE)\s+INTO|UPDATE|REFERENCES|TRUNCATE(?:\s+TABLE)?|(?:TABLE|VIEW|SEQUENCE|(?:DROP|ALTER)\s+INDEX)(?:\s+IF\s+(?:NOT\s+)?EXISTS)?|INDEX\b[^;()]*?\sON)(?:\s+ONLY)?\s+([a-z_]\w*(?:\.\w+)?)(\s*\()?`)
)

// foreignSQLFileReferences returns every table, view, sequence and index a schema file names outside owned.
func foreignSQLFileReferences(sql, owned string) (foreign []string, total int) {
	sql = strings.ReplaceAll(sqlFileNoiseRe.ReplaceAllString(sql, " "), `"`, "")
	sql = sqlFileNoRefRe.ReplaceAllString(sql, " ")
	ctes := map[string]bool{}
	for _, m := range sqlFileCTERe.FindAllStringSubmatch(sql, -1) {
		ctes[strings.ToLower(m[1])] = true
	}
	for _, m := range sqlFileTableRe.FindAllStringSubmatch(sql, -1) {
		clause, ref := strings.ToUpper(m[1]), strings.ToLower(m[2])
		// FROM and JOIN can also name a common table expression or call a function.
		if (clause == "FROM" || clause == "JOIN") && (ctes[ref] || m[3] != "") {
			continue
		}
		total++
		if !strings.HasPrefix(ref, owned+".") {
			foreign = append(foreign, m[1]+" "+m[2])
		}
	}
	return foreign, total
}

func TestSchemaFilesOnlyNameTheirOwnSchema(t *testing.T) {
	root := goRuntimeRoot(t)
	for _, mod := range modulesOf(t, root) {
		modDir := filepath.Join(root, modulesDir, mod.name)
		files, total := 0, 0
		err := filepath.WalkDir(modDir, func(path string, d os.DirEntry, err error) error {
			if err != nil || d.IsDir() || !strings.HasSuffix(path, ".sql") {
				return err
			}
			if filepath.Dir(path) != filepath.Join(modDir, "database") {
				t.Errorf("%s is never applied: schema files belong directly in the module's database folder", path)
			}
			sql, err := os.ReadFile(path)
			if err != nil {
				return err
			}
			foreign, count := foreignSQLFileReferences(string(sql), mod.schema)
			files++
			total += count
			if len(foreign) > 0 {
				t.Errorf("%s names tables outside schema '%s' or without a schema: %q", path, mod.schema, foreign)
			}
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		// A new module may have no schema file yet, but one that names no table means the scan is broken.
		if files > 0 && total == 0 {
			t.Errorf("module %s: expected table references in database/schema.sql", mod.name)
		}
	}
}

func TestSchemaFileScannerFindsForeignAndUnqualifiedTables(t *testing.T) {
	clean := `
		-- copied from the old notes table
		ALTER TABLE users.users ADD COLUMN note text NOT NULL DEFAULT 'moved from orders';
		ALTER TABLE "users"."user_roles" ADD CONSTRAINT fk_role FOREIGN KEY (role) REFERENCES users.roles(name) ON UPDATE CASCADE;
		CREATE UNIQUE INDEX IF NOT EXISTS ix_note ON users.users (note) WHERE note IS DISTINCT FROM email;
		WITH recent AS (SELECT id FROM users.users) UPDATE users.users SET note = '' FROM recent, generate_series(1, 2);
		INSERT INTO users.roles (name) SELECT * FROM unnest(ARRAY['x']) ON CONFLICT (name) DO UPDATE SET name = 'x';`
	if foreign, total := foreignSQLFileReferences(clean, "users"); len(foreign) != 0 || total != 7 {
		t.Errorf("clean migration: %d references, reported %q", total, foreign)
	}
	for _, sql := range []string{
		"ALTER TABLE accounts ADD COLUMN note text;",
		"ALTER TABLE IF EXISTS ONLY billing.accounts DROP COLUMN note;",
		`CREATE TABLE public."notes" (id uuid);`,
		"CREATE TABLE users.notes (id uuid REFERENCES billing.accounts (id));",
		"CREATE INDEX ix_note ON accounts (note);",
		"DROP INDEX IF EXISTS ix_note;",
		"UPDATE users.users u SET note = a.note FROM billing.accounts a;",
		"DELETE FROM billing.accounts;",
		"TRUNCATE billing.accounts;",
	} {
		if foreign, _ := foreignSQLFileReferences(sql, "users"); len(foreign) != 1 {
			t.Errorf("%s: reported %q", sql, foreign)
		}
	}
}

func TestSQLSchemaPerModuleIsolationAndForUpdateContentionLock(t *testing.T) {
	root := goRuntimeRoot(t)
	modules := modulesOf(t, root)
	total := 0
	for _, mod := range modules {
		statements := moduleSQL(t, root, mod, modules)
		total += len(statements)
		report(t, sqlViolations(mod, statements))

		if mod.name == "inventory" && !slices.ContainsFunc(statements, func(stmt sqlStatement) bool {
			return strings.Contains(stmt.text, "FROM inventory.stock_items") &&
				strings.Contains(stmt.text, "ORDER BY product_id") &&
				strings.Contains(stmt.text, "FOR UPDATE")
		}) {
			t.Errorf("expected inventory database to contain deadlock-free 'FROM inventory.stock_items ... ORDER BY product_id FOR UPDATE' lock")
		}
	}
	// A new module may have no SQL yet, but a scan that finds next to none is broken.
	if total < 3 {
		t.Errorf("expected the modules' SQL statements, found only %d", total)
	}
}

const sqlIdent = `(?:"[^"]+"|[a-zA-Z_]\w*)`

var (
	sqlNoiseRe        = regexp.MustCompile(`(?s)'(?:''|[^'])*'|--[^\n]*|/\*.*?\*/`)
	sqlDistinctFromRe = regexp.MustCompile(`(?i)\bIS\s+(?:NOT\s+)?DISTINCT\s+FROM\b`)
	sqlGroupRe        = regexp.MustCompile(`(?i)(\b(?:FROM|JOIN|EXTRACT|SUBSTRING|TRIM|OVERLAY)\s*)?\(([^()]*)\)`)
	sqlSubqueryRe     = regexp.MustCompile(`(?i)^\s*(?:SELECT|WITH|VALUES)\b`)
	sqlCTERe          = regexp.MustCompile(`(?i)(?:\bWITH\s+(?:RECURSIVE\s+)?|,\s*)(` + sqlIdent + `)\s*(?:\[\]\s*)?AS\s+(?:(?:NOT\s+)?MATERIALIZED\s+)?\[\]`)
	sqlClauseEndRe    = regexp.MustCompile(`(?i)[\s\]'](?:WHERE|GROUP|HAVING|ORDER|LIMIT|OFFSET|FETCH|FOR|UNION|INTERSECT|EXCEPT|RETURNING|WINDOW|SET|VALUES|SELECT)\b|;`)
	sqlClauseStartRe  = regexp.MustCompile(`(?i)\b(?:FROM|JOIN|MERGE\s+INTO)\b`)
	sqlSourceRe       = regexp.MustCompile(`(?i)(?:,|\b(?:FROM|JOIN|USING)\b)\s*(?:(?:ONLY|LATERAL)\s+)?(` + sqlIdent + `)(?:\s*\.\s*(` + sqlIdent + `))?(\s*\[\])?`)
	sqlTargetRe       = regexp.MustCompile(`(?i)(\b(?:FOR|KEY|DO|ON)\s+)?\b(?:INTO|UPDATE|REFERENCES|TRUNCATE(?:\s+TABLE)?|(?:CREATE|ALTER|DROP|LOCK)\s+TABLE(?:\s+IF(?:\s+NOT)?\s+EXISTS)?|INDEX\s+(?:CONCURRENTLY\s+)?(?:IF\s+NOT\s+EXISTS\s+)?` + sqlIdent + `\s+ON)\s+(?:ONLY\s+)?(` + sqlIdent + `)(?:\s*\.\s*(` + sqlIdent + `))?`)
	sqlKeywordRe      = regexp.MustCompile(`(?i)^(?:SET|ON|OR|OF|ONLY|LATERAL)$`)
)

// referencedTables returns every table the SQL names as `schema.table`, or `table` when it is unqualified. Commas
// only separate tables inside a FROM list, so each parenthesised group is read on its own, innermost first, and
// then replaced by `[]`: what is left is flat clauses. CTE names and unqualified function calls are not tables.
func referencedTables(sql string) (refs []string) {
	ctes := map[string]bool{}
	add := func(schema, table string) {
		schema, table = strings.Trim(schema, `"`), strings.Trim(table, `"`)
		if table != "" {
			refs = append(refs, schema+"."+table)
		} else if !sqlKeywordRe.MatchString(schema) {
			refs = append(refs, schema)
		}
	}
	readClauses := func(text string) {
		for _, m := range sqlCTERe.FindAllStringSubmatch(text, -1) {
			ctes[strings.ToLower(strings.Trim(m[1], `"`))] = true
		}
		for _, clause := range sqlClauseEndRe.Split(text, -1) {
			start := sqlClauseStartRe.FindStringIndex(clause)
			if start == nil {
				continue
			}
			for _, m := range sqlSourceRe.FindAllStringSubmatch(clause[start[0]:], -1) {
				if isCall := m[3] != ""; m[2] != "" || !isCall {
					add(m[1], m[2])
				}
			}
		}
		for _, m := range sqlTargetRe.FindAllStringSubmatch(text, -1) {
			if m[1] == "" {
				add(m[2], m[3])
			}
		}
	}

	text := sqlNoiseRe.ReplaceAllStringFunc(sql, func(noise string) string {
		if noise[0] == '\'' {
			return "''"
		}
		return " "
	})
	text = strings.NewReplacer("[", "(", "]", ")").Replace(sqlDistinctFromRe.ReplaceAllString(text, "="))
	for {
		group := sqlGroupRe.FindStringSubmatchIndex(text)
		if group == nil {
			break
		}
		before, body := "", text[group[4]:group[5]]
		if group[2] >= 0 {
			before = text[group[2]:group[3]]
		}
		switch strings.ToUpper(strings.TrimSpace(before)) {
		case "FROM", "JOIN": // FROM (a JOIN b ON ...) is a list of tables, not a subquery.
			if !sqlSubqueryRe.MatchString(body) {
				body = "FROM " + body
			}
			readClauses(body)
		case "": // Any other group: a subquery, a CTE, a column list or call arguments.
			readClauses(body)
		} // EXTRACT(field FROM source) and its kind name no table.
		text = text[:group[0]] + before + " [] " + text[group[1]:]
	}
	// A parenthesis without its pair comes from SQL split over several literals.
	readClauses(strings.NewReplacer("(", " [] ;", ")", ";").Replace(text))

	return slices.DeleteFunc(refs, func(ref string) bool { return ctes[strings.ToLower(ref)] })
}

func TestTheSQLScannerReadsEveryTableInAFromList(t *testing.T) {
	for _, sql := range []string{
		"SELECT 1 FROM billing.a x, purchase_orders.lines y",
		"SELECT x.id,\n y.id\nFROM billing.a AS x,\n     purchase_orders.lines AS y\nWHERE x.id = y.id",
		"SELECT 1 FROM billing.a x JOIN billing.b y ON y.id = x.id, purchase_orders.lines l",
		"SELECT 1 FROM billing.a x, LATERAL (SELECT 1, 2 FROM billing.b) y, purchase_orders.lines l",
		"SELECT 1 FROM billing.a x, unnest($1::int[], $2::int[]) u, purchase_orders.lines",
		"SELECT (SELECT count(*) FROM billing.a x, purchase_orders.lines y), 2",
		"SELECT 1 FROM (billing.a x CROSS JOIN purchase_orders.lines y)",
		"DELETE FROM billing.a USING billing.b, purchase_orders.lines l",
		"UPDATE billing.a AS x SET n = 1 FROM billing.b, purchase_orders.lines l",
		`SELECT 1 FROM billing.a, "purchase_orders"."lines"`,
		"SELECT 1 FROM billing.a, -- it's here\n purchase_orders.lines",
	} {
		refs := referencedTables(sql)
		if foreign := slices.DeleteFunc(refs, func(ref string) bool { return strings.HasPrefix(ref, "billing.") }); !slices.Equal(foreign, []string{"purchase_orders.lines"}) {
			t.Errorf("%s\nfound %v", sql, foreign)
		}
	}
	if refs := referencedTables("SELECT 1 FROM billing.a x, lines y"); !slices.Equal(refs, []string{"billing.a", "lines"}) {
		t.Errorf("an unqualified table in a list is still unqualified, got %v", refs)
	}
	if refs := referencedTables("INSERT INTO lines (id, n) VALUES ($1, $2)"); !slices.Equal(refs, []string{"lines"}) {
		t.Errorf("a column list does not make a table a function, got %v", refs)
	}

	for _, sql := range []string{
		"SELECT x.id, lower(x.m), y.n FROM billing.a x ORDER BY x.id, y.n",
		"SELECT x.id FROM billing.a x JOIN billing.b y ON coalesce(x.m, y.m) = y.m WHERE x.id IN ($1, $2) GROUP BY x.id, y.n",
		"SELECT t.id FROM unnest($1::uuid[], $2::int[]) AS t(id, n), billing.a",
		"WITH a AS (SELECT 1 FROM billing.a), b (m, n) AS (SELECT 1, 2 FROM a) SELECT 1 FROM a, b",
		"SELECT EXTRACT(EPOCH FROM x.created_at), x.id FROM billing.a x",
		"UPDATE billing.a SET m = 1, n = 2 WHERE o IS DISTINCT FROM p RETURNING m, n",
		"INSERT INTO billing.a (m, n) SELECT x.m, x.n FROM billing.b x ON CONFLICT (m) DO UPDATE SET n = 1, o = 2",
		"SELECT 'FROM b, c', x.n FROM billing.a x FOR UPDATE OF x SKIP LOCKED",
	} {
		for _, ref := range referencedTables(sql) {
			if !strings.HasPrefix(ref, "billing.") {
				t.Errorf("%s\nreported '%s'", sql, ref)
			}
		}
	}
}

// The rules above prove nothing about a module they never look at. These trees hold modules that no test names.

func writeModule(t *testing.T, root, name, schema, query string, featureImports ...string) {
	t.Helper()
	imports := ""
	for _, imp := range featureImports {
		imports += fmt.Sprintf("import _ %q\n", modulePrefix+"/"+imp)
	}
	pkg := strings.ReplaceAll(name, "_", "")
	for file, source := range map[string]string{
		"module.go":              "package " + pkg + "\n",
		"contracts/contracts.go": "package contracts\n",
		"domain/domain.go":       "package domain\n",
		"features/list.go":       "package features\n" + imports + "const query = `" + query + "`\n",
		"database/db.go":         "package database\nconst SchemaName = \"" + schema + "\"\n",
	} {
		writeFile(t, filepath.Join(root, modulesDir, name, filepath.FromSlash(file)), source)
	}
}

func writeFile(t *testing.T, path, source string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(source), 0o600); err != nil {
		t.Fatal(err)
	}
}

func allViolations(t *testing.T, root string) (violations []string) {
	t.Helper()
	modules := modulesOf(t, root)
	pkgs := loadAllProductionPackages(t, root)
	violations = append(layoutViolations(pkgs), boundaryViolations(pkgs)...)
	for _, mod := range modules {
		violations = append(violations, sqlViolations(mod, moduleSQL(t, root, mod, modules))...)
	}
	return violations
}

func TestUnregisteredModulesAreUnderEveryRule(t *testing.T) {
	newRoot := func(t *testing.T) string {
		root := t.TempDir()
		writeFile(t, filepath.Join(root, "cmd", "modular-monolith-api", "main.go"), "package main\n")
		writeModule(t, root, "purchase_orders", "purchase_orders", "SELECT id FROM purchase_orders.lines")
		return root
	}

	t.Run("a clean module passes", func(t *testing.T) {
		root := newRoot(t)
		writeModule(t, root, "billing", "billing", "SELECT id FROM billing.invoices", "internal/modules/purchase_orders/contracts")
		report(t, allViolations(t, root))
	})

	t.Run("a foreign join and a foreign internal import are reported", func(t *testing.T) {
		root := newRoot(t)
		writeModule(t, root, "billing", "billing",
			"SELECT i.id FROM billing.invoices i JOIN purchase_orders.lines l ON l.id = i.line_id", "internal/modules/purchase_orders/domain")
		violations := strings.Join(allViolations(t, root), "\n")
		for _, want := range []string{"cross-schema SQL violation", "module isolation violation"} {
			if strings.Count(violations, want) != 1 {
				t.Errorf("expected one %q, got:\n%s", want, violations)
			}
		}
	})

	t.Run("a comma join and a join in a second literal are reported", func(t *testing.T) {
		root := newRoot(t)
		writeModule(t, root, "billing", "billing", "SELECT i.id FROM billing.invoices i, purchase_orders.lines l")
		writeFile(t, filepath.Join(root, modulesDir, "billing", "features", "split.go"),
			"package features\nconst columns = \"SELECT id \"\nconst split = columns + \" FROM purchase_orders.lines\"\n")
		if v := allViolations(t, root); len(v) != 2 || strings.Count(strings.Join(v, "\n"), "referenced 'purchase_orders.lines'") != 2 {
			t.Errorf("expected both queries, got %v", v)
		}
	})

	t.Run("an unfinished module is fine but an unknown folder is not", func(t *testing.T) {
		root := newRoot(t)
		writeFile(t, filepath.Join(root, modulesDir, "billing", "module.go"), "package billing\n\nconst SchemaName = \"billing\"\n")
		report(t, allViolations(t, root))

		writeFile(t, filepath.Join(root, modulesDir, "billing", "services", "service.go"), "package services\n")
		if v := allViolations(t, root); len(v) != 1 || !strings.Contains(v[0], "internal/modules/billing/services' is not allowed") {
			t.Errorf("expected the unknown folder, got %v", v)
		}
	})

	for name, tc := range map[string]struct {
		arrange func(t *testing.T, root string)
		want    string
	}{
		"a module without a schema fails discovery": {
			func(t *testing.T, root string) {
				writeFile(t, filepath.Join(root, modulesDir, "billing", "module.go"), "package billing\n")
			}, "adding 'const SchemaName",
		},
		"a schema owned twice fails discovery": {
			func(t *testing.T, root string) { writeModule(t, root, "billing", "purchase_orders", "") }, "both declare schema 'purchase_orders'",
		},
		"a file outside every module fails discovery": {
			func(t *testing.T, root string) {
				writeFile(t, filepath.Join(root, modulesDir, "billing.go"), "package modules\n")
			}, "outside every module",
		},
		"no modules at all fails discovery": {
			func(t *testing.T, root string) {
				if err := os.RemoveAll(filepath.Join(root, modulesDir, "purchase_orders")); err != nil {
					t.Fatal(err)
				}
			}, "no modules found",
		},
	} {
		t.Run(name, func(t *testing.T) {
			root := newRoot(t)
			tc.arrange(t, root)
			if _, err := discoverModules(root); err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Errorf("expected an error with %q, got %v", tc.want, err)
			}
		})
	}
}

func TestSQLReferencesIncludeQuotedNamesAndUpdateAliases(t *testing.T) {
	for query, want := range map[string][]string{
		`SELECT * FROM "orders"."orders" o JOIN "users" . users u ON u.id = o.customer_id FOR UPDATE`: {"orders.orders", "users.users"},
		`UPDATE "public"."users" AS u SET email = $1`:                                                 {"public.users"},
		`UPDATE "users" u SET email = $1`:                                                             {"users"},
		`INSERT INTO users.roles VALUES ($1) ON CONFLICT DO UPDATE SET name = $1`:                     {"users.roles"},
	} {
		if got := referencedTables(query); !slices.Equal(got, want) {
			t.Errorf("%s: references %v, want %v", query, got, want)
		}
		if !sqlIndicatorRe.MatchString(query) {
			t.Errorf("%s: not recognised as SQL", query)
		}
	}
}
