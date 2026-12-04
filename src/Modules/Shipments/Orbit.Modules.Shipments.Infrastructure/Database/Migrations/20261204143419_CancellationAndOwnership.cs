using System;
using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace Orbit.Modules.Shipments.Infrastructure.Database.Migrations;

/// <inheritdoc />
public partial class _20261204143419_CancellationAndOwnership : Migration
{
    /// <inheritdoc />
    protected override void Up(MigrationBuilder migrationBuilder)
    {
        // Another Orbit runtime may already have applied these shared-schema changes.
        migrationBuilder.Sql(
            """
            CREATE TABLE IF NOT EXISTS shipments.cancelled_orders (order_id uuid PRIMARY KEY);
            ALTER TABLE shipments.shipments ADD COLUMN IF NOT EXISTS customer_id uuid;
            CREATE INDEX IF NOT EXISTS ix_shipments_customer_id_created_at_utc
                ON shipments.shipments (customer_id, created_at_utc);
            """);
    }

    /// <inheritdoc />
    protected override void Down(MigrationBuilder migrationBuilder)
    {
        migrationBuilder.DropTable(
            name: "cancelled_orders",
            schema: "shipments");

        migrationBuilder.DropIndex(
            name: "ix_shipments_customer_id_created_at_utc",
            schema: "shipments",
            table: "shipments");

        migrationBuilder.DropColumn(
            name: "customer_id",
            schema: "shipments",
            table: "shipments");
    }
}
