use async_trait::async_trait;
use orbit_common_domain::{DomainEventEnvelope, OrbitResult};
use orbit_users_domain::User;
use uuid::Uuid;

#[async_trait]
pub trait UsersRepository: Send + Sync {
    async fn get_by_id(&self, id: Uuid) -> OrbitResult<Option<User>>;
    async fn get_by_identity_id(&self, identity_id: &str) -> OrbitResult<Option<User>>;
    async fn get_by_email(&self, email: &str) -> OrbitResult<Option<User>>;
    async fn exists_by_email(&self, email: &str) -> OrbitResult<bool>;
    async fn insert(&self, user: &User, events: &[DomainEventEnvelope]) -> OrbitResult<()>;
    async fn update(&self, user: &User, events: &[DomainEventEnvelope]) -> OrbitResult<()>;
}
