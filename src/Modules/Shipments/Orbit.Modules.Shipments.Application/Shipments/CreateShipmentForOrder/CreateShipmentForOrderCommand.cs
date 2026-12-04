using Orbit.Common.Application.Messaging;
using Orbit.Modules.Shipments.Domain.Shipments;

namespace Orbit.Modules.Shipments.Application.Shipments.CreateShipmentForOrder;

public sealed record CreateShipmentForOrderCommand(
    Guid OrderId,
    string OrderNumber,
    string RecipientName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<ShipmentItemInput> Items,
    Guid? CustomerId = null) : ICommand<Guid>;
