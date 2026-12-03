use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_catalog_public_api::CatalogPublicApi;
use orbit_common_application::{
    publish_integration_event, DateTimeProvider, EventBus, PagedList, Validator,
};
use orbit_common_domain::{iso_utc, DomainEventEnvelope, OrbitResult};
use orbit_inventory_integration_events::{
    OrderStockRejectedIntegrationEvent, OrderStockReservedIntegrationEvent,
};
use orbit_orders_domain::{
    Customer, Order, OrderCancelledDomainEvent, OrderErrors, OrderLineSnapshot,
    OrderPlacedDomainEvent,
};
use orbit_orders_integration_events::{
    OrderCancelledIntegrationEvent, OrderLineItemContract, OrderPlacedIntegrationEvent,
};
use orbit_shipments_integration_events::{
    ShipmentDeliveredIntegrationEvent, ShipmentDispatchedIntegrationEvent,
};
use orbit_users_integration_events::{
    UserProfileUpdatedIntegrationEvent, UserRegisteredIntegrationEvent,
};
use rust_decimal::Decimal;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderItemResponse {
    pub id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity: i32,
    #[serde(with = "rust_decimal::serde::float")]
    pub unit_price: Decimal,
    #[serde(with = "rust_decimal::serde::float")]
    pub line_total: Decimal,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderResponse {
    pub id: Uuid,
    pub order_number: String,
    pub customer_id: Uuid,
    pub customer_name: String,
    pub customer_email: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub currency: String,
    #[serde(with = "rust_decimal::serde::float")]
    pub total_amount: Decimal,
    pub status: String,
    pub carrier: Option<String>,
    pub tracking_code: Option<String>,
    pub rejection_reason: Option<String>,
    pub cancellation_reason: Option<String>,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
    #[serde(with = "iso_utc")]
    pub updated_at_utc: DateTime<Utc>,
    pub items: Vec<OrderItemResponse>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrdersOverviewResponse {
    pub total_orders: i32,
    pub pending_stock_count: i32,
    pub confirmed_count: i32,
    pub shipped_count: i32,
    pub delivered_count: i32,
    pub rejected_or_cancelled_count: i32,
    #[serde(with = "rust_decimal::serde::float")]
    pub confirmed_revenue: Decimal,
}

#[async_trait]
pub trait OrdersRepository: Send + Sync {
    async fn get_customer_by_id(&self, id: Uuid) -> OrbitResult<Option<Customer>>;
    async fn insert_customer(&self, customer: &Customer) -> OrbitResult<()>;
    async fn update_customer(&self, customer: &Customer) -> OrbitResult<()>;

    async fn get_order_by_id(&self, id: Uuid) -> OrbitResult<Option<Order>>;
    async fn insert_order(
        &self,
        new_customer: Option<&Customer>,
        order: &Order,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()>;
    async fn update_order(
        &self,
        order: &Order,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()>;
}

#[async_trait]
pub trait OrdersReadRepository: Send + Sync {
    async fn get_order_by_id(&self, order_id: Uuid) -> OrbitResult<Option<OrderResponse>>;
    async fn get_orders(
        &self,
        customer_id: Option<Uuid>,
        status: Option<&str>,
        page: i32,
        page_size: i32,
    ) -> OrbitResult<PagedList<OrderResponse>>;
    async fn get_overview(&self) -> OrbitResult<OrdersOverviewResponse>;
}

#[derive(Debug, Clone)]
pub struct PlaceOrderLineRequest {
    pub product_id: Uuid,
    pub quantity: i32,
}

#[derive(Debug, Clone)]
pub struct PlaceOrderCommand {
    pub customer_id: Uuid,
    pub fallback_email: Option<String>,
    pub recipient_name: Option<String>,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub items: Vec<PlaceOrderLineRequest>,
}

#[derive(Debug, Clone)]
pub struct GetOrdersQuery {
    pub customer_id: Option<Uuid>,
    pub status: Option<String>,
    pub page: i32,
    pub page_size: i32,
}

pub struct OrdersModuleApi {
    repo: Arc<dyn OrdersRepository>,
    read_repo: Arc<dyn OrdersReadRepository>,
    catalog_public_api: Arc<dyn CatalogPublicApi>,
    clock: Arc<dyn DateTimeProvider>,
    event_bus: Arc<dyn EventBus>,
}

impl OrdersModuleApi {
    pub fn new(
        repo: Arc<dyn OrdersRepository>,
        read_repo: Arc<dyn OrdersReadRepository>,
        catalog_public_api: Arc<dyn CatalogPublicApi>,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
    ) -> Self {
        Self {
            repo,
            read_repo,
            catalog_public_api,
            clock,
            event_bus,
        }
    }

    pub async fn upsert_customer(
        &self,
        customer_id: Uuid,
        email: &str,
        first_name: &str,
        last_name: &str,
    ) -> OrbitResult<()> {
        if let Some(mut existing) = self.repo.get_customer_by_id(customer_id).await? {
            existing.update_name(first_name, last_name);
            self.repo.update_customer(&existing).await
        } else {
            let created = Customer::create(
                customer_id,
                email,
                first_name,
                last_name,
                self.clock.utc_now(),
            );
            self.repo.insert_customer(&created).await
        }
    }

    pub async fn place_order(&self, cmd: PlaceOrderCommand) -> OrbitResult<Uuid> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.customer_id, "CustomerId");
        v.not_empty(&cmd.shipping_street, "ShippingStreet");
        v.max_len(&cmd.shipping_street, 250, "ShippingStreet");
        v.not_empty(&cmd.shipping_city, "ShippingCity");
        v.max_len(&cmd.shipping_city, 100, "ShippingCity");
        v.not_empty(&cmd.shipping_country, "ShippingCountry");
        v.max_len(&cmd.shipping_country, 100, "ShippingCountry");
        v.not_empty(&cmd.shipping_postal_code, "ShippingPostalCode");
        v.max_len(&cmd.shipping_postal_code, 30, "ShippingPostalCode");
        v.check(
            !cmd.items.is_empty(),
            "Items.NotEmpty",
            "'Items' must contain at least one line item.",
        );
        for (idx, line) in cmd.items.iter().enumerate() {
            v.check(
                !line.product_id.is_nil(),
                &format!("Items[{idx}].ProductId.NotEmpty"),
                "Line item ProductId must not be empty.",
            );
            v.check(
                line.quantity > 0 && line.quantity <= 10_000,
                &format!("Items[{idx}].Quantity.Range"),
                "Line item Quantity must be between 1 and 10000.",
            );
        }
        v.finish()?;

        let utc_now = self.clock.utc_now();

        let mut new_customer_to_insert: Option<Customer> = None;
        let customer = match self.repo.get_customer_by_id(cmd.customer_id).await? {
            Some(existing) => existing,
            None => {
                let fallback_email = cmd
                    .fallback_email
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| OrderErrors::customer_not_found(cmd.customer_id))?;

                let fallback_name = cmd
                    .recipient_name
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| fallback_email.split('@').next().unwrap_or("Customer"));

                let created =
                    Customer::create(cmd.customer_id, fallback_email, fallback_name, "", utc_now);
                new_customer_to_insert = Some(created.clone());
                created
            }
        };

        // Consolidate duplicate product_id lines while preserving request order
        let mut consolidated: Vec<PlaceOrderLineRequest> = Vec::new();
        for item in &cmd.items {
            if let Some(existing) = consolidated
                .iter_mut()
                .find(|x| x.product_id == item.product_id)
            {
                existing.quantity += item.quantity;
            } else {
                consolidated.push(PlaceOrderLineRequest {
                    product_id: item.product_id,
                    quantity: item.quantity,
                });
            }
        }

        let product_ids: Vec<Uuid> = consolidated.iter().map(|l| l.product_id).collect();
        let active_products = self
            .catalog_public_api
            .get_active_products_by_ids(&product_ids)
            .await?;

        let mut snapshots = Vec::with_capacity(consolidated.len());
        let mut order_currency: Option<String> = None;

        for requested in &consolidated {
            let Some(product) = active_products.get(&requested.product_id) else {
                return Err(OrderErrors::product_unavailable(requested.product_id));
            };
            match &order_currency {
                None => order_currency = Some(product.currency.clone()),
                Some(curr) => {
                    if !curr.eq_ignore_ascii_case(&product.currency) {
                        return Err(OrderErrors::mixed_currencies());
                    }
                }
            }
            snapshots.push(OrderLineSnapshot {
                product_id: product.product_id,
                sku: product.sku.clone(),
                product_name: product.name.clone(),
                quantity: requested.quantity,
                unit_price: product.unit_price,
            });
        }

        let mut order = Order::create(
            customer.id,
            &customer.full_name(),
            cmd.recipient_name.as_deref(),
            &customer.email,
            &cmd.shipping_street,
            &cmd.shipping_city,
            &cmd.shipping_country,
            &cmd.shipping_postal_code,
            order_currency.as_deref().unwrap_or("USD"),
            snapshots,
            utc_now,
        )?;

        let events = order.take_domain_events();
        self.repo
            .insert_order(new_customer_to_insert.as_ref(), &order, &events)
            .await?;
        Ok(order.id)
    }

    pub async fn cancel_order(&self, order_id: Uuid, reason: &str) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(order_id, "OrderId");
        v.max_len(reason, 500, "Reason");
        v.finish()?;

        let Some(mut order) = self.repo.get_order_by_id(order_id).await? else {
            return Err(OrderErrors::not_found(order_id));
        };
        order.cancel(reason, self.clock.utc_now())?;
        let events = order.take_domain_events();
        self.repo.update_order(&order, &events).await
    }

    pub async fn confirm_order_stock(&self, order_id: Uuid) -> OrbitResult<()> {
        let Some(mut order) = self.repo.get_order_by_id(order_id).await? else {
            return Ok(());
        };
        order.confirm_stock(self.clock.utc_now());
        let events = order.take_domain_events();
        self.repo.update_order(&order, &events).await
    }

    pub async fn reject_order_stock(&self, order_id: Uuid, reason: &str) -> OrbitResult<()> {
        let Some(mut order) = self.repo.get_order_by_id(order_id).await? else {
            return Ok(());
        };
        order.reject_no_stock(reason, self.clock.utc_now());
        let events = order.take_domain_events();
        self.repo.update_order(&order, &events).await
    }

    pub async fn mark_order_shipped(
        &self,
        order_id: Uuid,
        carrier: &str,
        tracking_code: &str,
    ) -> OrbitResult<()> {
        let Some(mut order) = self.repo.get_order_by_id(order_id).await? else {
            return Ok(());
        };
        order.mark_shipped(carrier, tracking_code, self.clock.utc_now());
        let events = order.take_domain_events();
        self.repo.update_order(&order, &events).await
    }

    pub async fn mark_order_delivered(&self, order_id: Uuid) -> OrbitResult<()> {
        let Some(mut order) = self.repo.get_order_by_id(order_id).await? else {
            return Ok(());
        };
        order.mark_delivered(self.clock.utc_now());
        let events = order.take_domain_events();
        self.repo.update_order(&order, &events).await
    }

    pub async fn get_order_by_id(&self, order_id: Uuid) -> OrbitResult<OrderResponse> {
        self.read_repo
            .get_order_by_id(order_id)
            .await?
            .ok_or_else(|| OrderErrors::not_found(order_id))
    }

    pub async fn get_orders(&self, query: GetOrdersQuery) -> OrbitResult<PagedList<OrderResponse>> {
        let page = query.page.max(1);
        let page_size = query.page_size.clamp(1, 100);
        let status = query
            .status
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty());
        self.read_repo
            .get_orders(query.customer_id, status, page, page_size)
            .await
    }

    pub async fn get_overview(&self) -> OrbitResult<OrdersOverviewResponse> {
        self.read_repo.get_overview().await
    }

    // Domain Event Handlers (Outbox -> EventBus)
    pub async fn on_order_placed_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderPlacedDomainEvent,
    ) -> OrbitResult<()> {
        let items = ev
            .items
            .into_iter()
            .map(|i| OrderLineItemContract {
                product_id: i.product_id,
                sku: i.sku,
                product_name: i.product_name,
                quantity: i.quantity,
                unit_price: i.unit_price,
            })
            .collect();
        publish_integration_event(
            self.event_bus.as_ref(),
            &OrderPlacedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                order_id: ev.order_id,
                order_number: ev.order_number,
                customer_id: ev.customer_id,
                customer_name: ev.customer_name,
                customer_email: ev.customer_email,
                shipping_street: ev.shipping_street,
                shipping_city: ev.shipping_city,
                shipping_country: ev.shipping_country,
                shipping_postal_code: ev.shipping_postal_code,
                items,
            },
        )
        .await
    }

    pub async fn on_order_cancelled_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderCancelledDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            self.event_bus.as_ref(),
            &OrderCancelledIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                order_id: ev.order_id,
                order_number: ev.order_number,
                reason: ev.reason,
            },
        )
        .await
    }

    // Inbound Integration Event Handlers
    pub async fn handle_user_registered(
        &self,
        ev: UserRegisteredIntegrationEvent,
    ) -> OrbitResult<()> {
        self.upsert_customer(ev.user_id, &ev.email, &ev.first_name, &ev.last_name)
            .await
    }

    pub async fn handle_user_profile_updated(
        &self,
        ev: UserProfileUpdatedIntegrationEvent,
    ) -> OrbitResult<()> {
        if let Some(mut existing) = self.repo.get_customer_by_id(ev.user_id).await? {
            existing.update_name(&ev.first_name, &ev.last_name);
            self.repo.update_customer(&existing).await?;
        }
        Ok(())
    }

    pub async fn handle_order_stock_reserved(
        &self,
        ev: OrderStockReservedIntegrationEvent,
    ) -> OrbitResult<()> {
        self.confirm_order_stock(ev.order_id).await
    }

    pub async fn handle_order_stock_rejected(
        &self,
        ev: OrderStockRejectedIntegrationEvent,
    ) -> OrbitResult<()> {
        self.reject_order_stock(ev.order_id, &ev.reason).await
    }

    pub async fn handle_shipment_dispatched(
        &self,
        ev: ShipmentDispatchedIntegrationEvent,
    ) -> OrbitResult<()> {
        self.mark_order_shipped(ev.order_id, &ev.carrier, &ev.tracking_code)
            .await
    }

    pub async fn handle_shipment_delivered(
        &self,
        ev: ShipmentDeliveredIntegrationEvent,
    ) -> OrbitResult<()> {
        self.mark_order_delivered(ev.order_id).await
    }
}
