using Microsoft.EntityFrameworkCore;
using Orbit.Modules.Inventory.Domain.Reservations;
using Orbit.Modules.Inventory.Domain.Stock;

namespace Orbit.Modules.Inventory.Infrastructure.Stock;

internal sealed class StockRepository(InventoryDbContext dbContext) : IStockRepository
{
    public async Task<StockItem?> GetByProductIdAsync(Guid productId, CancellationToken cancellationToken = default) =>
        await dbContext.StockItems.SingleOrDefaultAsync(s => s.ProductId == productId, cancellationToken);

    public async Task<IReadOnlyDictionary<Guid, StockItem>> GetByProductIdsForUpdateAsync(
        IReadOnlyCollection<Guid> productIds,
        CancellationToken cancellationToken = default)
    {
        if (productIds.Count == 0)
        {
            return new Dictionary<Guid, StockItem>();
        }

        Guid[] orderedIds = productIds.OrderBy(id => id).ToArray();

        List<StockItem> locked = await dbContext.StockItems
            .FromSql(
                $"SELECT *, xmin FROM inventory.stock_items WHERE product_id = ANY({orderedIds}) ORDER BY product_id FOR UPDATE")
            .ToListAsync(cancellationToken);

        return locked.ToDictionary(s => s.ProductId);
    }

    public async Task<StockReservation?> GetReservationByOrderIdAsync(
        Guid orderId,
        CancellationToken cancellationToken = default) =>
        await dbContext.StockReservations
            .Include(r => r.Lines)
            .SingleOrDefaultAsync(r => r.OrderId == orderId, cancellationToken);

    public void InsertStockItem(StockItem item) => dbContext.StockItems.Add(item);

    public void InsertMovement(StockMovement movement) => dbContext.StockMovements.Add(movement);

    public void InsertReservation(StockReservation reservation) => dbContext.StockReservations.Add(reservation);
}
