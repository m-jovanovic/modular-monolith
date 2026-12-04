namespace Orbit.Modules.Shipments.Domain.Shipments;

public interface IShipmentRepository
{
    Task LockOrderAsync(Guid orderId, CancellationToken cancellationToken);

    Task<bool> WasOrderCancelledAsync(Guid orderId, CancellationToken cancellationToken);

    Task RecordCancellationAsync(Guid orderId, CancellationToken cancellationToken);

    Task<Shipment?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default);

    Task<Shipment?> GetByOrderIdAsync(Guid orderId, CancellationToken cancellationToken = default);

    void Insert(Shipment shipment);
}
