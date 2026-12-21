package architecture_test

import (
	"errors"
	"fmt"
	"go/ast"
	"go/parser"
	"go/token"
	"os"
	"path"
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

func layoutViolations(modules []module, pkgs map[string]*parsedPkg) (violations []string) {
	for relPkg := range pkgs {
		if _, kind, ok := modulePackage(relPkg); ok && !modulePackageKinds[kind] {
			violations = append(violations, fmt.Sprintf("package '%s' is not allowed: a module only has its root, contracts, domain, features and database packages", relPkg))
		}
	}
	for _, m := range modules {
		for kind := range modulePackageKinds {
			dir := path.Join(modulesDir, m.name, kind)
			if _, exists := pkgs[dir]; !exists {
				violations = append(violations, fmt.Sprintf("module '%s' is incomplete: add a Go file to %s", m.name, dir))
			}
		}
	}
	return violations
}

func TestModulesOnlyContainTheirFixedPackages(t *testing.T) {
	root := goRuntimeRoot(t)
	report(t, layoutViolations(modulesOf(t, root), loadAllProductionPackages(t, root)))
}

func boundaryViolations(pkgs map[string]*parsedPkg) (violations []string) {
	for relPkg, pkg := range pkgs {
		sourceModule, _, isModule := modulePackage(relPkg)
		for _, imp := range pkg.imports {
			targetModule, targetKind, ok := modulePackage(strings.TrimPrefix(imp, modulePrefix+"/"))
			if !ok || !strings.HasPrefix(imp, modulePrefix+"/") {
				continue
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
		if err != nil {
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

var (
	// Matches FROM <ref>, JOIN <ref>, INSERT INTO <ref>, CREATE [UNIQUE] TABLE [IF NOT EXISTS] <ref>.
	sqlTableClauseRe = regexp.MustCompile(`(?i)\b(?:FROM|JOIN|INSERT\s+INTO|CREATE\s+TABLE(?:\s+IF\s+NOT\s+EXISTS)?)\s+([a-zA-Z_][a-zA-Z0-9_.]*)`)
	// Matches UPDATE <ref> SET (avoiding "FOR UPDATE" and "DO UPDATE SET").
	sqlUpdateTableRe = regexp.MustCompile(`(?i)(?:^|[\s;])UPDATE\s+([a-zA-Z_][a-zA-Z0-9_.]*)\s+SET\b`)
	sqlIndicatorRe   = regexp.MustCompile(`(?i)\b(SELECT|INSERT\s+INTO|UPDATE\s+\S+\s+SET|DELETE\s+FROM|CREATE\s+SCHEMA|CREATE\s+TABLE)\b`)
)

type sqlStatement struct{ file, text string }

// moduleSQL returns every string literal in the module's production code that looks like SQL.
func moduleSQL(t *testing.T, root string, mod module) []sqlStatement {
	t.Helper()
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
				if val, err := strconv.Unquote(lit.Value); err == nil && sqlIndicatorRe.MatchString(val) {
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
		for _, ref := range extractSQLTableReferences(stmt.text) {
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

func TestSQLSchemaPerModuleIsolationAndForUpdateContentionLock(t *testing.T) {
	root := goRuntimeRoot(t)
	for _, mod := range modulesOf(t, root) {
		statements := moduleSQL(t, root, mod)
		if len(statements) == 0 {
			t.Errorf("found no SQL in module '%s': its queries and locks belong in %s/%s/database or features", mod.name, modulesDir, mod.name)
		}
		report(t, sqlViolations(mod, statements))

		if mod.name == "inventory" && !slices.ContainsFunc(statements, func(stmt sqlStatement) bool {
			return strings.Contains(stmt.text, "FROM inventory.stock_items") &&
				strings.Contains(stmt.text, "ORDER BY product_id") &&
				strings.Contains(stmt.text, "FOR UPDATE")
		}) {
			t.Errorf("expected inventory database to contain deadlock-free 'FROM inventory.stock_items ... ORDER BY product_id FOR UPDATE' lock")
		}
	}
}

func extractSQLTableReferences(sql string) []string {
	var out []string
	for _, m := range sqlTableClauseRe.FindAllStringSubmatch(sql, -1) {
		if len(m) > 1 {
			out = append(out, m[1])
		}
	}
	for _, m := range sqlUpdateTableRe.FindAllStringSubmatch(sql, -1) {
		if len(m) > 1 {
			if !strings.EqualFold(m[1], "SET") {
				out = append(out, m[1])
			}
		}
	}
	return out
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
	violations = append(layoutViolations(modules, pkgs), boundaryViolations(pkgs)...)
	for _, mod := range modules {
		violations = append(violations, sqlViolations(mod, moduleSQL(t, root, mod))...)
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

	t.Run("a missing part is reported", func(t *testing.T) {
		root := newRoot(t)
		if err := os.RemoveAll(filepath.Join(root, modulesDir, "purchase_orders", "domain")); err != nil {
			t.Fatal(err)
		}
		if v := allViolations(t, root); len(v) != 1 || !strings.Contains(v[0], "add a Go file to internal/modules/purchase_orders/domain") {
			t.Errorf("expected the missing domain package, got %v", v)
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
