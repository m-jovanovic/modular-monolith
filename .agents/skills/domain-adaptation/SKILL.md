---
name: domain-adaptation
description: Turn this template into another product by replacing the sample commerce modules with your own domain, or bring its module boundaries to an existing codebase.
---

# Adapt the template to another domain

## Agree on the modules first

Write down each module's name, schema, aggregates, the rule that needs a lock, the events it publishes and the events it listens to. Use `DOMAIN_BRIEF.md` if the repository has one. Show this to the user before you delete or build anything: module boundaries are the expensive thing to change later.

- Split by business decision, not by table. Three to seven modules is typical.
- If two modules must change in one transaction, they are probably one module.
- When a module can refuse something another module already accepted, it needs an event that says so, and the first module needs a state to go back to.

## Replace the sample modules

1. Keep the common code, the gateway, the test projects and the `users` module (accounts, roles, permissions). Change only its roles and permission codes.
2. Build the first new module with the `scaffold-module` skill while the samples are still there to copy from. Get it through the verify script.
3. Delete `catalog`, `inventory`, `orders` and `shipments`: their folders, everything that searching for their names finds (host wiring, demo seed, tests), and their screens and API calls in `web/`.
4. Add the remaining modules one at a time, with the verify script passing after each.

The conformance suite tests the sample shop. Rewrite it for the new domain or remove it, and tell the user which you did.

## Bring the boundaries to an existing codebase

1. Add the architecture and SQL tests first, with today's violations listed as known exceptions. New code can't add more, and the list shows what is left.
2. Move one module at a time, starting with the one that has the fewest incoming references: give it its own schema, replace joins into its tables with a local copy fed by events or a read-only call through its contracts, then remove its exceptions.
3. Take the outbox, inbox and event bus from this template's common code when the first event crosses a boundary, not before.
