# .NET modules

- **EF Core only defines the schema and the migration.** At runtime, writes use the module's `<Module>Db` class (hand-written SQL inside `db.Session.InTransactionAsync(...)`), and reads use Dapper on `NpgsqlDataSource`. Never save through a `DbContext`.
- `<Module>Db` moves an aggregate's domain events into the outbox when it writes the aggregate. Use it for every write, or the events are lost.
- Nothing is found by scanning. Register each handler, validator, domain event handler and endpoint in `<Module>Module.cs`: a missing registration compiles and only fails at runtime.
- Subscribe with `services.AddIdempotentIntegrationEventHandler<TEvent, THandler, TDbContext>("<consumer_schema>.<kebab-topic>")`. When the command it calls fails, throw `AppException`, so the bus retries it.
- For many child rows, use `INSERT ... SELECT unnest(@Ids), unnest(@Names)`. The SQL test rejects `FROM unnest(...)`.
- Take the time from `TimeProvider`.
- In integration tests, wait for events with `factory.WaitForAsyncProcessingAsync()`, never with a sleep. It also fails on dead letters. A rule about contended rows needs a test with concurrent requests.
- Write with `DbSession.WriteAsync` when the use case does not look at the result: queued writes share one round trip with the next statement or the COMMIT.
- A subscriber that builds up a backlog can implement `IGroupedIntegrationEventHandler<TEvent>`, so waiting events share one commit. `LockAsync` must take every lock `Handle` takes, sorted, or two groups deadlock.
