//! Automated Clean Architecture, Bounded Context Isolation, Acyclic Dependency,
//! and PostgreSQL Schema-per-Module SQL Guardrail Tests for the Orbit Rust Runtime.

#[cfg(test)]
mod tests {
    use std::collections::{HashMap, HashSet};
    use std::fs;
    use std::path::{Path, PathBuf};

    use regex::Regex;

    const MODULES: &[&str] = &["users", "catalog", "inventory", "orders", "shipments"];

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
        let root_val: toml::Value =
            toml::from_str(&root_toml_str).expect("parse root Cargo.toml");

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

    #[test]
    fn module_isolation_forbids_cross_module_internal_crate_dependencies() {
        let manifests = load_all_crate_manifests();
        assert!(
            manifests.len() >= 33,
            "Expected at least 33 Cargo workspace crates (5 common + 26 module + api + arch-tests)"
        );

        for manifest in &manifests {
            let Some(rest) = manifest.rel_dir.strip_prefix("crates/modules/") else {
                continue;
            };
            let owning_module = rest.split('/').next().expect("owning module");
            assert!(
                MODULES.contains(&owning_module),
                "Unknown module '{owning_module}'"
            );

            for dep in &manifest.deps {
                for &other_mod in MODULES {
                    if other_mod == owning_module {
                        continue;
                    }
                    let forbidden = [
                        format!("orbit-{other_mod}-domain"),
                        format!("orbit-{other_mod}-application"),
                        format!("orbit-{other_mod}-presentation"),
                        format!("orbit-{other_mod}-infrastructure"),
                    ];
                    assert!(
                        !forbidden.contains(dep),
                        "Module isolation violation: '{}' ({}) depends on internal crate '{}' of module '{}'! Only *-integration-events and orbit-catalog-public-api are permitted across modules.",
                        manifest.name,
                        manifest.rel_dir,
                        dep,
                        other_mod
                    );
                }
            }
        }
    }

    #[test]
    fn clean_architecture_layer_purity_is_strictly_enforced() {
        let manifests = load_all_crate_manifests();

        for manifest in &manifests {
            // Rule 1: Only orbit-api may depend on any module infrastructure crate
            if manifest.name != "orbit-api" {
                for &m in MODULES {
                    let infra_crate = format!("orbit-{m}-infrastructure");
                    assert!(
                        !manifest.deps.contains(&infra_crate),
                        "Layer violation: crate '{}' must NEVER depend on '{}' (only orbit-api composition root may wire module infrastructure).",
                        manifest.name,
                        infra_crate
                    );
                }
            }

            let Some(rest) = manifest.rel_dir.strip_prefix("crates/modules/") else {
                continue;
            };
            let parts: Vec<&str> = rest.split('/').collect();
            assert_eq!(parts.len(), 2, "Expected crates/modules/<mod>/<layer>");
            let (module_name, layer) = (parts[0], parts[1]);

            match layer {
                "domain" => {
                    for dep in &manifest.deps {
                        let bad = dep == "sqlx"
                            || dep == "axum"
                            || dep == "reqwest"
                            || dep == "tokio"
                            || dep.ends_with("-application")
                            || dep.ends_with("-presentation")
                            || dep.ends_with("-infrastructure")
                            || dep.ends_with("-integration-events")
                            || dep.ends_with("-public-api");
                        assert!(
                            !bad,
                            "Domain purity violation: '{}' depends on forbidden outward/framework crate '{}'",
                            manifest.name, dep
                        );
                    }
                }
                "integration-events" | "public-api" => {
                    for dep in &manifest.deps {
                        let is_module_app =
                            dep != "orbit-common-application" && dep.ends_with("-application");
                        let bad = dep == "sqlx"
                            || dep == "axum"
                            || dep == &format!("orbit-{module_name}-domain")
                            || is_module_app
                            || dep.ends_with("-presentation")
                            || dep.ends_with("-infrastructure");
                        assert!(
                            !bad,
                            "Contract seam purity violation: '{}' depends on internal/framework crate '{}'",
                            manifest.name, dep
                        );
                    }
                }
                "application" => {
                    for dep in &manifest.deps {
                        let bad = dep == "sqlx"
                            || dep == "axum"
                            || dep == "orbit-common-infrastructure"
                            || dep == "orbit-common-presentation"
                            || dep == "orbit-common-event-bus"
                            || dep.ends_with("-presentation")
                            || dep.ends_with("-infrastructure");
                        assert!(
                            !bad,
                            "Application layer purity violation: '{}' depends on forbidden presentation/infra/driver crate '{}'",
                            manifest.name, dep
                        );
                    }
                }
                "presentation" => {
                    for dep in &manifest.deps {
                        let bad = dep == "sqlx"
                            || dep == "orbit-common-infrastructure"
                            || dep == "orbit-common-event-bus"
                            || dep.ends_with("-infrastructure");
                        assert!(
                            !bad,
                            "Presentation layer purity violation: '{}' depends on forbidden infrastructure/SQL crate '{}'",
                            manifest.name, dep
                        );
                    }
                }
                "infrastructure" => {}
                other => panic!("Unexpected module layer '{other}'"),
            }
        }
    }

    #[test]
    fn production_crate_dependency_graph_is_strictly_acyclic() {
        let manifests = load_all_crate_manifests();
        let workspace_names: HashSet<String> = manifests
            .iter()
            .filter(|m| m.name != "orbit-architecture-tests")
            .map(|m| m.name.clone())
            .collect();

        let mut adj: HashMap<String, Vec<String>> = HashMap::new();
        for m in &manifests {
            if m.name == "orbit-architecture-tests" {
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

    #[test]
    fn static_sql_guardrail_enforces_owned_schema_qualification_in_every_module() {
        let root = workspace_root();
        let sql_table_re = Regex::new(
            r#"(?i)\b(?:FROM|JOIN|INSERT\s+INTO|UPDATE|DELETE\s+FROM|CREATE\s+TABLE(?:\s+IF\s+NOT\s+EXISTS)?)\s+([a-zA-Z_][a-zA-Z0-9_]*(?:\.[a-zA-Z_][a-zA-Z0-9_]*)?)"#,
        )
        .expect("valid SQL regex");
        let messaging_macro_re =
            Regex::new(r#"define_module_messaging_sql!\(\s*"([^"]+)""#).expect("macro regex");

        for &module in MODULES {
            let mod_dir = root.join("crates/modules").join(module);
            let mut rs_files = Vec::new();
            collect_rs_files(&mod_dir, &mut rs_files);
            assert!(!rs_files.is_empty(), "No .rs files found for module '{module}'");

            let mut qualified_sql_count = 0usize;

            for file_path in rs_files {
                let source = fs::read_to_string(&file_path).expect("read .rs file");
                let rel = file_path
                    .strip_prefix(&root)
                    .unwrap_or(&file_path)
                    .to_string_lossy()
                    .replace('\\', "/");

                // Verify define_module_messaging_sql! targets only owned schema
                for cap in messaging_macro_re.captures_iter(&source) {
                    let macro_schema = &cap[1];
                    assert_eq!(
                        macro_schema, module,
                        "Module '{module}' ({rel}) wired outbox/inbox SQL to foreign schema '{macro_schema}'!"
                    );
                    qualified_sql_count += 1;
                }

                // Scan string literals containing SQL keywords
                for literal in extract_string_literals(&source) {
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

                    assert!(
                        !rel.contains("/domain/") && !rel.contains("/presentation/"),
                        "Layer SQL leak: SQL statement found outside infrastructure in '{rel}': {literal}"
                    );

                    assert!(
                        !literal.to_ascii_lowercase().contains("public."),
                        "Forbidden 'public.' schema reference in '{rel}': {literal}"
                    );

                    for cap in sql_table_re.captures_iter(&literal) {
                        let target = &cap[1];
                        // Ignore PostgreSQL ON CONFLICT DO UPDATE SET / FROM ONLY keywords
                        if target.eq_ignore_ascii_case("ONLY")
                            || target.eq_ignore_ascii_case("SET")
                        {
                            continue;
                        }
                        assert!(
                            target.contains('.'),
                            "Unqualified SQL table reference '{target}' in module '{module}' ({rel})! Every table MUST be prefixed with '{module}.<table>'. SQL: {literal}"
                        );
                        let (schema_prefix, _table_name) =
                            target.split_once('.').expect("schema.table");
                        assert_eq!(
                            schema_prefix, module,
                            "Cross-schema SQL violation in module '{module}' ({rel}): referenced '{target}' instead of '{module}.*'!"
                        );
                        qualified_sql_count += 1;
                    }
                }
            }

            assert!(
                qualified_sql_count >= 5,
                "Expected module '{module}' to have schema-qualified SQL statements, found {qualified_sql_count}"
            );
        }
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
            if bytes[i] == b'r' && i + 1 < bytes.len() && (bytes[i + 1] == b'#' || bytes[i + 1] == b'"')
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
}
