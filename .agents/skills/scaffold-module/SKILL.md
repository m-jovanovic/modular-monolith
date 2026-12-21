---
name: scaffold-module
description: Add a new module (bounded context) with its own schema, contracts, wiring and test coverage, in any runtime.
---

# Add a module

1. Create the folders with `./scripts/new-module.sh <ModuleName> <schema_name> --runtime <runtime>` (PowerShell: `new-module.ps1 -ModuleName -SchemaName -Runtime`). It writes the skeleton and wires nothing. If the script is not in this repository, copy the folder layout of the `users` module.
2. Find every place that lists the modules by searching for an existing one outside its own folder, for example `grep -rli users --exclude-dir=users`. Add the new module next to it:
   - the host's startup file, for services and endpoints
   - the architecture tests' module list, **or the new module is not checked at all**
   - the schema lists in the integration tests
   - the outbox count in the test helper that waits for async work, or tests stop waiting too early
3. If it has endpoints, add its permission codes and role grants in the `users` module. Those are seed rows, so the `users` schema changes too.
4. Create its schema with the `database-migrations` skill if this repository has it. Otherwise write the module's schema file next to its database code, like the other modules do.
5. Add one use case end to end, with its test, before the rest. Copy the nearest existing one.
6. Run the verify script. Then break the boundary on purpose once (import another module's domain) and confirm the architecture test fails. That proves the module is registered.
