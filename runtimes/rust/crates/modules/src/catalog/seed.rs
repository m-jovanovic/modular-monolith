use modular_monolith_common::domain::AppResult;
use rust_decimal::Decimal;

use crate::catalog::features::create_category::{CreateCategoryCommand, CreateCategoryHandler};
use crate::catalog::features::create_product::{CreateProductCommand, CreateProductHandler};
use crate::catalog::features::get_categories::GetCategoriesHandler;
use crate::catalog::CatalogModule;

/// SKU, name, description, unit price in cents, weight in grams, and whether it goes on sale.
type DemoProduct = (&'static str, &'static str, &'static str, i64, i32, bool);

/// Slug, name, description and products.
type DemoCategory = (
    &'static str,
    &'static str,
    &'static str,
    &'static [DemoProduct],
);

const DEMO_CATALOG: &[DemoCategory] = &[
    (
        "compute-nodes",
        "Compute & Rack Nodes",
        "High-density rack servers and AI inference blade units.",
        &[
            (
                "SRV-BLADE-X2",
                "Rackmount Blade Server X2 (64-Core)",
                "Dual-socket 2U rackmount compute node with redundant NVMe bays.",
                425000,
                14800,
                true,
            ),
            (
                "GPU-MOD-H200",
                "Tensor Accelerator Module 141GB",
                "High-bandwidth PCIe Gen5 inference accelerator card — scarce allocation.",
                890000,
                3200,
                true,
            ),
        ],
    ),
    (
        "optical-networking",
        "Optical Networking",
        "Top-of-rack switches, transceivers, and low-latency interconnects.",
        &[
            (
                "SW-TOR-400G",
                "32-Port 400GbE Top-of-Rack Switch",
                "Non-blocking L2/L3 spine-leaf optical switch with redundant PSUs.",
                610000,
                9400,
                true,
            ),
            (
                "OPT-QSFP-DD",
                "400G QSFP-DD Optical Transceiver",
                "Single-mode 2km optical transceiver module for data center fabrics.",
                39000,
                180,
                true,
            ),
        ],
    ),
    (
        "industrial-edge",
        "Industrial Edge Gateways",
        "Ruggedized telemetry gateways and DIN-rail sensor controllers.",
        &[
            (
                "EDG-GW-PRO",
                "Rugged Industrial Telemetry Gateway",
                "IP67 fanless edge controller with dual LTE/5G uplink and Modbus/OPC-UA.",
                115000,
                2100,
                true,
            ),
            (
                "EDG-NPU-MINI",
                "Compact Vision Edge Unit (Draft)",
                "Next-generation DIN-rail optical inspection unit awaiting final QA sign-off.",
                78000,
                950,
                false,
            ),
        ],
    ),
];

impl CatalogModule {
    // Each category is committed before its products. Only the first N writes, with the
    // original category/SKU pairings, can be the result of an interrupted seed.
    pub async fn seed_demo_catalog(&self) -> AppResult<()> {
        let mut plan = Vec::new();
        for &(slug, _, _, products) in DEMO_CATALOG {
            plan.push((slug, ""));
            for product in products {
                plan.push((slug, product.0));
            }
        }
        if !GetCategoriesHandler::can_seed(&self.pool, &plan).await? {
            return Ok(());
        }
        for &(slug, name, description, products) in DEMO_CATALOG {
            let cmd = CreateCategoryCommand {
                slug: slug.into(),
                name: name.into(),
                description: description.into(),
            };
            let category_id = match CreateCategoryHandler::handle(&self.db, &self.clock, cmd).await
            {
                Ok(id) => id,
                Err(error) if error.code == "Catalog.CategorySlugExists" => {
                    GetCategoriesHandler::handle(&self.pool)
                        .await?
                        .into_iter()
                        .find(|c| c.slug == slug)
                        .ok_or(error)?
                        .id
                }
                Err(error) => return Err(error),
            };
            for &(sku, name, description, cents, weight_grams, publish_immediately) in products {
                let cmd = CreateProductCommand {
                    category_id,
                    sku: sku.into(),
                    name: name.into(),
                    description: description.into(),
                    unit_price: Decimal::new(cents, 2),
                    currency: "USD".into(),
                    weight_grams,
                    publish_immediately,
                };
                match CreateProductHandler::handle(&self.db, &self.clock, cmd).await {
                    Err(error) if error.code != "Catalog.DuplicateSku" => return Err(error),
                    _ => {}
                }
            }
        }
        Ok(())
    }
}
