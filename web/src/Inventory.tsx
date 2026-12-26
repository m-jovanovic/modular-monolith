import { useEffect, useState } from 'react';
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
  ScanControl,
  SearchBox,
  Title,
  words,
  type ScreenProps
} from './ui';
import { together, useScan, useSearch } from './scan';
import { append, isOutstanding, latest, onePage, useList } from './workspace';

function stockStatus(item: StockItem) {
  if (item.isDiscontinued) return 'Discontinued';
  if (item.availableQuantity === 0) return 'Out of stock';
  return item.isLowStock ? 'Low stock' : 'In stock';
}

const lowStockFirst = (a: StockItem, b: StockItem) =>
  Number(b.isLowStock) - Number(a.isLowStock) || a.productName.localeCompare(b.productName);

function usePurchaseOrders({ version, token, can }: ScreenProps) {
  return useList(
    'purchase orders',
    version,
    (page, signal) => api.getPurchaseOrders(token, page, signal),
    { enabled: can('inventory:modify') }
  );
}

const outstanding = (sum = { orders: 0, units: 0 }, rows: PurchaseOrder[]) =>
  rows.filter(isOutstanding).reduce(
    ({ orders, units }, p) => ({
      orders: orders + 1,
      units: units + p.orderedQuantity - p.receivedQuantity
    }),
    sum
  );

const stockUnits = (sum = { onHand: 0, reserved: 0, available: 0 }, rows: StockItem[]) =>
  rows.reduce(
    ({ onHand, reserved, available }, s) => ({
      onHand: onHand + s.quantityOnHand,
      reserved: reserved + s.quantityReserved,
      available: available + s.availableQuantity
    }),
    sum
  );

/** A total is only shown once every row is in it. */
const whole = (value: number | undefined, complete = true) =>
  complete && value !== undefined ? number(value) : '–';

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
          <tr key={s.productId}>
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
  const purchases = usePurchaseOrders(props);
  const ordered = useScan(
    purchases,
    stock.productId,
    (sum: ReturnType<typeof outstanding> | undefined, rows) =>
      outstanding(
        sum,
        rows.filter((p) => p.productId === stock.productId)
      )
  );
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
          <Fact label="On order">{whole(ordered.result?.units, ordered.complete)}</Fact>
        )}
      </dl>
      <LoadError lists={[purchases]} />
      {purchases.loaded && !ordered.complete && (
        <div className="buttons">
          <ScanControl
            scan={ordered}
            total={purchases.loaded.total}
            label="Add up units on order"
          />
        </div>
      )}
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
    api.getStock(page, false, signal)
  );
  const low = useList('low stock', version, (page, signal) => api.getStock(page, true, signal, 6));
  const pending = useList(
    'shipments',
    version,
    (page, signal) => api.getShipments(token, 'Pending', page, signal, 1),
    { enabled: can('shipments:read') }
  );
  const purchases = usePurchaseOrders(props);
  const units = useScan(stock, 'units', stockUnits);
  const ordered = useScan(purchases, 'outstanding', outstanding);
  const sums = together([units, ordered].filter((scan) => scan.result));
  const ledger = append(low.loaded?.rows ?? [], stock.loaded?.rows ?? [])
    .sort(lowStockFirst)
    .slice(0, 6);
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
      <LoadError lists={[stock, low, pending, purchases]} />
      <div className="overview-grid">
        <section className="stock-summary">
          <div className="stock-summary-content">
            <div className="summary-label">
              <Boxes size={16} /> Stock on hand
            </div>
            <div className="hero-number">
              {whole(units.result?.onHand, units.complete)}
              <span>units</span>
            </div>
            <dl className="summary-stats">
              <Fact label="Available">{whole(units.result?.available, units.complete)}</Fact>
              <Fact label="Reserved">{whole(units.result?.reserved, units.complete)}</Fact>
              {can('inventory:modify') && (
                <Fact label="On order">{whole(ordered.result?.units, ordered.complete)}</Fact>
              )}
            </dl>
            {stock.loaded && !sums.complete && (
              <div className="buttons">
                <ScanControl
                  scan={sums}
                  total={stock.loaded.total + (purchases.loaded?.total ?? 0)}
                  label={`Add up all ${number(stock.loaded.total)} stock items`}
                />
              </div>
            )}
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
              <b>{whole(ordered.result?.orders, ordered.complete)}</b>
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
  // The server knows only this one filter. Both other low states are part of it.
  const lowOnly = ['Needs replenishment', 'Low stock', 'Out of stock'].includes(status);
  const localStatus = status === 'Needs replenishment' ? '' : status;
  const list = useList(
    'stock items',
    version,
    (page, signal) => api.getStock(page, lowOnly, signal),
    { key: String(lowOnly) }
  );
  const stock = useSearch(
    list,
    query.trim() || localStatus ? query.trim() + '|' + localStatus : '',
    (s) =>
      matches(query, s.sku, s.productName) &&
      (!status || (localStatus ? localStatus === stockStatus(s) : s.isLowStock))
  );
  // The server sorts by SKU, so low stock can only come first when the whole list is here.
  const rows = list.loaded?.pageCount === 1 ? [...stock.rows].sort(lowStockFirst) : stock.rows;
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
            <span>{whole(list.loaded?.total, !list.stale)}</span>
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
        <Listing list={list} search={stock} empty="No stock items match this view.">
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

export function Purchasing(props: ScreenProps) {
  const { token, can } = props;
  const [search, setSearch] = useState('');
  const [filter, setFilter] = useState(props.filter === 'outstanding' ? 'Outstanding' : '');
  const [active, setActive] = useState<PurchaseOrder | 'new' | null>(null);
  const [action, setAction] = useState('');
  const list = usePurchaseOrders(props);
  const po = active && active !== 'new' ? latest(list, active) : null;
  const purchases = useSearch(
    list,
    search.trim() || filter ? search.trim() + '|' + filter : '',
    (p) =>
      matches(search, p.sku, p.supplier, p.productName, poNumber(p.id)) &&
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
          <SearchBox value={search} change={setSearch} label="Search purchase orders" />
          <Filter
            label="All statuses"
            options={['Outstanding', 'Open', 'PartiallyReceived', 'Received', 'Cancelled']}
            value={filter}
            change={setFilter}
          />
        </div>
        <Listing list={list} search={purchases} empty="No purchase orders match this view.">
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
              {purchases.rows.map((p) => (
                <tr key={p.id}>
                  <td>
                    <RowLink
                      onClick={() => {
                        setActive(p);
                        setAction('');
                      }}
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
