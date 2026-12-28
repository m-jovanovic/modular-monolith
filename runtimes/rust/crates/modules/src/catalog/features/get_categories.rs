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
use serde::Serialize;
use sqlx::PgPool;
use sqlx::Row;
use std::sync::Arc;
use uuid::Uuid;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CategoryResponse {
    pub id: Uuid,
    pub slug: String,
    pub name: String,
    pub description: String,
    pub product_count: i32,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
}

pub struct GetCategoriesHandler;

impl GetCategoriesHandler {
    pub async fn handle(pool: &PgPool) -> AppResult<Vec<CategoryResponse>> {
        let rows = sqlx::query(
            r#"SELECT
            c.id,
            c.slug,
            c.name,
            c.description,
            COALESCE(p.product_count, 0) AS product_count,
            c.created_at_utc
        FROM catalog.categories c
        LEFT JOIN (
            SELECT category_id, COUNT(*)::int AS product_count
            FROM catalog.products
            GROUP BY category_id
        ) p ON p.category_id = c.id
        ORDER BY c.name ASC"#,
        )
        .fetch_all(pool)
        .await
        .map_err(|e| AppError::failure("Catalog.QueryError", e.to_string()))?;

        Ok(rows
            .into_iter()
            .map(|r| CategoryResponse {
                id: r.get("id"),
                slug: r.get("slug"),
                name: r.get("name"),
                description: r.get("description"),
                product_count: r.get("product_count"),
                created_at_utc: r.get("created_at_utc"),
            })
            .collect())
    }

    /// Check a strict prefix of the planned writes in one bounded snapshot.
    /// An empty SKU identifies a category, otherwise the pair identifies its product.
    pub(crate) async fn can_seed(pool: &PgPool, plan: &[(&str, &str)]) -> AppResult<bool> {
        let rows = sqlx::query(
            "SELECT slug, '' AS sku FROM catalog.categories
             UNION ALL
             SELECT c.slug, p.sku FROM catalog.products p JOIN catalog.categories c ON c.id = p.category_id
             LIMIT $1",
        )
        .bind(plan.len() as i64)
        .fetch_all(pool)
        .await
        .map_err(|e| AppError::failure("Catalog.QueryError", e.to_string()))?;
        let existing: Vec<(&str, &str)> =
            rows.iter().map(|r| (r.get("slug"), r.get("sku"))).collect();
        Ok(existing.len() < plan.len()
            && plan[..existing.len()]
                .iter()
                .all(|entry| existing.contains(entry)))
    }
}

pub(crate) async fn get_categories(
    State(module): State<Arc<CatalogModule>>,
) -> Result<Response, Response> {
    let list = GetCategoriesHandler::handle(&module.pool)
        .await
        .map_err(api_problem)?;
    Ok((StatusCode::OK, Json(list)).into_response())
}
