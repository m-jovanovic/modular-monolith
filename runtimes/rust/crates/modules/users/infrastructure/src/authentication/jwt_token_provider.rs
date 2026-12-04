use orbit_common_domain::OrbitResult;
use orbit_common_infrastructure::{issue_hs512_jwt, AuthConfig};
use orbit_users_application::JwtTokenProvider;
use uuid::Uuid;

pub(crate) struct Hs512JwtTokenProvider {
    pub(crate) config: AuthConfig,
}

impl JwtTokenProvider for Hs512JwtTokenProvider {
    fn create_token(
        &self,
        user_id: Uuid,
        identity_id: &str,
        email: &str,
        roles: &[String],
    ) -> OrbitResult<String> {
        issue_hs512_jwt(&self.config, user_id, identity_id, email, roles)
    }
}
