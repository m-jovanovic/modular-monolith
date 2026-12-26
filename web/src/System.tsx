import { useEffect, useState } from 'react';
import {
  api,
  type ArchitectureSnapshot,
  type DeadLetterItem,
  type FailedOutboxMessage,
  type Order,
  type ReadinessReport
} from './api';
import { ActionForm, Badge, Empty, LoadError, Title, type ScreenProps } from './ui';
import { onePage, useList } from './workspace';

const delay = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

export default function System({
  token,
  version,
  can,
  done,
  seeded
}: ScreenProps & { seeded: boolean }) {
  const categories = useList('categories', version, () => onePage(api.getCategories()));
  const category = categories.loaded?.rows[0];
  const [arch, setArch] = useState<ArchitectureSnapshot>();
  const [deadLetters, setDeadLetters] = useState<DeadLetterItem[]>([]);
  const [failedEvents, setFailedEvents] = useState<FailedOutboxMessage[]>([]);
  const [ready, setReady] = useState<ReadinessReport>();
  const [error, setError] = useState('');
  const [revision, reload] = useState(0);
  const [results, setResults] = useState<Order[]>([]);
  useEffect(() => {
    let active = true;
    Promise.all([
      api.getArchitecture(),
      api.getReadiness(),
      api.getDeadLetters(token),
      api.getFailedOutbox(token)
    ])
      .then(([snapshot, health, undelivered, failed]) => {
        if (active) {
          setArch(snapshot);
          setDeadLetters(undelivered);
          setFailedEvents(failed);
          setReady(health);
          setError('');
        }
      })
      .catch((e: Error) => {
        if (active) setError(e.message);
      });
    return () => {
      active = false;
    };
  }, [revision, token]);
  const recovered = async (message: string) => {
    done(message);
    // The outbox and the consumers work in the background, so give them a moment before reading their state.
    await delay(500);
    reload((n) => n + 1);
  };
  return (
    <>
      <Title
        title="System diagnostics"
        description="Service readiness, event delivery and recovery."
      >
        <button className="secondary" onClick={() => reload((n) => n + 1)}>
          Refresh diagnostics
        </button>
      </Title>
      <LoadError lists={[categories]} />
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
      {ready && (
        <section className="panel">
          <div className="panel-heading">
            <h2>Readiness</h2>
            <Badge status={ready.status} />
          </div>
          <div className="diagnostics-grid">
            {ready.checks.map((c) => (
              <div key={c.name}>
                <strong>{c.name}</strong>
                <small>
                  {c.status} · {c.durationMs} ms
                </small>
              </div>
            ))}
          </div>
        </section>
      )}
      {arch && (
        <section className="panel">
          <div className="panel-heading">
            <h2>Event subscriptions</h2>
            <span>
              {arch.runtime} · {arch.messagingTransport}
            </span>
          </div>
          <div className="scroll-table">
            <table>
              <thead>
                <tr>
                  <th>Subscription</th>
                  <th>Pending</th>
                  <th>Delivered</th>
                  <th>Retries</th>
                  <th>Dead letters</th>
                </tr>
              </thead>
              <tbody>
                {arch.eventBus.subscriptions.map((s) => (
                  <tr key={s.subscriptionName}>
                    <td>
                      {s.subscriptionName}
                      <small>{s.topicName}</small>
                    </td>
                    <td>{s.pendingMessages}</td>
                    <td>{s.deliveredCount}</td>
                    <td>{s.retriedCount}</td>
                    <td>{s.deadLetteredCount}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {arch.eventBus.subscriptions
            .filter((s) => s.deadLetterQueueMessages > 0)
            .map((s) => (
              <div className="detail" key={s.subscriptionName}>
                <strong>{s.subscriptionName}</strong>
                <p>Messages in the RabbitMQ dead-letter queue: {s.deadLetterQueueMessages}</p>
                {can('system:manage') && (
                  <ActionForm
                    submit="Move back to queue"
                    done={recovered}
                    save={async () => {
                      const { moved } = await api.redriveSubscription(s.subscriptionName, token);
                      return `Messages moved back to the queue: ${moved}.`;
                    }}
                  />
                )}
              </div>
            ))}
          <div className="panel-heading">
            <h3>Dead letters</h3>
          </div>
          {deadLetters.length ? (
            deadLetters.map((d) => (
              <div className="detail" key={d.id}>
                <strong>{d.subscriptionName}</strong>
                <p>{d.errorMessage}</p>
                {can('system:manage') && (
                  <ActionForm
                    submit="Replay message"
                    done={(m) => {
                      done(m);
                      reload((n) => n + 1);
                    }}
                    save={async () => {
                      await api.replayDeadLetter(d.id, token);
                      return 'Message replayed.';
                    }}
                  />
                )}
              </div>
            ))
          ) : (
            <Empty>No messages awaiting replay.</Empty>
          )}
        </section>
      )}
      {arch && (
        <section className="panel">
          <div className="panel-heading">
            <h2>Failed events</h2>
          </div>
          {failedEvents.length ? (
            failedEvents.map((m) => (
              <div className="detail" key={m.id}>
                <strong>
                  {m.module} · {m.type}
                </strong>
                <p>{m.error}</p>
                <small>
                  Failed attempts: {m.attempts}.{' '}
                  {m.isParked ? 'Stopped until someone retries it.' : 'Will be retried automatically.'}
                </small>
                {can('system:manage') && (
                  <ActionForm
                    submit="Retry event"
                    done={recovered}
                    save={async () => {
                      await api.retryOutboxMessage(m.module, m.id, token);
                      return 'Event queued for another attempt.';
                    }}
                  />
                )}
              </div>
            ))
          ) : (
            <Empty>Every event has been published.</Empty>
          )}
        </section>
      )}
      {seeded && can('catalog:modify') && can('inventory:modify') && can('orders:create') && category && (
        <details className="panel diagnostic-lab">
          <summary>Concurrent checkout test</summary>
          <ActionForm
            submit="Run checkout test"
            done={done}
            save={async () => {
              const sku = 'RACE-' + crypto.randomUUID().slice(0, 8).toUpperCase();
              const { productId } = await api.createProduct(
                {
                  categoryId: category.id,
                  sku,
                  name: 'Allocation test ' + sku,
                  description: 'Single-unit reservation check',
                  unitPrice: 1,
                  currency: 'USD',
                  weightGrams: 1,
                  publishImmediately: true
                },
                token
              );
              for (let attempt = 0; attempt < 20; attempt++) {
                if (await api.getStockItem(productId).then(() => true, () => false)) break;
                await delay(200);
              }
              await api.adjustStock(
                productId,
                { quantityDelta: 1, reorderThreshold: 0, reason: 'Opening stock' },
                token
              );
              const submitted = await Promise.all(
                ['A', 'B', 'C', 'D'].map((name) =>
                  api.placeOrder(
                    {
                      recipientName: 'Reservation test ' + name,
                      shippingStreet: '100 Test Way',
                      shippingCity: 'Seattle',
                      shippingCountry: 'USA',
                      shippingPostalCode: '98101',
                      items: [{ productId, quantity: 1 }]
                    },
                    token
                  )
                )
              );
              let orders: Order[] = [];
              for (let attempt = 0; attempt < 12; attempt++) {
                orders = await Promise.all(
                  submitted.map((o) => api.getOrderById(o.orderId, token))
                );
                if (orders.every((o) => o.status !== 'PendingStock')) break;
                await delay(250);
              }
              setResults(orders);
              return 'Checkout test finished.';
            }}
          >
            <p>Creates one single-unit SKU and four competing customer orders in this workspace.</p>
          </ActionForm>
          {results.map((o) => (
            <div key={o.id} className="record-id">
              {o.orderNumber}
              <Badge status={o.status} />
            </div>
          ))}
        </details>
      )}
    </>
  );
}
