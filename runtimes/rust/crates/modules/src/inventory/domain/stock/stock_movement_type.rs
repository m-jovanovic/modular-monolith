#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StockMovementType {
    InitialStock,
    Restock,
    Adjustment,
    Reserved,
    Released,
    Dispatched,
}

impl StockMovementType {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::InitialStock => "InitialStock",
            Self::Restock => "Restock",
            Self::Adjustment => "Adjustment",
            Self::Reserved => "Reserved",
            Self::Released => "Released",
            Self::Dispatched => "Dispatched",
        }
    }
}

#[test]
fn movement_names_match_the_persisted_contract() {
    use StockMovementType::*;
    assert_eq!(
        [
            InitialStock,
            Restock,
            Adjustment,
            Reserved,
            Released,
            Dispatched
        ]
        .map(|t| t.as_str()),
        [
            "InitialStock",
            "Restock",
            "Adjustment",
            "Reserved",
            "Released",
            "Dispatched"
        ]
    );
}
