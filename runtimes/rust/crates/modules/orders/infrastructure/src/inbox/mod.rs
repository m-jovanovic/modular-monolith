mod consumers;

pub(crate) use consumers::{
    OrderStockRejectedConsumer, OrderStockReservedConsumer, ShipmentDeliveredOrdersConsumer,
    ShipmentDispatchedOrdersConsumer, UserProfileUpdatedConsumer, UserRegisteredConsumer,
};
