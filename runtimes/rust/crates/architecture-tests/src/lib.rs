//! Architecture guardrails for the Rust runtime: one `modular-monolith-modules` crate where each module is a
//! folder (`contracts`, `domain`, `features`, `database` + `mod.rs` root), module boundaries checked by path,
//! and schema-per-module SQL checks.

#[cfg(test)]
mod tests {
    use std::collections::{BTreeSet, HashMap, HashSet};
    use std::fs;
    use std::path::{Path, PathBuf};
    use std::sync::LazyLock;

    use regex::{Captures, Regex};
    use syn::visit::Visit;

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
            .map(|entry| {
                entry
                    .map(|e| e.path())
                    .map_err(|e| format!("{MODULES_SRC}: {e}"))
            })
            .collect::<Result<_, _>>()?;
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
        let database = module_dir.join("database");
        if database
            .try_exists()
            .map_err(|e| format!("{}: {e}", database.display()))?
        {
            collect_rs_files(&database, &mut files);
        }
        let found: BTreeSet<String> = files
            .iter()
            .map(|f| fs::read_to_string(f).unwrap_or_else(|e| panic!("{}: {e}", f.display())))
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

    fn directory(dir: &Path) -> impl Iterator<Item = fs::DirEntry> + '_ {
        fs::read_dir(dir)
            .unwrap_or_else(|e| panic!("{}: {e}", dir.display()))
            .map(|entry| entry.unwrap_or_else(|e| panic!("{}: {e}", dir.display())))
    }

    fn collect_rs_files(dir: &Path, out: &mut Vec<PathBuf>) {
        for entry in directory(dir) {
            let p = entry.path();
            if p.is_dir() {
                collect_rs_files(&p, out);
            } else if p.extension().and_then(|e| e.to_str()) == Some("rs") {
                out.push(p);
            }
        }
    }

    #[test]
    #[should_panic(expected = "not_a_directory")]
    fn an_unreadable_source_directory_fails_the_scan() {
        let workspace = FakeWorkspace::new("invalid_source");
        workspace.write("not_a_directory", "");
        collect_rs_files(
            &modules_src(&workspace.0).join("not_a_directory"),
            &mut Vec::new(),
        );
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

    /// The code without comments and with every literal emptied, so text never trips a rule, and the
    /// contents of its string literals with their escapes read.
    fn split_source(source: &str) -> (String, Vec<String>) {
        static TOKEN: LazyLock<Regex> = LazyLock::new(|| {
            Regex::new(concat!(
                r"(?s)//[^\n]*|/\*.*?\*/|'(?:\\(?:u\{[^}]*\}|x..|.)|[^\\'])'",
                r##"|\bb?r#"(.*?)"#|\bb?r"([^"]*)"|"((?:\\.|[^"\\])*)""##,
            ))
            .expect("token regex")
        });
        static CONTINUED_LINE: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"\\\r?\n\s*").expect("continued line regex"));
        let mut literals = Vec::new();
        let code = TOKEN.replace_all(source, |token: &Captures| {
            if let Some(raw) = token.get(1).or(token.get(2)) {
                literals.push(raw.as_str().to_string());
            } else if let Some(plain) = token.get(3) {
                literals.push(
                    CONTINUED_LINE
                        .replace_all(plain.as_str(), "")
                        .replace("\\n", "\n")
                        .replace("\\t", "\t")
                        .replace("\\\"", "\""),
                );
            }
            if token[0].starts_with('/') {
                " "
            } else {
                "\"\""
            }
        });
        (code.replace("r#", ""), literals)
    }

    fn code_only(source: &str) -> String {
        split_source(source).0
    }

    /// Every path a `use` declaration names, with groups expanded, so a grouped import is checked
    /// like a plain one: `use crate::{a::b, c::{d, e}};` gives `crate::a::b`, `crate::c::d` and
    /// `crate::c::e`.
    fn use_paths(code: &str) -> Vec<String> {
        static USE_RE: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"(?s)\buse\s+([^;]+);").expect("use regex"));
        let mut out = Vec::new();
        for cap in USE_RE.captures_iter(code) {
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

    /// A path in a module's code, from the crate root: `super::super::shipments::domain` written in
    /// `orders/features/place_order.rs` is `shipments::domain`.
    struct CratePath {
        segments: Vec<String>,
        imported: bool,
    }

    impl CratePath {
        /// The path is in `module::part`, or imports the whole module and with it every part.
        fn reaches(&self, module: &str, part: &str) -> bool {
            self.segments.first().is_some_and(|m| m == module)
                && match self.segments.get(1).map(String::as_str) {
                    None | Some("*") => self.imported,
                    Some(second) => second == part,
                }
        }
    }

    /// Every path in the file that starts at `crate`, `self` or `super`, in and outside `use`
    /// declarations. `rel` is the file's path from the workspace root.
    fn crate_paths(rel: &str, source: &str) -> Vec<CratePath> {
        static USE_RE: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"\buse\s[^;]+;").expect("use regex"));
        static PATH_RE: LazyLock<Regex> = LazyLock::new(|| {
            Regex::new(r"\b(?:crate|super|self)(?:\s*::\s*\w+)+").expect("path regex")
        });
        static INLINE_MOD_RE: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"\bmod\s+(\w+)\s*\{").expect("inline mod regex"));

        let code = code_only(source);
        let file_module: Vec<&str> = rel
            .trim_start_matches(MODULES_SRC)
            .trim_end_matches(".rs")
            .split('/')
            .filter(|s| !["", "mod", "lib"].contains(s))
            .collect();
        // `super` in `mod tests { ... }` is the file's own module.
        let inline_mods: Vec<(std::ops::Range<usize>, &str)> = INLINE_MOD_RE
            .captures_iter(&code)
            .map(|cap| {
                let start = cap.get(0).expect("match").end();
                let mut depth = 1usize;
                let end = code[start..].find(|c| {
                    match c {
                        '{' => depth += 1,
                        '}' => depth -= 1,
                        _ => {}
                    }
                    depth == 0
                });
                let end = end.map_or(code.len(), |len| start + len);
                (start..end, cap.get(1).expect("name").as_str())
            })
            .collect();
        let resolve = |path: &str, at: usize, imported: bool| -> Option<CratePath> {
            let mut scope: Vec<&str> = file_module.clone();
            scope.extend(
                inline_mods
                    .iter()
                    .filter(|(r, _)| r.contains(&at))
                    .map(|(_, name)| *name),
            );
            let path = path.split(" as ").next().unwrap_or_default();
            let mut parts = path.split("::").map(str::trim).peekable();
            match *parts.peek()? {
                "crate" => scope.clear(),
                "self" | "super" => {}
                _ if scope.is_empty() => {}
                _ => return None,
            }
            for part in parts {
                match part {
                    "crate" | "self" => {}
                    "super" => {
                        scope.pop();
                    }
                    _ => scope.push(part),
                }
            }
            Some(CratePath {
                segments: scope.into_iter().map(str::to_string).collect(),
                imported,
            })
        };

        let mut out = Vec::new();
        for declaration in USE_RE.find_iter(&code) {
            for path in use_paths(declaration.as_str()) {
                out.extend(resolve(&path, declaration.start(), true));
            }
        }
        let rest = USE_RE.replace_all(&code, |d: &Captures| " ".repeat(d[0].len()));
        for path in PATH_RE.find_iter(&rest) {
            out.extend(resolve(path.as_str(), path.start(), false));
        }
        out
    }

    #[test]
    fn crate_paths_resolve_super_chains_from_the_module_they_are_in() {
        let paths: Vec<String> = crate_paths(
            "crates/modules/src/orders/features/place_order.rs",
            r#"
            use super::super::database::{self, OrdersDb as Db};
            use sqlx::PgPool; // use crate::commented::out;
            const TEXT: &str = "crate::quoted::text";
            fn f<'a>(x: &'a str, y: char) -> super :: Id { x.trim_matches('"'); crate::r#catalog::contracts::f::<u8>() }
            mod tests { use super::*; fn g() { super::super::h(); } }
            fn last() { self::f(); super::super::super::users::contracts::u() }
            "#,
        )
        .into_iter()
        .map(|p| p.segments.join("::"))
        .collect();
        assert_eq!(
            paths,
            [
                "orders::database",
                "orders::database::OrdersDb",
                "orders::features::place_order::*",
                "orders::features::Id",
                "catalog::contracts::f",
                "orders::features::h",
                "orders::features::place_order::f",
                "users::contracts::u",
            ]
        );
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
                .any(|m| m.rel_dir.starts_with("crates/modules/")),
            "Modules are folders in crates/modules/src, not separate crates: {names:?}"
        );
        for manifest in &manifests {
            assert!(
                !manifest.deps.contains(&"modular-monolith-api".to_string()),
                "modular-monolith-api is the host and nothing may depend on it, but '{}' does",
                manifest.name
            );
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
        for entry in directory(&dir) {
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

    /// Outside its own folder a module is only reachable as `<module>::contracts`. An import of the
    /// module itself or of the crate root would put the rest of it in scope under another name.
    fn foreign_module_paths(
        rel: &str,
        source: &str,
        own: &str,
        all: &[Module],
    ) -> BTreeSet<String> {
        let mut out = BTreeSet::new();
        for path in crate_paths(rel, source) {
            let written = format!("crate::{}", path.segments.join("::"));
            match path.segments.first().map(String::as_str) {
                None | Some("*") if path.imported => {
                    out.insert(format!(
                        "Module isolation violation in {rel}: imports the crate root, and every module with it; name what you use"
                    ));
                }
                Some(target)
                    if target != own
                        && all.iter().any(|m| m.name == target)
                        && path.segments.get(1).is_none_or(|part| part != "contracts") =>
                {
                    out.insert(format!(
                        "Module isolation violation in {rel}: uses {written} (only crate::{target}::contracts is allowed)"
                    ));
                }
                _ => {}
            }
        }
        out
    }

    fn isolation_violations(root: &Path, module: &Module, all: &[Module]) -> Vec<String> {
        let own_crate_re = Regex::new(r"\bmodular_monolith_modules\b|\bextern\s+crate\s+self\b")
            .expect("own crate regex");
        let mut out = Vec::new();
        for (rel, source) in module_files(root, &module.name) {
            if own_crate_re.is_match(&code_only(&source)) {
                out.push(format!(
                    "{rel} must use crate:: paths, not modular_monolith_modules::"
                ));
            }
            out.extend(foreign_module_paths(&rel, &source, &module.name, all));
        }
        out
    }

    #[test]
    fn modules_only_use_other_modules_through_their_contracts() {
        let all = modules();
        for module in &all {
            assert_none(&isolation_violations(&workspace_root(), module, &all));
        }
        assert_none(&crate_root_violations(&workspace_root(), &all));
    }

    /// `lib.rs` belongs to no module, so a re-export there would open one to all of them.
    fn crate_root_violations(root: &Path, all: &[Module]) -> Vec<String> {
        let rel = format!("{MODULES_SRC}/lib.rs");
        let source = fs::read_to_string(root.join(&rel)).expect("read lib.rs");
        foreign_module_paths(&rel, &source, "", all)
            .into_iter()
            .collect()
    }

    #[test]
    fn api_crate_only_uses_module_roots_and_contracts() {
        let root = workspace_root();
        let mut files = Vec::new();
        collect_rs_files(&root.join("crates/modular-monolith-api/src"), &mut files);
        for file in files {
            let source = fs::read_to_string(&file).expect("read");
            assert_none(&host_violations(&file.display().to_string(), &source));
        }
    }

    /// The host may import a module and use its root through that name, so imports are followed.
    fn host_violations(file: &str, source: &str) -> Vec<String> {
        let code = code_only(source);
        let mut names = HashMap::from([("modular_monolith_modules".to_string(), String::new())]);
        let imports = use_paths(&code);
        let resolve = |path: &str, names: &HashMap<String, String>| -> Option<String> {
            let path = path.trim_start_matches("self::");
            let (first, rest) = path.split_once("::").unwrap_or((path, ""));
            let target = names.get(first)?;
            Some(format!("{target}::{rest}").trim_matches(':').to_string())
        };
        // Once per import, so a chain of aliases resolves whatever order it is written in.
        for _ in &imports {
            for import in &imports {
                let (path, alias) = import.split_once(" as ").unwrap_or((import, ""));
                let name = if alias.is_empty() {
                    path.rsplit("::").next().unwrap_or(path)
                } else {
                    alias.trim()
                };
                if let Some(target) = resolve(path, &names) {
                    names.insert(name.to_string(), target);
                }
            }
        }

        static PATH_RE: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"\b\w+(?:\s*::\s*\w+)+").expect("path regex"));
        let used = PATH_RE
            .find_iter(&code)
            .map(|m| m.as_str().split_whitespace().collect::<String>());
        let mut out = BTreeSet::new();
        for path in used.chain(imports.iter().cloned()) {
            let Some(target) = resolve(path.split(" as ").next().unwrap_or(""), &names) else {
                continue;
            };
            let mut segments = target.split("::");
            let module = segments.next().unwrap_or("");
            let part = segments.next().unwrap_or("");
            if module == "*" || ["domain", "features", "database"].contains(&part) {
                out.insert(format!(
                    "Composition root {file} reaches into modular_monolith_modules::{target}; use the module root or contracts"
                ));
            }
        }
        out.into_iter().collect()
    }

    #[test]
    fn the_host_check_follows_imported_names() {
        for source in [
            "use modular_monolith_modules::shipments::domain::Shipment;",
            "use modular_monolith_modules::shipments;\nfn f(x: shipments::domain::Shipment) {}",
            "use modular_monolith_modules::{orders, shipments as s};\nuse s::database as db;",
            "use modular_monolith_modules as m;\nfn f(x: m::shipments::features::Handler) {}",
            "use modular_monolith_modules::*;",
        ] {
            assert!(!host_violations("lib.rs", source).is_empty(), "{source}");
        }
        assert_none(&host_violations(
            "lib.rs",
            "use modular_monolith_modules::{orders::OrdersModule, shipments, users::contracts};\n\
             fn f(x: shipments::ShipmentsModule, y: contracts::User, z: sqlx::database::Database) {}",
        ));
    }

    #[test]
    fn layers_inside_a_module_keep_their_dependency_direction() {
        let all = modules();
        for module in all.iter().map(|m| m.name.as_str()) {
            for (rel, source) in module_files(&workspace_root(), module) {
                let code = code_with_use_paths(&source);
                let part = part_of(&rel, module);
                let paths = crate_paths(&rel, &source);
                let own = |part: &str| paths.iter().any(|p| p.reaches(module, part));
                let forbidden: Vec<&str> = match part.as_str() {
                    "domain" | "contracts" => {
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
                        if part == "domain" {
                            for token in [
                                "tokio::",
                                "modular_monolith_common::event_bus",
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
                                m.name != module
                                    && paths.iter().any(|p| p.segments.first() == Some(&m.name))
                            }) {
                                bad.push("another module");
                            }
                        } else if own("domain") || own("features") || own("database") {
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

    fn missing_endpoint_handler(source: &str) -> Option<String> {
        #[derive(Default)]
        struct HandlerCalls(Vec<syn::Ident>);

        impl<'ast> Visit<'ast> for HandlerCalls {
            fn visit_expr_call(&mut self, call: &'ast syn::ExprCall) {
                if let syn::Expr::Path(path) = call.func.as_ref() {
                    let mut segments = path.path.segments.iter().rev();
                    if let (Some(method), Some(owner)) = (segments.next(), segments.next()) {
                        if method.ident == "handle" && owner.ident.to_string().ends_with("Handler")
                        {
                            self.0.push(owner.ident.clone());
                        }
                    }
                }
                syn::visit::visit_expr_call(self, call);
            }
        }

        let file = syn::parse_file(source).expect("parse feature");
        let declared: HashSet<_> = file
            .items
            .iter()
            .filter_map(|item| match item {
                syn::Item::Struct(decl) if matches!(decl.vis, syn::Visibility::Public(_)) => {
                    Some(&decl.ident)
                }
                _ => None,
            })
            .collect();
        for item in &file.items {
            let syn::Item::Fn(endpoint) = item else {
                continue;
            };
            let uses_state = endpoint.sig.inputs.iter().any(|arg| {
                matches!(arg, syn::FnArg::Typed(arg)
                    if matches!(arg.ty.as_ref(), syn::Type::Path(ty)
                        if ty.path.segments.last().is_some_and(|seg| seg.ident == "State")))
            });
            if endpoint.sig.asyncness.is_none() || !uses_state {
                continue;
            }
            let mut calls = HandlerCalls::default();
            calls.visit_block(&endpoint.block);
            if calls.0.is_empty() || calls.0.iter().any(|name| !declared.contains(name)) {
                return Some(endpoint.sig.ident.to_string());
            }
        }
        None
    }

    #[test]
    fn endpoints_must_call_handlers_declared_in_the_same_file() {
        let endpoint = "pub(crate) async fn show(id: Id, State(other): State<Arc<App>>) { ShowHandler::handle(id).await }";
        for unrelated in ["// pub struct ShowHandler", "pub struct OtherHandler;"] {
            assert_eq!(
                missing_endpoint_handler(&format!("{endpoint} {unrelated}")).as_deref(),
                Some("show")
            );
        }
        assert_eq!(missing_endpoint_handler(&format!("/* {endpoint} */")), None);
        let valid = format!("{endpoint} pub struct ShowHandler;");
        assert_eq!(missing_endpoint_handler(&valid), None);
        let second = "async fn hide(_: axum::extract::State<App>) { /* ShowHandler::handle() */ }";
        assert_eq!(
            missing_endpoint_handler(&format!("{valid} {second}")).as_deref(),
            Some("hide")
        );
    }

    #[test]
    fn every_endpoint_lives_next_to_its_handler() {
        for Module { name: module, .. } in modules() {
            for (rel, source) in module_files(&workspace_root(), &module) {
                if part_of(&rel, &module) != "features" {
                    continue;
                }
                if let Some(name) = missing_endpoint_handler(&source) {
                    panic!("{rel}: endpoint '{name}' must sit in the same use-case file as its handler");
                }
            }
        }
    }

    /// The number of schema-qualified references in the module's SQL, and every rule it breaks.
    fn scan_sql(root: &Path, module: &Module, all: &[Module]) -> (usize, Vec<String>) {
        let sql = SqlScanner::new();
        let sql_re = sql_literal_regex(all);
        let Module { name, schema } = module;
        let mut qualified_sql_count = 0usize;
        let mut out = Vec::new();

        for (rel, source) in module_files(root, name) {
            for literal in split_source(&source).1 {
                if !sql_re.is_match(&literal) {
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

                for (prefix, target) in sql.referenced_tables(&literal) {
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
        let all = modules();
        for module in &all {
            let (qualified_sql_count, violations) = scan_sql(&workspace_root(), module, &all);
            assert_none(&violations);
            total += qualified_sql_count;
        }
        // A new module may have no SQL yet, but a scan that finds next to none is broken.
        assert!(
            total >= 5,
            "Expected schema-qualified SQL statements in the modules, found {total}"
        );
    }

    /// A literal that is SQL, or a piece of it that names a table of any module, as in
    /// `concat!("SELECT id ", "FROM orders.orders")`.
    fn sql_literal_regex(all: &[Module]) -> Regex {
        let schemas: Vec<&str> = all.iter().map(|m| m.schema.as_str()).collect();
        Regex::new(&format!(
            r#"(?i)\b(?:(?:SELECT|INSERT\s+INTO|MERGE\s+INTO|UPDATE|DELETE\s+FROM|TRUNCATE|CREATE\s+(?:TABLE|SCHEMA))\s|(?:FROM|JOIN|USING|INTO|UPDATE)\s+"?(?:{})"?\s*\.)"#,
            schemas.join("|")
        ))
        .expect("SQL literal regex")
    }

    struct SqlScanner {
        noise: Regex,
        distinct_from: Regex,
        group: Regex,
        subquery: Regex,
        cte: Regex,
        clause_end: Regex,
        clause_start: Regex,
        source: Regex,
        target: Regex,
    }

    impl SqlScanner {
        fn new() -> Self {
            const IDENT: &str = r#"(?:"[^"]+"|[a-zA-Z_]\w*)"#;
            let re = |pattern: &str| {
                Regex::new(&format!("(?is){}", pattern.replace("IDENT", IDENT))).expect("SQL regex")
            };
            Self {
                noise: re(r"'(?:''|[^'])*'|--[^\n]*|/\*.*?\*/"),
                distinct_from: re(r"\bIS\s+(?:NOT\s+)?DISTINCT\s+FROM\b"),
                group: re(r"(\b(?:FROM|JOIN|EXTRACT|SUBSTRING|TRIM|OVERLAY)\s*)?\(([^()]*)\)"),
                subquery: re(r"^\s*(?:SELECT|WITH|VALUES)\b"),
                cte: re(
                    r"(?:\bWITH\s+(?:RECURSIVE\s+)?|,\s*)(IDENT)\s*(?:\[\]\s*)?AS\s+(?:(?:NOT\s+)?MATERIALIZED\s+)?\[\]",
                ),
                clause_end: re(
                    r"[\s\]'](?:WHERE|GROUP|HAVING|ORDER|LIMIT|OFFSET|FETCH|FOR|UNION|INTERSECT|EXCEPT|RETURNING|WINDOW|SET|VALUES|SELECT)\b|;",
                ),
                clause_start: re(r"\b(?:FROM|JOIN|MERGE\s+INTO)\b"),
                source: re(
                    r"(?:,|\b(?:FROM|JOIN|USING)\b)\s*(?:(?:ONLY|LATERAL)\s+)?(IDENT)(?:\s*\.\s*(IDENT))?(\s*\[\])?",
                ),
                target: re(
                    r"(\b(?:FOR|KEY|DO|ON)\s+)?\b(?:INTO|UPDATE|REFERENCES|TRUNCATE(?:\s+TABLE)?|(?:TABLE|VIEW|SEQUENCE|(?:DROP|ALTER)\s+INDEX)(?:\s+IF(?:\s+NOT)?\s+EXISTS)?|INDEX\s+(?:CONCURRENTLY\s+)?(?:IF\s+NOT\s+EXISTS\s+)?(?:IDENT\s+)?ON)\s+(?:ONLY\s+)?(IDENT)(?:\s*\.\s*(IDENT))?",
                ),
            }
        }

        /// `(schema, as written)` for every table the SQL names; the schema is unquoted, and `None`
        /// when the table is unqualified. Commas only separate tables inside a FROM list, so each
        /// parenthesised group is read on its own, innermost first, and then replaced by `[]`: what
        /// is left is flat clauses. CTE names and unqualified function calls are not tables.
        fn referenced_tables(&self, sql: &str) -> Vec<(Option<String>, String)> {
            let text = self.noise.replace_all(sql, |noise: &Captures| {
                if noise[0].starts_with('\'') {
                    "''"
                } else {
                    " "
                }
            });
            text.split(';')
                .flat_map(|statement| self.statement_tables(statement))
                .collect()
        }

        fn statement_tables(&self, statement: &str) -> Vec<(Option<String>, String)> {
            let mut text = self
                .distinct_from
                .replace_all(statement, "=")
                .replace('[', "(")
                .replace(']', ")");
            let mut ctes = HashSet::new();
            let mut out = Vec::new();
            while let Some(group) = self.group.captures(&text) {
                let before = group.get(1).map_or("", |m| m.as_str());
                let body = &group[2];
                match before.trim().to_ascii_uppercase().as_str() {
                    // FROM (a JOIN b ON ...) is a list of tables, not a subquery.
                    "FROM" | "JOIN" if !self.subquery.is_match(body) => {
                        self.read_clauses(&format!("FROM {body}"), &mut ctes, &mut out);
                    }
                    // Any other group: a subquery, a CTE, a column list or call arguments.
                    "" | "FROM" | "JOIN" => self.read_clauses(body, &mut ctes, &mut out),
                    // EXTRACT(field FROM source) and its kind name no table.
                    _ => {}
                }
                let whole = group.get(0).expect("group").range();
                let reduced = format!("{before} [] ");
                text.replace_range(whole, &reduced);
            }
            // A parenthesis without its pair comes from SQL split over several literals.
            let rest = text.replace('(', " [] ;").replace(')', ";");
            self.read_clauses(&rest, &mut ctes, &mut out);
            out.retain(|(schema, table)| schema.is_some() || !ctes.contains(&cte_key(table)));
            out
        }

        fn read_clauses(
            &self,
            text: &str,
            ctes: &mut HashSet<String>,
            out: &mut Vec<(Option<String>, String)>,
        ) {
            const KEYWORDS: [&str; 6] = ["SET", "ON", "OR", "OF", "ONLY", "LATERAL"];
            let mut add = |first: &str, table: Option<regex::Match>| match table {
                Some(table) => out.push((
                    Some(first.trim_matches('"').to_ascii_lowercase()),
                    format!("{first}.{}", table.as_str()),
                )),
                None if KEYWORDS.iter().any(|k| first.eq_ignore_ascii_case(k)) => {}
                None => out.push((None, first.to_string())),
            };
            ctes.extend(self.cte.captures_iter(text).map(|cap| cte_key(&cap[1])));
            for clause in self.clause_end.split(text) {
                let Some(start) = self.clause_start.find(clause) else {
                    continue;
                };
                for cap in self.source.captures_iter(&clause[start.start()..]) {
                    let is_call = cap.get(3).is_some();
                    if cap.get(2).is_some() || !is_call {
                        add(&cap[1], cap.get(2));
                    }
                }
            }
            for cap in self.target.captures_iter(text) {
                if cap.get(1).is_none() {
                    add(&cap[2], cap.get(3));
                }
            }
        }
    }

    fn cte_key(name: &str) -> String {
        name.trim_matches('"').to_ascii_lowercase()
    }

    #[test]
    fn the_sql_scanner_sees_quoted_identifiers() {
        let schemas = |sql: &str| -> Vec<Option<String>> {
            SqlScanner::new()
                .referenced_tables(sql)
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

    #[test]
    fn ctes_are_local_to_one_statement() {
        assert_eq!(schema_file_references("WITH recent AS (SELECT 1) SELECT * FROM recent; SELECT * FROM recent, other.people"), ["recent","other.people"]);
    }

    /// Every table, view, sequence and index that schema SQL (`schema.sql` or a numbered migration) names, in
    /// lowercase and as written (`schema.table`), inner parentheses first.
    fn schema_file_references(sql: &str) -> Vec<String> {
        SqlScanner::new()
            .referenced_tables(sql)
            .into_iter()
            .map(|(_, reference)| reference.replace('"', "").to_lowercase())
            .collect()
    }

    /// The files listed as `("name.sql", include_str!("name.sql"))` in a module's `migrations.rs`.
    /// Parse the actual slice so nested comments and examples outside the list cannot register a file.
    fn listed_migrations(source: &str) -> Vec<String> {
        let file = syn::parse_file(source).expect("parse migrations.rs");
        let Some(list) = file.items.iter().find_map(|item| match item {
            syn::Item::Const(c) if c.ident == "MIGRATIONS" => Some(c.expr.as_ref()),
            _ => None,
        }) else {
            return Vec::new();
        };
        let syn::Expr::Reference(slice) = list else {
            panic!("expected MIGRATIONS = &[...]")
        };
        let syn::Expr::Array(entries) = slice.expr.as_ref() else {
            panic!("expected MIGRATIONS = &[...]")
        };
        entries
            .elems
            .iter()
            .map(|entry| {
                let syn::Expr::Tuple(pair) = entry else {
                    panic!("expected migration tuple")
                };
                let mut parts = pair.elems.iter();
                let (Some(syn::Expr::Lit(name)), Some(syn::Expr::Macro(include))) =
                    (parts.next(), parts.next())
                else {
                    panic!("expected migration filename and include_str!")
                };
                let syn::Lit::Str(name) = &name.lit else {
                    panic!("expected migration filename")
                };
                assert!(include.mac.path.is_ident("include_str"));
                let path = include
                    .mac
                    .parse_body::<syn::LitStr>()
                    .expect("expected include_str! path");
                assert_eq!(
                    name.value(),
                    path.value(),
                    "a migration is listed under another file's name"
                );
                name.value()
            })
            .collect()
    }

    /// Checks a module's sorted `.sql` files next to `schema.sql` against the list in `migrations.rs`.
    fn check_migration_list(files: &[String], listed: &[String]) -> Result<(), String> {
        for (index, file) in files.iter().enumerate() {
            let number = format!("{:04}_", index + 2);
            if !file.starts_with(&number) {
                return Err(format!(
                    "{file} should start with {number}: files are numbered from 0002 without gaps or duplicates"
                ));
            }
        }
        if files != listed {
            return Err(format!(
                "MIGRATIONS in migrations.rs must list every numbered file once, in order: files {files:?}, listed {listed:?}"
            ));
        }
        Ok(())
    }

    #[test]
    fn migration_lists_match_their_files_and_only_name_the_owned_schema() {
        fn collect_sql_files(dir: &Path, out: &mut Vec<PathBuf>) {
            for entry in directory(dir) {
                let path = entry.path();
                if path.is_dir() {
                    collect_sql_files(&path, out);
                } else if path.extension().is_some_and(|ext| ext == "sql") {
                    out.push(path);
                }
            }
        }

        let root = workspace_root();
        for Module { name, schema } in modules() {
            let module_dir = modules_src(&root).join(&name);
            let database = module_dir.join("database");
            let mut sql_files = Vec::new();
            collect_sql_files(&module_dir, &mut sql_files);
            sql_files.sort();

            let mut numbered = Vec::new();
            for path in &sql_files {
                assert_eq!(
                    path.parent(),
                    Some(database.as_path()),
                    "{path:?}: schema files belong directly in the module's database folder"
                );
                let references =
                    schema_file_references(&fs::read_to_string(path).expect("read .sql file"));
                let foreign: Vec<&String> = references
                    .iter()
                    .filter(|r| !r.starts_with(&format!("{schema}.")))
                    .collect();
                assert!(
                    foreign.is_empty(),
                    "{path:?} names tables outside schema '{schema}' or without a schema: {foreign:?}"
                );

                let file = path.file_name().expect("file name").to_string_lossy();
                if file == "schema.sql" {
                    assert!(!references.is_empty(), "no table references in {path:?}");
                } else {
                    numbered.push(file.into_owned());
                }
            }

            // A new module may have no migrations.rs yet, but then it may not have .sql files either.
            let source = match fs::read_to_string(database.join("migrations.rs")) {
                Ok(source) => source,
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => String::new(),
                Err(e) => panic!("{name}/database/migrations.rs: {e}"),
            };
            if let Err(problem) = check_migration_list(&numbered, &listed_migrations(&source)) {
                panic!("module '{name}': {problem}");
            }
        }
    }

    #[test]
    fn a_missing_duplicated_or_misordered_migration_is_reported() {
        let names =
            |names: &[&str]| -> Vec<String> { names.iter().map(|n| n.to_string()).collect() };
        let source = r#"
            /// `("0002_example.sql", include_str!("0002_example.sql")),`
            const MIGRATIONS: &[MigrationFile] = &[
                /* ("0005_disabled.sql", include_str!("0005_disabled.sql")), */
                /* disabled /* previous rollout */
                    ("0004_inactive.sql", include_str!("0004_inactive.sql")),
                */
                ("0002_a.sql", include_str!("0002_a.sql")),
                ("0003_b.sql", include_str!("0003_b.sql")),
            ];"#;
        let listed = listed_migrations(source);
        assert_eq!(listed, names(&["0002_a.sql", "0003_b.sql"]));
        assert_eq!(check_migration_list(&listed, &listed), Ok(()));

        for (files, listed) in [
            (names(&["0002_a.sql", "0003_b.sql"]), names(&["0002_a.sql"])),
            (names(&["0002_a.sql"]), names(&["0002_a.sql", "0003_b.sql"])),
            (
                names(&["0002_a.sql", "0003_b.sql"]),
                names(&["0003_b.sql", "0002_a.sql"]),
            ),
            (names(&["0002_a.sql"]), names(&["0002_a.sql", "0002_a.sql"])),
            (
                names(&["0002_a.sql", "0002_b.sql"]),
                names(&["0002_a.sql", "0002_b.sql"]),
            ),
            (names(&["0003_b.sql"]), names(&["0003_b.sql"])),
        ] {
            assert!(
                check_migration_list(&files, &listed).is_err(),
                "files {files:?} with list {listed:?} were accepted"
            );
        }
    }

    #[test]
    fn the_schema_file_scanner_finds_foreign_and_unqualified_tables() {
        let clean = r#"
            -- copied from the old notes table
            ALTER TABLE users.users ADD COLUMN note text NOT NULL DEFAULT 'moved from orders';
            ALTER TABLE "users"."user_roles" ADD CONSTRAINT fk FOREIGN KEY (role) REFERENCES users.roles(name)
                ON UPDATE CASCADE;
            CREATE UNIQUE INDEX IF NOT EXISTS ix_note ON users.users (note) WHERE note IS DISTINCT FROM email;
            WITH recent AS (SELECT id FROM users.users) UPDATE users.users SET note = '' FROM recent;
            INSERT INTO users.roles (name) SELECT * FROM unnest(ARRAY['x']) ON CONFLICT (name) DO UPDATE SET name = 'x';"#;
        let references = schema_file_references(clean);
        assert_eq!(references.len(), 7, "{references:?}");
        assert!(
            references.iter().all(|r| r.starts_with("users.")),
            "{references:?}"
        );

        for (sql, expected) in [
            (
                "ALTER TABLE accounts ADD COLUMN note text;",
                vec!["accounts"],
            ),
            (
                "ALTER TABLE IF EXISTS ONLY billing.accounts DROP COLUMN note;",
                vec!["billing.accounts"],
            ),
            (
                r#"CREATE TABLE public."notes" (id uuid);"#,
                vec!["public.notes"],
            ),
            (
                "CREATE TABLE users.notes (id uuid REFERENCES accounts (id));",
                vec!["accounts", "users.notes"],
            ),
            ("CREATE INDEX ix_note ON accounts (note);", vec!["accounts"]),
            ("CREATE INDEX ON accounts (note);", vec!["accounts"]),
            ("CREATE VIEW notes AS SELECT 1;", vec!["notes"]),
            ("DROP INDEX IF EXISTS ix_note;", vec!["ix_note"]),
            (
                "UPDATE users.users u SET note = a.note FROM accounts a;",
                vec!["accounts", "users.users"],
            ),
            ("DELETE FROM accounts;", vec!["accounts"]),
            ("TRUNCATE billing.accounts;", vec!["billing.accounts"]),
        ] {
            let mut references = schema_file_references(sql);
            references.sort();
            assert_eq!(references, expected, "{sql}");
        }
    }

    #[test]
    fn the_sql_scanner_reads_every_table_in_a_from_list() {
        let scanner = SqlScanner::new();
        let outside_billing = |sql: &str| -> Vec<String> {
            scanner
                .referenced_tables(sql)
                .into_iter()
                .filter(|(schema, _)| schema.as_deref() != Some("billing"))
                .map(|(_, table)| table)
                .collect()
        };
        for sql in [
            "SELECT 1 FROM billing.a x, purchase_orders.lines y",
            "SELECT x.id,\n y.id\nFROM billing.a AS x,\n     purchase_orders.lines AS y\nWHERE x.id = y.id",
            "SELECT 1 FROM billing.a x JOIN billing.b y ON y.id = x.id, purchase_orders.lines l",
            "SELECT 1 FROM billing.a x, LATERAL (SELECT 1, 2 FROM billing.b) y, purchase_orders.lines l",
            "SELECT 1 FROM billing.a x, unnest($1::int[], $2::int[]) u, purchase_orders.lines",
            "SELECT (SELECT count(*) FROM billing.a x, purchase_orders.lines y), 2",
            "SELECT 1 FROM (billing.a x CROSS JOIN purchase_orders.lines y)",
            "DELETE FROM billing.a USING billing.b, purchase_orders.lines l",
            "UPDATE billing.a AS x SET n = 1 FROM billing.b, purchase_orders.lines l",
            "SELECT 1 FROM billing.a, -- it's here\n purchase_orders.lines",
        ] {
            assert_eq!(outside_billing(sql), ["purchase_orders.lines"], "{sql}");
        }
        assert_eq!(
            outside_billing("SELECT 1 FROM billing.a x, lines y"),
            ["lines"]
        );
        assert_eq!(
            outside_billing("INSERT INTO lines (id, n) VALUES ($1, $2)"),
            ["lines"]
        );

        for sql in [
            "SELECT x.id, lower(x.m), y.n FROM billing.a x ORDER BY x.id, y.n",
            "SELECT x.id FROM billing.a x JOIN billing.b y ON coalesce(x.m, y.m) = y.m WHERE x.id IN ($1, $2) GROUP BY x.id, y.n",
            "SELECT t.id FROM unnest($1::uuid[], $2::int[]) AS t(id, n), billing.a",
            "WITH a AS (SELECT 1 FROM billing.a), b (m, n) AS (SELECT 1, 2 FROM a) SELECT 1 FROM a, b",
            "SELECT EXTRACT(EPOCH FROM x.created_at), x.id FROM billing.a x",
            "UPDATE billing.a SET m = 1, n = 2 WHERE o IS DISTINCT FROM p RETURNING m, n",
            "INSERT INTO billing.a (m, n) SELECT x.m, x.n FROM billing.b x ON CONFLICT (m) DO UPDATE SET n = 1, o = 2",
            "SELECT 'FROM b, c', x.n FROM billing.a x FOR UPDATE OF x SKIP LOCKED",
        ] {
            assert_eq!(outside_billing(sql), Vec::<String>::new(), "{sql}");
        }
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
                &format!("{uses}\nconst QUERY: &str = r#\"{sql}\"#;\n"),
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
                    out.extend(scan_sql(&self.0, m, &all).1);
                    out
                })
                .chain(crate_root_violations(&self.0, &all))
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
    fn every_way_to_name_another_modules_internals_is_reported() {
        for uses in [
            "use crate::purchase_orders;\nfn f(x: purchase_orders::domain::PurchaseOrder) {}",
            "use crate::purchase_orders as po;\nfn f(x: po::domain::PurchaseOrder) {}",
            "use crate::{billing::contracts, purchase_orders::{self as po}};",
            "use crate::{billing, purchase_orders::domain};",
            "use crate::purchase_orders::*;",
            "use super::super::purchase_orders::domain::PurchaseOrder;",
            "fn f(x: super::super::purchase_orders::domain::PurchaseOrder) {}",
            "mod inner { fn f(x: super::super::super::purchase_orders::domain::X) {} }",
            "use super::super as root;\nfn f(x: root::purchase_orders::domain::PurchaseOrder) {}",
            "use crate::*;\nfn f(x: purchase_orders::domain::PurchaseOrder) {}",
            "fn f(x: crate :: purchase_orders\n    :: domain::PurchaseOrder) {}",
            "extern crate self as modules;",
        ] {
            let workspace = FakeWorkspace::new("evasions");
            workspace.module("billing", "billing", uses, "");
            let violations = workspace.violations();
            assert_eq!(violations.len(), 1, "{uses}: {violations:?}");
            assert!(
                violations[0].contains("billing/features/mod.rs"),
                "{violations:?}"
            );
        }

        let workspace = FakeWorkspace::new("re-export");
        workspace.write(
            "lib.rs",
            "pub mod purchase_orders;\npub use purchase_orders::domain::PurchaseOrder;",
        );
        let violations = workspace.violations();
        assert_eq!(violations.len(), 1, "{violations:?}");
        assert!(violations[0].contains("src/lib.rs: uses crate::purchase_orders::domain"));

        let workspace = FakeWorkspace::new("look-alikes");
        workspace.module(
            "billing",
            "billing",
            "use crate::{billing::domain, purchase_orders::contracts as po};\n\
             use super::{database, super::purchase_orders::contracts::PurchaseOrderPlaced};\n\
             // use crate::purchase_orders::domain;\n\
             const TEXT: &str = \"crate::purchase_orders::domain\";\n\
             mod purchase_orders { pub mod domain {} }\n\
             fn f(x: purchase_orders::domain::Local, y: super::purchase_orders::domain::Local) {}\n\
             mod tests { use super::*; use super::super::domain::Invoice; }",
            "",
        );
        assert_eq!(workspace.violations(), Vec::<String>::new());
    }

    #[test]
    fn every_sql_literal_is_scanned_for_foreign_tables() {
        for sql in [
            "SELECT\n  id\nFROM purchase_orders.lines",
            "SELECT i.id FROM billing.invoices i, purchase_orders.lines l",
            "\"#; const PLAIN: &str = \"SELECT\\n id\\nFROM purchase_orders.lines\"; const X: &str = r#\"",
            "\"#; const SPLIT: &str = concat!(\"SELECT id \", \" FROM purchase_orders.lines\"); const X: &str = r#\"",
            "\"#; const QUOTE: char = '\"'; const Y: &str = \"SELECT id FROM purchase_orders.lines\"; const X: &str = r#\"",
        ] {
            let workspace = FakeWorkspace::new("sql");
            workspace.module("billing", "billing", "", sql);
            let violations = workspace.violations();
            assert_eq!(violations.len(), 1, "{sql}: {violations:?}");
            assert!(violations[0].contains("referenced 'purchase_orders.lines'"), "{violations:?}");
        }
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
