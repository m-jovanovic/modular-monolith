using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace ModularMonolith.Modules.Inventory.Database.Migrations;

/// <inheritdoc />
public partial class _20261208115348_DropDuplicateStockItemProductIdIndex : Migration
{
    /// <inheritdoc />
    protected override void Up(MigrationBuilder migrationBuilder)
    {
        // PostgreSQL bound the purchase-order foreign key to whichever unique index on product_id it found first,
        // so detach it, drop the duplicate, and re-attach it to the remaining ak_stock_items_product_id key.
        migrationBuilder.DropForeignKey(
            name: "fk_purchase_orders_stock_items_product_id",
            schema: "inventory",
            table: "purchase_orders");

        migrationBuilder.DropIndex(
            name: "ix_stock_items_product_id",
            schema: "inventory",
            table: "stock_items");

        migrationBuilder.AddForeignKey(
            name: "fk_purchase_orders_stock_items_product_id",
            schema: "inventory",
            table: "purchase_orders",
            column: "product_id",
            principalSchema: "inventory",
            principalTable: "stock_items",
            principalColumn: "product_id",
            onDelete: ReferentialAction.Restrict);
    }

    /// <inheritdoc />
    protected override void Down(MigrationBuilder migrationBuilder)
    {
        migrationBuilder.DropForeignKey(
            name: "fk_purchase_orders_stock_items_product_id",
            schema: "inventory",
            table: "purchase_orders");

        migrationBuilder.CreateIndex(
            name: "ix_stock_items_product_id",
            schema: "inventory",
            table: "stock_items",
            column: "product_id",
            unique: true);

        migrationBuilder.AddForeignKey(
            name: "fk_purchase_orders_stock_items_product_id",
            schema: "inventory",
            table: "purchase_orders",
            column: "product_id",
            principalSchema: "inventory",
            principalTable: "stock_items",
            principalColumn: "product_id",
            onDelete: ReferentialAction.Restrict);
    }
}
