use std::collections::HashMap;

use async_trait::async_trait;
use orbit_common_domain::{AppError, OrbitResult};
use orbit_shipments_application::{
    ShipmentItemResponse, ShipmentResponse, ShipmentsReadRepository,
};
use sqlx::{PgPool, Row};
use uuid::Uuid;

pub(crate) struct PgShipmentsReadRepository {
    pub(crate) pool: PgPool,
}

#[async_trait]
impl ShipmentsReadRepository for PgShipmentsReadRepository {
    async fn get_shipments(&self, status: Option<&str>, owner: Option<Uuid>) -> OrbitResult<Vec<ShipmentResponse>> {
        let heads = sqlx::query(
            r#"SELECT
                s.id,
                s.shipment_number,
                s.order_id,
                s.order_number,
                s.recipient_name,
                s.shipping_street,
                s.shipping_city,
                s.shipping_country,
                s.shipping_postal_code,
                s.status,
                s.carrier,
                s.tracking_code,
                s.created_at_utc,
                s.dispatched_at_utc,
                s.delivered_at_utc
            FROM shipments.shipments s
            WHERE ($1::text IS NULL OR s.status = $1) AND ($2::uuid IS NULL OR s.customer_id = $2)
            ORDER BY s.created_at_utc DESC
            LIMIT 100"#,
        )
        .bind(status)
        .bind(owner)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Shipments.QueryError", e.to_string()))?;

        if heads.is_empty() {
            return Ok(Vec::new());
        }

        let shipment_ids: Vec<Uuid> = heads.iter().map(|h| h.get("id")).collect();
        let item_rows = sqlx::query(
            r#"SELECT
                si.shipment_id,
                si.id,
                si.product_id,
                si.sku,
                si.product_name,
                si.quantity
            FROM shipments.shipment_items si
            WHERE si.shipment_id = ANY($1)
            ORDER BY si.sku ASC"#,
        )
        .bind(&shipment_ids)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Shipments.QueryError", e.to_string()))?;

        let mut items_by_shipment: HashMap<Uuid, Vec<ShipmentItemResponse>> = HashMap::new();
        for r in item_rows {
            let parent_id: Uuid = r.get("shipment_id");
            items_by_shipment
                .entry(parent_id)
                .or_default()
                .push(ShipmentItemResponse {
                    id: r.get("id"),
                    product_id: r.get("product_id"),
                    sku: r.get("sku"),
                    product_name: r.get("product_name"),
                    quantity: r.get("quantity"),
                });
        }

        Ok(heads
            .iter()
            .map(|h| {
                let id: Uuid = h.get("id");
                let items = items_by_shipment.remove(&id).unwrap_or_default();
                map_shipment_response(h, items)
            })
            .collect())
    }

    async fn get_shipment_by_id(&self, shipment_id: Uuid, owner: Option<Uuid>) -> OrbitResult<Option<ShipmentResponse>> {
        let Some(head) = sqlx::query(
            r#"SELECT
                s.id,
                s.shipment_number,
                s.order_id,
                s.order_number,
                s.recipient_name,
                s.shipping_street,
                s.shipping_city,
                s.shipping_country,
                s.shipping_postal_code,
                s.status,
                s.carrier,
                s.tracking_code,
                s.created_at_utc,
                s.dispatched_at_utc,
                s.delivered_at_utc
            FROM shipments.shipments s
            WHERE s.id = $1 AND ($2::uuid IS NULL OR s.customer_id = $2)"#,
        )
        .bind(shipment_id)
        .bind(owner)
        .fetch_optional(&self.pool)
        .await
        .map_err(|e| AppError::failure("Shipments.QueryError", e.to_string()))?
        else {
            return Ok(None);
        };

        let item_rows = sqlx::query(
            r#"SELECT
                si.id,
                si.product_id,
                si.sku,
                si.product_name,
                si.quantity
            FROM shipments.shipment_items si
            WHERE si.shipment_id = $1
            ORDER BY si.sku ASC"#,
        )
        .bind(shipment_id)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Shipments.QueryError", e.to_string()))?;

        let items = item_rows
            .into_iter()
            .map(|r| ShipmentItemResponse {
                id: r.get("id"),
                product_id: r.get("product_id"),
                sku: r.get("sku"),
                product_name: r.get("product_name"),
                quantity: r.get("quantity"),
            })
            .collect();

        Ok(Some(map_shipment_response(&head, items)))
    }
}

fn map_shipment_response(
    head: &sqlx::postgres::PgRow,
    items: Vec<ShipmentItemResponse>,
) -> ShipmentResponse {
    ShipmentResponse {
        id: head.get("id"),
        shipment_number: head.get("shipment_number"),
        order_id: head.get("order_id"),
        order_number: head.get("order_number"),
        recipient_name: head.get("recipient_name"),
        shipping_street: head.get("shipping_street"),
        shipping_city: head.get("shipping_city"),
        shipping_country: head.get("shipping_country"),
        shipping_postal_code: head.get("shipping_postal_code"),
        status: head.get("status"),
        carrier: head.get("carrier"),
        tracking_code: head.get("tracking_code"),
        created_at_utc: head.get("created_at_utc"),
        dispatched_at_utc: head.get("dispatched_at_utc"),
        delivered_at_utc: head.get("delivered_at_utc"),
        items,
    }
}
