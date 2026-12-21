# Agentic Software Factory Guide

This repository is designed so AI coding agents (Google Antigravity, Claude Code, Cursor, Codex, GitHub Copilot) can build features, add modules, or re-target the entire repository to a new domain with deterministic guardrails.

## 1. Where a rule lives

A rule that a machine can check is a check, not an instruction. Agents usually follow instructions, but a failing test always stops them.

| What | Where | When an agent meets it |
| :--- | :--- | :--- |
| Module boundaries, layers, schema ownership | Architecture tests and the SQL audit in every runtime, run by `./scripts/verify.sh` and CI | When a change breaks one |
| One migration per module, generated schema files, formatting, commit authorship | `.githooks/`, `.claude/hooks/`, CI | Before an edit or commit |
| Judgment calls: event order, locking, when to copy data | [AGENTS.md](../AGENTS.md) | Every session |
| Rules for one area | [.NET modules](../runtimes/dotnet/src/Api/Modules/AGENTS.md), [web/](../web/AGENTS.md) | When it works there |
| Multi-step jobs | `.agents/skills/`: `database-migrations`, `scaffold-module`, `domain-adaptation`, `observe-telemetry` | When the task matches |

Before you add a line to `AGENTS.md`, ask whether an agent could find it out by reading the code, and whether a test could enforce it instead. If either is true, leave it out.

## 2. Example Agent Prompts

### Add a Feature Slice Inside an Existing Module
> *"Add a `SetWarehouseReorderThreshold` command and `PUT /api/inventory/stock/{productId}/threshold` endpoint in the Inventory module, expose it in the Inventory tab of `web`, and verify all quality gates."*

### Add a Brand-New Bounded Context Module
> *"Use the `scaffold-module` skill to add a `Billing` module (`billing` schema) that subscribes to `OrderStockReservedIntegrationEvent` to issue an invoice and `OrderCancelledIntegrationEvent` to void unpaid invoices. Include EF Core migrations, architecture test registration, and PostgreSQL integration tests."*

### Re-Target the Baseline to a New Product Domain
> *"Use the `domain-adaptation` skill to transform this baseline into `PulseClinic`, a multi-clinic Healthcare Scheduling & Billing SaaS with modules `Users`, `Clinics`, `Appointments`, and `Billing`. Preserve `ModularMonolith.Common`, the event bus with its outbox and inbox, schema-per-module guardrails, Docker Compose setup, and adapt the React + TailwindCSS UI."*

## 3. Compatibility Across Coding Agents

- **Codex, Cursor, Copilot, OpenCode and others** read `AGENTS.md`, and most find `.agents/skills/` on their own.
- **Claude Code** reads `CLAUDE.md`, so each `AGENTS.md` has a one-line `CLAUDE.md` beside it that imports it. It lists skills only from `.claude/skills/`, where each entry points to the playbook in `.agents/skills/`. When you change a skill's name or description, change both; a CLI test compares them.
