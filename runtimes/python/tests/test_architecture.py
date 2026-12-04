from __future__ import annotations

import ast
import re
import unittest
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent
ORBIT_DIR = ROOT_DIR / "orbit"
MODULES_DIR = ORBIT_DIR / "modules"

EXPECTED_MODULES: tuple[str, ...] = ("users", "catalog", "inventory", "orders", "shipments")
EXPECTED_LAYERS: tuple[str, ...] = (
    "domain",
    "integration_events",
    "application",
    "presentation",
    "infrastructure",
)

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
FORBIDDEN_IN_APPLICATION: frozenset[str] = frozenset(
    {
        "fastapi",
        "starlette",
        "pydantic",
        "psycopg",
        "psycopg_pool",
        "uvicorn",
    }
)
FORBIDDEN_IN_PRESENTATION: frozenset[str] = frozenset(
    {
        "psycopg",
        "psycopg_pool",
    }
)

_SQL_STATEMENT_RE = re.compile(
    r"\b(?:SELECT|INSERT\s+INTO|UPDATE|DELETE\s+FROM|CREATE\s+(?:UNIQUE\s+)?(?:SCHEMA|TABLE|INDEX))\b",
    re.IGNORECASE,
)
_SINGLE_QUOTED_RE = re.compile(r"'(?:''|[^'])*'")
_LINE_COMMENT_RE = re.compile(r"--[^\n]*")

# Captures table references in DML, DQL, and DDL statements
_TABLE_REF_PATTERNS: tuple[re.Pattern[str], ...] = (
    re.compile(r"\bFROM\s+([a-zA-Z_][a-zA-Z0-9_.]*)", re.IGNORECASE),
    re.compile(r"\bJOIN\s+([a-zA-Z_][a-zA-Z0-9_.]*)", re.IGNORECASE),
    re.compile(r"\bINTO\s+([a-zA-Z_][a-zA-Z0-9_.]*)", re.IGNORECASE),
    re.compile(r"(?<!DO\s)\bUPDATE\s+([a-zA-Z_][a-zA-Z0-9_.]*)", re.IGNORECASE),
    re.compile(r"\bCREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?([a-zA-Z_][a-zA-Z0-9_.]*)", re.IGNORECASE),
    re.compile(
        r"\bCREATE\s+(?:UNIQUE\s+)?INDEX\s+(?:IF\s+NOT\s+EXISTS\s+)?[a-zA-Z0-9_]+\s+ON\s+([a-zA-Z_][a-zA-Z0-9_.]*)",
        re.IGNORECASE,
    ),
    re.compile(r"\bREFERENCES\s+([a-zA-Z_][a-zA-Z0-9_.]*)", re.IGNORECASE),
)


def _module_name_for_path(py_file: Path) -> str:
    rel = py_file.relative_to(ROOT_DIR).with_suffix("")
    parts = list(rel.parts)
    if parts[-1] == "__init__":
        parts = parts[:-1]
    return ".".join(parts)


def _iter_orbit_py_files() -> list[Path]:
    return sorted(ORBIT_DIR.rglob("*.py"))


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


def _owner_module(py_file: Path) -> str | None:
    try:
        rel = py_file.relative_to(MODULES_DIR)
    except ValueError:
        return None
    return rel.parts[0] if rel.parts else None


def _extract_imports(py_file: Path) -> list[str]:
    source = py_file.read_text(encoding="utf-8")
    tree = ast.parse(source, filename=str(py_file))
    current_pkg = _module_name_for_path(py_file.parent / "__init__.py")
    imports: list[str] = []

    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            for alias in node.names:
                imports.append(alias.name)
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
                    candidate_file = ROOT_DIR.joinpath(*candidate.split(".")).with_suffix(".py")
                    candidate_pkg = ROOT_DIR.joinpath(*candidate.split("."), "__init__.py")
                    if candidate_file.exists() or candidate_pkg.exists():
                        imports.append(candidate)

    return imports


class ArchitectureAndBoundaryTests(unittest.TestCase):
    def test_expected_bounded_contexts_and_clean_architecture_layers_exist(self) -> None:
        for mod in EXPECTED_MODULES:
            mod_dir = MODULES_DIR / mod
            self.assertTrue(mod_dir.is_dir(), f"Missing bounded context directory: {mod_dir}")
            for layer in EXPECTED_LAYERS:
                self.assertTrue(
                    _has_layer(mod_dir, layer),
                    f"Missing layer '{layer}.py' or '{layer}/__init__.py' in module '{mod}'",
                )

        if "catalog" in EXPECTED_MODULES:
            self.assertTrue(_has_layer(MODULES_DIR / "catalog", "public_api"))
        self.assertTrue((ORBIT_DIR / "api" / "main.py").is_file())
        for common_layer in ("domain", "application", "event_bus", "infrastructure", "presentation"):
            self.assertTrue((ORBIT_DIR / "common" / f"{common_layer}.py").is_file())

    def test_strict_module_isolation_forbids_internal_cross_module_imports(self) -> None:
        violations: list[str] = []
        for mod_a in EXPECTED_MODULES:
            for py_file in sorted((MODULES_DIR / mod_a).rglob("*.py")):
                for imp in _extract_imports(py_file):
                    if not imp.startswith("orbit.modules."):
                        continue
                    parts = imp.split(".")
                    if len(parts) < 4:
                        continue
                    mod_b = parts[2]
                    target_layer = parts[3]
                    if mod_b == mod_a:
                        continue
                    allowed = target_layer == "integration_events" or (
                        mod_b == "catalog" and target_layer == "public_api"
                    )
                    if not allowed:
                        violations.append(f"{_module_name_for_path(py_file)} -> {imp}")

        self.assertEqual([], violations, f"Module isolation violations: {violations}")

    def test_domain_layer_is_pure_and_has_zero_outward_dependencies(self) -> None:
        domain_files = [ORBIT_DIR / "common" / "domain.py"]
        for m in EXPECTED_MODULES:
            domain_files.extend(_iter_layer_files(MODULES_DIR / m, "domain"))

        violations: list[str] = []
        for py_file in domain_files:
            owner_mod = _owner_module(py_file)
            for imp in _extract_imports(py_file):
                root_pkg = imp.split(".")[0]
                if root_pkg in FORBIDDEN_IN_DOMAIN:
                    violations.append(f"{_module_name_for_path(py_file)} -> {imp}")
                if imp.startswith("orbit."):
                    allowed_intra = owner_mod is not None and (
                        imp == f"orbit.modules.{owner_mod}.domain"
                        or imp.startswith(f"orbit.modules.{owner_mod}.domain.")
                    )
                    if imp != "orbit.common.domain" and not allowed_intra:
                        violations.append(f"{_module_name_for_path(py_file)} -> {imp}")

        self.assertEqual([], violations, f"Domain layer purity violations: {violations}")

    def test_contract_seams_have_zero_internal_layer_or_framework_dependencies(self) -> None:
        seam_entries: list[tuple[str, str, Path]] = []
        for m in EXPECTED_MODULES:
            for py_file in _iter_layer_files(MODULES_DIR / m, "integration_events"):
                seam_entries.append((m, "integration_events", py_file))
            for py_file in _iter_layer_files(MODULES_DIR / m, "public_api"):
                seam_entries.append((m, "public_api", py_file))

        violations: list[str] = []
        for owner_mod, seam_name, py_file in seam_entries:
            for imp in _extract_imports(py_file):
                root_pkg = imp.split(".")[0]
                if root_pkg in FORBIDDEN_IN_DOMAIN:
                    violations.append(f"{_module_name_for_path(py_file)} -> {imp}")
                if imp.startswith("orbit."):
                    allowed_intra = imp == f"orbit.modules.{owner_mod}.{seam_name}" or imp.startswith(
                        f"orbit.modules.{owner_mod}.{seam_name}."
                    )
                    if imp not in ("orbit.common.domain", "orbit.common.application") and not allowed_intra:
                        violations.append(f"{_module_name_for_path(py_file)} -> {imp}")

        self.assertEqual([], violations, f"Contract seam purity violations: {violations}")

    def test_application_layer_never_imports_presentation_infrastructure_or_frameworks(self) -> None:
        app_files = [
            ORBIT_DIR / "common" / "application.py",
            ORBIT_DIR / "common" / "event_bus.py",
        ]
        for m in EXPECTED_MODULES:
            app_files.extend(_iter_layer_files(MODULES_DIR / m, "application"))

        violations: list[str] = []
        for py_file in app_files:
            for imp in _extract_imports(py_file):
                root_pkg = imp.split(".")[0]
                if root_pkg in FORBIDDEN_IN_APPLICATION:
                    violations.append(f"{_module_name_for_path(py_file)} -> {imp}")
                if (
                    imp.endswith(".presentation")
                    or ".presentation." in imp
                    or imp.endswith(".infrastructure")
                    or ".infrastructure." in imp
                    or imp.startswith("orbit.api")
                ):
                    violations.append(f"{_module_name_for_path(py_file)} -> {imp}")

        self.assertEqual([], violations, f"Application layer purity violations: {violations}")

    def test_presentation_layer_never_imports_infrastructure_or_sql_drivers(self) -> None:
        pres_files = [ORBIT_DIR / "common" / "presentation.py"]
        for m in EXPECTED_MODULES:
            pres_files.extend(_iter_layer_files(MODULES_DIR / m, "presentation"))

        violations: list[str] = []
        for py_file in pres_files:
            owner_mod = _owner_module(py_file)
            for imp in _extract_imports(py_file):
                root_pkg = imp.split(".")[0]
                if root_pkg in FORBIDDEN_IN_PRESENTATION:
                    violations.append(f"{_module_name_for_path(py_file)} -> {imp}")
                if imp.endswith(".infrastructure") or ".infrastructure." in imp or imp.startswith("orbit.api"):
                    violations.append(f"{_module_name_for_path(py_file)} -> {imp}")
                if owner_mod and imp.startswith(f"orbit.modules.{owner_mod}."):
                    allowed_app = (
                        imp == f"orbit.modules.{owner_mod}.application"
                        or imp.startswith(f"orbit.modules.{owner_mod}.application.")
                    )
                    allowed_pres = (
                        imp == f"orbit.modules.{owner_mod}.presentation"
                        or imp.startswith(f"orbit.modules.{owner_mod}.presentation.")
                    )
                    if not (allowed_app or allowed_pres):
                        violations.append(f"{_module_name_for_path(py_file)} -> {imp}")

        self.assertEqual([], violations, f"Presentation layer purity violations: {violations}")

    def test_only_api_composition_root_imports_module_infrastructure(self) -> None:
        violations: list[str] = []
        for py_file in _iter_orbit_py_files():
            mod_name = _module_name_for_path(py_file)
            if mod_name == "orbit.api.main":
                continue
            for imp in _extract_imports(py_file):
                if not imp.startswith("orbit.modules."):
                    continue
                parts = imp.split(".")
                if len(parts) < 4 or parts[3] != "infrastructure":
                    continue
                target_mod = parts[2]
                target_infra = f"orbit.modules.{target_mod}.infrastructure"
                is_own_infra_file = mod_name == target_infra or mod_name.startswith(f"{target_infra}.")
                is_subpackage_import = imp.startswith(f"{target_infra}.")
                if is_own_infra_file and (imp == mod_name or is_subpackage_import):
                    continue
                violations.append(f"{mod_name} -> {imp}")

        self.assertEqual([], violations, f"Unauthorized module infrastructure imports: {violations}")

    def test_production_module_dependency_graph_is_strictly_acyclic(self) -> None:
        known_modules = {_module_name_for_path(f): f for f in _iter_orbit_py_files()}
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


class SqlSchemaPerModuleTests(unittest.TestCase):
    def test_no_dynamic_fstring_sql_inside_modules(self) -> None:
        violations: list[str] = []
        for mod in EXPECTED_MODULES:
            for py_file in sorted((MODULES_DIR / mod).rglob("*.py")):
                tree = ast.parse(py_file.read_text(encoding="utf-8"), filename=str(py_file))
                for node in ast.walk(tree):
                    if isinstance(node, ast.JoinedStr):
                        literal_text = "".join(
                            part.value
                            for part in node.values
                            if isinstance(part, ast.Constant) and isinstance(part.value, str)
                        )
                        if _SQL_STATEMENT_RE.search(literal_text):
                            violations.append(f"{py_file.name}:{node.lineno}: f-string SQL forbidden")

        self.assertEqual([], violations, f"Dynamic f-string SQL found: {violations}")

    def test_every_module_sql_statement_explicitly_prefixes_owned_schema(self) -> None:
        other_schemas_by_mod = {
            m: tuple(s for s in EXPECTED_MODULES if s != m)
            for m in EXPECTED_MODULES
        }
        violations: list[str] = []

        for owned_schema in EXPECTED_MODULES:
            sql_count = 0
            for py_file in sorted((MODULES_DIR / owned_schema).rglob("*.py")):
                tree = ast.parse(py_file.read_text(encoding="utf-8"), filename=str(py_file))
                for node in ast.walk(tree):
                    if not (isinstance(node, ast.Constant) and isinstance(node.value, str)):
                        continue
                    raw = node.value
                    if not _SQL_STATEMENT_RE.search(raw):
                        continue

                    sql_count += 1
                    cleaned = _LINE_COMMENT_RE.sub("", _SINGLE_QUOTED_RE.sub("''", raw))

                    if re.search(r"\bpublic\.", cleaned, re.IGNORECASE):
                        violations.append(f"{owned_schema}/{py_file.name}:{node.lineno} references 'public.'")

                    for foreign_schema in other_schemas_by_mod[owned_schema]:
                        if re.search(rf"\b{foreign_schema}\.", cleaned, re.IGNORECASE):
                            violations.append(
                                f"{owned_schema}/{py_file.name}:{node.lineno} "
                                f"references foreign schema '{foreign_schema}.'"
                            )

                    schema_match = re.search(
                        r"\bCREATE\s+SCHEMA\s+IF\s+NOT\s+EXISTS\s+([a-zA-Z_][a-zA-Z0-9_]*)",
                        cleaned,
                        re.IGNORECASE,
                    )
                    if schema_match and schema_match.group(1).lower() != owned_schema:
                        violations.append(
                            f"{owned_schema}/{py_file.name}:{node.lineno} "
                            f"creates foreign schema '{schema_match.group(1)}'"
                        )

                    # A row-lock clause has no target table after its UPDATE keyword.
                    cleaned = re.sub(r"\bFOR\s+(?:NO\s+KEY\s+)?UPDATE\s+SKIP\s+LOCKED\b", "", cleaned, flags=re.I)
                    for pattern in _TABLE_REF_PATTERNS:
                        for match in pattern.finditer(cleaned):
                            table_ref = match.group(1)
                            expected_prefix = f"{owned_schema}."
                            if not table_ref.lower().startswith(expected_prefix):
                                violations.append(
                                    f"{owned_schema}/{py_file.name}:{node.lineno} "
                                    f"unqualified or foreign table '{table_ref}'"
                                )

            self.assertGreaterEqual(
                sql_count,
                8,
                f"Expected SQL statements in module '{owned_schema}', found only {sql_count}",
            )

        self.assertEqual([], violations, f"SQL schema-per-module violations: {violations}")

    def test_inventory_stock_reservation_uses_ordered_for_update_lock_and_xmin(self) -> None:
        if "inventory" not in EXPECTED_MODULES:
            return
        inv_infra = "\n".join(
            f.read_text(encoding="utf-8")
            for f in _iter_layer_files(MODULES_DIR / "inventory", "infrastructure")
        )
        self.assertIn("FROM inventory.stock_items", inv_infra)
        self.assertIn("ORDER BY product_id", inv_infra)
        self.assertIn("FOR UPDATE", inv_infra)
        self.assertIn("xmin", inv_infra)


if __name__ == "__main__":
    unittest.main()
