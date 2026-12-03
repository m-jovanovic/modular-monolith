package architecture_test

import (
	"go/ast"
	"go/parser"
	"go/token"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"testing"
)

const modulePrefix = "github.com/m-jovanovic/modular-monolith/runtimes/go"

var allModules = []string{"users", "catalog", "inventory", "orders", "shipments"}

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

func TestStrictModuleIsolation(t *testing.T) {
	root := goRuntimeRoot(t)
	pkgs := loadAllProductionPackages(t, root)

	for relPkg, pkg := range pkgs {
		if !strings.HasPrefix(relPkg, "internal/modules/") {
			continue
		}
		parts := strings.Split(relPkg, "/")
		if len(parts) < 4 {
			continue
		}
		sourceMod := parts[2]

		for _, imp := range pkg.imports {
			if !strings.HasPrefix(imp, modulePrefix+"/internal/modules/") {
				continue
			}
			targetRel := strings.TrimPrefix(imp, modulePrefix+"/internal/modules/")
			targetParts := strings.Split(targetRel, "/")
			if len(targetParts) < 2 {
				continue
			}
			targetMod := targetParts[0]
			targetLayer := targetParts[1]

			if targetMod == sourceMod {
				continue
			}

			// Cross-module imports are restricted strictly to <module>/integrationevents and catalog/publicapi!
			allowed := targetLayer == "integrationevents" || (targetMod == "catalog" && targetLayer == "publicapi")
			if !allowed {
				t.Errorf(
					"module isolation violation: package '%s' (module '%s') imports forbidden internal package '%s' of module '%s'",
					relPkg, sourceMod, imp, targetMod,
				)
			}
		}
	}
}

func TestCleanArchitectureLayerPurityAndCompositionRootExclusivity(t *testing.T) {
	root := goRuntimeRoot(t)
	pkgs := loadAllProductionPackages(t, root)

	expectedMin := 6 + len(allModules)*5
	if len(pkgs) < expectedMin {
		t.Fatalf("expected at least %d production packages across cmd + common + %d module(s), found %d", expectedMin, len(allModules), len(pkgs))
	}

	for relPkg, pkg := range pkgs {
		for _, imp := range pkg.imports {
			// Rule 1: Only cmd/orbit-api may import internal/modules/*/infrastructure!
			if strings.HasPrefix(imp, modulePrefix+"/internal/modules/") && strings.HasSuffix(imp, "/infrastructure") {
				if relPkg != "cmd/orbit-api" {
					t.Errorf("composition root violation: '%s' imports module infrastructure '%s' (only cmd/orbit-api is allowed)", relPkg, imp)
				}
			}

			// Rule 2: Domain packages must be 100% pure (no application, presentation, infrastructure, eventbus, pgx, net/http).
			if strings.HasSuffix(relPkg, "/domain") {
				if strings.Contains(imp, "/application") ||
					strings.Contains(imp, "/presentation") ||
					strings.Contains(imp, "/infrastructure") ||
					strings.Contains(imp, "/eventbus") ||
					strings.Contains(imp, "jackc/pgx") ||
					imp == "net/http" {
					t.Errorf("domain purity violation: '%s' imports forbidden dependency '%s'", relPkg, imp)
				}
			}

			// Rule 3: IntegrationEvents and PublicApi contracts must have zero internal layer/framework dependencies.
			if strings.HasSuffix(relPkg, "/integrationevents") || strings.HasSuffix(relPkg, "/publicapi") {
				if strings.Contains(imp, "/domain") ||
					strings.Contains(imp, "/application") ||
					strings.Contains(imp, "/presentation") ||
					strings.Contains(imp, "/infrastructure") ||
					strings.Contains(imp, "jackc/pgx") ||
					imp == "net/http" {
					t.Errorf("contract purity violation: '%s' imports forbidden dependency '%s'", relPkg, imp)
				}
			}

			// Rule 4: Application packages must never import presentation, infrastructure, pgx, or net/http.
			if strings.HasSuffix(relPkg, "/application") {
				if strings.Contains(imp, "/presentation") ||
					strings.Contains(imp, "/infrastructure") ||
					strings.Contains(imp, "jackc/pgx") ||
					imp == "net/http" {
					t.Errorf("application layer violation: '%s' imports forbidden dependency '%s'", relPkg, imp)
				}
			}

			// Rule 5: Presentation packages must never import infrastructure or pgx.
			if strings.HasSuffix(relPkg, "/presentation") {
				if strings.Contains(imp, "/infrastructure") || strings.Contains(imp, "jackc/pgx") {
					t.Errorf("presentation layer violation: '%s' imports forbidden dependency '%s'", relPkg, imp)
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

func TestSQLSchemaPerModuleIsolationAndForUpdateContentionLock(t *testing.T) {
	root := goRuntimeRoot(t)
	fset := token.NewFileSet()

	foundInventoryForUpdate := false

	for _, mod := range allModules {
		ownedSchema := mod
		modDir := filepath.Join(root, "internal", "modules", mod)
		sqlStatementCount := 0

		err := filepath.WalkDir(modDir, func(path string, d os.DirEntry, err error) error {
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

			relFile, _ := filepath.Rel(root, path)
			relFile = filepath.ToSlash(relFile)

			ast.Inspect(fileAST, func(n ast.Node) bool {
				lit, ok := n.(*ast.BasicLit)
				if !ok || lit.Kind != token.STRING {
					return true
				}
				val, err := strconv.Unquote(lit.Value)
				if err != nil || !sqlIndicatorRe.MatchString(val) {
					return true
				}

				// No SQL is allowed outside infrastructure!
				if !strings.Contains(relFile, "/infrastructure/") {
					t.Errorf("SQL statement found outside infrastructure layer in %s: %q", relFile, val)
				}

				sqlStatementCount++
				if mod == "inventory" &&
					strings.Contains(val, "FROM inventory.stock_items") &&
					strings.Contains(val, "ORDER BY product_id") &&
					strings.Contains(val, "FOR UPDATE") {
					foundInventoryForUpdate = true
				}

				refs := extractSQLTableReferences(val)
				for _, ref := range refs {
					lowerRef := strings.ToLower(ref)
					if strings.HasPrefix(lowerRef, "public.") {
						t.Errorf("forbidden public schema reference '%s' in %s", ref, relFile)
						continue
					}
					dot := strings.IndexByte(lowerRef, '.')
					if dot <= 0 {
						t.Errorf("unqualified SQL table reference '%s' in %s (must prefix '%s.<table>')", ref, relFile, ownedSchema)
						continue
					}
					schemaPrefix := lowerRef[:dot]
					if schemaPrefix != ownedSchema {
						t.Errorf(
							"cross-schema SQL violation in %s: module '%s' referenced '%s' (owned schema is '%s')",
							relFile, mod, ref, ownedSchema,
						)
					}
				}
				return true
			})
			return nil
		})
		if err != nil {
			t.Fatalf("scanning module %s failed: %v", mod, err)
		}
		if sqlStatementCount == 0 {
			t.Fatalf("expected SQL statements in module %s infrastructure, found 0", mod)
		}
	}

	hasInventory := false
	for _, m := range allModules {
		if m == "inventory" {
			hasInventory = true
		}
	}
	if hasInventory && !foundInventoryForUpdate {
		t.Errorf("expected inventory infrastructure to contain deadlock-free 'FROM inventory.stock_items ... ORDER BY product_id FOR UPDATE' lock")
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
