use chrono::{DateTime, Utc};
use orbit_common_domain::{AppError, DomainEventEnvelope, OrbitResult};
use rust_decimal::Decimal;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum OrderStatus {
    PendingStock,
    Confirmed,
    Shipped,
    Delivered,
    StockRejected,
    Cancelled,
}

impl OrderStatus {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::PendingStock => "PendingStock",
            Self::Confirmed => "Confirmed",
            Self::Shipped => "Shipped",
            Self::Delivered => "Delivered",
            Self::StockRejected => "StockRejected",
            Self::Cancelled => "Cancelled",
        }
    }

    pub fn parse(raw: &str) -> Self {
        match raw {
            "Confirmed" => Self::Confirmed,
            "Shipped" => Self::Shipped,
            "Delivered" => Self::Delivered,
            "StockRejected" => Self::StockRejected,
            "Cancelled" => Self::Cancelled,
            _ => Self::PendingStock,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderLineSnapshot {
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity: i32,
    #[serde(with = "rust_decimal::serde::float")]
    pub unit_price: Decimal,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderPlacedDomainEvent {
    pub order_id: Uuid,
    pub order_number: String,
    pub customer_id: Uuid,
    pub customer_name: String,
    pub customer_email: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub items: Vec<OrderLineSnapshot>,
}

impl OrderPlacedDomainEvent {
    pub const EVENT_TYPE: &'static str = "OrderPlacedDomainEvent";
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderCancelledDomainEvent {
    pub order_id: Uuid,
    pub order_number: String,
    pub reason: String,
}

impl OrderCancelledDomainEvent {
    pub const EVENT_TYPE: &'static str = "OrderCancelledDomainEvent";
}

pub struct OrderErrors;

impl OrderErrors {
    pub fn not_found(order_id: Uuid) -> AppError {
        AppError::not_found("Orders.NotFound", format!("Order '{order_id}' was not found."))
    }

    pub fn customer_not_found(customer_id: Uuid) -> AppError {
        AppError::not_found(
            "Orders.CustomerNotFound",
            format!("Customer '{customer_id}' has not been registered in Orders."),
        )
    }

    pub fn product_unavailable(product_id: Uuid) -> AppError {
        AppError::problem(
            "Orders.ProductUnavailable",
            format!("Product '{product_id}' is not active in the catalog."),
        )
    }

    pub fn empty_order() -> AppError {
        AppError::problem(
            "Orders.EmptyItems",
            "An order must contain at least one line item.",
        )
    }

    pub fn mixed_currencies() -> AppError {
        AppError::problem(
            "Orders.MixedCurrencies",
            "All items in an order must share the same currency.",
        )
    }

    pub fn cannot_cancel(status: OrderStatus) -> AppError {
        AppError::conflict(
            "Orders.CannotCancel",
            format!("Order in status '{}' cannot be cancelled.", status.as_str()),
        )
    }
}

#[derive(Debug, Clone)]
pub struct Customer {
    pub id: Uuid,
    pub email: String,
    pub first_name: String,
    pub last_name: String,
    pub created_at_utc: DateTime<Utc>,
}

impl Customer {
    pub fn create(
        id: Uuid,
        email: &str,
        first_name: &str,
        last_name: &str,
        created_at_utc: DateTime<Utc>,
    ) -> Self {
        Self {
            id,
            email: email.trim().to_ascii_lowercase(),
            first_name: first_name.trim().to_string(),
            last_name: last_name.trim().to_string(),
            created_at_utc,
        }
    }

    pub fn full_name(&self) -> String {
        format!("{} {}", self.first_name, self.last_name)
            .trim()
            .to_string()
    }

    pub fn update_name(&mut self, first_name: &str, last_name: &str) {
        self.first_name = first_name.trim().to_string();
        self.last_name = last_name.trim().to_string();
    }
}

#[derive(Debug, Clone)]
pub struct OrderItem {
    pub id: Uuid,
    pub order_id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity: i32,
    pub unit_price: Decimal,
    pub line_total: Decimal,
}

#[derive(Debug, Clone)]
pub struct Order {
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
    pub total_amount: Decimal,
    pub status: OrderStatus,
    pub carrier: Option<String>,
    pub tracking_code: Option<String>,
    pub rejection_reason: Option<String>,
    pub cancellation_reason: Option<String>,
    pub created_at_utc: DateTime<Utc>,
    pub updated_at_utc: DateTime<Utc>,
    pub items: Vec<OrderItem>,
    domain_events: Vec<DomainEventEnvelope>,
}

impl Order {
    #[allow(clippy::too_many_arguments)]
    pub fn create(
        customer_id: Uuid,
        customer_name: &str,
        recipient_name_override: Option<&str>,
        customer_email: &str,
        shipping_street: &str,
        shipping_city: &str,
        shipping_country: &str,
        shipping_postal_code: &str,
        currency: &str,
        line_snapshots: Vec<OrderLineSnapshot>,
        utc_now: DateTime<Utc>,
    ) -> OrbitResult<Self> {
        if line_snapshots.is_empty() {
            return Err(OrderErrors::empty_order());
        }

        let order_id = Uuid::new_v4();
        let simple_hex = order_id.simple().to_string().to_ascii_uppercase();
        let short_token = &simple_hex[..8];
        let order_number = format!("ORB-{}-{short_token}", utc_now.format("%Y%m%d"));

        let mut items = Vec::with_capacity(line_snapshots.len());
        let mut total = Decimal::ZERO;
        for line in &line_snapshots {
            let line_total = (line.unit_price * Decimal::from(line.quantity)).round_dp(2);
            total += line_total;
            items.push(OrderItem {
                id: Uuid::new_v4(),
                order_id,
                product_id: line.product_id,
                sku: line.sku.clone(),
                product_name: line.product_name.clone(),
                quantity: line.quantity,
                unit_price: line.unit_price,
                line_total,
            });
        }

        let clean_customer_name = customer_name.trim().to_string();
        let event_recipient = recipient_name_override
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| clean_customer_name.clone());

        let clean_email = customer_email.trim().to_ascii_lowercase();
        let clean_street = shipping_street.trim().to_string();
        let clean_city = shipping_city.trim().to_string();
        let clean_country = shipping_country.trim().to_string();
        let clean_postal = shipping_postal_code.trim().to_string();

        let ev = DomainEventEnvelope::new(
            OrderPlacedDomainEvent::EVENT_TYPE,
            utc_now,
            &OrderPlacedDomainEvent {
                order_id,
                order_number: order_number.clone(),
                customer_id,
                customer_name: event_recipient,
                customer_email: clean_email.clone(),
                shipping_street: clean_street.clone(),
                shipping_city: clean_city.clone(),
                shipping_country: clean_country.clone(),
                shipping_postal_code: clean_postal.clone(),
                items: line_snapshots,
            },
        );

        Ok(Self {
            id: order_id,
            order_number,
            customer_id,
            customer_name: clean_customer_name,
            customer_email: clean_email,
            shipping_street: clean_street,
            shipping_city: clean_city,
            shipping_country: clean_country,
            shipping_postal_code: clean_postal,
            currency: currency.trim().to_ascii_uppercase(),
            total_amount: total.round_dp(2),
            status: OrderStatus::PendingStock,
            carrier: None,
            tracking_code: None,
            rejection_reason: None,
            cancellation_reason: None,
            created_at_utc: utc_now,
            updated_at_utc: utc_now,
            items,
            domain_events: vec![ev],
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn rehydrate(
        id: Uuid,
        order_number: String,
        customer_id: Uuid,
        customer_name: String,
        customer_email: String,
        shipping_street: String,
        shipping_city: String,
        shipping_country: String,
        shipping_postal_code: String,
        currency: String,
        total_amount: Decimal,
        status: OrderStatus,
        carrier: Option<String>,
        tracking_code: Option<String>,
        rejection_reason: Option<String>,
        cancellation_reason: Option<String>,
        created_at_utc: DateTime<Utc>,
        updated_at_utc: DateTime<Utc>,
        items: Vec<OrderItem>,
    ) -> Self {
        Self {
            id,
            order_number,
            customer_id,
            customer_name,
            customer_email,
            shipping_street,
            shipping_city,
            shipping_country,
            shipping_postal_code,
            currency,
            total_amount,
            status,
            carrier,
            tracking_code,
            rejection_reason,
            cancellation_reason,
            created_at_utc,
            updated_at_utc,
            items,
            domain_events: Vec::new(),
        }
    }

    pub fn confirm_stock(&mut self, utc_now: DateTime<Utc>) {
        if self.status != OrderStatus::PendingStock {
            return;
        }
        self.status = OrderStatus::Confirmed;
        self.updated_at_utc = utc_now;
    }

    pub fn reject_no_stock(&mut self, reason: &str, utc_now: DateTime<Utc>) {
        if self.status != OrderStatus::PendingStock {
            return;
        }
        self.status = OrderStatus::StockRejected;
        self.rejection_reason = Some(reason.to_string());
        self.updated_at_utc = utc_now;
    }

    pub fn cancel(&mut self, reason: &str, utc_now: DateTime<Utc>) -> OrbitResult<()> {
        if !matches!(
            self.status,
            OrderStatus::PendingStock | OrderStatus::Confirmed
        ) {
            return Err(OrderErrors::cannot_cancel(self.status));
        }
        let clean_reason = if reason.trim().is_empty() {
            "Customer requested cancellation".to_string()
        } else {
            reason.trim().to_string()
        };
        self.status = OrderStatus::Cancelled;
        self.cancellation_reason = Some(clean_reason.clone());
        self.updated_at_utc = utc_now;
        self.domain_events.push(DomainEventEnvelope::new(
            OrderCancelledDomainEvent::EVENT_TYPE,
            utc_now,
            &OrderCancelledDomainEvent {
                order_id: self.id,
                order_number: self.order_number.clone(),
                reason: clean_reason,
            },
        ));
        Ok(())
    }

    pub fn mark_shipped(&mut self, carrier: &str, tracking_code: &str, utc_now: DateTime<Utc>) {
        if matches!(
            self.status,
            OrderStatus::Cancelled | OrderStatus::StockRejected | OrderStatus::Delivered
        ) {
            return;
        }
        self.status = OrderStatus::Shipped;
        self.carrier = Some(carrier.to_string());
        self.tracking_code = Some(tracking_code.to_string());
        self.updated_at_utc = utc_now;
    }

    pub fn mark_delivered(&mut self, utc_now: DateTime<Utc>) {
        if !matches!(self.status, OrderStatus::Shipped | OrderStatus::Confirmed) {
            return;
        }
        self.status = OrderStatus::Delivered;
        self.updated_at_utc = utc_now;
    }

    pub fn take_domain_events(&mut self) -> Vec<DomainEventEnvelope> {
        std::mem::take(&mut self.domain_events)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn order_state_machine_enforces_cancellation_and_fulfillment_transitions() {
        let now = Utc::now();
        let mut order = Order::create(
            Uuid::new_v4(),
            "Liam O'Connor",
            None,
            "buyer@orbit.io",
            "742 Evergreen Terrace",
            "Austin",
            "USA",
            "78701",
            "USD",
            vec![OrderLineSnapshot {
                product_id: Uuid::new_v4(),
                sku: "SW-TOR-400G".into(),
                product_name: "Switch".into(),
                quantity: 2,
                unit_price: Decimal::new(610000, 2),
            }],
            now,
        )
        .expect("order created");

        assert_eq!(order.total_amount, Decimal::new(1220000, 2));
        assert!(order.order_number.starts_with("ORB-"));
        assert_eq!(order.take_domain_events().len(), 1);

        order.confirm_stock(now);
        assert_eq!(order.status, OrderStatus::Confirmed);

        order.mark_shipped("FedEx", "TRK-123", now);
        assert_eq!(order.status, OrderStatus::Shipped);
        assert!(order.cancel("too late", now).is_err());

        order.mark_delivered(now);
        assert_eq!(order.status, OrderStatus::Delivered);
    }

    #[test]
    fn order_and_customer_edge_cases_cover_all_branches() {
        let now = Utc::now();
        for (st, raw) in [
            (OrderStatus::PendingStock, "PendingStock"),
            (OrderStatus::Confirmed, "Confirmed"),
            (OrderStatus::Shipped, "Shipped"),
            (OrderStatus::Delivered, "Delivered"),
            (OrderStatus::StockRejected, "StockRejected"),
            (OrderStatus::Cancelled, "Cancelled"),
        ] {
            assert_eq!(st.as_str(), raw);
            assert_eq!(OrderStatus::parse(raw), st);
        }

        let mut customer = Customer::create(Uuid::new_v4(), " A@B.IO ", " Ada ", " Lovelace ", now);
        assert_eq!(customer.email, "a@b.io");
        assert_eq!(customer.full_name(), "Ada Lovelace");
        customer.update_name("Grace", "Hopper");
        assert_eq!(customer.full_name(), "Grace Hopper");

        // Empty order error
        assert!(Order::create(
            customer.id,
            "Grace Hopper",
            Some("Dock B"),
            &customer.email,
            "1 Main",
            "NYC",
            "US",
            "10001",
            "usd",
            vec![],
            now
        )
        .is_err());

        let mut o = Order::create(
            customer.id,
            "Grace Hopper",
            Some("Dock B"),
            &customer.email,
            "1 Main",
            "NYC",
            "US",
            "10001",
            "usd",
            vec![OrderLineSnapshot {
                product_id: Uuid::new_v4(),
                sku: "SKU-1".into(),
                product_name: "Item".into(),
                quantity: 1,
                unit_price: Decimal::new(5000, 2),
            }],
            now,
        )
        .expect("order");
        let _ = o.take_domain_events();
        // mark_delivered on PendingStock is noop
        o.mark_delivered(now);
        assert_eq!(o.status, OrderStatus::PendingStock);

        // cancel with empty reason uses default
        o.cancel("  ", now).expect("cancelled");
        assert_eq!(
            o.cancellation_reason.as_deref(),
            Some("Customer requested cancellation")
        );
        assert_eq!(o.take_domain_events().len(), 1);
        // Noops on cancelled order
        o.confirm_stock(now);
        o.reject_no_stock("ignored", now);
        o.mark_shipped("UPS", "TRK", now);
        assert_eq!(o.status, OrderStatus::Cancelled);

        let mut rejected = Order::rehydrate(
            Uuid::new_v4(),
            "ORB-20261203-11111111".into(),
            customer.id,
            "Grace".into(),
            "a@b.io".into(),
            "1".into(),
            "NYC".into(),
            "US".into(),
            "10001".into(),
            "USD".into(),
            Decimal::new(5000, 2),
            OrderStatus::PendingStock,
            None,
            None,
            None,
            None,
            now,
            now,
            vec![],
        );
        rejected.reject_no_stock("Out of stock", now);
        assert_eq!(rejected.status, OrderStatus::StockRejected);
        assert_eq!(rejected.rejection_reason.as_deref(), Some("Out of stock"));

        let _ = OrderErrors::not_found(o.id);
        let _ = OrderErrors::customer_not_found(customer.id);
        let _ = OrderErrors::product_unavailable(Uuid::new_v4());
        let _ = OrderErrors::mixed_currencies();
    }
}
