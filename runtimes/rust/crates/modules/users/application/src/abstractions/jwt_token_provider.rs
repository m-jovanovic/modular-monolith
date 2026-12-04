use orbit_common_domain::OrbitResult;
use uuid::Uuid;

pub trait JwtTokenProvider: Send + Sync {
    fn create_token(
        &self,
        user_id: Uuid,
        identity_id: &str,
        email: &str,
        roles: &[String],
    ) -> OrbitResult<String>;
}
