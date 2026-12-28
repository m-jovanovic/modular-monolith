#!/usr/bin/env bash
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
fixture="$(mktemp -d)"
trap 'rm -rf "$fixture"' EXIT
dotnet build "$repo/scripts/PolyglotCli.cs" -o "$fixture/bin"
cd "$fixture"
cli=(dotnet bin/PolyglotCli.dll scaffold)
mkdir -p runtimes/dotnet runtimes/rust/crates/modules/src
touch runtimes/dotnet/ModularMonolith.slnx runtimes/rust/crates/modules/src/lib.rs

refuse() {
  if "${cli[@]}" "$@"; then
    echo "Expected scaffold $* to fail" >&2
    exit 1
  fi
  diff -ru snapshot runtimes
}

for runtime in rust go typescript python java kotlin; do
  case "$runtime" in
    rust) file=rust/crates/modules/src/billing_data/mod.rs ;;
    go) file=go/internal/modules/billing_data/module.go ;;
    typescript) file=typescript/src/modules/billing_data/index.ts ;;
    python) file=python/modular_monolith/modules/billing_data/__init__.py ;;
    java) file=java/src/main/java/io/modularmonolith/modules/billingdata/BillingModule.java ;;
    kotlin) file=kotlin/src/main/kotlin/io/modularmonolith/modules/billingdata/BillingModule.kt ;;
  esac
  "${cli[@]}" Billing billing_data --runtime "$runtime"
  test -s "runtimes/$file"
  echo "preserve this edit" >> "runtimes/$file"
  cp -R runtimes snapshot
  refuse Billing billing_data --runtime "$runtime"
  refuse Other billing_data --runtime "$runtime"
  if [ "$runtime" = java ] || [ "$runtime" = kotlin ]; then
    refuse Other billingdata --runtime "$runtime"
  fi
  refuse Other ../other --runtime "$runtime"
  rm -r snapshot
done
grep -Fx 'pub mod billing_data;' runtimes/rust/crates/modules/src/lib.rs

mkdir -p runtimes/dotnet/src/Api/Modules/Orders
cat > runtimes/dotnet/src/Api/Modules/Orders/Read.cs <<'EOF'
const string sql = "SELECT 1 FROM orders.orders o, \"users\" . \"users\" u";
EOF
if dotnet bin/PolyglotCli.dll audit-sql --runtime dotnet > audit.log 2>&1; then
  echo "The quoted second table must fail the SQL audit" >&2
  exit 1
fi
grep -F "referenced 'users.users'" audit.log
