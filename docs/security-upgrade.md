# Upgrading existing Orbit installations

## Accounts and the console

Start with a database backup and an inventory of active accounts and role assignments. Disable or rotate any seeded accounts on shared installations and revoke their active sessions using your identity provider or local token policy. Turning off seeding affects future starts. The published demo credentials may already exist in an older database. Audit recent sign-ins and privileged account changes before retaining those accounts.

New installations start with demo seeding disabled. For a disposable local demo, set `ASPNETCORE_ENVIRONMENT=Development`, `AUTH_MODE=LocalJwt` and `DATABASE_SEED_DEMO_DATA=true` before starting Compose. Restart the API after changing the setting. A Vite development server can additionally opt into automatic persona sign-in with `VITE_DEMO_AUTO_LOGIN=true`. The packaged web application opens at sign-in.

In OIDC mode, register the console as a public authorization-code client with S256 PKCE. Register the exact console origin plus `/` as a redirect URI and enable that origin for token exchange. Configure the API issuer and its required audience. Set `OIDC_CLIENT_ID`, `OIDC_SCOPE` and, when the provider uses a resource indicator, `OIDC_RESOURCE` before building the web image. Configure the provider to issue an access token for that API audience. The console discovers the provider's authorization endpoint. Orbit loads application permissions from the Users module.

## Existing OIDC accounts and the first administrator

Every OIDC account now uses an identity key consisting of `oidc:` followed by the lowercase hexadecimal SHA-256 digest of the UTF-8 issuer, one zero byte, and the UTF-8 subject. Use the exact verified issuer string, including its trailing slash if present. Existing accounts with a raw subject require explicit migration. A matching email by itself does not establish identity.

1. Verify the account holder and their existing Orbit user ID through your account recovery process. Independently obtain the verified issuer and stable subject from the provider. Check the user's roles and active status with the administrator who owns the installation.
2. Stop the old hosts. In a Users-schema transaction, lock the specific user row, confirm its old identity and intended roles, and check that the new key belongs to no other user. Replace only that account's `identity_id`, conditional on its ID and confirmed old identity. Require exactly one updated row. Preserve the user's ID and role assignments. Record who approved the binding.
3. Start the upgraded API. Verify the user's own profile and an action appropriate for their role. Resolve collisions individually through the same process. Review historical accounts with local password hashes separately before authorizing any identity transfer.

For a new installation, register the intended operator using local authentication or let their verified OIDC identity complete first sign-in. Confirm the new user ID and role. An existing administrator can then change that user's role through the Users API. When bootstrapping the first administrator, a database operator can assign the existing `Admin` role in `users.user_roles` to that verified user ID in a transaction and restart the API to clear permission caches. Record the assignment and verify the operator can manage users.

## Orders, shipments and event delivery

Apply the Inventory and Shipments migrations before serving requests. Historical shipments with an unknown customer ID are visible only to authorized staff. Backfill `shipments.shipments.customer_id` only from a verified order-to-customer mapping, using the existing order ID. Recipient names and addresses do not identify the purchasing account.

Quiesce old application hosts before upgrading or switching runtime. All new writers use versioned domain-event names. Upgrade all readers before allowing any writer to emit new-format events. Keep a rollback backup of the database and the matching application version.

A producer outbox row stays pending until subscribers commit their local effects. Retried deliveries reuse a stable subscriber ID. Check pending rows and their errors after startup. For older installations, reconcile orders still awaiting stock, reservations still open on cancelled orders, and missing shipments against the owning modules. Older hosts could record success before delivery. A processed row alone cannot establish that its effects occurred. Recover individual confirmed gaps using the relevant module's supported workflow after checking for existing effects.
