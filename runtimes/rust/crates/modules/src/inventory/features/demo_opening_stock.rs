//! Opening stock for the demo catalog. Inventory owns stock levels and reorder thresholds, so the demo
//! seed says here, by SKU, what the warehouse holds when each demo product is first provisioned. Every
//! other product starts empty and is stocked through restocks and supplier purchase orders.

use std::sync::atomic::{AtomicBool, Ordering};

const DEMO_LEVELS: [(&str, i32, i32); 6] = [
    ("SRV-BLADE-X2", 18, 5),
    ("GPU-MOD-H200", 2, 3),
    ("SW-TOR-400G", 12, 4),
    ("OPT-QSFP-DD", 60, 15),
    ("EDG-GW-PRO", 24, 6),
    ("EDG-NPU-MINI", 15, 5),
];

#[derive(Debug, Default)]
pub struct DemoOpeningStock {
    enabled: AtomicBool,
}

impl DemoOpeningStock {
    /// Turns on the demo opening stock; the host calls it only when it seeds demo data.
    pub fn enable(&self) {
        self.enabled.store(true, Ordering::Release);
    }

    /// The opening quantity and reorder threshold for a SKU, or zeros.
    pub fn for_sku(&self, sku: &str) -> (i32, i32) {
        if !self.enabled.load(Ordering::Acquire) {
            return (0, 0);
        }
        let key = sku.trim().to_ascii_uppercase();
        DEMO_LEVELS
            .iter()
            .find(|(s, _, _)| *s == key)
            .map_or((0, 0), |(_, q, t)| (*q, *t))
    }
}
