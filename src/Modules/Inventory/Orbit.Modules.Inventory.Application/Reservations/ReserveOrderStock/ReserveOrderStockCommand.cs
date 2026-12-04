using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Inventory.Application.Reservations.ReserveOrderStock;

public sealed record ReserveOrderStockCommand(
    Guid OrderId,
    string OrderNumber,
    string RecipientName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<ReserveOrderStockLine> Lines,
    Guid? CustomerId = null) : ICommand;
