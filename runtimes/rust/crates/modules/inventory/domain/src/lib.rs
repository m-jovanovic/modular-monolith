use chrono::{DateTime, Utc};
use orbit_common_domain::{AppError, DomainEventEnvelope, OrbitResult};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum StockMovementType {
    InitialStock,
    Restock,
    Adjustment,
    Reserved,
    Released,
    Dispatched,
}

impl StockMovementType {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::InitialStock => "InitialStock",
            Self::Restock => "Restock",
            Self::Adjustment => "Adjustment",
            Self::Reserved => "Reserved",
            Self::Released => "Released",
            Self::Dispatched => "Dispatched",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ReservationStatus {
    Reserved,
    Committed,
    Released,
    Rejected,
}

impl ReservationStatus {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Reserved => "Reserved",
            Self::Committed => "Committed",
            Self::Released => "Released",
            Self::Rejected => "Rejected",
        }
    }

    pub fn parse(raw: &str) -> Self {
        match raw {
            "Committed" => Self::Committed,
            "Released" => Self::Released,
            "Rejected" => Self::Rejected,
            _ => Self::Reserved,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LowStockDetectedDomainEvent {
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub available_quantity: i32,
    pub reorder_threshold: i32,
}

impl LowStockDetectedDomainEvent {
    pub const EVENT_TYPE: &'static str = "LowStockDetectedDomainEvent";
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReservedLineSnapshot {
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity: i32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderStockReservedDomainEvent {
    pub order_id: Uuid,
    pub order_number: String,
    pub recipient_name: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub reserved_items: Vec<ReservedLineSnapshot>,
}

impl OrderStockReservedDomainEvent {
    pub const EVENT_TYPE: &'static str = "OrderStockReservedDomainEvent";
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderStockRejectedDomainEvent {
    pub order_id: Uuid,
    pub order_number: String,
    pub reason: String,
}

impl OrderStockRejectedDomainEvent {
    pub const EVENT_TYPE: &'static str = "OrderStockRejectedDomainEvent";
}

pub struct InventoryErrors;

impl InventoryErrors {
    pub fn stock_item_not_found(product_id: Uuid) -> AppError {
        AppError::not_found(
            "Inventory.StockItemNotFound",
            format!("Stock item for product '{product_id}' was not found."),
        )
    }

    pub fn invalid_quantity() -> AppError {
        AppError::problem("Inventory.InvalidQuantity", "Stock quantity must be positive.")
    }

    pub fn discontinued_restock_forbidden() -> AppError {
        AppError::problem(
            "Inventory.DiscontinuedProduct",
            "Cannot restock a discontinued product.",
        )
    }

    pub fn insufficient_stock(sku: &str, requested: i32, available: i32) -> AppError {
        AppError::conflict(
            "Inventory.InsufficientStock",
            format!(
                "Insufficient available stock for SKU '{sku}': requested {requested}, available {available}."
            ),
        )
    }

    pub fn negative_on_hand() -> AppError {
        AppError::problem(
            "Inventory.NegativeOnHand",
            "Stock adjustment cannot reduce available stock below zero.",
        )
    }
}

#[derive(Debug, Clone)]
pub struct StockMovement {
    pub id: Uuid,
    pub stock_item_id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub movement_type: StockMovementType,
    pub quantity_delta: i32,
    pub reference: String,
    pub occurred_at_utc: DateTime<Utc>,
}

impl StockMovement {
    pub fn create(
        stock_item_id: Uuid,
        product_id: Uuid,
        sku: &str,
        movement_type: StockMovementType,
        quantity_delta: i32,
        reference: String,
        occurred_at_utc: DateTime<Utc>,
    ) -> Self {
        Self {
            id: Uuid::new_v4(),
            stock_item_id,
            product_id,
            sku: sku.to_string(),
            movement_type,
            quantity_delta,
            reference,
            occurred_at_utc,
        }
    }
}

#[derive(Debug, Clone)]
pub struct StockItem {
    pub id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity_on_hand: i32,
    pub quantity_reserved: i32,
    pub reorder_threshold: i32,
    pub is_discontinued: bool,
    pub updated_at_utc: DateTime<Utc>,
    domain_events: Vec<DomainEventEnvelope>,
}

impl StockItem {
    pub fn available_quantity(&self) -> i32 {
        self.quantity_on_hand - self.quantity_reserved
    }

    pub fn provision(
        product_id: Uuid,
        sku: &str,
        product_name: &str,
        initial_quantity: i32,
        reorder_threshold: i32,
        utc_now: DateTime<Utc>,
    ) -> (Self, Option<StockMovement>) {
        let safe_initial = initial_quantity.max(0);
        let id = Uuid::new_v4();
        let clean_sku = sku.trim().to_ascii_uppercase();
        let item = Self {
            id,
            product_id,
            sku: clean_sku.clone(),
            product_name: product_name.trim().to_string(),
            quantity_on_hand: safe_initial,
            quantity_reserved: 0,
            reorder_threshold: reorder_threshold.max(0),
            is_discontinued: false,
            updated_at_utc: utc_now,
            domain_events: Vec::new(),
        };
        let movement = if safe_initial > 0 {
            Some(StockMovement::create(
                id,
                product_id,
                &clean_sku,
                StockMovementType::InitialStock,
                safe_initial,
                "Catalog publish provisioning".to_string(),
                utc_now,
            ))
        } else {
            None
        };
        (item, movement)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn rehydrate(
        id: Uuid,
        product_id: Uuid,
        sku: String,
        product_name: String,
        quantity_on_hand: i32,
        quantity_reserved: i32,
        reorder_threshold: i32,
        is_discontinued: bool,
        updated_at_utc: DateTime<Utc>,
    ) -> Self {
        Self {
            id,
            product_id,
            sku,
            product_name,
            quantity_on_hand,
            quantity_reserved,
            reorder_threshold,
            is_discontinued,
            updated_at_utc,
            domain_events: Vec::new(),
        }
    }

    pub fn restock(
        &mut self,
        quantity: i32,
        reference: &str,
        utc_now: DateTime<Utc>,
    ) -> OrbitResult<StockMovement> {
        if self.is_discontinued {
            return Err(InventoryErrors::discontinued_restock_forbidden());
        }
        if quantity <= 0 {
            return Err(InventoryErrors::invalid_quantity());
        }
        self.quantity_on_hand += quantity;
        self.updated_at_utc = utc_now;
        let clean_ref = if reference.trim().is_empty() {
            "Manual warehouse restock".to_string()
        } else {
            reference.trim().to_string()
        };
        Ok(StockMovement::create(
            self.id,
            self.product_id,
            &self.sku,
            StockMovementType::Restock,
            quantity,
            clean_ref,
            utc_now,
        ))
    }

    pub fn adjust(
        &mut self,
        quantity_delta: i32,
        new_reorder_threshold: Option<i32>,
        reason: &str,
        utc_now: DateTime<Utc>,
    ) -> OrbitResult<StockMovement> {
        let projected_on_hand = self.quantity_on_hand + quantity_delta;
        if projected_on_hand < self.quantity_reserved {
            return Err(InventoryErrors::negative_on_hand());
        }
        self.quantity_on_hand = projected_on_hand;
        if let Some(th) = new_reorder_threshold {
            self.reorder_threshold = th.max(0);
        }
        self.updated_at_utc = utc_now;
        self.check_low_stock_threshold(utc_now);

        let clean_reason = if reason.trim().is_empty() {
            "Inventory cycle count adjustment".to_string()
        } else {
            reason.trim().to_string()
        };
        Ok(StockMovement::create(
            self.id,
            self.product_id,
            &self.sku,
            StockMovementType::Adjustment,
            quantity_delta,
            clean_reason,
            utc_now,
        ))
    }

    pub fn reserve(
        &mut self,
        quantity: i32,
        order_number: &str,
        utc_now: DateTime<Utc>,
    ) -> OrbitResult<StockMovement> {
        if quantity <= 0 {
            return Err(InventoryErrors::invalid_quantity());
        }
        if self.available_quantity() < quantity {
            return Err(InventoryErrors::insufficient_stock(
                &self.sku,
                quantity,
                self.available_quantity(),
            ));
        }
        self.quantity_reserved += quantity;
        self.updated_at_utc = utc_now;
        self.check_low_stock_threshold(utc_now);

        Ok(StockMovement::create(
            self.id,
            self.product_id,
            &self.sku,
            StockMovementType::Reserved,
            -quantity,
            format!("Reserved for order {order_number}"),
            utc_now,
        ))
    }

    pub fn release_reservation(
        &mut self,
        quantity: i32,
        order_number: &str,
        utc_now: DateTime<Utc>,
    ) -> StockMovement {
        let released = self.quantity_reserved.min(quantity.max(0));
        self.quantity_reserved -= released;
        self.updated_at_utc = utc_now;
        StockMovement::create(
            self.id,
            self.product_id,
            &self.sku,
            StockMovementType::Released,
            released,
            format!("Released from cancelled order {order_number}"),
            utc_now,
        )
    }

    pub fn commit_dispatch(
        &mut self,
        quantity: i32,
        shipment_number: &str,
        utc_now: DateTime<Utc>,
    ) -> StockMovement {
        let committed = self.quantity_reserved.min(quantity.max(0));
        self.quantity_reserved -= committed;
        self.quantity_on_hand = (self.quantity_on_hand - committed).max(0);
        self.updated_at_utc = utc_now;
        StockMovement::create(
            self.id,
            self.product_id,
            &self.sku,
            StockMovementType::Dispatched,
            -committed,
            format!("Dispatched in shipment {shipment_number}"),
            utc_now,
        )
    }

    pub fn mark_discontinued(&mut self, utc_now: DateTime<Utc>) {
        self.is_discontinued = true;
        self.updated_at_utc = utc_now;
    }

    fn check_low_stock_threshold(&mut self, utc_now: DateTime<Utc>) {
        if self.available_quantity() <= self.reorder_threshold && !self.is_discontinued {
            self.domain_events.push(DomainEventEnvelope::new(
                LowStockDetectedDomainEvent::EVENT_TYPE,
                utc_now,
                &LowStockDetectedDomainEvent {
                    product_id: self.product_id,
                    sku: self.sku.clone(),
                    product_name: self.product_name.clone(),
                    available_quantity: self.available_quantity(),
                    reorder_threshold: self.reorder_threshold,
                },
            ));
        }
    }

    pub fn take_domain_events(&mut self) -> Vec<DomainEventEnvelope> {
        std::mem::take(&mut self.domain_events)
    }
}

#[derive(Debug, Clone)]
pub struct StockReservationLine {
    pub id: Uuid,
    pub stock_reservation_id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity: i32,
}

#[derive(Debug, Clone)]
pub struct StockReservation {
    pub id: Uuid,
    pub order_id: Uuid,
    pub order_number: String,
    pub recipient_name: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub status: ReservationStatus,
    pub rejection_reason: Option<String>,
    pub created_at_utc: DateTime<Utc>,
    pub updated_at_utc: DateTime<Utc>,
    pub lines: Vec<StockReservationLine>,
    domain_events: Vec<DomainEventEnvelope>,
}

impl StockReservation {
    #[allow(clippy::too_many_arguments)]
    pub fn create_reserved(
        order_id: Uuid,
        order_number: String,
        recipient_name: String,
        shipping_street: String,
        shipping_city: String,
        shipping_country: String,
        shipping_postal_code: String,
        items: Vec<ReservedLineSnapshot>,
        utc_now: DateTime<Utc>,
    ) -> Self {
        let id = Uuid::new_v4();
        let lines = items
            .iter()
            .map(|i| StockReservationLine {
                id: Uuid::new_v4(),
                stock_reservation_id: id,
                product_id: i.product_id,
                sku: i.sku.clone(),
                product_name: i.product_name.clone(),
                quantity: i.quantity,
            })
            .collect();

        let ev = DomainEventEnvelope::new(
            OrderStockReservedDomainEvent::EVENT_TYPE,
            utc_now,
            &OrderStockReservedDomainEvent {
                order_id,
                order_number: order_number.clone(),
                recipient_name: recipient_name.clone(),
                shipping_street: shipping_street.clone(),
                shipping_city: shipping_city.clone(),
                shipping_country: shipping_country.clone(),
                shipping_postal_code: shipping_postal_code.clone(),
                reserved_items: items,
            },
        );

        Self {
            id,
            order_id,
            order_number,
            recipient_name,
            shipping_street,
            shipping_city,
            shipping_country,
            shipping_postal_code,
            status: ReservationStatus::Reserved,
            rejection_reason: None,
            created_at_utc: utc_now,
            updated_at_utc: utc_now,
            lines,
            domain_events: vec![ev],
        }
    }

    pub fn create_rejected(
        order_id: Uuid,
        order_number: String,
        recipient_name: String,
        reason: String,
        utc_now: DateTime<Utc>,
    ) -> Self {
        let ev = DomainEventEnvelope::new(
            OrderStockRejectedDomainEvent::EVENT_TYPE,
            utc_now,
            &OrderStockRejectedDomainEvent {
                order_id,
                order_number: order_number.clone(),
                reason: reason.clone(),
            },
        );
        Self {
            id: Uuid::new_v4(),
            order_id,
            order_number,
            recipient_name,
            shipping_street: String::new(),
            shipping_city: String::new(),
            shipping_country: String::new(),
            shipping_postal_code: String::new(),
            status: ReservationStatus::Rejected,
            rejection_reason: Some(reason),
            created_at_utc: utc_now,
            updated_at_utc: utc_now,
            lines: Vec::new(),
            domain_events: vec![ev],
        }
    }

    #[allow(clippy::too_many_arguments)]
    pub fn rehydrate(
        id: Uuid,
        order_id: Uuid,
        order_number: String,
        recipient_name: String,
        shipping_street: String,
        shipping_city: String,
        shipping_country: String,
        shipping_postal_code: String,
        status: ReservationStatus,
        rejection_reason: Option<String>,
        created_at_utc: DateTime<Utc>,
        updated_at_utc: DateTime<Utc>,
        lines: Vec<StockReservationLine>,
    ) -> Self {
        Self {
            id,
            order_id,
            order_number,
            recipient_name,
            shipping_street,
            shipping_city,
            shipping_country,
            shipping_postal_code,
            status,
            rejection_reason,
            created_at_utc,
            updated_at_utc,
            lines,
            domain_events: Vec::new(),
        }
    }

    pub fn mark_released(&mut self, utc_now: DateTime<Utc>) -> bool {
        if self.status != ReservationStatus::Reserved {
            return false;
        }
        self.status = ReservationStatus::Released;
        self.updated_at_utc = utc_now;
        true
    }

    pub fn mark_committed(&mut self, utc_now: DateTime<Utc>) -> bool {
        if self.status != ReservationStatus::Reserved {
            return false;
        }
        self.status = ReservationStatus::Committed;
        self.updated_at_utc = utc_now;
        true
    }

    pub fn take_domain_events(&mut self) -> Vec<DomainEventEnvelope> {
        std::mem::take(&mut self.domain_events)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stock_item_reserve_release_and_commit_enforce_available_bounds() {
        let now = Utc::now();
        let (mut item, init_mov) =
            StockItem::provision(Uuid::new_v4(), "GPU-H200", "Tensor GPU", 5, 2, now);
        assert!(init_mov.is_some());
        assert_eq!(item.available_quantity(), 5);

        item.reserve(3, "ORB-1", now).expect("reserved 3");
        assert_eq!(item.quantity_reserved, 3);
        assert_eq!(item.available_quantity(), 2);
        // Low stock threshold reached (2 <= 2)
        assert_eq!(item.take_domain_events().len(), 1);

        assert!(item.reserve(3, "ORB-2", now).is_err());

        item.commit_dispatch(2, "SHP-1", now);
        assert_eq!(item.quantity_on_hand, 3);
        assert_eq!(item.quantity_reserved, 1);

        item.release_reservation(1, "ORB-1", now);
        assert_eq!(item.quantity_reserved, 0);
        assert_eq!(item.available_quantity(), 3);
    }

    #[test]
    fn stock_item_adjust_restock_discontinue_and_reservation_cover_all_branches() {
        let now = Utc::now();
        for mt in [
            StockMovementType::InitialStock,
            StockMovementType::Restock,
            StockMovementType::Adjustment,
            StockMovementType::Reserved,
            StockMovementType::Released,
            StockMovementType::Dispatched,
        ] {
            assert!(!mt.as_str().is_empty());
        }
        for (st, raw) in [
            (ReservationStatus::Reserved, "Reserved"),
            (ReservationStatus::Committed, "Committed"),
            (ReservationStatus::Released, "Released"),
            (ReservationStatus::Rejected, "Rejected"),
        ] {
            assert_eq!(st.as_str(), raw);
            assert_eq!(ReservationStatus::parse(raw), st);
        }

        let product_id = Uuid::new_v4();
        let (mut item, no_mov) = StockItem::provision(product_id, "sku-zero", "Zero", 0, 2, now);
        assert!(no_mov.is_none());
        assert!(item.reserve(0, "ORB-0", now).is_err());
        assert!(item.restock(0, "", now).is_err());

        let m_default = item.restock(10, "  ", now).expect("restock default ref");
        assert_eq!(m_default.reference, "Manual warehouse restock");
        let m_custom = item.restock(5, "PO-99", now).expect("restock custom ref");
        assert_eq!(m_custom.reference, "PO-99");
        assert_eq!(item.quantity_on_hand, 15);

        assert!(item.adjust(-20, None, "shrinkage", now).is_err());
        let adj_def = item.adjust(-13, Some(3), "  ", now).expect("adjust default");
        assert_eq!(adj_def.reference, "Inventory cycle count adjustment");
        assert_eq!(item.reorder_threshold, 3);
        assert_eq!(item.take_domain_events().len(), 1);

        let adj_custom = item.adjust(5, None, "found box", now).expect("adjust custom");
        assert_eq!(adj_custom.reference, "found box");

        item.mark_discontinued(now);
        assert!(item.restock(1, "blocked", now).is_err());

        let rehydrated = StockItem::rehydrate(
            item.id,
            item.product_id,
            item.sku.clone(),
            item.product_name.clone(),
            5,
            1,
            2,
            false,
            now,
        );
        assert_eq!(rehydrated.available_quantity(), 4);

        let mut res = StockReservation::create_reserved(
            Uuid::new_v4(),
            "ORB-100".into(),
            "Buyer".into(),
            "Street".into(),
            "City".into(),
            "US".into(),
            "10001".into(),
            vec![ReservedLineSnapshot {
                product_id,
                sku: "SKU-ZERO".into(),
                product_name: "Zero".into(),
                quantity: 1,
            }],
            now,
        );
        assert_eq!(res.take_domain_events().len(), 1);
        assert!(res.mark_released(now));
        assert!(!res.mark_released(now));
        assert!(!res.mark_committed(now));

        let mut res2 = StockReservation::rehydrate(
            Uuid::new_v4(),
            Uuid::new_v4(),
            "ORB-101".into(),
            "Buyer".into(),
            "Street".into(),
            "City".into(),
            "US".into(),
            "10001".into(),
            ReservationStatus::Reserved,
            None,
            now,
            now,
            vec![],
        );
        assert!(res2.mark_committed(now));
        assert!(!res2.mark_committed(now));

        let mut rejected =
            StockReservation::create_rejected(Uuid::new_v4(), "ORB-102".into(), "Buyer".into(), "Out".into(), now);
        assert_eq!(rejected.status, ReservationStatus::Rejected);
        assert_eq!(rejected.take_domain_events().len(), 1);

        let _ = InventoryErrors::stock_item_not_found(product_id);
    }
}
