using ModularMonolith.Common.Domain;

namespace ModularMonolith.Modules.Shipments.Domain.Shipments;

public static class ShipmentErrors
{
    public static Error NotFound(Guid shipmentId) =>
        Error.NotFound("Shipments.NotFound", $"Shipment '{shipmentId}' was not found.");

    public static Error InvalidTransition(ShipmentStatus current, string action) =>
        Error.Conflict(
            "Shipments.InvalidTransition",
            $"Cannot perform '{action}' when shipment is in status '{current}'.");
}
