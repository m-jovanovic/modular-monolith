use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum OrderStatus {
    PendingStock,
    Confirmed,
    Shipped,
    Delivered,
    StockRejected,
    /// The customer asked to cancel; Shipments has not yet confirmed that fulfilment had not started.
    CancellationPending,
    Cancelled,
}

impl OrderStatus {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::PendingStock => "PendingStock",
            Self::Confirmed => "Confirmed",
            Self::Shipped => "Shipped",
            Self::Delivered => "Delivered",
            Self::StockRejected => "StockRejected",
            Self::CancellationPending => "CancellationPending",
            Self::Cancelled => "Cancelled",
        }
    }

    pub fn parse(raw: &str) -> Self {
        match raw {
            "Confirmed" => Self::Confirmed,
            "Shipped" => Self::Shipped,
            "Delivered" => Self::Delivered,
            "StockRejected" => Self::StockRejected,
            "CancellationPending" => Self::CancellationPending,
            "Cancelled" => Self::Cancelled,
            _ => Self::PendingStock,
        }
    }
}
