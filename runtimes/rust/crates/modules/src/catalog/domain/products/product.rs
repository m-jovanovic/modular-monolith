use chrono::{DateTime, Utc};
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::domain::DomainEventEnvelope;
use rust_decimal::Decimal;
use uuid::Uuid;

use crate::catalog::domain::CatalogErrors;

use super::{
    ProductDiscontinuedDomainEvent, ProductPriceUpdatedDomainEvent, ProductPublishedDomainEvent,
    ProductStatus,
};

/// The largest amount `catalog.products.unit_price` (`numeric(18,2)`) holds.
pub fn max_unit_price() -> Decimal {
    Decimal::new(999_999_999_999_999_999, 2)
}

/// Rounds a unit price to cents (banker's rounding) and checks it is positive and fits its column.
pub fn round_unit_price(unit_price: Decimal) -> AppResult<Decimal> {
    let rounded = unit_price.round_dp(2);
    if rounded <= Decimal::ZERO {
        return Err(CatalogErrors::non_positive_price());
    }
    if rounded > max_unit_price() {
        return Err(CatalogErrors::price_too_large());
    }
    Ok(rounded)
}

#[derive(Debug, Clone)]
pub struct Product {
    pub id: Uuid,
    pub category_id: Uuid,
    pub sku: String,
    pub name: String,
    pub description: String,
    pub unit_price: Decimal,
    pub currency: String,
    pub weight_grams: i32,
    pub status: ProductStatus,
    pub created_at_utc: DateTime<Utc>,
    pub updated_at_utc: DateTime<Utc>,
    domain_events: Vec<DomainEventEnvelope>,
}

impl Product {
    #[allow(clippy::too_many_arguments)]
    pub fn create_draft(
        category_id: Uuid,
        sku: &str,
        name: &str,
        description: &str,
        unit_price: Decimal,
        currency: &str,
        weight_grams: i32,
        created_at_utc: DateTime<Utc>,
    ) -> AppResult<Self> {
        let unit_price = round_unit_price(unit_price)?;
        let resolved_currency = if currency.trim().is_empty() {
            "USD".to_string()
        } else {
            currency.trim().to_ascii_uppercase()
        };
        Ok(Self {
            id: Uuid::now_v7(),
            category_id,
            sku: sku.trim().to_ascii_uppercase(),
            name: name.trim().to_string(),
            description: description.trim().to_string(),
            unit_price,
            currency: resolved_currency,
            weight_grams: weight_grams.max(1),
            status: ProductStatus::Draft,
            created_at_utc,
            updated_at_utc: created_at_utc,
            domain_events: Vec::new(),
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn rehydrate(
        id: Uuid,
        category_id: Uuid,
        sku: String,
        name: String,
        description: String,
        unit_price: Decimal,
        currency: String,
        weight_grams: i32,
        status: ProductStatus,
        created_at_utc: DateTime<Utc>,
        updated_at_utc: DateTime<Utc>,
    ) -> Self {
        Self {
            id,
            category_id,
            sku,
            name,
            description,
            unit_price,
            currency,
            weight_grams,
            status,
            created_at_utc,
            updated_at_utc,
            domain_events: Vec::new(),
        }
    }

    pub fn publish(&mut self, utc_now: DateTime<Utc>) -> AppResult<()> {
        if self.status == ProductStatus::Discontinued {
            return Err(CatalogErrors::cannot_publish_discontinued());
        }
        if self.status == ProductStatus::Active {
            return Err(CatalogErrors::already_published());
        }
        if self.unit_price <= Decimal::ZERO {
            return Err(CatalogErrors::non_positive_price());
        }

        self.status = ProductStatus::Active;
        self.updated_at_utc = utc_now;
        self.domain_events.push(DomainEventEnvelope::new(
            ProductPublishedDomainEvent::EVENT_TYPE,
            utc_now,
            &ProductPublishedDomainEvent {
                product_id: self.id,
                sku: self.sku.clone(),
                name: self.name.clone(),
                unit_price: self.unit_price,
                currency: self.currency.clone(),
            },
        ));
        Ok(())
    }

    pub fn update_details(
        &mut self,
        name: &str,
        description: &str,
        weight_grams: i32,
        utc_now: DateTime<Utc>,
    ) -> AppResult<()> {
        if self.status == ProductStatus::Discontinued {
            return Err(CatalogErrors::cannot_modify_discontinued());
        }
        self.name = name.trim().to_string();
        self.description = description.trim().to_string();
        self.weight_grams = weight_grams.max(1);
        self.updated_at_utc = utc_now;
        Ok(())
    }

    pub fn update_price(
        &mut self,
        new_unit_price: Decimal,
        utc_now: DateTime<Utc>,
    ) -> AppResult<()> {
        if self.status == ProductStatus::Discontinued {
            return Err(CatalogErrors::cannot_modify_discontinued());
        }
        let rounded = round_unit_price(new_unit_price)?;
        if self.unit_price == rounded {
            return Ok(());
        }
        let previous = self.unit_price;
        self.unit_price = rounded;
        self.updated_at_utc = utc_now;

        if self.status == ProductStatus::Active {
            self.domain_events.push(DomainEventEnvelope::new(
                ProductPriceUpdatedDomainEvent::EVENT_TYPE,
                utc_now,
                &ProductPriceUpdatedDomainEvent {
                    product_id: self.id,
                    sku: self.sku.clone(),
                    previous_unit_price: previous,
                    new_unit_price: self.unit_price,
                    currency: self.currency.clone(),
                },
            ));
        }
        Ok(())
    }

    pub fn discontinue(&mut self, utc_now: DateTime<Utc>) -> AppResult<()> {
        if self.status == ProductStatus::Discontinued {
            return Err(CatalogErrors::not_active_for_discontinue());
        }
        let was_active = self.status == ProductStatus::Active;
        self.status = ProductStatus::Discontinued;
        self.updated_at_utc = utc_now;

        if was_active {
            self.domain_events.push(DomainEventEnvelope::new(
                ProductDiscontinuedDomainEvent::EVENT_TYPE,
                utc_now,
                &ProductDiscontinuedDomainEvent {
                    product_id: self.id,
                    sku: self.sku.clone(),
                },
            ));
        }
        Ok(())
    }

    pub fn take_domain_events(&mut self) -> Vec<DomainEventEnvelope> {
        std::mem::take(&mut self.domain_events)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::catalog::domain::Category;

    #[test]
    fn published_price_round_trips_through_the_outbox_without_losing_cents() {
        let now = Utc::now();
        let price = Decimal::new(9_007_199_254_740_993, 2);
        let mut product =
            Product::create_draft(Uuid::now_v7(), "SKU", "Server", "", price, "USD", 1, now)
                .unwrap();
        product.publish(now).unwrap();
        let event = product.take_domain_events().pop().unwrap();
        assert_eq!(event.content["unitPrice"].to_string(), "90071992547409.93");
        let published: ProductPublishedDomainEvent = serde_json::from_value(event.content).unwrap();
        assert_eq!(published.unit_price, price);
    }

    #[test]
    fn product_lifecycle_enforces_publish_price_and_discontinue_invariants() {
        let now = Utc::now();
        let mut p = Product::create_draft(
            Uuid::now_v7(),
            "srv-blade-x2",
            "Blade Server",
            "Desc",
            Decimal::new(425000, 2),
            "usd",
            14800,
            now,
        )
        .expect("draft created");

        assert_eq!(p.sku, "SRV-BLADE-X2");
        assert_eq!(p.status, ProductStatus::Draft);

        p.publish(now).expect("published");
        assert_eq!(p.status, ProductStatus::Active);
        assert!(p.publish(now).is_err());

        p.update_price(Decimal::new(450000, 2), now)
            .expect("price updated");
        assert_eq!(p.take_domain_events().len(), 2);

        p.discontinue(now).expect("discontinued");
        assert_eq!(p.status, ProductStatus::Discontinued);
        assert!(p.publish(now).is_err());
        assert!(p.update_price(Decimal::new(500000, 2), now).is_err());
        assert!(p.update_details("X", "Y", 10, now).is_err());
        assert!(p.discontinue(now).is_err());
    }

    #[test]
    fn category_product_edge_cases_and_status_parsing_cover_all_branches() {
        let now = Utc::now();
        assert_eq!(ProductStatus::Draft.as_str(), "Draft");
        assert_eq!(ProductStatus::Active.as_str(), "Active");
        assert_eq!(ProductStatus::Discontinued.as_str(), "Discontinued");
        assert_eq!(ProductStatus::parse("Active"), ProductStatus::Active);
        assert_eq!(
            ProductStatus::parse("Discontinued"),
            ProductStatus::Discontinued
        );
        assert_eq!(ProductStatus::parse("Draft"), ProductStatus::Draft);

        assert!(Category::create(" ", "Valid", "Desc", now).is_err());
        let cat = Category::create(" Edge ", " Edge ", " Desc ", now).expect("category");
        assert_eq!(cat.slug, "edge");

        assert!(
            Product::create_draft(cat.id, "SKU-0", "Bad", "", Decimal::ZERO, "USD", 10, now)
                .is_err()
        );

        let mut draft = Product::create_draft(
            cat.id,
            "sku-draft",
            "Draft Item",
            "desc",
            Decimal::new(1000, 2),
            "  ",
            0,
            now,
        )
        .expect("draft");
        assert_eq!(draft.currency, "USD");
        assert_eq!(draft.weight_grams, 1);

        draft
            .update_details("Renamed", "Updated", 250, now)
            .expect("details");
        assert!(draft.update_price(Decimal::ZERO, now).is_err());
        // Same price is noop
        draft
            .update_price(Decimal::new(1000, 2), now)
            .expect("same price");
        // Draft price update emits no event
        draft
            .update_price(Decimal::new(1500, 2), now)
            .expect("draft price");
        assert!(draft.take_domain_events().is_empty());

        // Discontinuing a draft emits no event
        draft.discontinue(now).expect("discontinue draft");
        assert!(draft.take_domain_events().is_empty());

        let mut rehydrated_zero = Product::rehydrate(
            Uuid::now_v7(),
            cat.id,
            "ZERO".into(),
            "Zero".into(),
            "".into(),
            Decimal::ZERO,
            "USD".into(),
            10,
            ProductStatus::Draft,
            now,
            now,
        );
        assert!(rehydrated_zero.publish(now).is_err());

        let _ = CatalogErrors::category_not_found(cat.id);
        let _ = CatalogErrors::category_slug_exists();
        let _ = CatalogErrors::product_not_found(draft.id);
        let _ = CatalogErrors::duplicate_sku("SKU-1");
    }
}
