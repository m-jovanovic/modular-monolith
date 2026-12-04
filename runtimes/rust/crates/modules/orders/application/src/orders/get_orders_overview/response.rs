use rust_decimal::Decimal;
use serde::{Deserialize, Serialize};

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
