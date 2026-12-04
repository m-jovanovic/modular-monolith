use orbit_catalog_public_api::CatalogPublicApi;
use orbit_common_application::{DateTimeProvider, Validator};
use orbit_common_domain::OrbitResult;
use orbit_orders_domain::{Customer, Order, OrderErrors, OrderLineSnapshot};
use uuid::Uuid;

use crate::abstractions::OrdersRepository;

use super::{PlaceOrderCommand, PlaceOrderLineRequest};

pub struct PlaceOrderHandler;

impl PlaceOrderHandler {
    pub async fn handle(
        repo: &dyn OrdersRepository,
        catalog_public_api: &dyn CatalogPublicApi,
        clock: &dyn DateTimeProvider,
        cmd: PlaceOrderCommand,
    ) -> OrbitResult<Uuid> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.customer_id, "CustomerId");
        v.max_len(cmd.recipient_name.as_deref().unwrap_or_default().trim(), 200, "RecipientName");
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

        let utc_now = clock.utc_now();

        let mut new_customer_to_insert: Option<Customer> = None;
        let customer = match repo.get_customer_by_id(cmd.customer_id).await? {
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
        let active_products = catalog_public_api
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
        repo.insert_order(new_customer_to_insert.as_ref(), &order, &events)
            .await?;
        Ok(order.id)
    }
}
