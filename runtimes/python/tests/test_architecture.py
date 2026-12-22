from __future__ import annotations

import ast
import re
import tempfile
import unittest
from collections.abc import Iterable
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent
APP_DIR = ROOT_DIR / "modular_monolith"
MODULES_DIR = APP_DIR / "modules"

MODULE_FOLDERS: tuple[str, ...] = ("contracts", "domain", "features", "database")

FORBIDDEN_IN_DOMAIN: frozenset[str] = frozenset(
    {
        "fastapi",
        "starlette",
        "pydantic",
        "psycopg",
        "psycopg_pool",
        "uvicorn",
    }
)
FORBIDDEN_IN_FEATURES: frozenset[str] = frozenset({"psycopg", "psycopg_pool"})
FORBIDDEN_IN_DATABASE: frozenset[str] = frozenset({"fastapi", "starlette", "pydantic", "uvicorn"})

_SQL_STATEMENT_RE = re.compile(
    r"\b(?:SELECT|INSERT\s+INTO|UPDATE|DELETE\s+FROM|CREATE\s+(?:UNIQUE\s+)?(?:SCHEMA|TABLE|INDEX)"
    r"|(?:ALTER|DROP)\s+(?:SCHEMA|TABLE)|TRUNCATE)\b",
    re.IGNORECASE,
)
_QUOTED_IDENT = r'"(?:[^"]|"")*"'
_IDENT = rf"(?:{_QUOTED_IDENT}|[^\W\d][\w$]*)"
_SQL_NOISE_RE = re.compile(rf"({_QUOTED_IDENT})|'(?:''|[^'])*'|--[^\n]*|/\*.*?\*/", re.DOTALL)
_DISTINCT_FROM_RE = re.compile(r"\bIS\s+(?:NOT\s+)?DISTINCT\s+FROM\b", re.IGNORECASE)
_GROUP_RE = re.compile(r"(\b(?:FROM|JOIN|EXTRACT|SUBSTRING|TRIM|OVERLAY)\s*)?\(([^()]*)\)", re.IGNORECASE)
_SUBQUERY_RE = re.compile(r"\s*(?:SELECT|WITH|VALUES)\b", re.IGNORECASE)
_CTE_RE = re.compile(
    rf"(?:\bWITH\s+(?:RECURSIVE\s+)?|,\s*)({_IDENT})\s*(?:\[\]\s*)?AS\s+(?:(?:NOT\s+)?MATERIALIZED\s+)?\[\]",
    re.IGNORECASE,
)
_CLAUSE_END_RE = re.compile(
    r"[\s\]'](?:WHERE|GROUP|HAVING|ORDER|LIMIT|OFFSET|FETCH|FOR|UNION|INTERSECT|EXCEPT|RETURNING|WINDOW|SET|VALUES|SELECT)\b"
    r"|;",
    re.IGNORECASE,
)
_CLAUSE_START_RE = re.compile(r"\b(?:FROM|JOIN|MERGE\s+INTO)\b", re.IGNORECASE)
_SOURCE_RE = re.compile(
    rf"(?:,|\b(?:FROM|JOIN|USING)\b)\s*(?:(?:ONLY|LATERAL)\s+)?({_IDENT})(?:\s*\.\s*({_IDENT}))?(\s*\.)?(\s*\[\])?",
    re.IGNORECASE,
)
_TARGET_RE = re.compile(
    r"(\b(?:FOR|KEY|DO|ON)\s+)?\b(?:INTO|UPDATE|REFERENCES|TRUNCATE(?:\s+TABLE)?"
    r"|(?:CREATE|ALTER|DROP|LOCK)\s+TABLE(?:\s+IF(?:\s+NOT)?\s+EXISTS)?"
    rf"|INDEX\s+(?:CONCURRENTLY\s+)?(?:IF\s+NOT\s+EXISTS\s+)?{_IDENT}\s+ON)\b"
    rf"\s*(?:ONLY\b\s*)?({_IDENT})(?:\s*\.\s*({_IDENT}))?(\s*\.)?",
    re.IGNORECASE,
)
_SCHEMA_RE = re.compile(
    rf"\b(?:CREATE|ALTER|DROP)\s+SCHEMA(?:\s+IF\s+(?:NOT\s+)?EXISTS)?\b\s*({_IDENT})", re.IGNORECASE
)
_NOT_A_TABLE: frozenset[str] = frozenset({"set", "on", "or", "of", "only", "lateral"})

# Schema files (schema.sql and the numbered migrations) are scanned as text, with comments, string literals and the
# uses of FROM and UPDATE that name no table removed first.
_SQL_FILE_NOISE_RE = re.compile(r"--[^\n]*|/\*.*?\*/|'(?:[^']|'')*'", re.DOTALL)
_SQL_FILE_NO_REF_RE = re.compile(
    r"\b(?:(?:ON|DO|FOR|KEY|BEFORE|AFTER|OR)\s+UPDATE|DISTINCT\s+FROM|EXTRACT\s*\(\s*\w+\s+FROM)\b", re.IGNORECASE
)
_SQL_FILE_CTE_RE = re.compile(r"\b(\w+)\s+AS\s+(?:(?:NOT\s+)?MATERIALIZED\s+)?\(", re.IGNORECASE)
_SQL_FILE_TABLE_RE = re.compile(
    r"\b(FROM|JOIN|(?:INSERT|MERGE)\s+INTO|UPDATE|REFERENCES|TRUNCATE(?:\s+TABLE)?"
    r"|(?:TABLE|VIEW|SEQUENCE|(?:DROP|ALTER)\s+INDEX)(?:\s+IF\s+(?:NOT\s+)?EXISTS)?|INDEX\b[^;()]*?\sON)"
    r"(?:\s+ONLY)?\s+([a-z_]\w*(?:\.\w+)?)(\s*\()?",
    re.IGNORECASE,
)


def _schema_file_references(sql: str) -> list[str]:
    """Every table, view, sequence and index a schema file names, in lowercase and as written (`schema.table`)."""
    sql = _SQL_FILE_NO_REF_RE.sub(" ", _SQL_FILE_NOISE_RE.sub(" ", sql).replace('"', ""))
    ctes = {name.lower() for name in _SQL_FILE_CTE_RE.findall(sql)}
    return [
        ref.lower()
        for clause, ref, call in _SQL_FILE_TABLE_RE.findall(sql)
        # FROM and JOIN can also name a common table expression or call a function.
        if not (clause.upper() in {"FROM", "JOIN"} and (call or ref.lower() in ctes))
    ]


def _sql_source(raw: str) -> str:
    """The SQL without string values and comments. Quoted identifiers stay, also with a comment marker inside."""
    return _SQL_NOISE_RE.sub(lambda noise: noise[1] or ("''" if noise[0].startswith("'") else " "), raw)


def _identifier(name: str) -> str:
    # PostgreSQL folds unquoted identifiers only. "users.accounts" is one unqualified identifier.
    return name[1:-1].replace('""', '"') if name.startswith('"') else name.lower()


def _referenced_tables(sql: str) -> list[tuple[str | None, str]]:
    """Every table the SQL names, with its schema, or None when it is unqualified or has more than two parts.

    Commas only separate tables inside a FROM list, so each parenthesised group is read on its own, innermost first,
    and then replaced by `[]`: what is left is flat clauses. CTE names and unqualified function calls are not tables.
    """
    refs: list[tuple[str | None, str]] = []
    ctes: set[str] = set()

    def add(first: str, table: str | None, more: str | None) -> None:
        if more:
            refs.append((None, f"{first}.{table}.*"))
        elif table:
            refs.append((_identifier(first), _identifier(table)))
        elif first.lower() not in _NOT_A_TABLE:
            refs.append((None, _identifier(first)))

    def read_clauses(text: str) -> None:
        ctes.update(_identifier(m[1]) for m in _CTE_RE.finditer(text))
        for clause in _CLAUSE_END_RE.split(text):
            start = _CLAUSE_START_RE.search(clause)
            if start is None:
                continue
            for m in _SOURCE_RE.finditer(clause, start.start()):
                if m[2] or not m[4]:
                    add(m[1], m[2], m[3])
        for m in _TARGET_RE.finditer(text):
            if not m[1]:
                add(m[2], m[3], m[4])

    text = _DISTINCT_FROM_RE.sub("=", _sql_source(sql)).replace("[", "(").replace("]", ")")
    while group := _GROUP_RE.search(text):
        before, body = group[1] or "", group[2]
        lead = before.strip().upper()
        if lead in ("FROM", "JOIN") and not _SUBQUERY_RE.match(body):
            read_clauses(f"FROM {body}")  # FROM (a JOIN b ON ...) is a list of tables, not a subquery.
        elif lead in ("", "FROM", "JOIN"):
            read_clauses(body)  # A subquery, a CTE, a column list or call arguments.
        # EXTRACT(field FROM source) and its kind name no table.
        text = f"{text[: group.start()]}{before} [] {text[group.end() :]}"
    # A parenthesis without its pair comes from SQL split over several strings.
    read_clauses(text.replace("(", " [] ;").replace(")", ";"))

    return [(schema, table) for schema, table in refs if schema is not None or table not in ctes]


def _sql_violations(sql: str, owner: str, schemas: Iterable[str]) -> list[str]:
    """Every reference outside the schema the module owns; `schemas` are those of all modules."""
    violations = [
        f"unqualified or foreign table '{table if schema is None else f'{schema}.{table}'}'"
        for schema, table in _referenced_tables(sql)
        if schema != owner
    ]
    source = _sql_source(sql)
    violations += [
        f"creates or changes foreign schema '{schema}'"
        for schema in map(_identifier, _SCHEMA_RE.findall(source))
        if schema != owner
    ]
    for foreign in ("public", *schemas):
        if foreign != owner and re.search(rf'\b{foreign}\s*\.|"{foreign}"\s*\.', source, re.IGNORECASE):
            violations.append(f"references foreign schema '{foreign}.'")
    return violations


def _discover_modules(modules_dir: Path) -> dict[str, str]:
    """Return {module folder: schema it declares}. Nothing registers a module here, so a new folder is under every rule.

    The folder's database/schema.py names the schema: `ORDERS_SCHEMA = "orders"` or `SCHEMA_NAME = "orders"`.
    """
    modules: dict[str, str] = {}
    for path in sorted(modules_dir.iterdir()):
        if path.suffix == ".py" and path.name != "__init__.py":
            raise AssertionError(f"{path} is outside every module: move it into a module folder")
        # Skips __pycache__, also what a deleted module leaves behind.
        if not path.is_dir() or all(p.is_dir() or p.suffix == ".pyc" for p in path.rglob("*")):
            continue
        schema_file = path / "database" / "schema.py"
        source = schema_file.read_text(encoding="utf-8") if schema_file.is_file() else ""
        found = set(re.findall(r"^(?:\w+_SCHEMA|SCHEMA_NAME)\b[^=\n]*=\s*[\"']([^\"']*)[\"']", source, re.MULTILINE))
        schema = next(iter(found), "")
        if len(found) != 1 or schema == "public" or not re.fullmatch(r"[a-z][a-z0-9_]*", schema):
            raise AssertionError(
                f"Module '{path.name}' declares schemas {sorted(found)}: declare exactly one snake_case schema, never "
                f"'public', by adding '{path.name.upper()}_SCHEMA = \"<schema>\"' to {schema_file}"
            )
        owner = next((name for name, owned in modules.items() if owned == schema), None)
        if owner is not None:
            raise AssertionError(f"Modules '{owner}' and '{path.name}' both declare schema '{schema}'")
        modules[path.name] = schema
    if not modules:
        raise AssertionError(f"No modules found under {modules_dir}")
    return modules


MODULES: dict[str, str] = _discover_modules(MODULES_DIR)


def _module_name_for_path(py_file: Path, root: Path = ROOT_DIR) -> str:
    rel = py_file.relative_to(root).with_suffix("")
    parts = list(rel.parts)
    if parts[-1] == "__init__":
        parts = parts[:-1]
    return ".".join(parts)


def _iter_modular_monolith_py_files() -> list[Path]:
    return sorted(APP_DIR.rglob("*.py"))


def _has_layer(mod_dir: Path, layer: str) -> bool:
    return (mod_dir / f"{layer}.py").is_file() or (mod_dir / layer / "__init__.py").is_file()


def _iter_layer_files(mod_dir: Path, layer: str) -> list[Path]:
    layer_file = mod_dir / f"{layer}.py"
    if layer_file.is_file():
        return [layer_file]
    layer_dir = mod_dir / layer
    if layer_dir.is_dir():
        return sorted(layer_dir.rglob("*.py"))
    return []


def _module_area(module_name: str) -> tuple[str, str] | None:
    """Return (module, area) for a dotted name under modular_monolith.modules; area is 'root' for the module package."""
    parts = module_name.split(".")
    if len(parts) < 3 or parts[:2] != ["modular_monolith", "modules"]:
        return None
    return parts[2], parts[3] if len(parts) > 3 else "root"


def _owner_module(py_file: Path) -> str | None:
    try:
        rel = py_file.relative_to(MODULES_DIR)
    except ValueError:
        return None
    return rel.parts[0] if rel.parts else None


def _extract_imports(py_file: Path, root: Path = ROOT_DIR) -> list[str]:
    source = py_file.read_text(encoding="utf-8")
    tree = ast.parse(source, filename=str(py_file))
    current_pkg = _module_name_for_path(py_file.parent / "__init__.py", root)
    imports: list[str] = []
    names: dict[str, str] = {}  # what each imported name stands for
    inner = {id(node.value) for node in ast.walk(tree) if isinstance(node, ast.Attribute)}

    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            for alias in node.names:
                imports.append(alias.name)
                package = alias.name.split(".")[0]
                names[alias.asname or package] = alias.name if alias.asname else package
        elif isinstance(node, ast.ImportFrom):
            base = node.module or ""
            if node.level > 0:
                pkg_parts = current_pkg.split(".")
                keep = max(0, len(pkg_parts) - (node.level - 1))
                prefix = ".".join(pkg_parts[:keep])
                base = f"{prefix}.{base}" if base else prefix
            if base:
                imports.append(base)
                for alias in node.names:
                    candidate = f"{base}.{alias.name}"
                    names[alias.asname or alias.name] = candidate
                    candidate_file = root.joinpath(*candidate.split(".")).with_suffix(".py")
                    candidate_pkg = root.joinpath(*candidate.split("."), "__init__.py")
                    if candidate_file.exists() or candidate_pkg.exists():
                        imports.append(candidate)
                    elif alias.name == "*" and base in ("modular_monolith", "modular_monolith.modules"):
                        imports.append("modular_monolith.modules.*")
        elif isinstance(node, ast.Call) and node.args and isinstance(node.args[0], ast.Constant):
            function = node.func.attr if isinstance(node.func, ast.Attribute) else getattr(node.func, "id", "")
            if function in ("import_module", "__import__") and isinstance(node.args[0].value, str):
                imports.append(node.args[0].value)

    # A package reaches its submodules by attribute: `import modular_monolith` and `modular_monolith.modules.x.domain`.
    for node in ast.walk(tree):
        if isinstance(node, ast.Attribute) and id(node) not in inner:
            path: list[str] = []
            while isinstance(node, ast.Attribute):
                path.insert(0, node.attr)
                node = node.value
            if isinstance(node, ast.Name) and node.id in names:
                dotted = ".".join([names[node.id], *path])
                through_package = names[node.id] in ("modular_monolith", "modular_monolith.modules")
                if through_package and _module_area(dotted) is not None:
                    imports.append(dotted)

    return imports


def _layout_violations(modules_dir: Path, modules: dict[str, str]) -> list[str]:
    allowed = {*MODULE_FOLDERS, "__init__.py", "__pycache__"}
    violations: list[str] = []
    for mod in modules:
        mod_dir = modules_dir / mod
        if not (mod_dir / "__init__.py").is_file():
            violations.append(f"Module '{mod}' has no root: add {mod_dir}/__init__.py")
        for folder in MODULE_FOLDERS:
            if not _has_layer(mod_dir, folder):
                violations.append(f"Module '{mod}' has no '{folder}' package: add {mod_dir}/{folder}/__init__.py")
        unexpected = sorted(p.name for p in mod_dir.iterdir() if p.name not in allowed)
        if unexpected:
            violations.append(
                f"Module '{mod}' may only contain __init__.py, contracts/, domain/, features/ and database/, "
                f"found {unexpected}"
            )
    return violations


def _isolation_violations(root: Path, modules: dict[str, str]) -> list[str]:
    violations: list[str] = []
    for mod in modules:
        for py_file in sorted((root / "modular_monolith" / "modules" / mod).rglob("*.py")):
            for imp in _extract_imports(py_file, root):
                target = _module_area(imp)
                if target is not None and target[0] != mod and target[1] != "contracts":
                    violations.append(f"{_module_name_for_path(py_file, root)} -> {imp}")
    return violations


class ArchitectureAndBoundaryTests(unittest.TestCase):
    def test_modules_have_root_contracts_domain_features_and_database(self) -> None:
        self.assertEqual([], _layout_violations(MODULES_DIR, MODULES))

        if "catalog" in MODULES:
            self.assertTrue((MODULES_DIR / "catalog" / "contracts" / "catalog_public_api.py").is_file())
        self.assertTrue((APP_DIR / "api" / "main.py").is_file())
        # Common is organized by concern, like .NET's ModularMonolith.Common, not by layer.
        for concern in ("auth", "config", "database", "domain", "inbox", "kernel", "outbox", "telemetry", "web"):
            self.assertTrue((APP_DIR / "common" / f"{concern}.py").is_file(), concern)
        self.assertTrue((APP_DIR / "common" / "event_bus" / "__init__.py").is_file())
        for layer in ("application", "infrastructure", "presentation"):
            self.assertFalse((APP_DIR / "common" / f"{layer}.py").exists(), layer)

    def test_strict_module_isolation_only_allows_other_modules_contracts(self) -> None:
        violations = _isolation_violations(ROOT_DIR, MODULES)
        self.assertEqual([], violations, f"Module isolation violations: {violations}")

    def test_host_only_uses_module_roots_and_contracts(self) -> None:
        violations: list[str] = []
        for py_file in _iter_modular_monolith_py_files():
            if _owner_module(py_file) is not None:
                continue
            mod_name = _module_name_for_path(py_file)
            for imp in _extract_imports(py_file):
                target = _module_area(imp)
                if target is None:
                    continue
                if mod_name.startswith("modular_monolith.common") or target[1] not in ("root", "contracts"):
                    violations.append(f"{mod_name} -> {imp}")

        self.assertEqual([], violations, f"Host boundary violations: {violations}")

    def test_domain_is_pure_and_has_zero_outward_dependencies(self) -> None:
        domain_files = [APP_DIR / "common" / "domain.py"]
        for m in MODULES:
            domain_files.extend(_iter_layer_files(MODULES_DIR / m, "domain"))

        violations: list[str] = []
        for py_file in domain_files:
            owner_mod = _owner_module(py_file)
            for imp in _extract_imports(py_file):
                root_pkg = imp.split(".")[0]
                if root_pkg in FORBIDDEN_IN_DOMAIN:
                    violations.append(f"{_module_name_for_path(py_file)} -> {imp}")
                if imp.startswith("modular_monolith."):
                    allowed_intra = owner_mod is not None and _module_area(imp) == (owner_mod, "domain")
                    if imp != "modular_monolith.common.domain" and not allowed_intra:
                        violations.append(f"{_module_name_for_path(py_file)} -> {imp}")

        self.assertEqual([], violations, f"Domain purity violations: {violations}")

    def test_contracts_have_zero_internal_or_framework_dependencies(self) -> None:
        violations: list[str] = []
        for m in MODULES:
            for py_file in _iter_layer_files(MODULES_DIR / m, "contracts"):
                for imp in _extract_imports(py_file):
                    root_pkg = imp.split(".")[0]
                    if root_pkg in FORBIDDEN_IN_DOMAIN:
                        violations.append(f"{_module_name_for_path(py_file)} -> {imp}")
                    if imp.startswith("modular_monolith."):
                        allowed_intra = _module_area(imp) == (m, "contracts")
                        shared_kernel = ("modular_monolith.common.domain", "modular_monolith.common.event_bus.events")
                        if imp not in shared_kernel and not allowed_intra:
                            violations.append(f"{_module_name_for_path(py_file)} -> {imp}")

        self.assertEqual([], violations, f"Contracts purity violations: {violations}")

    def test_features_never_import_module_root_host_or_sql_driver(self) -> None:
        violations: list[str] = []
        for m in MODULES:
            for py_file in _iter_layer_files(MODULES_DIR / m, "features"):
                for imp in _extract_imports(py_file):
                    if imp.split(".")[0] in FORBIDDEN_IN_FEATURES:
                        violations.append(f"{_module_name_for_path(py_file)} -> {imp}")
                    if imp.startswith("modular_monolith.api") or _module_area(imp) == (m, "root"):
                        violations.append(f"{_module_name_for_path(py_file)} -> {imp}")

        self.assertEqual([], violations, f"Features violations: {violations}")

    def test_database_never_imports_features_module_root_http_or_host(self) -> None:
        violations: list[str] = []
        for m in MODULES:
            for py_file in _iter_layer_files(MODULES_DIR / m, "database"):
                for imp in _extract_imports(py_file):
                    area = _module_area(imp)
                    if (
                        imp.split(".")[0] in FORBIDDEN_IN_DATABASE
                        or imp.startswith("modular_monolith.api")
                        or imp.startswith("modular_monolith.common.web")
                        or (area is not None and area[1] in ("features", "root"))
                    ):
                        violations.append(f"{_module_name_for_path(py_file)} -> {imp}")

        self.assertEqual([], violations, f"Database violations: {violations}")

    def test_no_service_protocols_or_abcs_in_features_or_database(self) -> None:
        # Contracts may declare a Protocol (CatalogPublicApi); module internals use concrete classes.
        violations: list[str] = []
        for m in MODULES:
            internals = _iter_layer_files(MODULES_DIR / m, "features") + _iter_layer_files(MODULES_DIR / m, "database")
            for py_file in internals:
                tree = ast.parse(py_file.read_text(encoding="utf-8"), filename=str(py_file))
                for node in ast.walk(tree):
                    if not isinstance(node, ast.ClassDef):
                        continue
                    bases = {b.id if isinstance(b, ast.Name) else getattr(b, "attr", "") for b in node.bases}
                    if bases & {"Protocol", "ABC"}:
                        violations.append(f"{_module_name_for_path(py_file)}.{node.name}")

        self.assertEqual([], violations, f"Use concrete classes instead of Protocol/ABC interfaces: {violations}")

    def test_common_protocols_are_only_seams_with_several_implementations(self) -> None:
        # A Protocol in common is warranted only when more than one class implements it.
        allowed = {"modular_monolith.common.event_bus.events.EventBus"}  # InMemoryEventBus + RabbitMqEventBus
        found: list[str] = []
        for py_file in sorted((APP_DIR / "common").rglob("*.py")):
            tree = ast.parse(py_file.read_text(encoding="utf-8"), filename=str(py_file))
            for node in ast.walk(tree):
                if isinstance(node, ast.ClassDef):
                    bases = {b.id if isinstance(b, ast.Name) else getattr(b, "attr", "") for b in node.bases}
                    if bases & {"Protocol", "ABC"}:
                        found.append(f"{_module_name_for_path(py_file)}.{node.name}")
        self.assertEqual([], sorted(set(found) - allowed), f"Single-implementation abstractions in common: {found}")

    def test_modules_have_no_repository_classes_or_application_facades(self) -> None:
        violations: list[str] = []
        for m in MODULES:
            for py_file in sorted((MODULES_DIR / m).rglob("*.py")):
                if py_file.name.endswith("_repository.py") or py_file.name == "application.py":
                    violations.append(_module_name_for_path(py_file))
                tree = ast.parse(py_file.read_text(encoding="utf-8"), filename=str(py_file))
                for node in ast.walk(tree):
                    if isinstance(node, ast.ClassDef) and node.name.endswith(("Repository", "Application")):
                        violations.append(f"{_module_name_for_path(py_file)}.{node.name}")
        self.assertEqual([], violations, f"Use the module Db class and plain handlers: {violations}")

    def test_only_features_register_http_routes(self) -> None:
        route_re = re.compile(r"@router\.(?:get|post|put|patch|delete)\(")
        violations: list[str] = []
        for m in MODULES:
            for py_file in sorted((MODULES_DIR / m).rglob("*.py")):
                if _module_area(_module_name_for_path(py_file)) == (m, "features"):
                    continue
                if route_re.search(py_file.read_text(encoding="utf-8")):
                    violations.append(_module_name_for_path(py_file))

        self.assertEqual([], violations, f"HTTP routes belong in features/: {violations}")

    def test_sql_lives_only_in_database_or_features(self) -> None:
        violations: list[str] = []
        for m in MODULES:
            for py_file in sorted((MODULES_DIR / m).rglob("*.py")):
                if _module_area(_module_name_for_path(py_file))[1] in ("database", "features"):
                    continue
                tree = ast.parse(py_file.read_text(encoding="utf-8"), filename=str(py_file))
                for node in ast.walk(tree):
                    if (
                        isinstance(node, ast.Constant)
                        and isinstance(node.value, str)
                        and _SQL_STATEMENT_RE.search(_sql_source(node.value))
                        and re.search(r"\b(?:FROM|INTO|SET|TABLE|SCHEMA|TRUNCATE)\b", node.value, re.I)
                    ):
                        violations.append(f"{_module_name_for_path(py_file)}:{node.lineno}")

        self.assertEqual([], violations, f"SQL must live in database/ or features/: {violations}")

    def test_production_module_dependency_graph_is_strictly_acyclic(self) -> None:
        known_modules = {_module_name_for_path(f): f for f in _iter_modular_monolith_py_files()}
        adjacency: dict[str, set[str]] = {m: set() for m in known_modules}

        for mod_name, py_file in known_modules.items():
            for imp in _extract_imports(py_file):
                if imp in known_modules and imp != mod_name:
                    adjacency[mod_name].add(imp)

        state: dict[str, int] = dict.fromkeys(known_modules, 0)  # 0=unvisited, 1=visiting, 2=visited
        cycles: list[list[str]] = []

        def _dfs(node: str, stack: list[str]) -> None:
            state[node] = 1
            stack.append(node)
            for nxt in sorted(adjacency[node]):
                if state[nxt] == 1:
                    idx = stack.index(nxt)
                    cycles.append([*stack[idx:], nxt])
                elif state[nxt] == 0:
                    _dfs(nxt, stack)
            stack.pop()
            state[node] = 2

        for node in sorted(known_modules):
            if state[node] == 0:
                _dfs(node, [])

        self.assertEqual([], cycles, f"Cyclic dependencies detected: {cycles}")


def _scan_sql(modules_dir: Path, mod: str, modules: dict[str, str]) -> tuple[int, list[str]]:
    """The number of SQL strings in the module, and every table reference outside the schema it owns."""
    # A piece of a statement, as in "SELECT id " + "FROM orders.orders", counts when it names a module's table.
    fragment_re = re.compile(
        rf"\b(?:FROM|JOIN|USING|INTO|UPDATE)\s+\"?(?:{'|'.join(modules.values())})\"?\s*\.", re.IGNORECASE
    )
    sql_count = 0
    violations: list[str] = []
    for py_file in sorted((modules_dir / mod).rglob("*.py")):
        tree = ast.parse(py_file.read_text(encoding="utf-8"), filename=str(py_file))
        for node in ast.walk(tree):
            if not (isinstance(node, ast.Constant) and isinstance(node.value, str)):
                continue
            sql = _sql_source(node.value)
            if not _SQL_STATEMENT_RE.search(sql) and not fragment_re.search(sql):
                continue

            sql_count += 1
            where = f"{mod}/{py_file.name}:{node.lineno}"
            violations.extend(f"{where} {error}" for error in _sql_violations(sql, modules[mod], modules.values()))
    return sql_count, violations


class SqlSchemaPerModuleTests(unittest.TestCase):
    def test_no_dynamic_fstring_sql_inside_modules(self) -> None:
        violations: list[str] = []
        for mod in MODULES:
            for py_file in sorted((MODULES_DIR / mod).rglob("*.py")):
                tree = ast.parse(py_file.read_text(encoding="utf-8"), filename=str(py_file))
                for node in ast.walk(tree):
                    if isinstance(node, ast.JoinedStr):
                        literal_text = "".join(
                            part.value
                            for part in node.values
                            if isinstance(part, ast.Constant) and isinstance(part.value, str)
                        )
                        if _SQL_STATEMENT_RE.search(_sql_source(literal_text)):
                            violations.append(f"{py_file.name}:{node.lineno}: f-string SQL forbidden")

        self.assertEqual([], violations, f"Dynamic f-string SQL found: {violations}")

    def test_every_module_sql_statement_explicitly_prefixes_owned_schema(self) -> None:
        total = 0
        for mod in MODULES:
            sql_count, violations = _scan_sql(MODULES_DIR, mod, MODULES)
            self.assertEqual([], violations, f"SQL schema-per-module violations: {violations}")
            total += sql_count
        # A new module may have no SQL yet, but a scan that finds next to none is broken.
        self.assertGreaterEqual(total, 8, f"Expected SQL statements in the modules, found only {total}")

    def test_schema_files_only_name_their_own_schema(self) -> None:
        for module, schema in MODULES.items():
            sql_files = sorted((MODULES_DIR / module).rglob("*.sql"))
            references: list[str] = []
            for sql_file in sql_files:
                self.assertEqual(
                    MODULES_DIR / module / "database",
                    sql_file.parent,
                    f"{sql_file} is never applied: schema files belong directly in the module's database folder",
                )
                found = _schema_file_references(sql_file.read_text(encoding="utf-8"))
                foreign = [ref for ref in found if not ref.startswith(f"{schema}.")]
                self.assertEqual([], foreign, f"{sql_file} names tables outside schema '{schema}' or without a schema")
                references += found
            # A new module may have no schema file yet, but one that names no table means the scan is broken.
            if sql_files:
                self.assertTrue(references, f"Expected table references in {module}/database/schema.sql")

    def test_schema_file_scanner_finds_foreign_and_unqualified_tables(self) -> None:
        clean = """
            -- copied from the old notes table
            ALTER TABLE users.users ADD COLUMN note text NOT NULL DEFAULT 'moved from orders';
            ALTER TABLE "users"."user_roles" ADD CONSTRAINT fk FOREIGN KEY (role) REFERENCES users.roles(name)
                ON UPDATE CASCADE;
            CREATE UNIQUE INDEX IF NOT EXISTS ix_note ON users.users (note) WHERE note IS DISTINCT FROM email;
            WITH recent AS (SELECT id FROM users.users) UPDATE users.users SET note = '' FROM recent;
            INSERT INTO users.roles (name) SELECT * FROM unnest(ARRAY['x']) ON CONFLICT (name) DO UPDATE SET name = 'x';
        """
        self.assertEqual({"users.users", "users.user_roles", "users.roles"}, set(_schema_file_references(clean)))
        for sql, expected in {
            "ALTER TABLE accounts ADD COLUMN note text;": ["accounts"],
            "ALTER TABLE IF EXISTS ONLY billing.accounts DROP COLUMN note;": ["billing.accounts"],
            'CREATE TABLE public."notes" (id uuid);': ["public.notes"],
            "CREATE TABLE users.notes (id uuid REFERENCES accounts (id));": ["users.notes", "accounts"],
            "CREATE INDEX ix_note ON accounts (note);": ["accounts"],
            "DROP INDEX IF EXISTS ix_note;": ["ix_note"],
            "UPDATE users.users u SET note = a.note FROM accounts a;": ["users.users", "accounts"],
            "DELETE FROM accounts;": ["accounts"],
            "TRUNCATE billing.accounts;": ["billing.accounts"],
        }.items():
            with self.subTest(sql):
                self.assertEqual(expected, _schema_file_references(sql))

    def test_generated_module_schemas_only_access_owned_tables(self) -> None:
        for mod, owner in MODULES.items():
            for sql_file in sorted((MODULES_DIR / mod).rglob("*.sql")):
                with self.subTest(file=str(sql_file)):
                    sql = sql_file.read_text(encoding="utf-8")
                    self.assertEqual([], _sql_violations(sql, owner, MODULES.values()))

    def test_sql_guard_rejects_unqualified_or_foreign_tables_even_in_a_single_module_project(self) -> None:
        for sql in (
            'SELECT * FROM "accounts"',
            'SELECT * FROM "accounts--archive"',
            "SELECT * FROM users.external.accounts",
            'SELECT * FROM "users.accounts"',
            'SELECT * FROM "USERS"."accounts"',
            'SELECT * FROM users.roles JOIN "external" . "accounts" ON true',
            'UPDATE "accounts" SET status = 1',
            'update only "external"."accounts" set status = 1',
            "UPDATE /* target */ external.accounts SET status = 1",
            'DELETE FROM "public"."accounts"',
            'INSERT INTO "external".accounts VALUES (1)',
            'INSERT/* comment */INTO "external".accounts VALUES (1)',
            'CREATE TABLE users.accounts (id int REFERENCES "external".roles)',
            'CREATE INDEX "idx" ON "external".accounts (id)',
            'CREATE SCHEMA users; CREATE SCHEMA IF NOT EXISTS "external"',
            'ALTER TABLE "accounts" DROP COLUMN active',
            "TRUNCATE external.accounts",
        ):
            with self.subTest(sql=sql):
                self.assertRegex(_sql_source(sql), _SQL_STATEMENT_RE)
                self.assertTrue(_sql_violations(sql, "users", ["users"]))

    def test_sql_guard_allows_owned_tables_row_locks_and_upserts(self) -> None:
        for sql in (
            'SELECT * FROM "users" . "accounts" FOR UPDATE SKIP LOCKED',
            'SELECT * FROM USERS."accounts" FOR NO KEY UPDATE OF accounts NOWAIT',
            "INSERT INTO users.accounts VALUES (1) ON CONFLICT (id) DO\n UPDATE SET value = 2",
            "UPDATE users.accounts SET value = 'FROM public.accounts' -- JOIN external.accounts",
            'CREATE SCHEMA "users"; CREATE TABLE IF NOT EXISTS "users"."accounts" (id int)',
        ):
            with self.subTest(sql=sql):
                self.assertEqual([], _sql_violations(sql, "users", ["users"]))

    def test_inventory_stock_reservation_uses_ordered_for_update_lock_and_xmin(self) -> None:
        if "inventory" not in MODULES:
            return
        inv_infra = "\n".join(
            f.read_text(encoding="utf-8") for f in _iter_layer_files(MODULES_DIR / "inventory", "database")
        )
        self.assertIn("FROM inventory.stock_items", inv_infra)
        self.assertIn("ORDER BY product_id", inv_infra)
        self.assertIn("FOR UPDATE", inv_infra)
        self.assertIn("xmin", inv_infra)


class UnregisteredModuleTests(unittest.TestCase):
    """The rules above prove nothing about a module they never look at. These trees hold modules no test names."""

    def setUp(self) -> None:
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.modules_dir = self.root / "modular_monolith" / "modules"
        self._write("__init__.py", "")
        self._write_module("purchase_orders", "purchase_orders", "", "SELECT id FROM purchase_orders.lines")

    def _write(self, file: str, source: str) -> None:
        path = self.modules_dir / file
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(source, encoding="utf-8")

    def _write_module(self, name: str, schema: str, imports: str, sql: str) -> None:
        for package in ("", *(f"{folder}/" for folder in MODULE_FOLDERS)):
            self._write(f"{name}/{package}__init__.py", "")
        self._write(f"{name}/database/schema.py", f'{name.upper()}_SCHEMA = "{schema}"\n')
        self._write(f"{name}/features/list_all.py", f'{imports}\nQUERY = "{sql}"\n')

    def _violations(self) -> list[str]:
        modules = _discover_modules(self.modules_dir)
        sql = [v for mod in modules for v in _scan_sql(self.modules_dir, mod, modules)[1]]
        return _layout_violations(self.modules_dir, modules) + _isolation_violations(self.root, modules) + sql

    def test_a_clean_module_passes(self) -> None:
        self._write_module(
            "billing",
            "billing",
            "from modular_monolith.modules.purchase_orders.contracts import PurchaseOrderPlaced",
            "SELECT id FROM billing.invoices",
        )
        self.assertEqual([], self._violations())

    def test_a_foreign_join_and_a_foreign_internal_import_are_reported(self) -> None:
        self._write_module(
            "billing",
            "billing",
            "from modular_monolith.modules.purchase_orders.domain import PurchaseOrder",
            "SELECT i.id FROM billing.invoices i JOIN purchase_orders.lines l ON l.id = i.line_id",
        )
        violations = self._violations()
        self.assertIn(
            "modular_monolith.modules.billing.features.list_all -> modular_monolith.modules.purchase_orders.domain",
            violations,
        )
        self.assertIn("billing/list_all.py:2 references foreign schema 'purchase_orders.'", violations)

    def test_a_module_without_sql_or_use_cases_passes(self) -> None:
        self._write_module("billing", "billing", "", "")
        (self.modules_dir / "billing" / "features" / "list_all.py").unlink()
        self.assertEqual([], self._violations())

    def test_every_way_to_name_another_modules_internals_is_reported(self) -> None:
        for imports in (
            "from modular_monolith.modules import purchase_orders",
            "from modular_monolith.modules import purchase_orders as po",
            "from modular_monolith.modules import *",
            "import modular_monolith.modules.purchase_orders.domain as po",
            "from ...purchase_orders.domain import PurchaseOrder",
            "from ... import purchase_orders",
            "import modular_monolith\nmodular_monolith.modules.purchase_orders.domain.PurchaseOrder()",
            "import modular_monolith.common.domain\nx: modular_monolith.modules.purchase_orders.domain.PurchaseOrder",
            "from modular_monolith import modules as m\nm.purchase_orders.domain.PurchaseOrder()",
            "import importlib\nimportlib.import_module('modular_monolith.modules.purchase_orders.domain')",
        ):
            with self.subTest(imports):
                self._write_module("billing", "billing", imports, "")
                self.assertRegex(
                    "\n".join(self._violations()), r"^modular_monolith\.modules\.billing\.features\.list_all -> "
                )

        self._write_module(
            "billing",
            "billing",
            "import modular_monolith.modules.purchase_orders.contracts as po\n"
            "from ...purchase_orders.contracts import PurchaseOrderPlaced\n"
            "from .. import database\n"
            "from modular_monolith import modules\n"
            "modules.purchase_orders.contracts.PurchaseOrderPlaced()\n"
            "modules.billing.domain.Invoice()\n"
            "purchase_orders = object()\n"
            "purchase_orders.domain.anything()",
            "",
        )
        self.assertEqual([], self._violations())

    def test_every_table_in_a_from_list_is_read(self) -> None:
        for sql in (
            "SELECT 1 FROM billing.a x, purchase_orders.lines y",
            "SELECT x.id,\n y.id\nFROM billing.a AS x,\n     purchase_orders.lines AS y\nWHERE x.id = y.id",
            "SELECT 1 FROM billing.a x JOIN billing.b y ON y.id = x.id, purchase_orders.lines l",
            "SELECT 1 FROM billing.a x, LATERAL (SELECT 1, 2 FROM billing.b) y, purchase_orders.lines l",
            "SELECT 1 FROM billing.a x, unnest($1::int[], $2::int[]) u, purchase_orders.lines",
            "SELECT (SELECT count(*) FROM billing.a x, purchase_orders.lines y), 2",
            "SELECT 1 FROM (billing.a x CROSS JOIN purchase_orders.lines y)",
            "DELETE FROM billing.a USING billing.b, purchase_orders.lines l",
            "UPDATE billing.a AS x SET n = 1 FROM billing.b, purchase_orders.lines l",
            'SELECT 1 FROM billing.a, "purchase_orders"."lines"',
            "SELECT 1 FROM billing.a, -- it's here\n purchase_orders.lines",
        ):
            with self.subTest(sql):
                foreign = [ref for ref in _referenced_tables(sql) if ref[0] != "billing"]
                self.assertEqual([("purchase_orders", "lines")], foreign)
        self.assertEqual([("billing", "a"), (None, "lines")], _referenced_tables("SELECT 1 FROM billing.a x, lines y"))
        self.assertEqual([(None, "lines")], _referenced_tables("INSERT INTO lines (id, n) VALUES ($1, $2)"))

        for sql in (
            "SELECT x.id, lower(x.m), y.n FROM billing.a x ORDER BY x.id, y.n",
            "SELECT x.id FROM billing.a x JOIN billing.b y ON lower(x.m, y.m) = 1 WHERE x.id = 1 GROUP BY x.id, y.n",
            "SELECT t.id FROM unnest(%s::uuid[], %s::int[]) AS t(id, n), billing.a",
            "WITH a AS (SELECT 1 FROM billing.a), b (m, n) AS (SELECT 1, 2 FROM a) SELECT 1 FROM a, b",
            "SELECT EXTRACT(EPOCH FROM x.created_at), x.id FROM billing.a x",
            "UPDATE billing.a SET m = 1, n = 2 WHERE o IS DISTINCT FROM p RETURNING m, n",
            "INSERT INTO billing.a (m, n) SELECT x.m, x.n FROM billing.b x ON CONFLICT (m) DO UPDATE SET n = 1, o = 2",
            "SELECT 'FROM b, c', x.n FROM billing.a x FOR UPDATE OF x SKIP LOCKED",
        ):
            with self.subTest(sql):
                self.assertEqual([], [ref for ref in _referenced_tables(sql) if ref[0] != "billing"])

    def test_quoted_and_split_statements_are_reported(self) -> None:
        for sql in (
            'SELECT id FROM billing.invoices, \\"purchase_orders\\".\\"lines\\"',
            'SELECT id " + " FROM purchase_orders.lines',
        ):
            with self.subTest(sql):
                self._write_module("billing", "billing", "", sql)
                self.assertRegex("\n".join(self._violations()), "foreign table 'purchase_orders.lines'")

    def test_a_missing_part_is_reported(self) -> None:
        (self.modules_dir / "purchase_orders" / "domain" / "__init__.py").unlink()
        self.assertRegex("\n".join(self._violations()), r"has no 'domain' package: add .*/domain/__init__\.py")

    def test_discovery_never_skips_a_module_it_cannot_check(self) -> None:
        self._write("billing/__init__.py", "")
        with self.assertRaisesRegex(AssertionError, "adding 'BILLING_SCHEMA = "):
            _discover_modules(self.modules_dir)

        self._write_module("billing", "purchase_orders", "", "")
        with self.assertRaisesRegex(AssertionError, "both declare schema 'purchase_orders'"):
            _discover_modules(self.modules_dir)

        self._write("invoices.py", "")
        with self.assertRaisesRegex(AssertionError, "outside every module"):
            _discover_modules(self.modules_dir)

        with tempfile.TemporaryDirectory() as empty, self.assertRaisesRegex(AssertionError, "No modules found"):
            _discover_modules(Path(empty))


if __name__ == "__main__":
    unittest.main()
