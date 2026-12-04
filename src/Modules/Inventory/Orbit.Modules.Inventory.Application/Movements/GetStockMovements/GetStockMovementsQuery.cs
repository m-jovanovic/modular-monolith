using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Inventory.Application.Movements.GetStockMovements;

public sealed record GetStockMovementsQuery(Guid? ProductId = null, int Limit = 50)
    : IQuery<IReadOnlyCollection<StockMovementResponse>>;
