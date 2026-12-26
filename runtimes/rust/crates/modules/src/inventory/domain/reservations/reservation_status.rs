#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ReservationStatus {
    Reserved,
    Committed,
    Released,
    Rejected,
}

impl ReservationStatus {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Reserved => "Reserved",
            Self::Committed => "Committed",
            Self::Released => "Released",
            Self::Rejected => "Rejected",
        }
    }

    pub fn parse(raw: &str) -> Self {
        match raw {
            "Committed" => Self::Committed,
            "Released" => Self::Released,
            "Rejected" => Self::Rejected,
            _ => Self::Reserved,
        }
    }
}
