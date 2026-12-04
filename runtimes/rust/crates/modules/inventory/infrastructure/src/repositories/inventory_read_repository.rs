use async_trait::async_trait;
use orbit_common_domain::{AppError, OrbitResult};
use orbit_inventory_application::{
    InventoryReadRepository, StockItemResponse, StockMovementResponse,
};
use sqlx::{PgPool, Row};
use uuid::Uuid;

pub(crate) struct PgInventoryReadRepository {
    pub(crate) pool: PgPool,
}

#[async_trait]
impl InventoryReadRepository for PgInventoryReadRepository {
    async fn get_purchase_orders(&self) -> OrbitResult<Vec<orbit_inventory_application::PurchaseOrderResponse>> {
        let rows = sqlx::query(
            r#"SELECT p.id, p.product_id, s.sku, s.product_name, p.supplier, p.ordered_quantity, p.received_quantity,
                      p.status, p.created_at_utc, p.updated_at_utc
               FROM inventory.purchase_orders p
               JOIN inventory.stock_items s ON s.product_id = p.product_id
               ORDER BY p.created_at_utc DESC, p.id"#,
        )
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Inventory.QueryError", e.to_string()))?;

        Ok(rows.iter().map(|r| orbit_inventory_application::PurchaseOrderResponse {
            id: r.get("id"), product_id: r.get("product_id"), sku: r.get("sku"), product_name: r.get("product_name"),
            supplier: r.get("supplier"), ordered_quantity: r.get("ordered_quantity"), received_quantity: r.get("received_quantity"),
            status: r.get("status"), created_at_utc: r.get("created_at_utc"), updated_at_utc: r.get("updated_at_utc"),
        }).collect())
    }

    async fn get_stock_items(&self, low_stock_only: bool) -> OrbitResult<Vec<StockItemResponse>> {
        let rows = sqlx::query(
            r#"SELECT
                s.id,
                s.product_id,
                s.sku,
                s.product_name,
                s.quantity_on_hand,
                s.quantity_reserved,
                (s.quantity_on_hand - s.quantity_reserved) AS available_quantity,
                s.reorder_threshold,
                ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued) AS is_low_stock,
                s.is_discontinued,
                s.updated_at_utc
            FROM inventory.stock_items s
            WHERE (NOT $1 OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))
            ORDER BY s.sku ASC"#,
        )
        .bind(low_stock_only)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Inventory.QueryError", e.to_string()))?;

        Ok(rows.iter().map(map_stock_response).collect())
    }

    async fn get_stock_by_product(
        &self,
        product_id: Uuid,
    ) -> OrbitResult<Option<StockItemResponse>> {
        let row_opt = sqlx::query(
            r#"SELECT
                s.id,
                s.product_id,
                s.sku,
                s.product_name,
                s.quantity_on_hand,
                s.quantity_reserved,
                (s.quantity_on_hand - s.quantity_reserved) AS available_quantity,
                s.reorder_threshold,
                ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued) AS is_low_stock,
                s.is_discontinued,
                s.updated_at_utc
            FROM inventory.stock_items s
            WHERE s.product_id = $1"#,
        )
        .bind(product_id)
        .fetch_optional(&self.pool)
        .await
        .map_err(|e| AppError::failure("Inventory.QueryError", e.to_string()))?;

        Ok(row_opt.map(|r| map_stock_response(&r)))
    }

    async fn get_stock_movements(
        &self,
        product_id: Option<Uuid>,
        limit: i32,
    ) -> OrbitResult<Vec<StockMovementResponse>> {
        let rows = sqlx::query(
            r#"SELECT
                m.id,
                m.product_id,
                m.sku,
                m.movement_type,
                m.quantity_delta,
                m.reference,
                m.occurred_at_utc
            FROM inventory.stock_movements m
            WHERE ($1::uuid IS NULL OR m.product_id = $1)
            ORDER BY m.occurred_at_utc DESC
            LIMIT $2"#,
        )
        .bind(product_id)
        .bind(limit as i64)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Inventory.QueryError", e.to_string()))?;

        Ok(rows
            .into_iter()
            .map(|r| StockMovementResponse {
                id: r.get("id"),
                product_id: r.get("product_id"),
                sku: r.get("sku"),
                movement_type: r.get("movement_type"),
                quantity_delta: r.get("quantity_delta"),
                reference: r.get("reference"),
                occurred_at_utc: r.get("occurred_at_utc"),
            })
            .collect())
    }
}

fn map_stock_response(r: &sqlx::postgres::PgRow) -> StockItemResponse {
    StockItemResponse {
        id: r.get("id"),
        product_id: r.get("product_id"),
        sku: r.get("sku"),
        product_name: r.get("product_name"),
        quantity_on_hand: r.get("quantity_on_hand"),
        quantity_reserved: r.get("quantity_reserved"),
        available_quantity: r.get("available_quantity"),
        reorder_threshold: r.get("reorder_threshold"),
        is_low_stock: r.get("is_low_stock"),
        is_discontinued: r.get("is_discontinued"),
        updated_at_utc: r.get("updated_at_utc"),
    }
}
