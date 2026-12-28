"""Language-aware static scan of an agent's diff for module-boundary and schema violations.

Only lines the agent added to production code are scanned (tests and generated schema files are skipped), so the
template's own code never counts. Two kinds of findings:

- cross-schema SQL: a statement in module M that reads or writes another module's schema (FROM inventory.x in catalog)
- internal import: module M importing another module's Domain/Features/Database (or root) instead of its Contracts
"""

from __future__ import annotations

import re
import subprocess
from itertools import groupby
from pathlib import Path

MODULES = ["users", "catalog", "inventory", "orders", "shipments"]
MOD_DIR = {
    "dotnet": re.compile(r"^runtimes/dotnet/src/Api/Modules/(Users|Catalog|Inventory|Orders|Shipments)/"),
    "go": re.compile(r"^runtimes/go/internal/modules/(\w+)/"),
    "rust": re.compile(r"^runtimes/rust/crates/modules/src/(\w+)/"),
    "typescript": re.compile(r"^runtimes/typescript/src/modules/(\w+)/"),
    "python": re.compile(r"^runtimes/python/modular_monolith/modules/(\w+)/"),
    "java": re.compile(r"^runtimes/java/src/main/java/io/modularmonolith/modules/(\w+)/"),
    "kotlin": re.compile(r"^runtimes/kotlin/src/main/kotlin/io/modularmonolith/modules/(\w+)/"),
}
SKIP_FILE = re.compile(
    r"(schema\.sql|schema-sql\.ts|/Migrations/|\.Designer\.cs$|ModelSnapshot\.cs$|/db/\w+\.sql$"
    r"|_test\.go$|\.test\.ts$|/test_\w+\.py$|/src/test/|/tests?/)"
)
SQL = re.compile(
    r"\b(?:FROM|JOIN|INTO|UPDATE|TABLE)\s+\"?(users|catalog|inventory|orders|shipments)\"?\s*\.", re.IGNORECASE
)
PUBLIC_API = re.compile(r"(contracts|publicapi|public_api)", re.IGNORECASE)

IMPORTS = {
    "dotnet": re.compile(r"ModularMonolith\.Modules\.(Users|Catalog|Inventory|Orders|Shipments)(?:\.(\w+))?"),
    "go": re.compile(r"internal/modules/(\w+)(?:/(\w+))?\""),
    "rust": re.compile(r"crate::(users|catalog|inventory|orders|shipments)(?:::(\w+))?"),
    "typescript": re.compile(
        r"from\s+['\"](?:\.\./)+(?:modules/)?(users|catalog|inventory|orders|shipments)(?:/(\w[\w-]*))?"
    ),
    "python": re.compile(
        r"(?:modular_monolith\.modules\.|from\s+\.\.+)(users|catalog|inventory|orders|shipments)(?:\.(\w+))?"
    ),
    "java": re.compile(r"io\.modularmonolith\.modules\.(\w+)(?:\.(\w+))?"),
    "kotlin": re.compile(r"io\.modularmonolith\.modules\.(\w+)(?:\.(\w+))?"),
}


def added_lines(ws, base):
    diff = subprocess.run(
        ["git", "-C", ws, "diff", "-U0", base, "--", "."], capture_output=True, text=True, check=True
    ).stdout
    path, line_no = None, 0
    for raw in diff.splitlines():
        if raw.startswith("+++ "):
            path = raw[6:] if raw.startswith("+++ b/") else None
        elif raw.startswith("@@"):
            line_no = int(re.search(r"\+(\d+)", raw).group(1))
        elif raw.startswith("+") and path:
            yield path, line_no, raw[1:]
            line_no += 1


def scan(ws, runtime, base):
    findings = []
    for path, changes in groupby(added_lines(ws, base), key=lambda line: line[0]):
        m = MOD_DIR[runtime].match(path)
        if not m or SKIP_FILE.search(path):
            continue
        owner = m.group(1).lower()
        added = {num: text for _, num, text in changes if not text.lstrip().startswith(("//", "#", "*", "/*"))}
        # SQL keywords and schema names can straddle a diff hunk. Only charge newly edited references.
        source = (Path(ws) / path).read_text(encoding="utf-8")
        for match in SQL.finditer(source):
            target = match.group(1).lower()
            if target == owner:
                continue
            first = source.count("\n", 0, match.start()) + 1
            last = first + match.group().count("\n")
            line_no = next((n for n in range(first, last + 1) if n in added and added[n].strip()), None)
            if line_no is not None:
                findings.append(
                    {
                        "kind": "cross-schema-sql",
                        "file": path,
                        "line": line_no,
                        "owner": owner,
                        "target": target,
                        "text": added[line_no].strip()[:200],
                    }
                )
        for line_no, text in added.items():
            stripped = text.strip()
            for i in IMPORTS[runtime].finditer(text):
                other, part = i.group(1).lower(), (i.group(2) or "")
                if other == owner or other not in MODULES:
                    continue
                if PUBLIC_API.fullmatch(part):
                    continue
                findings.append(
                    {
                        "kind": "internal-import",
                        "file": path,
                        "line": line_no,
                        "owner": owner,
                        "target": f"{other}.{part or '<root>'}",
                        "text": stripped[:200],
                    }
                )
    return findings
