using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common.Inbox;
using ModularMonolith.Common.Outbox;
using ModularMonolith.Modules.Inventory.Domain.PurchaseOrders;
using ModularMonolith.Modules.Inventory.Domain.Reservations;
using ModularMonolith.Modules.Inventory.Domain.Stock;

namespace ModularMonolith.Modules.Inventory.Database;

public sealed class InventoryDbContext(DbContextOptions<InventoryDbContext> options) : DbContext(options)
{
    internal DbSet<StockItem> StockItems => Set<StockItem>();

    internal DbSet<StockMovement> StockMovements => Set<StockMovement>();

    internal DbSet<StockReservation> StockReservations => Set<StockReservation>();

    public async Task<T> RunInTransactionAsync<T>(Func<Task<T>> work, CancellationToken cancellationToken)
    {
        Database.AutoSavepointsEnabled = false;
        await using var transaction = await Database.BeginTransactionAsync(cancellationToken);
        T result = await work();
        await transaction.CommitAsync(cancellationToken);
        return result;
    }

    internal DbSet<PurchaseOrder> PurchaseOrders => Set<PurchaseOrder>();

    internal DbSet<PurchaseOrderReceipt> PurchaseOrderReceipts => Set<PurchaseOrderReceipt>();

    internal Task LockOrderAsync(Guid orderId, CancellationToken cancellationToken) =>
        Database.ExecuteSqlAsync(
            $"SELECT pg_advisory_xact_lock(hashtextextended({orderId}::text, 0))",
            cancellationToken);

    internal Task<bool> WasOrderCancelledAsync(Guid orderId, CancellationToken cancellationToken) =>
        Database.SqlQuery<bool>($"SELECT EXISTS (SELECT 1 FROM inventory.cancelled_orders WHERE order_id = {orderId}) AS \"Value\"")
            .SingleAsync(cancellationToken);

    internal Task RecordCancellationAsync(Guid orderId, CancellationToken cancellationToken) =>
        Database.ExecuteSqlAsync(
            $"INSERT INTO inventory.cancelled_orders (order_id) VALUES ({orderId}) ON CONFLICT (order_id) DO NOTHING",
            cancellationToken);

    internal async Task<IReadOnlyDictionary<Guid, StockItem>> GetStockItemsForUpdateAsync(
        IReadOnlyCollection<Guid> productIds,
        CancellationToken cancellationToken = default)
    {
        if (productIds.Count == 0)
        {
            return new Dictionary<Guid, StockItem>();
        }

        Guid[] orderedIds = productIds.OrderBy(id => id).ToArray();

        List<StockItem> locked = await StockItems
            .FromSql(
                $"SELECT *, xmin FROM inventory.stock_items WHERE product_id = ANY({orderedIds}) ORDER BY product_id FOR UPDATE")
            .ToListAsync(cancellationToken);

        return locked.ToDictionary(s => s.ProductId);
    }

    internal Task<PurchaseOrder?> GetPurchaseOrderForUpdateAsync(Guid id, CancellationToken cancellationToken) =>
        PurchaseOrders
            .FromSql($"SELECT *, xmin FROM inventory.purchase_orders WHERE id = {id} FOR UPDATE")
            .SingleOrDefaultAsync(cancellationToken);

    protected override void OnModelCreating(ModelBuilder modelBuilder)
    {
        modelBuilder.HasDefaultSchema(Schemas.Inventory);
        modelBuilder.SharedTypeEntity<Dictionary<string, object>>("CancelledOrder", table =>
        {
            table.ToTable("cancelled_orders");
            table.IndexerProperty<Guid>("OrderId").HasColumnName("order_id").ValueGeneratedNever();
            table.HasKey("OrderId");
        });

        modelBuilder.ApplyConfiguration(new OutboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new OutboxMessageConsumerConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConsumerConfiguration());

        modelBuilder.ApplyConfiguration(new StockItemConfiguration());
        modelBuilder.ApplyConfiguration(new PurchaseOrderConfiguration());
        modelBuilder.ApplyConfiguration(new PurchaseOrderReceiptConfiguration());
        modelBuilder.ApplyConfiguration(new StockMovementConfiguration());
        modelBuilder.ApplyConfiguration(new StockReservationConfiguration());
        modelBuilder.ApplyConfiguration(new StockReservationLineConfiguration());
    }
}
