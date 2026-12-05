from __future__ import annotations

from modular_monolith.common.application import CacheService, ExternalIdentityInfo, PermissionsResponse
from modular_monolith.common.domain import Result
from modular_monolith.modules.users.features.application import UsersApplication
from modular_monolith.modules.users.features.provision_external_user import ProvisionExternalUserCommand


class UsersPermissionService:
    CACHE_TTL_SECONDS = 300

    def __init__(
        self,
        users_app: UsersApplication,
        cache: CacheService,
    ) -> None:
        self._users_app = users_app
        self._cache = cache

    async def get_user_permissions(self, identity_id: str) -> Result[PermissionsResponse]:
        cache_key = f"auth:permissions:{identity_id}"
        cached = await self._cache.get(cache_key)
        if isinstance(cached, PermissionsResponse):
            return Result.success(cached)

        res = await self._users_app.get_permissions(identity_id)
        if res.is_success:
            await self._cache.set(cache_key, res.value, self.CACHE_TTL_SECONDS)
        return res

    async def get_or_provision_external_user(
        self, external_identity: ExternalIdentityInfo
    ) -> Result[PermissionsResponse]:
        cache_key = f"auth:permissions:{external_identity.identity_id}"
        cached = await self._cache.get(cache_key)
        if isinstance(cached, PermissionsResponse):
            return Result.success(cached)

        existing = await self._users_app.get_permissions(external_identity.identity_id)
        if existing.is_success:
            await self._cache.set(cache_key, existing.value, self.CACHE_TTL_SECONDS)
            return existing

        provisioned = await self._users_app.provision_external_user(
            ProvisionExternalUserCommand(
                identity_id=external_identity.identity_id,
                email=external_identity.email,
                first_name=external_identity.first_name,
                last_name=external_identity.last_name,
            )
        )
        if provisioned.is_failure:
            return Result.failure(provisioned.error)

        resolved = await self._users_app.get_permissions(external_identity.identity_id)
        if resolved.is_success:
            await self._cache.set(cache_key, resolved.value, self.CACHE_TTL_SECONDS)
        return resolved
