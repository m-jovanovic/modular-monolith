using Microsoft.EntityFrameworkCore;
using Orbit.Modules.Shipments.Domain.Shipments;

namespace Orbit.Modules.Shipments.Infrastructure.Shipments;

internal sealed class ShipmentRepository(ShipmentsDbContext dbContext) : IShipmentRepository
{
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
