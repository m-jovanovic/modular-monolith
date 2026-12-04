mod consumers;

pub(crate) use consumers::{
    OrderCancelledConsumer, OrderPlacedConsumer, ProductDiscontinuedConsumer,
    ProductPublishedConsumer, ShipmentDispatchedConsumer,
};
