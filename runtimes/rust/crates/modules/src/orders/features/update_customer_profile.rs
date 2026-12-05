use crate::orders::database::OrdersDb;
use crate::users::contracts::UserProfileUpdatedIntegrationEvent;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

pub struct UpdateCustomerProfileHandler;

impl UpdateCustomerProfileHandler {
    pub async fn handle(
        db: &OrdersDb,
        user_id: Uuid,
        first_name: &str,
        last_name: &str,
    ) -> OrbitResult<()> {
        if let Some(mut existing) = db.get_customer_by_id(user_id).await? {
            existing.update_name(first_name, last_name);
            db.update_customer(&existing).await?;
        }
        Ok(())
    }
}

pub struct UserProfileUpdatedIntegrationEventHandler;

impl UserProfileUpdatedIntegrationEventHandler {
    pub async fn handle(db: &OrdersDb, ev: UserProfileUpdatedIntegrationEvent) -> OrbitResult<()> {
        UpdateCustomerProfileHandler::handle(db, ev.user_id, &ev.first_name, &ev.last_name).await
    }
}
