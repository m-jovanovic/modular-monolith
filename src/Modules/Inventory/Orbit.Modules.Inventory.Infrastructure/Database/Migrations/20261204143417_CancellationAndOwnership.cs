using System;
using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace Orbit.Modules.Inventory.Infrastructure.Database.Migrations;

/// <inheritdoc />
public partial class _20261204143417_CancellationAndOwnership : Migration
{
    /// <inheritdoc />
    protected override void Up(MigrationBuilder migrationBuilder)
    {
        // Another Orbit runtime may already have applied these shared-schema changes.
        migrationBuilder.Sql(
            """
            CREATE TABLE IF NOT EXISTS inventory.cancelled_orders (order_id uuid PRIMARY KEY);
            """);
    }

    /// <inheritdoc />
    protected override void Down(MigrationBuilder migrationBuilder)
    {
        migrationBuilder.DropTable(
            name: "cancelled_orders",
            schema: "inventory");
    }
}
