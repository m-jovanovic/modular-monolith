use chrono::{DateTime, Utc};
use modular_monolith_common::domain::AppError;
use modular_monolith_common::domain::AppResult;
use uuid::Uuid;

#[derive(Debug)]
pub struct PurchaseOrder {
    pub id: Uuid,
    pub product_id: Uuid,
    pub supplier: String,
    pub ordered_quantity: i32,
    pub received_quantity: i32,
    pub status: String,
    pub created_at_utc: DateTime<Utc>,
    pub updated_at_utc: DateTime<Utc>,
}

pub struct PurchaseReceipt {
    pub reference: String,
    pub quantity: i32,
}

fn validate_quantity(quantity: i32) -> AppResult<()> {
    if !(1..=1_000_000).contains(&quantity) {
        return Err(AppError::single_validation(
            "Quantity.Invalid",
            "Quantity must be between 1 and 1,000,000.",
        ));
    }
    Ok(())
}

impl PurchaseReceipt {
    pub fn new(reference: &str, quantity: i32) -> AppResult<Self> {
        let reference = reference.trim();
        if !(1..=100).contains(&reference.chars().count()) {
            return Err(AppError::single_validation(
                "ReceiptReference.Invalid",
                "Receipt reference must have between 1 and 100 characters.",
            ));
        }
        validate_quantity(quantity)?;
        Ok(Self {
            reference: reference.to_owned(),
            quantity,
        })
    }
}

impl PurchaseOrder {
    pub fn open(
        product_id: Uuid,
        supplier: &str,
        quantity: i32,
        now: DateTime<Utc>,
    ) -> AppResult<Self> {
        let supplier = supplier.trim();
        if product_id.is_nil() {
            return Err(AppError::single_validation(
                "ProductId.Invalid",
                "A product is required.",
            ));
        }
        if !(1..=120).contains(&supplier.chars().count()) {
            return Err(AppError::single_validation(
                "Supplier.Invalid",
                "Supplier must have between 1 and 120 characters.",
            ));
        }
        validate_quantity(quantity)?;
        Ok(Self {
            id: Uuid::new_v4(),
            product_id,
            supplier: supplier.to_owned(),
            ordered_quantity: quantity,
            received_quantity: 0,
            status: "Open".into(),
            created_at_utc: now,
            updated_at_utc: now,
        })
    }

    pub fn receive(&mut self, receipt: &PurchaseReceipt, now: DateTime<Utc>) -> AppResult<()> {
        if !matches!(self.status.as_str(), "Open" | "PartiallyReceived") {
            return Err(Self::closed());
        }
        if receipt.quantity > self.ordered_quantity - self.received_quantity {
            return Err(AppError::conflict(
                "Inventory.OverReceipt",
                "Quantity exceeds the remaining purchase order balance.",
            ));
        }
        self.received_quantity += receipt.quantity;
        self.status = if self.ordered_quantity == self.received_quantity {
            "Received"
        } else {
            "PartiallyReceived"
        }
        .into();
        self.updated_at_utc = now;
        Ok(())
    }

    pub fn cancel(&mut self, now: DateTime<Utc>) -> AppResult<()> {
        if self.status == "Received" {
            return Err(Self::closed());
        }
        if self.status != "Cancelled" {
            self.status = "Cancelled".into();
            self.updated_at_utc = now;
        }
        Ok(())
    }

    fn closed() -> AppError {
        AppError::conflict(
            "Inventory.PurchaseOrderClosed",
            "This purchase order is closed.",
        )
    }

    pub fn ensure_active_stock(discontinued: bool) -> AppResult<()> {
        if discontinued {
            return Err(AppError::conflict(
                "Inventory.DiscontinuedProduct",
                "Cannot order or receive a discontinued product.",
            ));
        }
        Ok(())
    }
}
