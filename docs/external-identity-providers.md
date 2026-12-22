# External identity providers

The app can leave sign-in to any OpenID Connect provider. It validates the provider's tokens with the standard discovery document, so there is no vendor SDK. Permissions stay in the app.

- **Sign-in**: with `AUTH_MODE=Oidc`, the API accepts the provider's access tokens, and `/api/users/login` and `/api/users/register` are turned off.
- **First request**: the app creates a local user from the token's `iss`, `sub`, `email`, `given_name` and `family_name`, with the `Customer` role, and publishes `user-registered` like a normal registration does.
- **Permissions**: roles and permissions live in the `users` schema. An admin changes a role with `PUT /api/users/{id}/role` (`Admin`, `CatalogManager`, `WarehouseOperator` or `Customer`). They can take a person's access away with `PUT /api/users/{id}/status`; signing in again doesn't restore it. The console's Users page does both.
- **First administrator**: set `FIRST_ADMIN_OIDC_SUBJECT` to that person's `sub` claim. They become an administrator when they sign in, as long as no active user is one yet.

## Settings

Set these in `.env`:

```dotenv
AUTH_MODE=Oidc
AUTH_OIDC_AUTHORITY=<issuer URL>
AUTH_OIDC_AUDIENCE=<audience>
```

| Provider | `AUTH_OIDC_AUTHORITY` | `AUTH_OIDC_AUDIENCE` |
| :--- | :--- | :--- |
| Clerk | `https://<frontend-api>.clerk.accounts.dev` | `modular-monolith-api` |
| Auth0 | `https://<tenant>.us.auth0.com/` | `https://api.example.com` |
| Microsoft Entra ID | `https://login.microsoftonline.com/<tenant-id>/v2.0` | `api://<client-id>` |
| AWS Cognito | `https://cognito-idp.<region>.amazonaws.com/<user-pool-id>` | `<app-client-id>` |
| WorkOS AuthKit | `https://<authkit-domain>.authkit.app` | `<workos-client-id>` |
| Supabase Auth | `https://<project-ref>.supabase.co/auth/v1` | `authenticated` |
| Zitadel | `https://<instance>.zitadel.cloud` | `<project-client-id>` |

## Keycloak in Docker

`docker compose --profile keycloak up -d` starts Keycloak on `http://localhost:8081` with the `modular-monolith` realm, the `modular-monolith-web` client and four demo users (`admin@`, `catalog@`, `warehouse@` and `buyer@example.com`). A project created with `--auth oidc --oidc-provider keycloak` has it on already.

```dotenv
AUTH_MODE=Oidc
AUTH_OIDC_AUTHORITY=http://localhost:8081/realms/modular-monolith
AUTH_OIDC_AUDIENCE=modular-monolith-api
AUTH_OIDC_REQUIRE_HTTPS=false
AUTH_OIDC_METADATA_ADDRESS=http://keycloak:8080/realms/modular-monolith/.well-known/openid-configuration
```

The browser and the API reach Keycloak under different host names. The metadata address lets the API fetch it over the Docker network while tokens keep `localhost:8081` as the issuer. Leave it empty when the API runs outside Docker.
