use crate::orders::database::OrdersDb;
use crate::orders::domain::Customer;
use crate::users::contracts::UserRegisteredIntegrationEvent;
use modular_monolith_common_application::DateTimeProvider;
use modular_monolith_common_domain::AppResult;
use uuid::Uuid;

pub struct UpsertCustomerHandler;

impl UpsertCustomerHandler {
    pub async fn handle(
        db: &OrdersDb,
        clock: &dyn DateTimeProvider,
        customer_id: Uuid,
        email: &str,
        first_name: &str,
        last_name: &str,
    ) -> AppResult<()> {
        if let Some(mut existing) = db.get_customer_by_id(customer_id).await? {
            existing.update_name(first_name, last_name);
            db.update_customer(&existing).await
        } else {
            let created =
                Customer::create(customer_id, email, first_name, last_name, clock.utc_now());
            db.insert_customer(&created).await
        }
    }
}

pub struct UserRegisteredIntegrationEventHandler;

impl UserRegisteredIntegrationEventHandler {
    pub async fn handle(
        db: &OrdersDb,
        clock: &dyn DateTimeProvider,
        ev: UserRegisteredIntegrationEvent,
    ) -> AppResult<()> {
        UpsertCustomerHandler::handle(
            db,
            clock,
            ev.user_id,
            &ev.email,
            &ev.first_name,
            &ev.last_name,
        )
        .await
    }
}
