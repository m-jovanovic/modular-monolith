//! Architecture guardrails for the Rust runtime: one `modular-monolith-modules` crate where each module is a
//! folder (`contracts`, `domain`, `features`, `database` + `mod.rs` root), module boundaries checked by path,
//! an acyclic crate graph, and schema-per-module SQL checks.

#[cfg(test)]
mod tests {
    use std::collections::{BTreeSet, HashMap, HashSet};
    use std::fs;
    use std::path::{Path, PathBuf};

    use regex::Regex;

    /// A bounded context found on disk: its folder under `crates/modules/src` and the PostgreSQL schema it
    /// declares as `SCHEMA`. Nothing registers a module here, so a new folder is under every rule at once.
    #[derive(Debug)]
    struct Module {
        name: String,
        schema: String,
    }

    fn discover_modules(root: &Path) -> Result<Vec<Module>, String> {
        let mut entries: Vec<PathBuf> = fs::read_dir(modules_src(root))
            .map_err(|e| format!("{MODULES_SRC}: {e}"))?
            .flatten()
            .map(|e| e.path())
            .collect();
        entries.sort();

        let mut modules: Vec<Module> = Vec::new();
        for path in entries {
            let name = path
                .file_name()
                .unwrap_or_default()
                .to_string_lossy()
                .to_string();
            if !path.is_dir() {
                if name.ends_with(".rs") && name != "lib.rs" {
                    return Err(format!(
                        "{MODULES_SRC}/{name} is outside every module: move it into a module folder"
                    ));
                }
                continue;
            }
            let schema = declared_schema(&path).map_err(|e| format!("Module '{name}': {e}"))?;
            if let Some(owner) = modules.iter().find(|m| m.schema == schema) {
                return Err(format!(
                    "Modules '{}' and '{name}' both declare schema '{schema}': every module owns its own",
                    owner.name
                ));
            }
            modules.push(Module { name, schema });
        }
        if modules.is_empty() {
            return Err(format!("No modules found under {MODULES_SRC}"));
        }
        Ok(modules)
    }

    /// Reads `const SCHEMA: &str = "..."` from the module's `mod.rs` or `database/`.
    fn declared_schema(module_dir: &Path) -> Result<String, String> {
        let schema_re =
            Regex::new(r#"(?m)^\s*(?:pub(?:\([^)]*\))?\s+)?const\s+SCHEMA(?:_NAME)?\s*:\s*&(?:'static\s+)?str\s*=\s*"([^"]*)""#)
                .expect("schema regex");
        let mut files = vec![module_dir.join("mod.rs")];
        collect_rs_files(&module_dir.join("database"), &mut files);
        let found: BTreeSet<String> = files
            .iter()
            .filter_map(|f| fs::read_to_string(f).ok())
            .flat_map(|source| {
                schema_re
                    .captures_iter(&source)
                    .map(|c| c[1].to_string())
                    .collect::<Vec<_>>()
            })
            .collect();
        let name_re = Regex::new("^[a-z][a-z0-9_]*$").expect("schema name regex");
        match found.first() {
            Some(schema) if found.len() == 1 && schema != "public" && name_re.is_match(schema) => {
                Ok(schema.clone())
            }
            _ => Err(format!(
                "found schemas {found:?}: declare exactly one snake_case schema, never 'public', by adding `pub(crate) const SCHEMA: &str = \"<schema>\";` to its database/"
            )),
        }
    }

    fn modules() -> Vec<Module> {
        discover_modules(&workspace_root()).unwrap_or_else(|e| panic!("{e}"))
    }

    fn assert_none(violations: &[String]) {
        assert!(violations.is_empty(), "{}", violations.join("\n"));
    }

    #[derive(Debug, Clone)]
    struct CrateManifest {
        name: String,
        rel_dir: String,
        deps: Vec<String>,
    }

    fn workspace_root() -> PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR"))
            .parent()
            .and_then(|p| p.parent())
            .expect("workspace root")
            .to_path_buf()
    }

    fn load_all_crate_manifests() -> Vec<CrateManifest> {
        let root = workspace_root();
        let root_toml_str =
            fs::read_to_string(root.join("Cargo.toml")).expect("read root Cargo.toml");
        let root_val: toml::Value = toml::from_str(&root_toml_str).expect("parse root Cargo.toml");

        let members = root_val["workspace"]["members"]
            .as_array()
            .expect("workspace.members array");

        let mut out = Vec::with_capacity(members.len());
        for m in members {
            let rel_dir = m.as_str().expect("member path").to_string();
            let cargo_path = root.join(&rel_dir).join("Cargo.toml");
            let content = fs::read_to_string(&cargo_path)
                .unwrap_or_else(|e| panic!("Failed reading {}: {e}", cargo_path.display()));
            let parsed: toml::Value = toml::from_str(&content)
                .unwrap_or_else(|e| panic!("Failed parsing {}: {e}", cargo_path.display()));

            let name = parsed["package"]["name"]
                .as_str()
                .expect("package.name")
                .to_string();

            let mut deps = Vec::new();
            for section in ["dependencies", "dev-dependencies"] {
                if let Some(table) = parsed.get(section).and_then(|v| v.as_table()) {
                    for (dep_key, dep_val) in table {
                        let pkg_name = dep_val
                            .as_table()
                            .and_then(|t| t.get("package"))
                            .and_then(|p| p.as_str())
                            .unwrap_or(dep_key.as_str());
                        deps.push(pkg_name.to_string());
                    }
                }
            }
            out.push(CrateManifest {
                name,
                rel_dir,
                deps,
            });
        }
        out
    }

    fn collect_rs_files(dir: &Path, out: &mut Vec<PathBuf>) {
        if let Ok(entries) = fs::read_dir(dir) {
            for entry in entries.flatten() {
                let p = entry.path();
                if p.is_dir() {
                    collect_rs_files(&p, out);
                } else if p.extension().and_then(|e| e.to_str()) == Some("rs") {
                    out.push(p);
                }
            }
        }
    }

    const PARTS: &[&str] = &["contracts", "domain", "features", "database"];

    const MODULES_SRC: &str = "crates/modules/src";

    fn modules_src(root: &Path) -> PathBuf {
        root.join(MODULES_SRC)
    }

    /// Every `.rs` file of a module, with its path relative to the workspace root.
    fn module_files(root: &Path, module: &str) -> Vec<(String, String)> {
        let mut files = Vec::new();
        collect_rs_files(&modules_src(root).join(module), &mut files);
        assert!(
            !files.is_empty(),
            "No .rs files found for module '{module}'"
        );
        files
            .into_iter()
            .map(|p| {
                let rel = p
                    .strip_prefix(root)
                    .unwrap_or(&p)
                    .to_string_lossy()
                    .replace('\\', "/");
                (rel, fs::read_to_string(&p).expect("read .rs file"))
            })
            .collect()
    }

    /// `contracts`, `domain`, `features`, `database`, or `root` (mod.rs and other root files).
    fn part_of(rel: &str, module: &str) -> String {
        let prefix = format!("crates/modules/src/{module}/");
        let rest = rel.strip_prefix(&prefix).expect("module file");
        match rest.split_once('/') {
            Some((dir, _)) => dir.to_string(),
            None => "root".to_string(),
        }
    }

    /// Source without line comments, so doc text never trips a rule.
    fn code_only(source: &str) -> String {
        source
            .lines()
            .map(|l| l.split("//").next().unwrap_or(""))
            .collect::<Vec<_>>()
            .join("\n")
    }

    /// Every path a `use` declaration names, with groups expanded, so a grouped import is checked
    /// like a plain one: `use crate::{a::b, c::{d, e}};` gives `crate::a::b`, `crate::c::d` and
    /// `crate::c::e`.
    fn use_paths(code: &str) -> Vec<String> {
        let use_re = Regex::new(r"(?s)\buse\s+([^;]+);").expect("use regex");
        let mut out = Vec::new();
        for cap in use_re.captures_iter(code) {
            let tree: String = cap[1].split_whitespace().collect::<Vec<_>>().join(" ");
            expand_use_tree(
                "",
                &tree.replace(" :: ", "::").replace(":: ", "::"),
                &mut out,
            );
        }
        out
    }

    fn expand_use_tree(prefix: &str, tree: &str, out: &mut Vec<String>) {
        let tree = tree.trim();
        let Some(open) = tree.find('{') else {
            match tree {
                "" => {}
                "self" => out.push(prefix.trim_end_matches("::").to_string()),
                _ => out.push(format!("{prefix}{tree}")),
            }
            return;
        };
        let group_prefix = format!("{prefix}{}", tree[..open].trim());
        let mut depth = 0usize;
        let mut start = open + 1;
        for (i, c) in tree.char_indices().skip(open + 1) {
            match c {
                '{' => depth += 1,
                '}' if depth == 0 => {
                    expand_use_tree(&group_prefix, &tree[start..i], out);
                    return;
                }
                '}' => depth -= 1,
                ',' if depth == 0 => {
                    expand_use_tree(&group_prefix, &tree[start..i], out);
                    start = i + 1;
                }
                _ => {}
            }
        }
    }

    /// The code plus its expanded `use` paths, for the path checks below.
    fn code_with_use_paths(source: &str) -> String {
        let code = code_only(source);
        let paths = use_paths(&code).join("\n");
        format!("{code}\n{paths}")
    }

    #[test]
    fn grouped_use_declarations_expand_to_every_path() {
        let paths = use_paths(
            "use crate::{orders::{domain::Order, contracts}, shipments::database::{self, ShipmentsDb}};\n\
             pub use modular_monolith_modules::catalog::{\n    features::search_products as search,\n};",
        );
        assert_eq!(
            paths,
            [
                "crate::orders::domain::Order",
                "crate::orders::contracts",
                "crate::shipments::database",
                "crate::shipments::database::ShipmentsDb",
                "modular_monolith_modules::catalog::features::search_products as search",
            ]
        );
    }

    #[test]
    fn workspace_has_one_modules_crate_next_to_common_and_api() {
        let manifests = load_all_crate_manifests();
        let names: Vec<&str> = manifests.iter().map(|m| m.name.as_str()).collect();
        assert!(
            names.contains(&"modular-monolith-modules"),
            "Expected the single modular-monolith-modules crate"
        );
        assert!(
            !manifests
                .iter()
                .any(|m| m.rel_dir.starts_with("crates/modules/") && m.rel_dir != "crates/modules"),
            "Modules are folders in crates/modules/src, not separate crates: {names:?}"
        );
        for manifest in &manifests {
            if manifest.name != "modular-monolith-api"
                && manifest.name != "modular-monolith-architecture-tests"
            {
                assert!(
                    !manifest.deps.contains(&"modular-monolith-modules".to_string())
                        || manifest.name == "modular-monolith-modules",
                    "Only modular-monolith-api may depend on modular-monolith-modules, but '{}' does",
                    manifest.name
                );
            }
        }
    }

    #[test]
    fn shared_code_is_one_common_crate_split_by_concern() {
        let manifests = load_all_crate_manifests();
        let common: Vec<&str> = manifests
            .iter()
            .map(|m| m.name.as_str())
            .filter(|n| n.starts_with("modular-monolith-common"))
            .collect();
        assert_eq!(
            common,
            vec!["modular-monolith-common"],
            "Shared code lives in one crate, split into modules by concern"
        );
        let src = workspace_root().join("crates/common/src");
        for concern in [
            "auth",
            "database",
            "domain",
            "inbox",
            "kernel",
            "module",
            "outbox",
            "telemetry",
            "web",
        ] {
            assert!(
                src.join(format!("{concern}.rs")).exists(),
                "crates/common/src/{concern}.rs is missing"
            );
        }
        assert!(
            src.join("event_bus/mod.rs").exists(),
            "crates/common/src/event_bus/ is missing"
        );
    }

    #[test]
    fn common_declares_traits_only_for_seams_with_several_implementations() {
        // EventBus has an in-memory and a RabbitMQ implementation; IntegrationEvent is implemented
        // by every contract event. Anything else is a concrete type.
        const ALLOWED: &[&str] = &["EventBus", "IntegrationEvent"];
        let trait_re =
            Regex::new(r"(?m)^\s*(?:pub(?:\([^)]*\))?\s+)?trait\s+(\w+)").expect("trait regex");
        let mut files = Vec::new();
        collect_rs_files(&workspace_root().join("crates/common/src"), &mut files);
        for file in files {
            let code = code_only(&fs::read_to_string(&file).expect("read"));
            for cap in trait_re.captures_iter(&code) {
                assert!(
                    ALLOWED.contains(&&cap[1]),
                    "{} declares trait '{}'; only {ALLOWED:?} are shared seams",
                    file.display(),
                    &cap[1]
                );
            }
        }
    }

    #[test]
    fn modules_declare_no_repository_or_application_service_types() {
        let type_re = Regex::new(r"(?m)^\s*(?:pub(?:\([^)]*\))?\s+)?(?:struct|trait)\s+(\w*(?:Repository|ApplicationService|UnitOfWork)\w*)")
            .expect("type regex");
        for Module { name: module, .. } in modules() {
            for (rel, source) in module_files(&workspace_root(), &module) {
                if let Some(cap) = type_re.captures(&code_only(&source)) {
                    panic!(
                        "{rel} declares '{}': use cases talk to the module database directly",
                        &cap[1]
                    );
                }
            }
        }
    }

    fn layout_violations(root: &Path, module: &Module) -> Vec<String> {
        let name = &module.name;
        let dir = modules_src(root).join(name);
        let mut out = Vec::new();
        for entry in fs::read_dir(&dir).expect("module dir").flatten() {
            let folder = entry.file_name().to_string_lossy().to_string();
            if entry.path().is_dir() && !PARTS.contains(&folder.as_str()) {
                out.push(format!(
                    "Unexpected folder '{name}/{folder}': a module holds only contracts/, domain/, features/, database/"
                ));
            }
        }
        if !dir.join("mod.rs").exists() {
            out.push(format!(
                "Module '{name}' needs a root: add {MODULES_SRC}/{name}/mod.rs"
            ));
        }
        for part in PARTS {
            if !dir.join(part).join("mod.rs").exists() {
                out.push(format!(
                    "Module '{name}' is missing {part}/: add {MODULES_SRC}/{name}/{part}/mod.rs"
                ));
            }
        }
        out
    }

    #[test]
    fn every_module_has_only_contracts_domain_features_database_and_a_root() {
        for module in modules() {
            assert_none(&layout_violations(&workspace_root(), &module));
        }
    }

    fn isolation_violations(root: &Path, module: &Module, all: &[Module]) -> Vec<String> {
        let path_re = Regex::new(r"crate::(\w+)::(\w+)").expect("path regex");
        let mut out = Vec::new();
        for (rel, source) in module_files(root, &module.name) {
            let code = code_with_use_paths(&source);
            if code.contains("modular_monolith_modules::") {
                out.push(format!(
                    "{rel} must use crate:: paths, not modular_monolith_modules::"
                ));
            }
            for cap in path_re.captures_iter(&code) {
                let (target, part) = (&cap[1], &cap[2]);
                if target != module.name
                    && part != "contracts"
                    && all.iter().any(|m| m.name == target)
                {
                    out.push(format!(
                        "Module isolation violation in {rel}: uses crate::{target}::{part} (only crate::{target}::contracts is allowed)"
                    ));
                }
            }
        }
        out
    }

    #[test]
    fn modules_only_use_other_modules_through_their_contracts() {
        let all = modules();
        for module in &all {
            assert_none(&isolation_violations(&workspace_root(), module, &all));
        }
    }

    #[test]
    fn api_crate_only_uses_module_roots_and_contracts() {
        let root = workspace_root();
        let mut files = Vec::new();
        collect_rs_files(&root.join("crates/modular-monolith-api/src"), &mut files);
        let path_re = Regex::new(r"modular_monolith_modules::(\w+)::(\w+)").expect("path regex");
        for file in files {
            let code = code_with_use_paths(&fs::read_to_string(&file).expect("read"));
            for cap in path_re.captures_iter(&code) {
                let part = &cap[2];
                assert!(
                    !["domain", "features", "database"].contains(&part),
                    "Composition root {} reaches into modular_monolith_modules::{}::{part}; use the module root or contracts",
                    file.display(),
                    &cap[1]
                );
            }
        }
    }

    #[test]
    fn layers_inside_a_module_keep_their_dependency_direction() {
        let all = modules();
        for module in all.iter().map(|m| m.name.as_str()) {
            for (rel, source) in module_files(&workspace_root(), module) {
                let code = code_with_use_paths(&source);
                let part = part_of(&rel, module);
                let own = |p: &str| code.contains(&format!("crate::{module}::{p}"));
                let forbidden: Vec<&str> = match part.as_str() {
                    "domain" => {
                        let mut bad = Vec::new();
                        for token in [
                            "sqlx::",
                            "axum::",
                            "tokio::",
                            "modular_monolith_common::database",
                            "modular_monolith_common::web",
                            "modular_monolith_common::event_bus",
                            "modular_monolith_common::outbox",
                            "modular_monolith_common::inbox",
                            "modular_monolith_common::module",
                        ] {
                            if code.contains(token) {
                                bad.push(token);
                            }
                        }
                        if own("features") || own("database") || own("contracts") {
                            bad.push("module features/database/contracts");
                        }
                        if all.iter().any(|m| {
                            m.name != module && code.contains(&format!("crate::{}::", m.name))
                        }) {
                            bad.push("another module");
                        }
                        bad
                    }
                    "contracts" => {
                        let mut bad = Vec::new();
                        for token in [
                            "sqlx::",
                            "axum::",
                            "modular_monolith_common::database",
                            "modular_monolith_common::web",
                            "modular_monolith_common::outbox",
                            "modular_monolith_common::inbox",
                        ] {
                            if code.contains(token) {
                                bad.push(token);
                            }
                        }
                        if own("domain") || own("features") || own("database") {
                            bad.push("module internals");
                        }
                        bad
                    }
                    "database" => {
                        let mut bad = Vec::new();
                        if code.contains("axum::") || code.contains("modular_monolith_common::web")
                        {
                            bad.push("HTTP");
                        }
                        if own("features") {
                            bad.push("features");
                        }
                        bad
                    }
                    _ => Vec::new(),
                };
                assert!(
                    forbidden.is_empty(),
                    "Layer violation in {rel} ({part}/): depends on {forbidden:?}"
                );
            }
        }
    }

    #[test]
    fn features_and_database_declare_no_traits() {
        let trait_re =
            Regex::new(r"(?m)^\s*(?:pub(?:\([^)]*\))?\s+)?trait\s+(\w+)").expect("trait regex");
        for Module { name: module, .. } in modules() {
            for (rel, source) in module_files(&workspace_root(), &module) {
                let part = part_of(&rel, &module);
                if part != "features" && part != "database" {
                    continue;
                }
                if let Some(cap) = trait_re.captures(&code_only(&source)) {
                    panic!(
                        "{rel} declares trait '{}': use cases and the module database are concrete types (only contracts may define a trait)",
                        &cap[1]
                    );
                }
            }
        }
    }

    #[test]
    fn every_endpoint_lives_next_to_its_handler() {
        let endpoint_re = Regex::new(r"(?s)pub\(crate\) async fn (\w+)\(\s*State\(module\)")
            .expect("endpoint regex");
        let handler_re = Regex::new(r"pub struct \w+Handler\b").expect("handler regex");
        for Module { name: module, .. } in modules() {
            for (rel, source) in module_files(&workspace_root(), &module) {
                if part_of(&rel, &module) != "features" {
                    continue;
                }
                if let Some(cap) = endpoint_re.captures(&source) {
                    assert!(
                        handler_re.is_match(&source),
                        "{rel}: endpoint '{}' must sit in the same use-case file as its handler",
                        &cap[1]
                    );
                }
            }
        }
    }

    #[test]
    fn production_crate_dependency_graph_is_strictly_acyclic() {
        let manifests = load_all_crate_manifests();
        let workspace_names: HashSet<String> = manifests
            .iter()
            .filter(|m| m.name != "modular-monolith-architecture-tests")
            .map(|m| m.name.clone())
            .collect();

        let mut adj: HashMap<String, Vec<String>> = HashMap::new();
        for m in &manifests {
            if m.name == "modular-monolith-architecture-tests" {
                continue;
            }
            let internal_deps: Vec<String> = m
                .deps
                .iter()
                .filter(|d| workspace_names.contains(*d))
                .cloned()
                .collect();
            adj.insert(m.name.clone(), internal_deps);
        }

        // 0 = unvisited, 1 = visiting (on stack), 2 = visited
        let mut state: HashMap<String, u8> = HashMap::new();
        let mut stack: Vec<String> = Vec::new();

        fn dfs(
            node: &str,
            adj: &HashMap<String, Vec<String>>,
            state: &mut HashMap<String, u8>,
            stack: &mut Vec<String>,
        ) {
            state.insert(node.to_string(), 1);
            stack.push(node.to_string());

            if let Some(neighbors) = adj.get(node) {
                for next in neighbors {
                    match state.get(next).copied().unwrap_or(0) {
                        0 => dfs(next, adj, state, stack),
                        1 => {
                            panic!(
                                "Cycle detected in Cargo workspace dependency graph: {} -> {}",
                                stack.join(" -> "),
                                next
                            );
                        }
                        _ => {}
                    }
                }
            }

            stack.pop();
            state.insert(node.to_string(), 2);
        }

        for crate_name in workspace_names {
            if state.get(&crate_name).copied().unwrap_or(0) == 0 {
                dfs(&crate_name, &adj, &mut state, &mut stack);
            }
        }
    }

    /// The number of schema-qualified references in the module's SQL, and every rule it breaks.
    fn scan_sql(root: &Path, module: &Module) -> (usize, Vec<String>) {
        let sql_table_re = sql_table_regex();
        let messaging_macro_re =
            Regex::new(r#"define_module_messaging_sql!\(\s*"([^"]+)""#).expect("macro regex");
        let Module { name, schema } = module;
        let mut qualified_sql_count = 0usize;
        let mut out = Vec::new();

        for (rel, source) in module_files(root, name) {
            // Verify define_module_messaging_sql! targets only owned schema
            for cap in messaging_macro_re.captures_iter(&source) {
                if &cap[1] != schema {
                    out.push(format!(
                        "Module '{name}' ({rel}) wired outbox/inbox SQL to foreign schema '{}'!",
                        &cap[1]
                    ));
                }
                qualified_sql_count += 1;
            }

            // Scan string literals containing SQL keywords
            for literal in extract_string_literals(&source) {
                // A quoted identifier in a plain string literal is written `\"name\"`.
                let literal = literal.replace("\\\"", "\"");
                let upper = literal.to_ascii_uppercase();
                let looks_like_sql = upper.contains("SELECT ")
                    || upper.contains("INSERT INTO ")
                    || upper.contains("UPDATE ")
                    || upper.contains("DELETE FROM ")
                    || upper.contains("CREATE TABLE ")
                    || upper.contains("CREATE SCHEMA ");
                if !looks_like_sql {
                    continue;
                }

                if !rel.contains("/database/") && !rel.contains("/features/") {
                    out.push(format!(
                        "Layer SQL leak: SQL belongs in database/ or features/, found in '{rel}': {literal}"
                    ));
                }
                if literal.to_ascii_lowercase().contains("public.") {
                    out.push(format!(
                        "Forbidden 'public.' schema reference in '{rel}': {literal}"
                    ));
                }

                for (prefix, target) in referenced_tables(&sql_table_re, &literal) {
                    match prefix {
                        None => out.push(format!(
                            "Unqualified SQL table reference '{target}' in module '{name}' ({rel})! Every table MUST be prefixed with '{schema}.<table>'. SQL: {literal}"
                        )),
                        Some(prefix) if prefix != *schema => out.push(format!(
                            "Cross-schema SQL violation in module '{name}' ({rel}): referenced '{target}' instead of '{schema}.*'!"
                        )),
                        Some(_) => qualified_sql_count += 1,
                    }
                }
            }
        }
        (qualified_sql_count, out)
    }

    #[test]
    fn static_sql_guardrail_enforces_owned_schema_qualification_in_every_module() {
        let mut total = 0usize;
        for module in modules() {
            let (qualified_sql_count, violations) = scan_sql(&workspace_root(), &module);
            assert_none(&violations);
            assert!(
                qualified_sql_count > 0,
                "Found no SQL in module '{0}': its queries and locks belong in {MODULES_SRC}/{0}/database or features",
                module.name
            );
            total += qualified_sql_count;
        }
        assert!(
            total >= 5,
            "Expected schema-qualified SQL statements in the modules, found {total}"
        );
    }

    /// The table named after `FROM`, `JOIN`, `INSERT INTO`, `UPDATE`, `DELETE FROM` and
    /// `CREATE TABLE`, each part plain or double-quoted (`"orders"."orders"`).
    fn sql_table_regex() -> Regex {
        const IDENT: &str = r#"(?:"[^"]+"|[a-zA-Z_][a-zA-Z0-9_]*)"#;
        Regex::new(&format!(
            r#"(?i)\b(?:FROM|JOIN|INSERT\s+INTO|UPDATE|DELETE\s+FROM|CREATE\s+TABLE(?:\s+IF\s+NOT\s+EXISTS)?)\s+({IDENT})(?:\s*\.\s*({IDENT}))?"#
        ))
        .expect("valid SQL regex")
    }

    /// `(schema, as written)` for every table the SQL names; the schema is unquoted, and `None`
    /// when the table is unqualified.
    fn referenced_tables(sql_table_re: &Regex, sql: &str) -> Vec<(Option<String>, String)> {
        let unquote = |ident: &str| ident.trim_matches('"').to_string();
        let mut out = Vec::new();
        for cap in sql_table_re.captures_iter(sql) {
            let first = &cap[1];
            let Some(table) = cap.get(2) else {
                // ON CONFLICT DO UPDATE SET / FROM ONLY / JOIN LATERAL are keywords, not tables;
                // the tables inside a LATERAL subquery are still scanned.
                if ["ONLY", "SET", "LATERAL"]
                    .iter()
                    .any(|k| first.eq_ignore_ascii_case(k))
                {
                    continue;
                }
                out.push((None, first.to_string()));
                continue;
            };
            out.push((Some(unquote(first)), format!("{first}.{}", table.as_str())));
        }
        out
    }

    #[test]
    fn the_sql_scanner_sees_quoted_identifiers() {
        let re = sql_table_regex();
        let schemas = |sql: &str| -> Vec<Option<String>> {
            referenced_tables(&re, sql)
                .into_iter()
                .map(|(schema, _)| schema)
                .collect()
        };
        assert_eq!(
            schemas(r#"SELECT 1 FROM "catalog"."products" p JOIN catalog."categories" c ON true"#),
            [Some("catalog".to_string()), Some("catalog".to_string())]
        );
        assert_eq!(
            schemas(r#"UPDATE "orders" SET x = 1"#),
            [None],
            "a quoted unqualified table is still unqualified"
        );
        assert_eq!(
            schemas("INSERT INTO inventory . stock_items (id) VALUES ($1) ON CONFLICT DO UPDATE SET id = $1"),
            [Some("inventory".to_string())]
        );
    }

    fn extract_string_literals(src: &str) -> Vec<String> {
        let mut out = Vec::new();
        let bytes = src.as_bytes();
        let mut i = 0;

        while i < bytes.len() {
            // Skip line comments
            if i + 1 < bytes.len() && bytes[i] == b'/' && bytes[i + 1] == b'/' {
                while i < bytes.len() && bytes[i] != b'\n' {
                    i += 1;
                }
                continue;
            }
            // Raw string r#"..."# or r"..."
            if bytes[i] == b'r'
                && i + 1 < bytes.len()
                && (bytes[i + 1] == b'#' || bytes[i + 1] == b'"')
            {
                let mut hashes = 0usize;
                let mut j = i + 1;
                while j < bytes.len() && bytes[j] == b'#' {
                    hashes += 1;
                    j += 1;
                }
                if j < bytes.len() && bytes[j] == b'"' {
                    let start = j + 1;
                    let mut k = start;
                    while k < bytes.len() {
                        if bytes[k] == b'"' {
                            let mut end_hashes = 0usize;
                            while k + 1 + end_hashes < bytes.len()
                                && bytes[k + 1 + end_hashes] == b'#'
                                && end_hashes < hashes
                            {
                                end_hashes += 1;
                            }
                            if end_hashes == hashes {
                                if let Ok(s) = std::str::from_utf8(&bytes[start..k]) {
                                    out.push(s.to_string());
                                }
                                i = k + 1 + hashes;
                                break;
                            }
                        }
                        k += 1;
                    }
                    continue;
                }
            }
            // Normal string "..."
            if bytes[i] == b'"' {
                let start = i + 1;
                let mut k = start;
                while k < bytes.len() {
                    if bytes[k] == b'\\' {
                        k += 2;
                        continue;
                    }
                    if bytes[k] == b'"' {
                        if let Ok(s) = std::str::from_utf8(&bytes[start..k]) {
                            out.push(s.to_string());
                        }
                        i = k + 1;
                        break;
                    }
                    k += 1;
                }
                continue;
            }
            i += 1;
        }
        out
    }

    // The rules above prove nothing about a module they never look at. These trees hold modules that no
    // test names.

    /// A temporary workspace with one clean module, removed when the test ends.
    struct FakeWorkspace(PathBuf);

    impl FakeWorkspace {
        fn new(test: &str) -> Self {
            let root = std::env::temp_dir().join(format!("arch-{test}-{}", std::process::id()));
            let _ = fs::remove_dir_all(&root);
            let workspace = Self(root);
            workspace.write("lib.rs", "");
            workspace.module(
                "purchase_orders",
                "purchase_orders",
                "",
                "SELECT id FROM purchase_orders.lines",
            );
            workspace
        }

        fn write(&self, file: &str, source: &str) {
            let path = modules_src(&self.0).join(file);
            fs::create_dir_all(path.parent().expect("parent")).expect("create folder");
            fs::write(path, source).expect("write file");
        }

        fn module(&self, name: &str, schema: &str, uses: &str, sql: &str) {
            self.write(&format!("{name}/mod.rs"), "pub mod contracts;\n");
            self.write(&format!("{name}/contracts/mod.rs"), "");
            self.write(&format!("{name}/domain/mod.rs"), "");
            self.write(
                &format!("{name}/features/mod.rs"),
                &format!("{uses}\nconst QUERY: &str = \"{sql}\";\n"),
            );
            self.write(
                &format!("{name}/database/mod.rs"),
                &format!("pub(crate) const SCHEMA: &str = \"{schema}\";\n"),
            );
        }

        fn violations(&self) -> Vec<String> {
            let all = discover_modules(&self.0).expect("modules");
            all.iter()
                .flat_map(|m| {
                    let mut out = layout_violations(&self.0, m);
                    out.extend(isolation_violations(&self.0, m, &all));
                    out.extend(scan_sql(&self.0, m).1);
                    out
                })
                .collect()
        }
    }

    impl Drop for FakeWorkspace {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn an_unregistered_clean_module_passes() {
        let workspace = FakeWorkspace::new("clean");
        workspace.module(
            "billing",
            "billing",
            "use crate::purchase_orders::contracts::PurchaseOrderPlaced;",
            "SELECT id FROM billing.invoices",
        );
        assert_eq!(workspace.violations(), Vec::<String>::new());
    }

    #[test]
    fn an_unregistered_module_is_caught_crossing_a_boundary() {
        let workspace = FakeWorkspace::new("crossing");
        workspace.module(
            "billing",
            "billing",
            "use crate::purchase_orders::{contracts, domain::PurchaseOrder};",
            "SELECT i.id FROM billing.invoices i JOIN purchase_orders.lines l ON l.id = i.line_id",
        );
        let violations = workspace.violations();
        assert_eq!(violations.len(), 2, "{violations:?}");
        assert!(violations[0].contains("uses crate::purchase_orders::domain"));
        assert!(violations[1].contains("referenced 'purchase_orders.lines'"));
    }

    #[test]
    fn a_missing_part_is_reported() {
        let workspace = FakeWorkspace::new("part");
        fs::remove_dir_all(modules_src(&workspace.0).join("purchase_orders/domain"))
            .expect("remove");
        let violations = workspace.violations();
        assert_eq!(violations.len(), 1, "{violations:?}");
        assert!(violations[0].contains("add crates/modules/src/purchase_orders/domain/mod.rs"));
    }

    #[test]
    fn discovery_never_skips_a_module_it_cannot_check() {
        let error = |workspace: &FakeWorkspace| discover_modules(&workspace.0).unwrap_err();

        let workspace = FakeWorkspace::new("discovery");
        workspace.write("billing/mod.rs", "");
        assert!(error(&workspace).contains("adding `pub(crate) const SCHEMA"));

        workspace.module("billing", "purchase_orders", "", "");
        assert!(error(&workspace).contains("both declare schema 'purchase_orders'"));

        fs::remove_dir_all(modules_src(&workspace.0)).expect("remove");
        workspace.write("lib.rs", "");
        assert!(error(&workspace).contains("No modules found"));

        workspace.write("billing.rs", "");
        assert!(error(&workspace).contains("outside every module"));
    }
}
