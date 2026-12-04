using Orbit.Modules.Inventory.Domain.Reservations;

namespace Orbit.Modules.Inventory.Domain.Stock;

public interface IStockRepository
{
    Task LockOrderAsync(Guid orderId, CancellationToken cancellationToken);

    Task<bool> WasOrderCancelledAsync(Guid orderId, CancellationToken cancellationToken);

    Task RecordCancellationAsync(Guid orderId, CancellationToken cancellationToken);

    Task<StockItem?> GetByProductIdAsync(Guid productId, CancellationToken cancellationToken = default);

    Task<IReadOnlyDictionary<Guid, StockItem>> GetByProductIdsForUpdateAsync(
        IReadOnlyCollection<Guid> productIds,
        CancellationToken cancellationToken = default);

    Task<StockReservation?> GetReservationByOrderIdAsync(Guid orderId, CancellationToken cancellationToken = default);

    void InsertStockItem(StockItem item);

    void InsertMovement(StockMovement movement);

    void InsertReservation(StockReservation reservation);
}
