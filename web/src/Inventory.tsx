import { memo, useCallback, useEffect, useState } from 'react';
import {
  ArrowRight,
  Boxes,
  ChevronRight,
  ClipboardList,
  PackagePlus,
  Plus,
  TriangleAlert,
  Truck
} from 'lucide-react';
import { api, type PurchaseOrder, type StockItem, type StockMovement } from './api';
import {
  ActionForm,
  Badge,
  date,
  Empty,
  Fact,
  field,
  Filter,
  Listing,
  LoadError,
  matches,
  Modal,
  number,
  poNumber,
  ProductMark,
  ProductPicker,
  RowLink,
  SearchBox,
  Title,
  words,
  type ScreenProps
} from './ui';
import { everyPage, isOutstanding, latest, onePage, shown, typingPause, useList } from './workspace';

function stockStatus(item: StockItem) {
  if (item.isDiscontinued) return 'Discontinued';
  if (item.availableQuantity === 0) return 'Out of stock';
  return item.isLowStock ? 'Low stock' : 'In stock';
}

/** "Out of stock" is OutOfStock to the server. */
const stockStatusCode = (status: string) =>
  status.replace(/ (.)/g, (_, letter: string) => letter.toUpperCase());

/** A total, or a dash as long as it is unknown. */
const whole = (value: number | null | undefined) => (value == null ? '–' : number(value));

function PurchaseForm({ token, done, initial }: ScreenProps & { initial?: StockItem }) {
  return (
    <ActionForm
      submit="Create purchase order"
      done={done}
      save={async (form) => {
        const result = await api.createPurchaseOrder(
          field(form, 'productId'),
          field(form, 'supplier'),
          Number(form.get('quantity')),
          token
        );
        return poNumber(result.purchaseOrderId) + ' created.';
      }}
    >
      <ProductPicker
        name="productId"
        initial={
          initial && { id: initial.productId, label: initial.productName + ' · ' + initial.sku }
        }
      />
      <label>
        Supplier
        <input name="supplier" required pattern=".{1,120}" title="Up to 120 characters" />
      </label>
      <label>
        Quantity ordered
        <input name="quantity" type="number" min="1" max="1000000" step="1" required />
      </label>
    </ActionForm>
  );
}

// Memoized like the other rows: a key press or a dialog must not render thousands of rows again.
const StockRow = memo(function StockRow({
  item: s,
  select
}: {
  item: StockItem;
  select: (s: StockItem) => void;
}) {
  return (
    <tr>
      <td>
        <button className="product-cell" onClick={() => select(s)}>
          <ProductMark sku={s.sku} />
          <span>
            <strong>{s.productName}</strong>
            <small className="mono">{s.sku}</small>
          </span>
        </button>
      </td>
      <td className="numeric">{number(s.quantityOnHand)}</td>
      <td className="numeric subdued">{number(s.quantityReserved)}</td>
      <td className="numeric strong">{number(s.availableQuantity)}</td>
      <td>
        <Badge status={stockStatus(s)} />
      </td>
      <td>
        <button
          className="icon-button"
          aria-label={'View ' + s.sku}
          onClick={() => select(s)}
        >
          <ChevronRight size={16} />
        </button>
      </td>
    </tr>
  );
});

function StockTable({ stock, select }: { stock: StockItem[]; select: (s: StockItem) => void }) {
  return (
    <table className="stock-table">
      <thead>
        <tr>
          <th>Product / SKU</th>
          <th className="numeric">On hand</th>
          <th className="numeric">Reserved</th>
          <th className="numeric">Available</th>
          <th>Stock status</th>
          <th aria-label="Details" />
        </tr>
      </thead>
      <tbody>
        {stock.map((s) => (
          <StockRow key={s.productId} item={s} select={select} />
        ))}
      </tbody>
    </table>
  );
}

function StockDetail({ stock, ...props }: ScreenProps & { stock: StockItem }) {
  const [action, setAction] = useState('');
  const [movements, setMovements] = useState<StockMovement[]>();
  const [movementError, setMovementError] = useState(false);
  const canRead = props.can('inventory:read');
  const purchases = useList(
    'purchase orders',
    props.version,
    (_, signal) =>
      onePage(
        everyPage((page) =>
          api.getPurchaseOrders(
            props.token,
            { page, status: 'Outstanding', search: stock.sku },
            signal
          )
        )
      ),
    { enabled: props.can('inventory:modify') }
  );
  const ordered = purchases.loaded?.rows
    // The search also finds SKUs that contain this one.
    .filter((p) => p.productId === stock.productId)
    .reduce((units, p) => units + p.orderedQuantity - p.receivedQuantity, 0);
  useEffect(() => {
    let current = true;
    if (canRead)
      api
        .getMovements(props.token, stock.productId)
        .then((rows) => {
          if (current) setMovements(rows);
        })
        .catch(() => {
          if (current) setMovementError(true);
        });
    return () => {
      current = false;
    };
  }, [props.token, stock.productId, canRead]);
  if (action === 'purchase') return <PurchaseForm {...props} initial={stock} />;
  if (action === 'count')
    return (
      <ActionForm
        submit="Save count"
        done={props.done}
        save={async (f) => {
          await api.adjustStock(
            stock.productId,
            {
              quantityDelta: Number(f.get('delta')),
              reorderThreshold: Number(f.get('reorder')),
              reason: field(f, 'reason')
            },
            props.token
          );
          return 'Count updated for ' + stock.sku + '.';
        }}
      >
        <div className="form-pair">
          <label>
            Change on hand by
            <input name="delta" type="number" defaultValue="0" required />
          </label>
          <label>
            Reorder point
            <input
              name="reorder"
              type="number"
              min="0"
              defaultValue={stock.reorderThreshold}
              required
            />
          </label>
        </div>
        <label>
          Reason
          <input name="reason" required maxLength={250} placeholder="Opening stock" />
        </label>
      </ActionForm>
    );
  if (action === 'adjust')
    return (
      <ActionForm
        submit="Add stock"
        done={props.done}
        save={async (f) => {
          await api.restock(
            stock.productId,
            Number(f.get('quantity')),
            field(f, 'reference'),
            props.token
          );
          return 'Stock added to ' + stock.sku + '.';
        }}
      >
        <label>
          Quantity received
          <input name="quantity" type="number" min="1" required />
        </label>
        <label>
          Reference
          <input name="reference" required maxLength={100} />
        </label>
      </ActionForm>
    );
  return (
    <div className="detail">
      <div className="record-id">
        {stock.sku}
        <Badge status={stockStatus(stock)} />
      </div>
      <dl className="facts">
        <Fact label="On hand">{stock.quantityOnHand}</Fact>
        <Fact label="Reserved">{stock.quantityReserved}</Fact>
        <Fact label="Available">{stock.availableQuantity}</Fact>
        <Fact label="Reorder point">{stock.reorderThreshold}</Fact>
        {props.can('inventory:modify') && (
          <Fact label="On order">{whole(ordered)}</Fact>
        )}
      </dl>
      <LoadError lists={[purchases]} />
      {props.can('inventory:modify') && !stock.isDiscontinued && (
        <div className="buttons">
          <button className="primary" onClick={() => setAction('purchase')}>
            Order stock
          </button>
          <button className="secondary" onClick={() => setAction('adjust')}>
            Add stock directly
          </button>
          <button className="secondary" onClick={() => setAction('count')}>
            Correct count
          </button>
        </div>
      )}
      {canRead && (
        <>
          <h3>Recent movements</h3>
          {movements?.length ? (
            <ul className="activity">
              {movements.map((m) => (
                <li key={m.id}>
                  <div>
                    <strong>{words(m.movementType)}</strong>
                    <small>
                      {m.reference} · {date(m.occurredAtUtc)}
                    </small>
                  </div>
                  <b className="mono">
                    {m.quantityDelta > 0 ? '+' : ''}
                    {m.quantityDelta}
                  </b>
                </li>
              ))}
            </ul>
          ) : (
            <Empty>
              {movementError
                ? 'Could not load recent movements.'
                : movements
                  ? 'No recent movements for this SKU.'
                  : 'Loading recent movements…'}
            </Empty>
          )}
        </>
      )}
    </div>
  );
}

function StockDialog({
  selected,
  close,
  ...props
}: ScreenProps & { selected: StockItem | 'create' | null; close: () => void }) {
  if (!selected) return null;
  const finish = (message: string) => {
    close();
    props.done(message);
  };
  return (
    <Modal
      title={selected === 'create' ? 'New purchase order' : selected.productName}
      close={close}
    >
      {selected === 'create' ? (
        <PurchaseForm {...props} done={finish} />
      ) : (
        <StockDetail {...props} stock={selected} done={finish} />
      )}
    </Modal>
  );
}

export function Overview(props: ScreenProps) {
  const { version, token, can } = props;
  const [selected, setSelected] = useState<StockItem | 'create' | null>(null);
  const stock = useList('stock items', version, (page, signal) =>
    api.getStock({ page, pageSize: 6, lowStockFirst: true }, signal)
  );
  const low = useList('low stock', version, (page, signal) =>
    api.getStock({ page, pageSize: 1, lowStockOnly: true }, signal)
  );
  const pending = useList(
    'shipments',
    version,
    (page, signal) => api.getShipments(token, 'Pending', page, signal, 1),
    { enabled: can('shipments:read') }
  );
  const overview = useList('stock totals', version, () =>
    onePage(api.getInventoryOverview(token).then((totals) => [{ id: 'totals', ...totals }]))
  );
  const totals = overview.loaded?.rows[0];
  const ledger = stock.loaded?.rows ?? [];
  return (
    <>
      <Title
        title="Warehouse overview"
        description="Stock position and open work across your warehouse."
      >
        {can('inventory:modify') && (
          <button className="primary" onClick={() => setSelected('create')}>
            <Plus size={17} />
            Purchase order
          </button>
        )}
      </Title>
      <LoadError lists={[stock, low, pending, overview]} />
      <div className="overview-grid">
        <section className="stock-summary">
          <div className="stock-summary-content">
            <div className="summary-label">
              <Boxes size={16} /> Stock on hand
            </div>
            <div className="hero-number">
              {whole(totals?.quantityOnHand)}
              <span>units</span>
            </div>
            <dl className="summary-stats">
              <Fact label="Available">{whole(totals?.availableQuantity)}</Fact>
              <Fact label="Reserved">{whole(totals?.quantityReserved)}</Fact>
              {can('inventory:modify') && (
                <Fact label="On order">{whole(totals?.quantityOnOrder)}</Fact>
              )}
            </dl>
          </div>
        </section>
        <section className="panel queue">
          <div className="panel-heading">
            <h2>Work queue</h2>
            <ClipboardList size={17} />
          </div>
          <a href="#inventory/low">
            <span className="queue-icon amber">
              <TriangleAlert />
            </span>
            <span>Needs replenishment</span>
            <b>{whole(low.loaded?.total)}</b>
            <ChevronRight />
          </a>
          {can('inventory:modify') && (
            <a href="#purchasing/outstanding">
              <span className="queue-icon blue">
                <PackagePlus />
              </span>
              <span>Awaiting receipt</span>
              <b>{whole(totals?.outstandingPurchaseOrderCount)}</b>
              <ChevronRight />
            </a>
          )}
          {can('shipments:read') && (
            <a href="#shipments/Pending">
              <span className="queue-icon green">
                <Truck />
              </span>
              <span>Ready to pick</span>
              <b>{whole(pending.loaded?.total)}</b>
              <ChevronRight />
            </a>
          )}
        </section>
      </div>
      <section className="panel">
        <div className="panel-heading">
          <div className="heading-count">
            <h2>Stock ledger</h2>
            <span>{whole(stock.loaded?.total)}</span>
          </div>
          <a className="text-link" href="#inventory">
            View inventory <ArrowRight size={15} />
          </a>
        </div>
        {ledger.length ? (
          <div className="scroll-table">
            <StockTable stock={ledger} select={setSelected} />
          </div>
        ) : stock.loaded ? (
          <Empty>No stock items yet.</Empty>
        ) : (
          stock.loading && (
            <div className="loading" role="status">
              Loading stock items…
            </div>
          )
        )}
        {stock.loaded && (
          <div className="table-foot">
            {number(ledger.length)} of {number(stock.loaded.total)} stock items
          </div>
        )}
      </section>
      <StockDialog {...props} selected={selected} close={() => setSelected(null)} />
    </>
  );
}

export function Inventory(props: ScreenProps) {
  const { version, token, can } = props;
  const [selected, setSelected] = useState<StockItem | 'create' | null>(null);
  const [query, setQuery] = useState('');
  const [status, setStatus] = useState(props.filter === 'low' ? 'Needs replenishment' : '');
  const low = status === 'Needs replenishment';
  const search = query.trim();
  const list = useList(
    'stock items',
    version,
    (page, signal) =>
      api.getStock(
        {
          page,
          search,
          lowStockOnly: low,
          lowStockFirst: true,
          status: low ? '' : stockStatusCode(status)
        },
        signal
      ),
    { key: JSON.stringify([search, status]), delay: search ? typingPause : 0 }
  );
  const rows = shown(
    list,
    (s) =>
      matches(query, s.sku, s.productName) &&
      (!status || (low ? s.isLowStock : stockStatus(s) === status))
  );
  const movements = useList('stock movements', version, () => onePage(api.getMovements(token)), {
    enabled: can('inventory:read')
  });
  const movementRows = movements.loaded?.rows ?? [];
  return (
    <>
      <Title
        title="Inventory"
        description="Review stock balances, replenishment needs and recent movements."
      >
        {can('inventory:modify') && (
          <button className="primary" onClick={() => setSelected('create')}>
            <Plus size={17} />
            Purchase order
          </button>
        )}
      </Title>
      <section className="panel">
        <div className="panel-heading">
          <div className="heading-count">
            <h2>Stock items</h2>
            <span>{whole(list.stale ? null : list.loaded?.total)}</span>
          </div>
        </div>
        <div className="toolbar">
          <SearchBox label="Search products or SKUs" value={query} change={setQuery} />
          <Filter
            label="All stock statuses"
            options={[
              'Needs replenishment',
              'In stock',
              'Low stock',
              'Out of stock',
              'Discontinued'
            ]}
            value={status}
            change={setStatus}
          />
        </div>
        <Listing list={list} rows={rows} empty="No stock items match this view.">
          <StockTable stock={rows} select={setSelected} />
        </Listing>
      </section>
      <LoadError lists={[movements]} />
      {can('inventory:read') && (
        <details className="panel diagnostic-lab">
          <summary>Warehouse movement history</summary>
          {movementRows.length ? (
            <div className="scroll-table">
              <table>
                <thead>
                  <tr>
                    <th>Recorded</th>
                    <th>SKU</th>
                    <th>Movement</th>
                    <th>Reference</th>
                    <th className="numeric">Quantity</th>
                  </tr>
                </thead>
                <tbody>
                  {movementRows.map((m) => (
                    <tr key={m.id}>
                      <td>{date(m.occurredAtUtc)}</td>
                      <td className="mono">{m.sku}</td>
                      <td>{words(m.movementType)}</td>
                      <td>{m.reference}</td>
                      <td className="numeric">{m.quantityDelta}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : (
            movements.loaded && <Empty>No stock movements recorded.</Empty>
          )}
        </details>
      )}
      <StockDialog {...props} selected={selected} close={() => setSelected(null)} />
    </>
  );
}

const PurchaseRow = memo(function PurchaseRow({
  order: p,
  open
}: {
  order: PurchaseOrder;
  open: (p: PurchaseOrder) => void;
}) {
  return (
    <tr>
      <td>
        <RowLink
          onClick={() => open(p)}
        >
          {poNumber(p.id)}
        </RowLink>
        <small>{date(p.createdAtUtc)}</small>
      </td>
      <td>{p.supplier}</td>
      <td className="mono">{p.sku}</td>
      <td className="numeric">
        {p.receivedQuantity} / {p.orderedQuantity}
      </td>
      <td>
        <Badge status={p.status} />
      </td>
    </tr>
  );
});

export function Purchasing(props: ScreenProps) {
  const { version, token, can } = props;
  const [query, setQuery] = useState('');
  const [filter, setFilter] = useState(props.filter === 'outstanding' ? 'Outstanding' : '');
  const [active, setActive] = useState<PurchaseOrder | 'new' | null>(null);
  const [action, setAction] = useState('');
  const openOrder = useCallback((p: PurchaseOrder) => {
    setActive(p);
    setAction('');
  }, []);
  const search = query.trim();
  const list = useList(
    'purchase orders',
    version,
    (page, signal) => api.getPurchaseOrders(token, { page, search, status: filter }, signal),
    {
      key: JSON.stringify([search, filter]),
      delay: search ? typingPause : 0,
      enabled: can('inventory:modify')
    }
  );
  const po = active && active !== 'new' ? latest(list, active) : null;
  const rows = shown(
    list,
    (p) =>
      matches(query, p.sku, p.supplier, p.productName, poNumber(p.id)) &&
      (!filter || (filter === 'Outstanding' ? isOutstanding(p) : p.status === filter))
  );
  const finish = (message: string) => {
    setActive(null);
    props.done(message);
  };
  return (
    <>
      <Title
        title="Purchase orders"
        description="Order from suppliers and reconcile deliveries against outstanding quantities."
      >
        {can('inventory:modify') && (
          <button className="primary" onClick={() => setActive('new')}>
            <Plus size={16} />
            Purchase order
          </button>
        )}
      </Title>
      <section className="panel">
        <div className="toolbar">
          <SearchBox value={query} change={setQuery} label="Search purchase orders" />
          <Filter
            label="All statuses"
            options={['Outstanding', 'Open', 'PartiallyReceived', 'Received', 'Cancelled']}
            value={filter}
            change={setFilter}
          />
        </div>
        <Listing list={list} rows={rows} empty="No purchase orders match this view.">
          <table>
            <thead>
              <tr>
                <th>Purchase order</th>
                <th>Supplier</th>
                <th>SKU</th>
                <th className="numeric">Received / ordered</th>
                <th>Status</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((p) => (
                <PurchaseRow key={p.id} order={p} open={openOrder} />
              ))}
            </tbody>
          </table>
        </Listing>
      </section>
      {active === 'new' && (
        <Modal title="New purchase order" close={() => setActive(null)}>
          <PurchaseForm {...props} done={finish} />
        </Modal>
      )}
      {po && (
        <Modal title={poNumber(po.id)} close={() => setActive(null)}>
          <div className="detail">
            <div className="record-id">
              {po.supplier}
              <Badge status={po.status} />
            </div>
            <p>
              {po.productName} <small className="mono">{po.sku}</small>
            </p>
            <dl className="facts">
              <Fact label="Ordered">{po.orderedQuantity}</Fact>
              <Fact label="Received">{po.receivedQuantity}</Fact>
              <Fact label={po.status === 'Cancelled' ? 'Cancelled units' : 'Remaining'}>
                {po.orderedQuantity - po.receivedQuantity}
              </Fact>
            </dl>
            {can('inventory:modify') &&
              isOutstanding(po) &&
              (action === 'cancel' ? (
                <ActionForm
                  danger
                  submit="Confirm cancellation"
                  done={finish}
                  save={async () => {
                    await api.cancelPurchaseOrder(po.id, token);
                    return 'Outstanding balance cancelled.';
                  }}
                >
                  <p>
                    Cancel the remaining {po.orderedQuantity - po.receivedQuantity} units? Earlier
                    receipts stay in stock.
                  </p>
                </ActionForm>
              ) : (
                <>
                  <ActionForm
                    submit="Record receipt"
                    done={finish}
                    save={async (form) => {
                      await api.receivePurchaseOrder(
                        po.id,
                        Number(form.get('quantity')),
                        field(form, 'reference'),
                        token
                      );
                      return 'Receipt recorded for ' + poNumber(po.id) + '.';
                    }}
                  >
                    <label>
                      Delivery reference
                      <input
                        name="reference"
                        required
                        pattern=".{1,100}"
                        placeholder="Supplier delivery note"
                      />
                    </label>
                    <label>
                      Quantity received
                      <input
                        name="quantity"
                        type="number"
                        min="1"
                        max={po.orderedQuantity - po.receivedQuantity}
                        required
                      />
                    </label>
                  </ActionForm>
                  <button className="text-danger" onClick={() => setAction('cancel')}>
                    Cancel outstanding balance
                  </button>
                </>
              ))}
          </div>
        </Modal>
      )}
    </>
  );
}
