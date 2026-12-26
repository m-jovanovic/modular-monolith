# Upgrading existing installations

## Accounts and the console

Back up the database and inventory active accounts and role assignments. Disabling demo seeding affects future starts. Audit any existing demo accounts and disable the ones the installation no longer needs. Rotate the passwords of any retained local accounts and review recent sign-ins and privilege changes.

A password change or an OIDC sign-out can leave an issued access token usable until it expires. To remove somebody's access to the application, have an administrator deactivate the account on the console's Users page, or with `PUT /api/users/{id}/status` and the body `{ "isActive": false }`. The instance that handles the request refuses the account's tokens at once. Every other instance keeps cached permissions for up to one minute, after this change and after a role change; restart them if that is too long. For OIDC accounts, also revoke the provider's sign-in sessions and refresh tokens when appropriate. Rotating the shared LocalJwt signing key across every API instance invalidates all local access tokens, including those of other users.

New installations start with demo seeding disabled. For a disposable local demo, set `ASPNETCORE_ENVIRONMENT=Development`, `AUTH_MODE=LocalJwt` and `DATABASE_SEED_DEMO_DATA=true` before starting Compose. Restart the API after changing the setting. A Vite development server can additionally opt into automatic persona sign-in with `VITE_DEMO_AUTO_LOGIN=true`. The packaged web application opens at sign-in.

In OIDC mode, register the console as a public authorization-code client with S256 PKCE. Register the exact console origin plus `/` as a redirect URI and enable that origin for token exchange. Configure the API issuer and its required audience. Set `OIDC_CLIENT_ID`, `OIDC_SCOPE` and, when the provider uses a resource indicator, `OIDC_RESOURCE` before building the web image. Configure the provider to issue an access token for that API audience. The console discovers the provider's authorization endpoint. The API loads application permissions from the Users module.

## Existing OIDC accounts and the first administrator

Every OIDC account now uses an identity key consisting of `oidc:` followed by the lowercase hexadecimal SHA-256 digest of the UTF-8 issuer, one zero byte, and the UTF-8 subject. Use the exact verified issuer string, including its trailing slash if present. Existing accounts with a raw subject require explicit migration. A matching email by itself does not establish identity.

1. Verify the account holder and their existing application user ID through your account recovery process. Independently obtain the verified issuer and stable subject from the provider. Check the user's roles and active status with the administrator who owns the installation.
2. Stop the old hosts. In a Users-schema transaction, lock the specific user row, confirm its old identity and intended roles, and check that the new key belongs to no other user. Replace only that account's `identity_id`, conditional on its ID and confirmed old identity. Require exactly one updated row. Preserve the user's ID and role assignments. Record who approved the binding.
3. Start the upgraded API. Have the user sign in with the verified provider account, then check their application user ID, profile and a role-appropriate action. An unexpired bearer token from that issuer and subject may still be accepted after the binding changes. If the cutover requires a fresh sign-in, revoke provider sessions and refresh tokens and keep access closed until previously issued access tokens have expired, including the API's clock tolerance. Resolve collisions individually. Review historical accounts with local password hashes separately before authorizing any identity transfer.

A new installation has no administrator. Name one in the configuration before the first start:

- **LocalJwt**: set `FIRST_ADMIN_EMAIL` and `FIRST_ADMIN_PASSWORD`. The API creates the account at startup. If you already registered that email, set its current password and the account becomes the administrator.
- **OIDC**: set `FIRST_ADMIN_OIDC_SUBJECT` to the operator's `sub` claim. They become the administrator on their next request after signing in, even with automatic provisioning off.

The settings do nothing while an active user has the `Admin` role, so they can stay in place. Remove the password once the account works. A refusal, such as a weak password or an email registered with another password, is logged as an error and the API still starts. After that, the administrator assigns the other roles through the Users API.

## Moving a database with `schema_migrations` to .NET

This applies only to databases from older versions of the template, where the Rust, Go, TypeScript, Python and Java runtimes recorded versions in `schema_migrations`. Every current runtime writes the same `"__EFMigrationsHistory"` rows as EF Core, so its database needs no move.

Check migration history in each of the five module schemas. On a database with `schema_migrations`, .NET can attempt the initial EF migration and fail with PostgreSQL error `42P07` on an existing table. An empty EF history table from an earlier startup attempt has the same effect. A `schema_migrations` row alone is insufficient evidence to insert an EF history row.

Use a fresh, EF-managed destination when the existing tables lack matching EF history. Rehearse on a backup with the actual source data and both release versions. The following commands use PostgreSQL 18 client tools and libpq connection service names `modular_monolith_source` and `modular_monolith_destination` for two separate databases.

1. Stop all writers and background workers on the source and take a recoverable backup. Keep the source quiescent during the cutover so its data stays consistent with the export. Inventory the five module schemas, any custom tables or triggers, and the role grants. Handle site-specific schema objects separately.
2. Initialize a new, empty destination with the target .NET release, `Database__ApplyMigrationsOnStartup=true` and `Database__SeedDemoData=false`. Keep it off the public network. Once migrations finish, stop the API so no workers process rows during import. Verify that all five module histories are populated and that the only data present is the built-in Users roles, permissions and role grants.
3. Copy application data, including pending outbox messages, inbox receipts, cancellation records and user-role assignments. Keep EF's own migration metadata in the destination. The restore replaces the three sets of built-in authorization rows with the source's sets inside a single transaction. Run it only against the **new destination**. Treat the export as a database backup containing credentials and personal data.

   ```sh
   pg_dump --dbname='service=modular_monolith_source' --data-only --no-owner --no-privileges \
     --schema=users --schema=catalog --schema=inventory --schema=orders --schema=shipments \
     --exclude-table='*.schema_migrations' --exclude-table='*."__EFMigrationsHistory"' \
     --file=modular-monolith-module-data.sql &&
   psql -X --dbname='service=modular_monolith_destination' --set=ON_ERROR_STOP=1 --single-transaction \
     --command='DELETE FROM users.role_permissions; DELETE FROM users.permissions; DELETE FROM users.roles;' \
     --file=modular-monolith-module-data.sql
   ```

4. Compare per-table counts and contents, role grants, pending work and consumer receipts before starting workers. A restore error rolls back the import. Resolve any schema or data differences on a copy and repeat against a fresh destination. Start .NET there, verify readiness, sign in with an existing account, confirm its user ID and permissions, and check that pending work completes. Route traffic only after those checks pass. Keep the original database available for rollback and account for any writes accepted after cutover.

## Orders, shipments and event delivery

Apply the Inventory and Shipments migrations before serving requests. Historical shipments with an unknown customer ID are visible only to authorized staff. Backfill `shipments.shipments.customer_id` only from a verified order-to-customer mapping, using the existing order ID. Recipient names and addresses do not identify the purchasing account.

Quiesce old application hosts before upgrading or switching runtime. All new writers use versioned domain-event names. Upgrade all readers before allowing any writer to emit new-format events. Keep a rollback backup of the database and the matching application version.

A producer outbox row stays pending until subscribers commit their local effects. Retried deliveries reuse a stable subscriber ID. Check pending rows and their errors after startup. For older installations, reconcile orders still awaiting stock, reservations still open on cancelled orders, and missing shipments against the owning modules. Older hosts could record success before delivery. A processed row alone cannot establish that its effects occurred. Recover individual confirmed gaps using the relevant module's supported workflow after checking for existing effects.
