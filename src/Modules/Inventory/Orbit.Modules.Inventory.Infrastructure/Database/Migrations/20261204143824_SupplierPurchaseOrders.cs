using System;
using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace Orbit.Modules.Inventory.Infrastructure.Database.Migrations;

/// <inheritdoc />
public partial class _20261204143824_SupplierPurchaseOrders : Migration
{
    /// <inheritdoc />
    protected override void Up(MigrationBuilder migrationBuilder)
    {
        migrationBuilder.AddUniqueConstraint(
            name: "ak_stock_items_product_id",
            schema: "inventory",
            table: "stock_items",
            column: "product_id");

        migrationBuilder.CreateTable(
            name: "purchase_orders",
            schema: "inventory",
            columns: table => new
            {
                id = table.Column<Guid>(type: "uuid", nullable: false),
                product_id = table.Column<Guid>(type: "uuid", nullable: false),
                supplier = table.Column<string>(type: "character varying(120)", maxLength: 120, nullable: false),
                ordered_quantity = table.Column<int>(type: "integer", nullable: false),
                received_quantity = table.Column<int>(type: "integer", nullable: false),
                status = table.Column<string>(type: "character varying(30)", maxLength: 30, nullable: false),
                created_at_utc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                updated_at_utc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                xmin = table.Column<uint>(type: "xid", rowVersion: true, nullable: false)
            },
            constraints: table =>
            {
                table.PrimaryKey("pk_purchase_orders", x => x.id);
                table.CheckConstraint("purchase_orders_ordered_quantity_check", "ordered_quantity BETWEEN 1 AND 1000000");
                table.CheckConstraint("purchase_orders_received_quantity_check", "received_quantity BETWEEN 0 AND ordered_quantity");
                table.CheckConstraint("purchase_orders_status_check", "status IN ('Open', 'PartiallyReceived', 'Received', 'Cancelled')");
                table.ForeignKey(
                    name: "fk_purchase_orders_stock_items_product_id",
                    column: x => x.product_id,
                    principalSchema: "inventory",
                    principalTable: "stock_items",
                    principalColumn: "product_id",
                    onDelete: ReferentialAction.Restrict);
            });

        migrationBuilder.CreateTable(
            name: "purchase_order_receipts",
            schema: "inventory",
            columns: table => new
            {
                purchase_order_id = table.Column<Guid>(type: "uuid", nullable: false),
                receipt_reference = table.Column<string>(type: "character varying(100)", maxLength: 100, nullable: false),
                quantity = table.Column<int>(type: "integer", nullable: false)
            },
            constraints: table =>
            {
                table.PrimaryKey("pk_purchase_order_receipts", x => new { x.purchase_order_id, x.receipt_reference });
                table.CheckConstraint("purchase_order_receipts_quantity_check", "quantity BETWEEN 1 AND 1000000");
                table.ForeignKey(
                    name: "fk_purchase_order_receipts_purchase_orders_purchase_order_id",
                    column: x => x.purchase_order_id,
                    principalSchema: "inventory",
                    principalTable: "purchase_orders",
                    principalColumn: "id",
                    onDelete: ReferentialAction.Cascade);
            });

        migrationBuilder.CreateIndex(
            name: "ix_purchase_orders_created_at_utc",
            schema: "inventory",
            table: "purchase_orders",
            column: "created_at_utc");

        migrationBuilder.CreateIndex(
            name: "ix_purchase_orders_product_id",
            schema: "inventory",
            table: "purchase_orders",
            column: "product_id");
    }

    /// <inheritdoc />
    protected override void Down(MigrationBuilder migrationBuilder)
    {
        migrationBuilder.DropTable(
            name: "purchase_order_receipts",
            schema: "inventory");

        migrationBuilder.DropTable(
            name: "purchase_orders",
            schema: "inventory");

        migrationBuilder.DropUniqueConstraint(
            name: "ak_stock_items_product_id",
            schema: "inventory",
            table: "stock_items");
    }
}
