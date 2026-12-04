use std::collections::HashMap;

use async_trait::async_trait;
use orbit_common_application::PagedList;
use orbit_common_domain::{AppError, OrbitResult};
use orbit_orders_application::{
    OrderItemResponse, OrderResponse, OrdersOverviewResponse, OrdersReadRepository,
};
use sqlx::{PgPool, Row};
use uuid::Uuid;

pub(crate) struct PgOrdersReadRepository {
    pub(crate) pool: PgPool,
}

#[async_trait]
impl OrdersReadRepository for PgOrdersReadRepository {
    async fn get_order_by_id(&self, order_id: Uuid) -> OrbitResult<Option<OrderResponse>> {
        let Some(head) = sqlx::query(
            r#"SELECT
                o.id,
                o.order_number,
                o.customer_id,
                o.customer_name,
                o.customer_email,
                o.shipping_street,
                o.shipping_city,
                o.shipping_country,
                o.shipping_postal_code,
                o.currency,
                o.total_amount,
                o.status,
                o.carrier,
                o.tracking_code,
                o.rejection_reason,
                o.cancellation_reason,
                o.created_at_utc,
                o.updated_at_utc
            FROM orders.orders o
            WHERE o.id = $1"#,
        )
        .bind(order_id)
        .fetch_optional(&self.pool)
        .await
        .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?
        else {
            return Ok(None);
        };

        let item_rows = sqlx::query(
            r#"SELECT
                oi.id,
                oi.product_id,
                oi.sku,
                oi.product_name,
                oi.quantity,
                oi.unit_price,
                oi.line_total
            FROM orders.order_items oi
            WHERE oi.order_id = $1
            ORDER BY oi.sku ASC"#,
        )
        .bind(order_id)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?;

        let items = item_rows
            .into_iter()
            .map(|r| OrderItemResponse {
                id: r.get("id"),
                product_id: r.get("product_id"),
                sku: r.get("sku"),
                product_name: r.get("product_name"),
                quantity: r.get("quantity"),
                unit_price: r.get("unit_price"),
                line_total: r.get("line_total"),
            })
            .collect();

        Ok(Some(map_order_response(&head, items)))
    }

    async fn get_orders(
        &self,
        customer_id: Option<Uuid>,
        status: Option<&str>,
        page: i32,
        page_size: i32,
    ) -> OrbitResult<PagedList<OrderResponse>> {
        let offset = (page - 1) * page_size;
        let total_count: i32 = sqlx::query_scalar(
            r#"SELECT COUNT(*)::int
               FROM orders.orders o
               WHERE ($1::uuid IS NULL OR o.customer_id = $1)
                 AND ($2::text IS NULL OR o.status = $2)"#,
        )
        .bind(customer_id)
        .bind(status)
        .fetch_one(&self.pool)
        .await
        .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?;

        let heads = sqlx::query(
            r#"SELECT
                o.id,
                o.order_number,
                o.customer_id,
                o.customer_name,
                o.customer_email,
                o.shipping_street,
                o.shipping_city,
                o.shipping_country,
                o.shipping_postal_code,
                o.currency,
                o.total_amount,
                o.status,
                o.carrier,
                o.tracking_code,
                o.rejection_reason,
                o.cancellation_reason,
                o.created_at_utc,
                o.updated_at_utc
            FROM orders.orders o
            WHERE ($1::uuid IS NULL OR o.customer_id = $1)
              AND ($2::text IS NULL OR o.status = $2)
            ORDER BY o.created_at_utc DESC
            LIMIT $3 OFFSET $4"#,
        )
        .bind(customer_id)
        .bind(status)
        .bind(page_size as i64)
        .bind(offset as i64)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?;

        if heads.is_empty() {
            return Ok(PagedList::new(Vec::new(), page, page_size, total_count));
        }

        let order_ids: Vec<Uuid> = heads.iter().map(|h| h.get("id")).collect();
        let item_rows = sqlx::query(
            r#"SELECT
                oi.order_id,
                oi.id,
                oi.product_id,
                oi.sku,
                oi.product_name,
                oi.quantity,
                oi.unit_price,
                oi.line_total
            FROM orders.order_items oi
            WHERE oi.order_id = ANY($1)
            ORDER BY oi.sku ASC"#,
        )
        .bind(&order_ids)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?;

        let mut items_by_order: HashMap<Uuid, Vec<OrderItemResponse>> = HashMap::new();
        for r in item_rows {
            let parent_id: Uuid = r.get("order_id");
            items_by_order
                .entry(parent_id)
                .or_default()
                .push(OrderItemResponse {
                    id: r.get("id"),
                    product_id: r.get("product_id"),
                    sku: r.get("sku"),
                    product_name: r.get("product_name"),
                    quantity: r.get("quantity"),
                    unit_price: r.get("unit_price"),
                    line_total: r.get("line_total"),
                });
        }

        let responses = heads
            .iter()
            .map(|h| {
                let id: Uuid = h.get("id");
                let items = items_by_order.remove(&id).unwrap_or_default();
                map_order_response(h, items)
            })
            .collect();

        Ok(PagedList::new(responses, page, page_size, total_count))
    }

    async fn get_overview(&self, customer_id: Option<Uuid>) -> OrbitResult<OrdersOverviewResponse> {
        let row = sqlx::query(
            r#"SELECT
                COUNT(*)::int AS total_orders,
                COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS pending_stock_count,
                COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS confirmed_count,
                COUNT(*) FILTER (WHERE status = 'Shipped')::int AS shipped_count,
                COUNT(*) FILTER (WHERE status = 'Delivered')::int AS delivered_count,
                COUNT(*) FILTER (WHERE status IN ('StockRejected', 'Cancelled'))::int AS rejected_or_cancelled_count,
                COALESCE(SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')), 0::numeric) AS confirmed_revenue
            FROM orders.orders WHERE ($1::uuid IS NULL OR customer_id = $1)"#,
        )
        .bind(customer_id)
        .fetch_one(&self.pool)
        .await
        .map_err(|e| AppError::failure("Orders.OverviewQueryError", e.to_string()))?;

        Ok(OrdersOverviewResponse {
            total_orders: row.get("total_orders"),
            pending_stock_count: row.get("pending_stock_count"),
            confirmed_count: row.get("confirmed_count"),
            shipped_count: row.get("shipped_count"),
            delivered_count: row.get("delivered_count"),
            rejected_or_cancelled_count: row.get("rejected_or_cancelled_count"),
            confirmed_revenue: row.get("confirmed_revenue"),
        })
    }
}

fn map_order_response(
    head: &sqlx::postgres::PgRow,
    items: Vec<OrderItemResponse>,
) -> OrderResponse {
    OrderResponse {
        id: head.get("id"),
        order_number: head.get("order_number"),
        customer_id: head.get("customer_id"),
        customer_name: head.get("customer_name"),
        customer_email: head.get("customer_email"),
        shipping_street: head.get("shipping_street"),
        shipping_city: head.get("shipping_city"),
        shipping_country: head.get("shipping_country"),
        shipping_postal_code: head.get("shipping_postal_code"),
        currency: head.get("currency"),
        total_amount: head.get("total_amount"),
        status: head.get("status"),
        carrier: head.get("carrier"),
        tracking_code: head.get("tracking_code"),
        rejection_reason: head.get("rejection_reason"),
        cancellation_reason: head.get("cancellation_reason"),
        created_at_utc: head.get("created_at_utc"),
        updated_at_utc: head.get("updated_at_utc"),
        items,
    }
}
