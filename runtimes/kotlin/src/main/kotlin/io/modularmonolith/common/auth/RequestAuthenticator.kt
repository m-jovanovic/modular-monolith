package io.modularmonolith.common.auth

/**
 * Turns the `Authorization` header into the calling user. The token only proves the identity; the permissions are
 * looked up, so a role change applies to tokens that were issued before it.
 */
class RequestAuthenticator(
    private val tokens: TokenVerifier,
    private val permissions: PermissionService,
    private val cache: PermissionCache,
    private val external: ExternalUsers? = null,
) {
    /** What Oidc mode does with users this application has not seen. Null in LocalJwt mode. */
    class ExternalUsers(val autoProvision: Boolean, val firstAdminSubject: String)

    /** Null when the request has no valid token, or its user is unknown. */
    suspend fun authenticate(authorization: String?): AuthenticatedUser? {
        if (authorization == null || !authorization.startsWith("Bearer ", ignoreCase = true)) return null
        val claims = tokens.verify(authorization.substring("Bearer ".length).trim()) ?: return null
        val resolved = cache.getOrLoad(claims.identityId) { resolve(claims) } ?: return null
        return AuthenticatedUser(resolved.userId, claims.identityId, claims.email, resolved.permissions)
    }

    private suspend fun resolve(claims: TokenClaims): UserPermissions? {
        val known = permissions.permissionsOf(claims.identityId)
        if (external == null) return known
        val isFirstAdmin = external.firstAdminSubject.isNotEmpty() &&
            claims.subject == external.firstAdminSubject && !permissions.adminExists()
        val provision = isFirstAdmin || known == null && external.autoProvision
        return if (provision) permissions.provisionExternalUser(identityOf(claims, isFirstAdmin)) else known
    }

    /** Providers differ in the name claims they send; what is missing comes from the full name or the email. */
    private fun identityOf(claims: TokenClaims, isFirstAdmin: Boolean): ExternalIdentity {
        val fullName = claims.fullName.orEmpty().split(Regex("\\s+"), limit = 2)
        return ExternalIdentity(
            identityId = claims.identityId,
            email = claims.email.lowercase(),
            firstName = claims.givenName
                ?: fullName[0].ifEmpty { claims.email.substringBefore('@').ifEmpty { claims.identityId } },
            lastName = claims.familyName
                ?: (if (claims.givenName == null) fullName.getOrNull(1) else null)
                ?: "User",
            isFirstAdmin = isFirstAdmin,
        )
    }
}
