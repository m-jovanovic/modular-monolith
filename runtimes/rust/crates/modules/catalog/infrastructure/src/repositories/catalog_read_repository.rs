use async_trait::async_trait;
use orbit_catalog_application::{CatalogReadRepository, CategoryResponse, ProductResponse};
use orbit_common_application::PagedList;
use orbit_common_domain::{AppError, OrbitResult};
use sqlx::{PgPool, Row};
use uuid::Uuid;

pub(crate) struct PgCatalogReadRepository {
    pub(crate) pool: PgPool,
}

#[async_trait]
impl CatalogReadRepository for PgCatalogReadRepository {
    async fn get_categories(&self) -> OrbitResult<Vec<CategoryResponse>> {
        let rows = sqlx::query(
            r#"SELECT
                c.id,
                c.slug,
                c.name,
                c.description,
                COUNT(p.id)::int AS product_count,
                c.created_at_utc
            FROM catalog.categories c
            LEFT JOIN catalog.products p ON p.category_id = c.id
            GROUP BY c.id, c.slug, c.name, c.description, c.created_at_utc
            ORDER BY c.name ASC"#,
        )
        .fetch_all(&self.pool)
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

    async fn get_product_by_id(&self, product_id: Uuid) -> OrbitResult<Option<ProductResponse>> {
        let row_opt = sqlx::query(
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
                p.initial_stock_quantity,
                p.reorder_threshold,
                p.status,
                p.created_at_utc,
                p.updated_at_utc
            FROM catalog.products p
            JOIN catalog.categories c ON c.id = p.category_id
            WHERE p.id = $1"#,
        )
        .bind(product_id)
        .fetch_optional(&self.pool)
        .await
        .map_err(|e| AppError::failure("Catalog.QueryError", e.to_string()))?;

        Ok(row_opt.map(|r| map_product_row(&r)))
    }

    async fn search_products(
        &self,
        search_term: Option<&str>,
        category_id: Option<Uuid>,
        status: Option<&str>,
        page: i32,
        page_size: i32,
    ) -> OrbitResult<PagedList<ProductResponse>> {
        let pattern = search_term.map(|s| format!("%{s}%"));
        let offset = (page - 1) * page_size;

        let total_count: i32 = sqlx::query_scalar(
            r#"SELECT COUNT(*)::int
               FROM catalog.products p
               WHERE ($1::uuid IS NULL OR p.category_id = $1)
                 AND ($2::text IS NULL OR p.status = $2)
                 AND ($3::text IS NULL OR p.name ILIKE $3 OR p.sku ILIKE $3)"#,
        )
        .bind(category_id)
        .bind(status)
        .bind(pattern.as_deref())
        .fetch_one(&self.pool)
        .await
        .map_err(|e| AppError::failure("Catalog.QueryError", e.to_string()))?;

        let rows = sqlx::query(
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
                p.initial_stock_quantity,
                p.reorder_threshold,
                p.status,
                p.created_at_utc,
                p.updated_at_utc
            FROM catalog.products p
            JOIN catalog.categories c ON c.id = p.category_id
            WHERE ($1::uuid IS NULL OR p.category_id = $1)
              AND ($2::text IS NULL OR p.status = $2)
              AND ($3::text IS NULL OR p.name ILIKE $3 OR p.sku ILIKE $3)
            ORDER BY p.created_at_utc DESC
            LIMIT $4 OFFSET $5"#,
        )
        .bind(category_id)
        .bind(status)
        .bind(pattern.as_deref())
        .bind(page_size as i64)
        .bind(offset as i64)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Catalog.QueryError", e.to_string()))?;

        let items = rows.iter().map(map_product_row).collect();
        Ok(PagedList::new(items, page, page_size, total_count))
    }
}

fn map_product_row(r: &sqlx::postgres::PgRow) -> ProductResponse {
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
        initial_stock_quantity: r.get("initial_stock_quantity"),
        reorder_threshold: r.get("reorder_threshold"),
        status: r.get("status"),
        created_at_utc: r.get("created_at_utc"),
        updated_at_utc: r.get("updated_at_utc"),
    }
}
