using System;
using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace Orbit.Modules.Inventory.Infrastructure.Database.Migrations;

/// <inheritdoc />
public partial class _20261202105254_InitialCreate : Migration
{
    /// <inheritdoc />
    protected override void Up(MigrationBuilder migrationBuilder)
    {
        migrationBuilder.EnsureSchema(
            name: "inventory");

        migrationBuilder.CreateTable(
            name: "inbox_message_consumers",
            schema: "inventory",
            columns: table => new
            {
                inbox_message_id = table.Column<Guid>(type: "uuid", nullable: false),
                name = table.Column<string>(type: "character varying(500)", maxLength: 500, nullable: false)
            },
            constraints: table =>
            {
                table.PrimaryKey("pk_inbox_message_consumers", x => new { x.inbox_message_id, x.name });
            });

        migrationBuilder.CreateTable(
            name: "inbox_messages",
            schema: "inventory",
            columns: table => new
            {
                id = table.Column<Guid>(type: "uuid", nullable: false),
                type = table.Column<string>(type: "character varying(300)", maxLength: 300, nullable: false),
                content = table.Column<string>(type: "jsonb", nullable: false),
                occurred_on_utc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                processed_on_utc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
            },
            constraints: table =>
            {
                table.PrimaryKey("pk_inbox_messages", x => x.id);
            });

        migrationBuilder.CreateTable(
            name: "outbox_message_consumers",
            schema: "inventory",
            columns: table => new
            {
                outbox_message_id = table.Column<Guid>(type: "uuid", nullable: false),
                name = table.Column<string>(type: "character varying(500)", maxLength: 500, nullable: false)
            },
            constraints: table =>
            {
                table.PrimaryKey("pk_outbox_message_consumers", x => new { x.outbox_message_id, x.name });
            });

        migrationBuilder.CreateTable(
            name: "outbox_messages",
            schema: "inventory",
            columns: table => new
            {
                id = table.Column<Guid>(type: "uuid", nullable: false),
                type = table.Column<string>(type: "character varying(300)", maxLength: 300, nullable: false),
                content = table.Column<string>(type: "jsonb", nullable: false),
                trace_parent = table.Column<string>(type: "character varying(128)", maxLength: 128, nullable: true),
                occurred_on_utc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                processed_on_utc = table.Column<DateTime>(type: "timestamp with time zone", nullable: true),
                error = table.Column<string>(type: "character varying(2000)", maxLength: 2000, nullable: true)
            },
            constraints: table =>
            {
                table.PrimaryKey("pk_outbox_messages", x => x.id);
            });

        migrationBuilder.CreateTable(
            name: "stock_items",
            schema: "inventory",
            columns: table => new
            {
                id = table.Column<Guid>(type: "uuid", nullable: false),
                product_id = table.Column<Guid>(type: "uuid", nullable: false),
                sku = table.Column<string>(type: "character varying(40)", maxLength: 40, nullable: false),
                product_name = table.Column<string>(type: "character varying(200)", maxLength: 200, nullable: false),
                quantity_on_hand = table.Column<int>(type: "integer", nullable: false),
                quantity_reserved = table.Column<int>(type: "integer", nullable: false),
                reorder_threshold = table.Column<int>(type: "integer", nullable: false),
                is_discontinued = table.Column<bool>(type: "boolean", nullable: false),
                updated_at_utc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                xmin = table.Column<uint>(type: "xid", rowVersion: true, nullable: false)
            },
            constraints: table =>
            {
                table.PrimaryKey("pk_stock_items", x => x.id);
            });

        migrationBuilder.CreateTable(
            name: "stock_movements",
            schema: "inventory",
            columns: table => new
            {
                id = table.Column<Guid>(type: "uuid", nullable: false),
                stock_item_id = table.Column<Guid>(type: "uuid", nullable: false),
                product_id = table.Column<Guid>(type: "uuid", nullable: false),
                sku = table.Column<string>(type: "character varying(40)", maxLength: 40, nullable: false),
                movement_type = table.Column<string>(type: "character varying(30)", maxLength: 30, nullable: false),
                quantity_delta = table.Column<int>(type: "integer", nullable: false),
                reference = table.Column<string>(type: "character varying(250)", maxLength: 250, nullable: false),
                occurred_at_utc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
            },
            constraints: table =>
            {
                table.PrimaryKey("pk_stock_movements", x => x.id);
            });

        migrationBuilder.CreateTable(
            name: "stock_reservations",
            schema: "inventory",
            columns: table => new
            {
                id = table.Column<Guid>(type: "uuid", nullable: false),
                order_id = table.Column<Guid>(type: "uuid", nullable: false),
                order_number = table.Column<string>(type: "character varying(40)", maxLength: 40, nullable: false),
                recipient_name = table.Column<string>(type: "character varying(200)", maxLength: 200, nullable: false),
                shipping_street = table.Column<string>(type: "character varying(250)", maxLength: 250, nullable: false),
                shipping_city = table.Column<string>(type: "character varying(100)", maxLength: 100, nullable: false),
                shipping_country = table.Column<string>(type: "character varying(100)", maxLength: 100, nullable: false),
                shipping_postal_code = table.Column<string>(type: "character varying(30)", maxLength: 30, nullable: false),
                status = table.Column<string>(type: "character varying(30)", maxLength: 30, nullable: false),
                rejection_reason = table.Column<string>(type: "character varying(1000)", maxLength: 1000, nullable: true),
                created_at_utc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                updated_at_utc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
            },
            constraints: table =>
            {
                table.PrimaryKey("pk_stock_reservations", x => x.id);
            });

        migrationBuilder.CreateTable(
            name: "stock_reservation_lines",
            schema: "inventory",
            columns: table => new
            {
                id = table.Column<Guid>(type: "uuid", nullable: false),
                stock_reservation_id = table.Column<Guid>(type: "uuid", nullable: false),
                product_id = table.Column<Guid>(type: "uuid", nullable: false),
                sku = table.Column<string>(type: "character varying(40)", maxLength: 40, nullable: false),
                product_name = table.Column<string>(type: "character varying(200)", maxLength: 200, nullable: false),
                quantity = table.Column<int>(type: "integer", nullable: false)
            },
            constraints: table =>
            {
                table.PrimaryKey("pk_stock_reservation_lines", x => x.id);
                table.ForeignKey(
                    name: "fk_stock_reservation_lines_stock_reservations_stock_reservatio",
                    column: x => x.stock_reservation_id,
                    principalSchema: "inventory",
                    principalTable: "stock_reservations",
                    principalColumn: "id",
                    onDelete: ReferentialAction.Cascade);
            });

        migrationBuilder.CreateIndex(
            name: "ix_outbox_messages_processed_on_utc_occurred_on_utc",
            schema: "inventory",
            table: "outbox_messages",
            columns: new[] { "processed_on_utc", "occurred_on_utc" });

        migrationBuilder.CreateIndex(
            name: "ix_stock_items_product_id",
            schema: "inventory",
            table: "stock_items",
            column: "product_id",
            unique: true);

        migrationBuilder.CreateIndex(
            name: "ix_stock_items_sku",
            schema: "inventory",
            table: "stock_items",
            column: "sku",
            unique: true);

        migrationBuilder.CreateIndex(
            name: "ix_stock_movements_product_id_occurred_at_utc",
            schema: "inventory",
            table: "stock_movements",
            columns: new[] { "product_id", "occurred_at_utc" });

        migrationBuilder.CreateIndex(
            name: "ix_stock_reservation_lines_stock_reservation_id",
            schema: "inventory",
            table: "stock_reservation_lines",
            column: "stock_reservation_id");

        migrationBuilder.CreateIndex(
            name: "ix_stock_reservations_order_id",
            schema: "inventory",
            table: "stock_reservations",
            column: "order_id",
            unique: true);
    }

    /// <inheritdoc />
    protected override void Down(MigrationBuilder migrationBuilder)
    {
        migrationBuilder.DropTable(
            name: "inbox_message_consumers",
            schema: "inventory");

        migrationBuilder.DropTable(
            name: "inbox_messages",
            schema: "inventory");

        migrationBuilder.DropTable(
            name: "outbox_message_consumers",
            schema: "inventory");

        migrationBuilder.DropTable(
            name: "outbox_messages",
            schema: "inventory");

        migrationBuilder.DropTable(
            name: "stock_items",
            schema: "inventory");

        migrationBuilder.DropTable(
            name: "stock_movements",
            schema: "inventory");

        migrationBuilder.DropTable(
            name: "stock_reservation_lines",
            schema: "inventory");

        migrationBuilder.DropTable(
            name: "stock_reservations",
            schema: "inventory");
    }
}
