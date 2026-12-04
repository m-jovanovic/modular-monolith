use orbit_common_application::PagedList;
use orbit_common_domain::OrbitResult;

use crate::abstractions::CatalogReadRepository;
use crate::products::get_product_by_id::ProductResponse;

use super::SearchProductsQuery;

pub struct SearchProductsHandler;

impl SearchProductsHandler {
    pub async fn handle(
        read_repo: &dyn CatalogReadRepository,
        query: SearchProductsQuery,
    ) -> OrbitResult<PagedList<ProductResponse>> {
        let page = query.page.max(1);
        let page_size = query.page_size.clamp(1, 100);
        let search = query
            .search_term
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty());
        let status = query
            .status
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty());

        read_repo
            .search_products(search, query.category_id, status, page, page_size)
            .await
    }
}
