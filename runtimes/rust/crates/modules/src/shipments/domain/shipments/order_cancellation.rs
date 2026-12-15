use chrono::{DateTime, Utc};
use modular_monolith_common::domain::DomainEventEnvelope;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::Shipment;

/// Raised when Shipments accepts an order's cancellation.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderCancellationAcceptedDomainEvent {
    pub order_id: Uuid,
    pub order_number: String,
}

impl OrderCancellationAcceptedDomainEvent {
    pub const EVENT_TYPE: &'static str = "OrderCancellationAcceptedDomainEvent";
}

/// Shipments is the single place that decides between a cancellation and the start of
/// fulfilment: it accepts a cancellation only while the order's shipment is still pending (or not
/// created yet), and refuses it once picking has started. Returns the acceptance event, or `None`
/// when refused; an accepted pending shipment is cancelled.
pub fn decide_order_cancellation(
    order_id: Uuid,
    order_number: &str,
    shipment: Option<&mut Shipment>,
    utc_now: DateTime<Utc>,
) -> Option<DomainEventEnvelope> {
    if let Some(shipment) = shipment {
        if shipment.cancel_before_fulfilment(utc_now).is_err() {
            return None;
        }
    }
    Some(DomainEventEnvelope::new(
        OrderCancellationAcceptedDomainEvent::EVENT_TYPE,
        utc_now,
        &OrderCancellationAcceptedDomainEvent {
            order_id,
            order_number: order_number.to_string(),
        },
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::shipments::domain::ShipmentStatus;

    fn shipment(order_id: Uuid, now: DateTime<Utc>) -> Shipment {
        Shipment::create(
            order_id,
            "ORD-1".into(),
            "Bob".into(),
            "2 St".into(),
            "NYC".into(),
            "USA".into(),
            "10001".into(),
            vec![],
            now,
        )
    }

    #[test]
    fn a_cancellation_is_accepted_only_before_picking_starts() {
        let now = Utc::now();
        let order_id = Uuid::now_v7();
        let accepted = decide_order_cancellation(order_id, "ORD-1", None, now).expect("accepted");
        assert_eq!(
            accepted.event_type,
            OrderCancellationAcceptedDomainEvent::EVENT_TYPE
        );

        let mut pending = shipment(order_id, now);
        assert!(decide_order_cancellation(order_id, "ORD-1", Some(&mut pending), now).is_some());
        assert_eq!(pending.status, ShipmentStatus::Cancelled);

        let mut picking = shipment(order_id, now);
        picking.start_picking(now).expect("picking");
        assert!(decide_order_cancellation(order_id, "ORD-1", Some(&mut picking), now).is_none());
        assert_eq!(picking.status, ShipmentStatus::Picking);
    }
}
