from __future__ import annotations

from orbit.modules.orders.application.customers.update_customer_profile import (
    UserProfileUpdatedIntegrationEventHandler,
)
from orbit.modules.orders.application.customers.upsert_customer import (
    UpsertCustomerCommand,
    UpsertCustomerCommandHandler,
    UserRegisteredIntegrationEventHandler,
)

__all__ = [
    "UpsertCustomerCommand",
    "UpsertCustomerCommandHandler",
    "UserProfileUpdatedIntegrationEventHandler",
    "UserRegisteredIntegrationEventHandler",
]
