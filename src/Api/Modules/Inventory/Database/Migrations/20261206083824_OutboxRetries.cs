using System;
using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace ModularMonolith.Modules.Inventory.Database.Migrations;

/// <inheritdoc />
public partial class _20261206083824_OutboxRetries : Migration
{
    /// <inheritdoc />
    protected override void Up(MigrationBuilder migrationBuilder)
    {
        migrationBuilder.AddColumn<int>(
            name: "attempt_count",
            schema: "inventory",
            table: "outbox_messages",
            type: "integer",
            nullable: false,
            defaultValue: 0);

        migrationBuilder.AddColumn<DateTime>(
            name: "next_attempt_on_utc",
            schema: "inventory",
            table: "outbox_messages",
            type: "timestamp with time zone",
            nullable: true);
    }

    /// <inheritdoc />
    protected override void Down(MigrationBuilder migrationBuilder)
    {
        migrationBuilder.DropColumn(
            name: "attempt_count",
            schema: "inventory",
            table: "outbox_messages");

        migrationBuilder.DropColumn(
            name: "next_attempt_on_utc",
            schema: "inventory",
            table: "outbox_messages");
    }
}
