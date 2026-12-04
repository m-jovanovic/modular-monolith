using Microsoft.EntityFrameworkCore;
using Orbit.Modules.Shipments.Domain.Shipments;

namespace Orbit.Modules.Shipments.Infrastructure.Shipments;

internal sealed class ShipmentRepository(ShipmentsDbContext dbContext) : IShipmentRepository
{
    public Task LockOrderAsync(Guid orderId, CancellationToken cancellationToken) =>
        dbContext.Database.ExecuteSqlAsync(
            $"SELECT pg_advisory_xact_lock(hashtextextended({orderId}::text, 0))",
            cancellationToken);

    public Task<bool> WasOrderCancelledAsync(Guid orderId, CancellationToken cancellationToken) =>
        dbContext.Database.SqlQuery<bool>($"SELECT EXISTS (SELECT 1 FROM shipments.cancelled_orders WHERE order_id = {orderId}) AS \"Value\"")
            .SingleAsync(cancellationToken);

    public Task RecordCancellationAsync(Guid orderId, CancellationToken cancellationToken) =>
        dbContext.Database.ExecuteSqlAsync(
            $"INSERT INTO shipments.cancelled_orders (order_id) VALUES ({orderId}) ON CONFLICT (order_id) DO NOTHING",
            cancellationToken);

    public async Task<Shipment?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default) =>
        await dbContext.Shipments
            .Include(s => s.Items)
            .SingleOrDefaultAsync(s => s.Id == id, cancellationToken);

    public async Task<Shipment?> GetByOrderIdAsync(Guid orderId, CancellationToken cancellationToken = default) =>
        await dbContext.Shipments
            .Include(s => s.Items)
            .SingleOrDefaultAsync(s => s.OrderId == orderId, cancellationToken);

    public void Insert(Shipment shipment) => dbContext.Shipments.Add(shipment);
}
