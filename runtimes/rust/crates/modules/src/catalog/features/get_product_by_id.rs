use crate::catalog::domain::CatalogErrors;
use crate::catalog::CatalogModule;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use chrono::DateTime;
use chrono::Utc;
use modular_monolith_common::domain::iso_utc;
use modular_monolith_common::domain::AppError;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::web::api_problem;
use modular_monolith_common::web::parse_uuid_param;
use rust_decimal::Decimal;
use serde::Serialize;
use sqlx::PgPool;
use sqlx::Row;
use std::sync::Arc;
use uuid::Uuid;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ProductResponse {
    pub id: Uuid,
    pub category_id: Uuid,
    pub category_name: String,
    pub sku: String,
    pub name: String,
    pub description: String,
    #[serde(serialize_with = "modular_monolith_common::web::json_decimal::serialize")]
    pub unit_price: Decimal,
    pub currency: String,
    pub weight_grams: i32,
    pub status: String,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
    #[serde(with = "iso_utc")]
    pub updated_at_utc: DateTime<Utc>,
}

pub struct GetProductByIdHandler;

impl GetProductByIdHandler {
    pub async fn handle(pool: &PgPool, product_id: Uuid) -> AppResult<ProductResponse> {
        let row = sqlx::query(
            r#"SELECT
            p.id,
            p.category_id,
            c.name AS category_name,
            p.sku,
            p.name,
            p.description,
            p.unit_price,
            p.currency,
            p.weight_grams,
            p.status,
            p.created_at_utc,
            p.updated_at_utc
        FROM catalog.products p
        JOIN catalog.categories c ON c.id = p.category_id
        WHERE p.id = $1"#,
        )
        .bind(product_id)
        .fetch_optional(pool)
        .await
        .map_err(|e| AppError::failure("Catalog.QueryError", e.to_string()))?;

        row.map(|r| map_product_row(&r))
            .ok_or_else(|| CatalogErrors::product_not_found(product_id))
    }
}

pub(crate) async fn get_product_by_id(
    State(module): State<Arc<CatalogModule>>,
    axum::extract::Path(raw_id): axum::extract::Path<String>,
) -> Result<Response, Response> {
    let id = parse_uuid_param(&raw_id, "id")?;
    let prod = GetProductByIdHandler::handle(&module.pool, id)
        .await
        .map_err(api_problem)?;
    Ok((StatusCode::OK, Json(prod)).into_response())
}

pub(crate) fn map_product_row(r: &sqlx::postgres::PgRow) -> ProductResponse {
    ProductResponse {
        id: r.get("id"),
        category_id: r.get("category_id"),
        category_name: r.get("category_name"),
        sku: r.get("sku"),
        name: r.get("name"),
        description: r.get("description"),
        unit_price: r.get("unit_price"),
        currency: r.get("currency"),
        weight_grams: r.get("weight_grams"),
        status: r.get("status"),
        created_at_utc: r.get("created_at_utc"),
        updated_at_utc: r.get("updated_at_utc"),
    }
}
