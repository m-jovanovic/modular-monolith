using Orbit.Common.Domain;

namespace Orbit.Modules.Inventory.Domain.Reservations;

public sealed record OrderStockReservedDomainEvent(
    Guid OrderId,
    string OrderNumber,
    string RecipientName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<ReservedLineSnapshot> ReservedItems,
    Guid? CustomerId = null) : DomainEvent;
