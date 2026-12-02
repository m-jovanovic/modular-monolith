---
name: configure-auth-idp
description: >-
  Configures plug-and-play external OIDC Identity Providers (Clerk, Auth0, Microsoft Entra ID,
  AWS Cognito, WorkOS, Supabase Auth, Zitadel, or Keycloak) for Authentication while keeping
  RBAC Authorization inside Orbit's Users module. Use this skill when connecting an external IdP
  or customizing authentication claim mappings.
---

# Plug-and-Play External OIDC Authentication + In-App Authorization

## Design Principle

Orbit cleanly separates **Authentication** from **Authorization**:
1. **Authentication (`Who are you?`)**: Handled via standard OpenID Connect (OIDC) Discovery (`/.well-known/openid-configuration` + JWKS) when `Authentication:Mode = "Oidc"`, or zero-dependency symmetric JWT (`LocalJwt`) in local dev and automated tests. **Zero vendor SDKs or proprietary Admin REST clients are needed on the backend.**
2. **Just-In-Time (JIT) Provisioning**: On a user's first authenticated API call, `CustomClaimsTransformation` extracts `(sub, email, given_name, family_name)` from the validated OIDC token and atomically provisions a local `User` (`PasswordHash = null`, `IdentityId = sub`, default `Customer` role) in `users.users`, raising `UserRegisteredDomainEvent` so downstream modules (`Orders`) sync their local projections automatically.
3. **Authorization (`What can you do?`)**: Managed 100% inside the monolith via `IPermissionService` (`users.roles` + `users.role_permissions`, cached in memory for 5 minutes) and enforced on endpoints via `.RequirePermission("orders:create")`.

## Drop-In `.env` Recipes

Set `AUTH_MODE=Oidc` in `.env` (this automatically disables `/api/users/login` and `/api/users/register` password endpoints) and supply your provider's issuer URL and audience:

### Clerk
```dotenv
AUTH_MODE=Oidc
AUTH_OIDC_AUTHORITY=https://<your-clerk-frontend-api>.clerk.accounts.dev
AUTH_OIDC_AUDIENCE=orbit-api
```

### Auth0
```dotenv
AUTH_MODE=Oidc
AUTH_OIDC_AUTHORITY=https://<your-tenant>.us.auth0.com/
AUTH_OIDC_AUDIENCE=https://api.orbit.io
```

### Microsoft Entra ID (Azure AD v2.0)
```dotenv
AUTH_MODE=Oidc
AUTH_OIDC_AUTHORITY=https://login.microsoftonline.com/<tenant-id>/v2.0
AUTH_OIDC_AUDIENCE=api://<client-id>
```

### AWS Cognito
```dotenv
AUTH_MODE=Oidc
AUTH_OIDC_AUTHORITY=https://cognito-idp.<region>.amazonaws.com/<user-pool-id>
AUTH_OIDC_AUDIENCE=<app-client-id>
```

### Supabase Auth
```dotenv
AUTH_MODE=Oidc
AUTH_OIDC_AUTHORITY=https://<project-ref>.supabase.co/auth/v1
AUTH_OIDC_AUDIENCE=authenticated
```

### Self-Hosted Keycloak (Local HTTP Dev Example)
```dotenv
AUTH_MODE=Oidc
AUTH_OIDC_AUTHORITY=http://localhost:8081/realms/orbit
AUTH_OIDC_AUDIENCE=orbit-api
AUTH_OIDC_REQUIRE_HTTPS=false
```
*(If running both `Orbit.Api` and Keycloak in Docker where browser issuer `http://localhost:8081/...` differs from internal metadata URL `http://keycloak:8080/...`, set `Authentication__Oidc__MetadataAddress=http://keycloak:8080/realms/orbit/.well-known/openid-configuration` and `Authentication__Oidc__ValidIssuers__0=http://localhost:8081/realms/orbit`.)*

## Promoting an External OIDC User's Role

Once a user authenticates once (JIT-provisioned as `Customer`), an `Admin` can promote them via `PUT /api/users/{id}/role` (`Admin`, `CatalogManager`, `WarehouseOperator`, `Customer`), which immediately invalidates their cached permission set.
