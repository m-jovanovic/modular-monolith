import { beginSignIn, completeSignIn } from './oidc';
import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Activity,
  AlertTriangle,
  Boxes,
  CheckCircle2,
  Database,
  Layers,
  PackageCheck,
  Plus,
  RefreshCw,
  ShieldCheck,
  ShoppingCart,
  Sparkles,
  Truck,
  UserCheck,
  XCircle,
  Zap
} from 'lucide-react';
import {
  api,
  type ArchitectureSnapshot,
  type AuthSession,
  type Category,
  type DemoPersona,
  type Order,
  type OrdersOverview,
  type Product,
  type ReadinessReport,
  type Shipment,
  type StockItem,
  type StockMovement
} from './api';

type TabKey = 'overview' | 'catalog' | 'inventory' | 'orders' | 'shipments';

interface ToastMessage {
  id: number;
  kind: 'success' | 'error' | 'info';
  text: string;
}

const SESSION_KEY = 'orbit_auth_session_v1';

function statusBadgeClass(status: string): string {
  switch (status) {
    case 'Active':
    case 'Confirmed':
    case 'Delivered':
    case 'Healthy':
      return 'bg-emerald-500/15 text-emerald-300 ring-1 ring-emerald-500/30';
    case 'Shipped':
    case 'Dispatched':
    case 'Packed':
      return 'bg-sky-500/15 text-sky-300 ring-1 ring-sky-500/30';
    case 'PendingStock':
    case 'Pending':
    case 'Picking':
    case 'Draft':
      return 'bg-amber-500/15 text-amber-300 ring-1 ring-amber-500/30';
    case 'StockRejected':
    case 'Cancelled':
    case 'Discontinued':
      return 'bg-rose-500/15 text-rose-300 ring-1 ring-rose-500/30';
    default:
      return 'bg-slate-500/15 text-slate-300 ring-1 ring-slate-500/30';
  }
}

export default function App() {
  const [activeTab, setActiveTab] = useState<TabKey>('overview');
  const [session, setSession] = useState<AuthSession | null>(() => {
    try {
      const raw = localStorage.getItem(SESSION_KEY);
      return raw ? (JSON.parse(raw) as AuthSession) : null;
    } catch {
      return null;
    }
  });

  const [personas, setPersonas] = useState<DemoPersona[]>([]);
  const [categories, setCategories] = useState<Category[]>([]);
  const [products, setProducts] = useState<Product[]>([]);
  const [stock, setStock] = useState<StockItem[]>([]);
  const [movements, setMovements] = useState<StockMovement[]>([]);
  const [orders, setOrders] = useState<Order[]>([]);
  const [overview, setOverview] = useState<OrdersOverview | null>(null);
  const [shipments, setShipments] = useState<Shipment[]>([]);
  const [architecture, setArchitecture] = useState<ArchitectureSnapshot | null>(null);
  const [readiness, setReadiness] = useState<ReadinessReport | null>(null);

  const [loading, setLoading] = useState(false);
  const [toasts, setToasts] = useState<ToastMessage[]>([]);

  // Catalog filters & form
  const [catalogSearch, setCatalogSearch] = useState('');
  const [catalogStatus, setCatalogStatus] = useState('');
  const [showNewProduct, setShowNewProduct] = useState(false);
  const [newProd, setNewProd] = useState({
    categoryId: '',
    sku: '',
    name: '',
    description: '',
    unitPrice: '950',
    weightGrams: '2400',
    initialStockQuantity: '12',
    reorderThreshold: '4',
    publishImmediately: true
  });
  const [priceEdit, setPriceEdit] = useState<Record<string, string>>({});

  // Inventory restock state
  const [restockQty, setRestockQty] = useState<Record<string, string>>({});

  // New Order builder
  const [orderForm, setOrderForm] = useState({
    recipientName: 'Liam O’Connor',
    shippingStreet: '500 Congress Ave, Suite 1400',
    shippingCity: 'Austin',
    shippingCountry: 'USA',
    shippingPostalCode: '78701'
  });
  const [orderLines, setOrderLines] = useState<{ productId: string; quantity: number }[]>([]);

  // Shipment carrier inputs
  const [carrierInputs, setCarrierInputs] = useState<Record<string, { carrier: string; tracking: string }>>({});

  // Concurrency race lab state
  const [raceRunning, setRaceRunning] = useState(false);
  const [raceResults, setRaceResults] = useState<Order[] | null>(null);

  // Manual Login modal
  const [showLoginModal, setShowLoginModal] = useState(false);
  const [loginEmail, setLoginEmail] = useState('');
  const [loginPassword, setLoginPassword] = useState('');

  const pushToast = useCallback((kind: ToastMessage['kind'], text: string) => {
    const id = Date.now() + Math.floor(Math.random() * 1000);
    setToasts((prev) => [...prev.slice(-3), { id, kind, text }]);
    setTimeout(() => {
      setToasts((prev) => prev.filter((t) => t.id !== id));
    }, 4500);
  }, []);

  const hasPermission = useCallback(
    (perm: string) => Boolean(session?.permissions.includes(perm)),
    [session]
  );

  const saveSession = useCallback((next: AuthSession | null) => {
    setSession(next);
    if (next) {
      localStorage.setItem(SESSION_KEY, JSON.stringify(next));
    } else {
      localStorage.removeItem(SESSION_KEY);
    }
  }, []);

  const refreshAll = useCallback(
    async (overrideToken?: string | null) => {
      const token = overrideToken !== undefined ? overrideToken : session?.accessToken;
      setLoading(true);
      try {
        const [cats, prods, stk, arch, ready] = await Promise.all([
          api.getCategories(),
          api.getProducts({
            search: catalogSearch || undefined,
            status: catalogStatus || undefined
          }),
          api.getStock(false),
          api.getArchitecture(),
          api.getReadiness()
        ]);

        setCategories(cats);
        setProducts(prods.items);
        setStock(stk);
        setArchitecture(arch);
        setReadiness(ready);

        if (cats.length > 0) {
          setNewProd((prev) => (prev.categoryId ? prev : { ...prev, categoryId: cats[0].id }));
        }

        if (token) {
          const tasks: Promise<void>[] = [];

          tasks.push(
            api
              .getOrders(token)
              .then((res) => setOrders(res.items))
              .catch(() => setOrders([]))
          );

          tasks.push(
            api
              .getOrdersOverview(token)
              .then(setOverview)
              .catch(() => setOverview(null))
          );

          tasks.push(
            api
              .getShipments(token)
              .then(setShipments)
              .catch(() => setShipments([]))
          );

          tasks.push(
            api
              .getMovements(token)
              .then(setMovements)
              .catch(() => setMovements([]))
          );

          await Promise.all(tasks);
        }
      } catch (err) {
        pushToast('error', err instanceof Error ? err.message : 'Failed to refresh workspace data.');
      } finally {
        setLoading(false);
      }
    },
    [catalogSearch, catalogStatus, pushToast, session?.accessToken]
  );

  const isOidc = architecture?.authentication?.mode?.toLowerCase() === 'oidc';

  useEffect(() => {
    let cancelled = false;
    (async () => {
      try {
        const [demoList, arch] = await Promise.all([
          api.getDemoPersonas().catch(() => []),
          api.getArchitecture().catch(() => null)
        ]);
        if (cancelled) return;
        const external = arch?.authentication?.mode?.toLowerCase() === 'oidc';
        setPersonas(external ? [] : demoList);
        if (arch) {
          setArchitecture(arch);
        }

        const params = new URLSearchParams(window.location.search);
        if (external && params.has('state') && (params.has('code') || params.has('error'))) {
          const callback = window.location.href;
          window.history.replaceState(null, '', window.location.pathname);
          if (!arch?.authentication?.oidcAuthority) throw new Error('Missing identity provider authority.');
          const token = await completeSignIn(arch.authentication.oidcAuthority, callback);
          const signedIn = await api.sessionFromAccessToken(token);
          if (!cancelled) {
            saveSession(signedIn);
            await refreshAll(token);
          }
          return;
        }
        if (import.meta.env.DEV && import.meta.env.VITE_DEMO_AUTO_LOGIN === 'true' &&
            !external && !session && demoList.length > 0) {
          const adminPersona = demoList[0];
          const loggedIn = await api.login(adminPersona.email, adminPersona.password);
          if (!cancelled) {
            saveSession(loggedIn);
            await refreshAll(loggedIn.accessToken);
          }
          return;
        }
      } catch (err) {
        if (!cancelled) pushToast('error', err instanceof Error ? err.message : 'Sign-in failed.');
      }
      if (!cancelled) {
        await refreshAll();
      }
    })();

    return () => {
      cancelled = true;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    void refreshAll();
  }, [catalogSearch, catalogStatus, refreshAll]);

  const activeProducts = useMemo(
    () => products.filter((p) => p.status === 'Active'),
    [products]
  );

  useEffect(() => {
    if (orderLines.length === 0 && activeProducts.length > 0) {
      setOrderLines([{ productId: activeProducts[0].id, quantity: 1 }]);
    }
  }, [activeProducts, orderLines.length]);

  const stockByProduct = useMemo(() => {
    const map = new Map<string, StockItem>();
    for (const s of stock) map.set(s.productId, s);
    return map;
  }, [stock]);

  async function switchPersona(persona: DemoPersona) {
    try {
      const auth = await api.login(persona.email, persona.password);
      saveSession(auth);
      pushToast('info', `Signed in as ${persona.label} (${persona.role})`);
      await refreshAll(auth.accessToken);
    } catch (err) {
      pushToast('error', err instanceof Error ? err.message : 'Persona login failed.');
    }
  }

  async function handleManualLogin(e: React.FormEvent) {
    e.preventDefault();
    try {
      if (isOidc) {
        const authority = architecture?.authentication?.oidcAuthority;
        if (!authority) throw new Error('Missing identity provider authority.');
        await beginSignIn(authority);
        return;
      }
      const auth = await api.login(loginEmail, loginPassword);
      saveSession(auth);
      setShowLoginModal(false);
      pushToast('success', `Signed in as ${auth.email}`);
      await refreshAll(auth.accessToken);
    } catch (err) {
      pushToast('error', err instanceof Error ? err.message : 'Login failed.');
    }
  }

  async function handleCreateProduct(e: React.FormEvent) {
    e.preventDefault();
    if (!session) return;
    try {
      await api.createProduct(
        {
          categoryId: newProd.categoryId,
          sku: newProd.sku,
          name: newProd.name,
          description: newProd.description,
          unitPrice: Number(newProd.unitPrice),
          currency: 'USD',
          weightGrams: Number(newProd.weightGrams),
          initialStockQuantity: Number(newProd.initialStockQuantity),
          reorderThreshold: Number(newProd.reorderThreshold),
          publishImmediately: newProd.publishImmediately
        },
        session.accessToken
      );
      pushToast(
        'success',
        newProd.publishImmediately
          ? `Published SKU ${newProd.sku.toUpperCase()} — Inventory stock provisioned via EventBus.`
          : `Saved draft SKU ${newProd.sku.toUpperCase()}.`
      );
      setShowNewProduct(false);
      setNewProd((prev) => ({ ...prev, sku: '', name: '', description: '' }));
      setTimeout(() => void refreshAll(), 250);
    } catch (err) {
      pushToast('error', err instanceof Error ? err.message : 'Could not create product.');
    }
  }

  async function handlePublishProduct(product: Product) {
    if (!session) return;
    try {
      await api.publishProduct(product.id, session.accessToken);
      pushToast('success', `${product.sku} published -> ProductPublishedIntegrationEvent dispatched.`);
      setTimeout(() => void refreshAll(), 250);
    } catch (err) {
      pushToast('error', err instanceof Error ? err.message : 'Publish failed.');
    }
  }

  async function handleUpdatePrice(product: Product) {
    if (!session) return;
    const raw = priceEdit[product.id];
    const nextPrice = Number(raw);
    if (!raw || Number.isNaN(nextPrice) || nextPrice <= 0) {
      pushToast('error', 'Enter a valid positive unit price.');
      return;
    }
    try {
      await api.updateProductPrice(product.id, nextPrice, session.accessToken);
      pushToast('success', `Updated ${product.sku} price to $${nextPrice.toFixed(2)}.`);
      setPriceEdit((prev) => ({ ...prev, [product.id]: '' }));
      await refreshAll();
    } catch (err) {
      pushToast('error', err instanceof Error ? err.message : 'Price update failed.');
    }
  }

  async function handleDiscontinueProduct(product: Product) {
    if (!session) return;
    try {
      await api.discontinueProduct(product.id, session.accessToken);
      pushToast('info', `Discontinued ${product.sku}.`);
      setTimeout(() => void refreshAll(), 250);
    } catch (err) {
      pushToast('error', err instanceof Error ? err.message : 'Discontinue failed.');
    }
  }

  async function handleRestock(item: StockItem) {
    if (!session) return;
    const qty = Number(restockQty[item.productId] || '10');
    if (Number.isNaN(qty) || qty <= 0) {
      pushToast('error', 'Restock quantity must be positive.');
      return;
    }
    try {
      await api.restock(item.productId, qty, 'Console warehouse receipt', session.accessToken);
      pushToast('success', `Restocked +${qty} units of ${item.sku}.`);
      setRestockQty((prev) => ({ ...prev, [item.productId]: '' }));
      await refreshAll();
    } catch (err) {
      pushToast('error', err instanceof Error ? err.message : 'Restock failed.');
    }
  }

  async function handlePlaceOrder(e: React.FormEvent) {
    e.preventDefault();
    if (!session) return;
    const validLines = orderLines.filter((l) => l.productId && l.quantity > 0);
    if (validLines.length === 0) {
      pushToast('error', 'Select at least one active product.');
      return;
    }

    try {
      const created = await api.placeOrder(
        {
          ...orderForm,
          items: validLines
        },
        session.accessToken
      );

      pushToast('info', 'Order submitted — awaiting async Inventory reservation via Channels EventBus...');

      // Brief poll for Outbox -> Channels EventBus -> Inbox saga settlement
      for (let i = 0; i < 8; i++) {
        await new Promise((r) => setTimeout(r, 180));
        const current = await api.getOrderById(created.orderId, session.accessToken);
        if (current.status !== 'PendingStock') {
          if (current.status === 'Confirmed') {
            pushToast(
              'success',
              `Order ${current.orderNumber} Confirmed! Stock reserved & Shipment created.`
            );
          } else if (current.status === 'StockRejected') {
            pushToast(
              'error',
              `Order ${current.orderNumber} Compensated (StockRejected): ${current.rejectionReason}`
            );
          }
          break;
        }
      }

      await refreshAll();
    } catch (err) {
      pushToast('error', err instanceof Error ? err.message : 'Order submission failed.');
    }
  }

  async function handleCancelOrder(order: Order) {
    if (!session) return;
    try {
      await api.cancelOrder(order.id, 'Cancelled from Operations Console', session.accessToken);
      pushToast(
        'info',
        `Cancelled ${order.orderNumber} — Inventory & Shipments notified asynchronously.`
      );
      setTimeout(() => void refreshAll(), 300);
    } catch (err) {
      pushToast('error', err instanceof Error ? err.message : 'Cannot cancel order.');
    }
  }

  async function handleShipmentStep(
    shipment: Shipment,
    step: 'pick' | 'pack' | 'dispatch' | 'deliver'
  ) {
    if (!session) return;
    try {
      if (step === 'pick') {
        await api.startPicking(shipment.id, session.accessToken);
        pushToast('info', `Shipment ${shipment.shipmentNumber} moved to Picking.`);
      } else if (step === 'pack') {
        await api.packShipment(shipment.id, session.accessToken);
        pushToast('info', `Shipment ${shipment.shipmentNumber} Packed.`);
      } else if (step === 'dispatch') {
        const input = carrierInputs[shipment.id] || { carrier: 'DHL Express', tracking: '' };
        await api.dispatchShipment(
          shipment.id,
          input.carrier || 'DHL Express',
          input.tracking,
          session.accessToken
        );
        pushToast(
          'success',
          `Dispatched ${shipment.shipmentNumber} — Orders & Inventory updated via Pub/Sub!`
        );
      } else if (step === 'deliver') {
        await api.deliverShipment(shipment.id, session.accessToken);
        pushToast('success', `Confirmed delivery of ${shipment.shipmentNumber}!`);
      }

      setTimeout(() => void refreshAll(), 300);
    } catch (err) {
      pushToast('error', err instanceof Error ? err.message : 'Shipment transition failed.');
    }
  }

  const canRunRace = hasPermission('catalog:modify') && hasPermission('orders:create');

  async function runConcurrencyRaceDemo() {
    if (!session || !canRunRace || categories.length === 0) return;
    setRaceRunning(true);
    setRaceResults(null);
    try {
      const raceToken = session.accessToken;

      const suffix = Math.random().toString(36).substring(2, 7).toUpperCase();
      const sku = `RACE-${suffix}`;
      const { productId } = await api.createProduct(
        {
          categoryId: categories[0].id,
          sku,
          name: `Limited Allocation Node ${suffix}`,
          description: '1-unit concurrency race verification SKU',
          unitPrice: 4800,
          currency: 'USD',
          weightGrams: 5200,
          initialStockQuantity: 1,
          reorderThreshold: 1,
          publishImmediately: true
        },
        raceToken
      );

      // Wait briefly for Inventory StockItem provisioning
      await new Promise((r) => setTimeout(r, 350));

      // Fire 4 simultaneous checkout requests racing for the single unit!
      const contenders = ['Apex Cloud Corp', 'Vertex Labs', 'Nova Robotics', 'Helios Data'];
      const createdOrders = await Promise.all(
        contenders.map((buyerName) =>
          api.placeOrder(
            {
              recipientName: buyerName,
              shippingStreet: '100 Concurrency Way',
              shippingCity: 'Seattle',
              shippingCountry: 'USA',
              shippingPostalCode: '98101',
              items: [{ productId, quantity: 1 }]
            },
            raceToken
          )
        )
      );

      // Poll until all 4 orders finish async stock validation
      let settled: Order[] = [];
      for (let attempt = 0; attempt < 12; attempt++) {
        await new Promise((r) => setTimeout(r, 220));
        settled = await Promise.all(
          createdOrders.map((o) => api.getOrderById(o.orderId, raceToken))
        );
        if (settled.every((o) => o.status !== 'PendingStock')) {
          break;
        }
      }

      setRaceResults(settled);
      const winners = settled.filter((o) => o.status === 'Confirmed').length;
      pushToast(
        'success',
        `Race complete on ${sku}: ${winners} Confirmed winner, ${settled.length - winners} StockRejected!`
      );
      await refreshAll();
    } catch (err) {
      pushToast('error', err instanceof Error ? err.message : 'Concurrency race failed.');
    } finally {
      setRaceRunning(false);
    }
  }

  const lowStockItems = useMemo(() => stock.filter((s) => s.isLowStock), [stock]);

  return (
    <div className="min-h-screen bg-slate-950 text-slate-100">
      {/* Toast Notifications */}
      <div className="fixed right-4 bottom-4 z-50 flex flex-col gap-2 max-w-md">
        {toasts.map((t) => (
          <div
            key={t.id}
            className={`flex items-start gap-2.5 rounded-xl px-4 py-3 text-sm shadow-xl backdrop-blur border ${
              t.kind === 'success'
                ? 'bg-emerald-950/90 border-emerald-500/40 text-emerald-100'
                : t.kind === 'error'
                  ? 'bg-rose-950/90 border-rose-500/40 text-rose-100'
                  : 'bg-slate-900/95 border-indigo-500/40 text-slate-100'
            }`}
          >
            {t.kind === 'success' ? (
              <CheckCircle2 className="w-4 h-4 mt-0.5 shrink-0 text-emerald-400" />
            ) : t.kind === 'error' ? (
              <XCircle className="w-4 h-4 mt-0.5 shrink-0 text-rose-400" />
            ) : (
              <Sparkles className="w-4 h-4 mt-0.5 shrink-0 text-indigo-400" />
            )}
            <span>{t.text}</span>
          </div>
        ))}
      </div>

      {/* Top Navigation & Persona Switcher */}
      <header className="border-b border-slate-800/80 bg-slate-950/90 sticky top-0 z-30 backdrop-blur">
        <div className="mx-auto max-w-7xl px-4 sm:px-6 py-3.5 flex flex-wrap items-center justify-between gap-4">
          <div className="flex items-center gap-3">
            <div className="h-9 w-9 rounded-xl bg-indigo-500/20 ring-1 ring-indigo-400/40 flex items-center justify-center">
              <Layers className="w-5 h-5 text-indigo-400" />
            </div>
            <div>
              <div className="flex items-center gap-2">
                <h1 className="font-semibold tracking-tight text-white">Orbit Operations</h1>
                <span className="text-[11px] font-medium px-2 py-0.5 rounded-full bg-indigo-500/15 text-indigo-300 ring-1 ring-indigo-500/30">
                  {architecture?.runtime ? `${architecture.runtime} · Modular Monolith` : '.NET 11 Modular Monolith'}
                </span>
              </div>
              <p className="text-xs text-slate-400">
                5 Isolated Schemas · Channels Topic Pub/Sub · Transactional Outbox & Inbox
              </p>
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            {personas.length > 0 && (
              <div className="flex items-center gap-1 bg-slate-900 p-1 rounded-xl border border-slate-800">
                <span className="text-[11px] text-slate-400 px-2 hidden md:inline">Persona:</span>
                {personas.map((p) => {
                  const active = session?.email === p.email;
                  return (
                    <button
                      key={p.email}
                      onClick={() => void switchPersona(p)}
                      title={p.summary}
                      className={`px-2.5 py-1 rounded-lg text-xs font-medium transition cursor-pointer ${
                        active
                          ? 'bg-indigo-600 text-white shadow-sm'
                          : 'text-slate-300 hover:bg-slate-800 hover:text-white'
                      }`}
                    >
                      {p.role}
                    </button>
                  );
                })}
              </div>
            )}

            <button
              onClick={() => setShowLoginModal(true)}
              className="inline-flex items-center gap-1.5 rounded-xl bg-slate-900 hover:bg-slate-800 border border-slate-800 px-3 py-1.5 text-xs text-slate-300 cursor-pointer"
            >
              <UserCheck className="w-3.5 h-3.5 text-indigo-400" />
              {session ? session.email : 'Sign In'}
            </button>

            <button
              onClick={() => void refreshAll()}
              disabled={loading}
              className="inline-flex items-center gap-1.5 rounded-xl bg-slate-900 hover:bg-slate-800 border border-slate-800 px-3 py-1.5 text-xs text-slate-300 cursor-pointer disabled:opacity-50"
            >
              <RefreshCw className={`w-3.5 h-3.5 ${loading ? 'animate-spin text-indigo-400' : ''}`} />
              Sync
            </button>
          </div>
        </div>

        {/* Module Navigation Tabs */}
        <div className="mx-auto max-w-7xl px-4 sm:px-6 flex gap-1 overflow-x-auto">
          {(
            [
              { key: 'overview', label: 'Overview & Race Lab', icon: Activity },
              { key: 'catalog', label: 'Catalog (catalog)', icon: Boxes },
              { key: 'inventory', label: 'Inventory (inventory)', icon: PackageCheck },
              { key: 'orders', label: 'Orders (orders)', icon: ShoppingCart },
              { key: 'shipments', label: 'Shipments & EventBus', icon: Truck }
            ] as const
          ).map((tab) => {
            const Icon = tab.icon;
            const active = activeTab === tab.key;
            return (
              <button
                key={tab.key}
                onClick={() => setActiveTab(tab.key)}
                className={`flex items-center gap-2 px-4 py-2.5 text-xs sm:text-sm font-medium border-b-2 transition whitespace-nowrap cursor-pointer ${
                  active
                    ? 'border-indigo-500 text-white'
                    : 'border-transparent text-slate-400 hover:text-slate-200'
                }`}
              >
                <Icon className={`w-4 h-4 ${active ? 'text-indigo-400' : 'text-slate-500'}`} />
                {tab.label}
              </button>
            );
          })}
        </div>
      </header>

      <main className="mx-auto max-w-7xl px-4 sm:px-6 py-6 space-y-6">
        {/* TAB 1: OVERVIEW & CONCURRENCY LAB */}
        {activeTab === 'overview' && (
          <div className="space-y-6">
            <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4">
              <div className="rounded-2xl bg-slate-900/70 border border-slate-800 p-4">
                <div className="flex items-center justify-between text-xs text-slate-400">
                  <span>Confirmed B2B Revenue</span>
                  <ShoppingCart className="w-4 h-4 text-emerald-400" />
                </div>
                <div className="mt-2 text-2xl font-semibold tabular-nums text-white">
                  ${(overview?.confirmedRevenue ?? 0).toLocaleString('en-US', { minimumFractionDigits: 2 })}
                </div>
                <div className="mt-1 text-xs text-slate-400">
                  {overview?.totalOrders ?? orders.length} total orders ({overview?.confirmedCount ?? 0} confirmed,{' '}
                  {overview?.deliveredCount ?? 0} delivered)
                </div>
              </div>

              <div className="rounded-2xl bg-slate-900/70 border border-slate-800 p-4">
                <div className="flex items-center justify-between text-xs text-slate-400">
                  <span>Catalog & Warehouse SKUs</span>
                  <Boxes className="w-4 h-4 text-indigo-400" />
                </div>
                <div className="mt-2 text-2xl font-semibold tabular-nums text-white">
                  {activeProducts.length}{' '}
                  <span className="text-sm font-normal text-slate-400">/ {products.length} SKUs</span>
                </div>
                <div className="mt-1 text-xs text-slate-400">
                  {categories.length} categories · {lowStockItems.length} low-stock alerts
                </div>
              </div>

              <div className="rounded-2xl bg-slate-900/70 border border-slate-800 p-4">
                <div className="flex items-center justify-between text-xs text-slate-400">
                  <span>Channels Pub/Sub Bus</span>
                  <Zap className="w-4 h-4 text-amber-400" />
                </div>
                <div className="mt-2 text-2xl font-semibold tabular-nums text-white">
                  {architecture?.eventBus.totalDelivered ?? 0}{' '}
                  <span className="text-sm font-normal text-slate-400">deliveries</span>
                </div>
                <div className="mt-1 text-xs text-slate-400">
                  {architecture?.eventBus.totalPublished ?? 0} published ·{' '}
                  {architecture?.eventBus.subscriptions.length ?? 0} topic subscriptions
                </div>
              </div>

              <div className="rounded-2xl bg-slate-900/70 border border-slate-800 p-4">
                <div className="flex items-center justify-between text-xs text-slate-400">
                  <span>PostgreSQL Schema Health</span>
                  <Database className="w-4 h-4 text-sky-400" />
                </div>
                <div className="mt-2 flex items-center gap-2">
                  <span className="text-2xl font-semibold text-white">
                    {readiness?.checks.filter((c) => c.status === 'Healthy').length ?? 0}/5
                  </span>
                  <span
                    className={`text-xs px-2 py-0.5 rounded-full ${statusBadgeClass(
                      readiness?.status ?? 'Healthy'
                    )}`}
                  >
                    {readiness?.status ?? 'Checking'}
                  </span>
                </div>
                <div className="mt-1 text-xs text-slate-400">
                  users · catalog · inventory · orders · shipments
                </div>
              </div>
            </div>

            {/* Interactive Concurrency Race Card */}
            <div className="rounded-2xl bg-gradient-to-br from-indigo-950/50 via-slate-900 to-slate-900 border border-indigo-500/30 p-5">
              <div className="flex flex-col md:flex-row md:items-center justify-between gap-4">
                <div className="space-y-1">
                  <div className="inline-flex items-center gap-1.5 text-xs font-medium text-indigo-300">
                    <ShieldCheck className="w-4 h-4" />
                    Database-Backed Concurrency & Saga Compensation Proof
                  </div>
                  <h2 className="text-lg font-semibold text-white">
                    4-Way Concurrent Last-Unit Checkout Race
                  </h2>
                  <p className="text-sm text-slate-300 max-w-2xl">
                    Provisions a scarce 1-unit SKU in <code className="text-indigo-300">catalog</code>, waits for{' '}
                    <code className="text-indigo-300">inventory</code> to initialize stock, and fires{' '}
                    <strong>4 simultaneous HTTP purchase orders</strong>. PostgreSQL{' '}
                    <code className="text-indigo-300">FOR UPDATE</code> row locking guarantees exactly{' '}
                    <strong>1 Confirmed winner</strong> while the other 3 compensate asynchronously to{' '}
                    <strong>StockRejected</strong>.
                  </p>
                </div>

                <button
                  onClick={() => void runConcurrencyRaceDemo()}
                  disabled={raceRunning || !canRunRace}
                  title={canRunRace ? undefined : 'Requires permission to create products and orders'}
                  className="shrink-0 inline-flex items-center gap-2 rounded-xl bg-indigo-600 hover:bg-indigo-500 px-4 py-2.5 text-sm font-medium text-white shadow-lg shadow-indigo-600/20 transition cursor-pointer disabled:opacity-50"
                >
                  <Zap className="w-4 h-4" />
                  {raceRunning ? 'Running 4-Way Race...' : 'Run Concurrency Race'}
                </button>
              </div>

              {raceResults && (
                <div className="mt-4 grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-3">
                  {raceResults.map((r) => (
                    <div
                      key={r.id}
                      className="rounded-xl bg-slate-950/80 border border-slate-800 p-3 text-xs space-y-1.5"
                    >
                      <div className="flex items-center justify-between">
                        <span className="font-mono text-slate-300">{r.orderNumber}</span>
                        <span className={`px-2 py-0.5 rounded-full font-medium ${statusBadgeClass(r.status)}`}>
                          {r.status}
                        </span>
                      </div>
                      <div className="font-medium text-white">{r.items[0]?.sku} · Qty 1</div>
                      <div className="text-slate-400 truncate">
                        {r.status === 'Confirmed'
                          ? 'Won lock & reserved sole unit'
                          : r.rejectionReason || 'Compensated: 0 units remaining'}
                      </div>
                    </div>
                  ))}
                </div>
              )}
            </div>

            {/* Low Stock + Recent Orders Dual Panel */}
            <div className="grid grid-cols-1 lg:grid-cols-2 gap-6">
              <div className="rounded-2xl bg-slate-900/70 border border-slate-800 p-5">
                <div className="flex items-center justify-between mb-3">
                  <h3 className="text-sm font-semibold text-white flex items-center gap-2">
                    <AlertTriangle className="w-4 h-4 text-amber-400" />
                    Low-Stock Warehouse Watchlist
                  </h3>
                  <button
                    onClick={() => setActiveTab('inventory')}
                    className="text-xs text-indigo-400 hover:text-indigo-300 cursor-pointer"
                  >
                    Manage Inventory →
                  </button>
                </div>

                {lowStockItems.length === 0 ? (
                  <p className="text-sm text-slate-400 py-4">
                    All active SKUs are currently above their reorder thresholds.
                  </p>
                ) : (
                  <div className="divide-y divide-slate-800/80">
                    {lowStockItems.map((item) => (
                      <div key={item.id} className="py-2.5 flex items-center justify-between text-sm">
                        <div>
                          <span className="font-mono text-xs text-indigo-300 mr-2">{item.sku}</span>
                          <span className="text-slate-200">{item.productName}</span>
                        </div>
                        <span className="text-xs px-2.5 py-1 rounded-full bg-amber-500/15 text-amber-300 ring-1 ring-amber-500/30 tabular-nums">
                          {item.availableQuantity} avail (min {item.reorderThreshold})
                        </span>
                      </div>
                    ))}
                  </div>
                )}
              </div>

              <div className="rounded-2xl bg-slate-900/70 border border-slate-800 p-5">
                <div className="flex items-center justify-between mb-3">
                  <h3 className="text-sm font-semibold text-white">Recent Orders Across Lifecycle</h3>
                  <button
                    onClick={() => setActiveTab('orders')}
                    className="text-xs text-indigo-400 hover:text-indigo-300 cursor-pointer"
                  >
                    Open Orders →
                  </button>
                </div>

                {orders.length === 0 ? (
                  <p className="text-sm text-slate-400 py-4">
                    No orders placed yet. Submit an order in the Orders tab or run the Concurrency Race above!
                  </p>
                ) : (
                  <div className="divide-y divide-slate-800/80">
                    {orders.slice(0, 5).map((o) => (
                      <div key={o.id} className="py-2.5 flex items-center justify-between text-sm">
                        <div>
                          <span className="font-mono text-xs text-slate-300 mr-2">{o.orderNumber}</span>
                          <span className="text-slate-400 text-xs">${o.totalAmount.toLocaleString()}</span>
                        </div>
                        <span className={`text-xs px-2 py-0.5 rounded-full ${statusBadgeClass(o.status)}`}>
                          {o.status}
                        </span>
                      </div>
                    ))}
                  </div>
                )}
              </div>
            </div>
          </div>
        )}

        {/* TAB 2: CATALOG */}
        {activeTab === 'catalog' && (
          <div className="space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div className="flex flex-wrap items-center gap-2">
                <input
                  type="text"
                  value={catalogSearch}
                  onChange={(e) => setCatalogSearch(e.target.value)}
                  placeholder="Search SKU or name..."
                  className="rounded-xl bg-slate-900 border border-slate-800 px-3.5 py-2 text-sm text-white placeholder:text-slate-500 focus:outline-none focus:border-indigo-500"
                />
                <select
                  value={catalogStatus}
                  onChange={(e) => setCatalogStatus(e.target.value)}
                  className="rounded-xl bg-slate-900 border border-slate-800 px-3 py-2 text-sm text-slate-200"
                >
                  <option value="">All Statuses</option>
                  <option value="Active">Active</option>
                  <option value="Draft">Draft</option>
                  <option value="Discontinued">Discontinued</option>
                </select>
              </div>

              {hasPermission('catalog:modify') && (
                <button
                  onClick={() => setShowNewProduct((v) => !v)}
                  className="inline-flex items-center gap-1.5 rounded-xl bg-indigo-600 hover:bg-indigo-500 px-4 py-2 text-sm font-medium text-white cursor-pointer"
                >
                  <Plus className="w-4 h-4" />
                  New Catalog SKU
                </button>
              )}
            </div>

            {showNewProduct && (
              <form
                onSubmit={(e) => void handleCreateProduct(e)}
                className="rounded-2xl bg-slate-900 border border-slate-800 p-5 grid grid-cols-1 md:grid-cols-3 gap-4"
              >
                <div>
                  <label className="block text-xs text-slate-400 mb-1">Category</label>
                  <select
                    value={newProd.categoryId}
                    onChange={(e) => setNewProd({ ...newProd, categoryId: e.target.value })}
                    className="w-full rounded-xl bg-slate-950 border border-slate-800 px-3 py-2 text-sm"
                    required
                  >
                    {categories.map((c) => (
                      <option key={c.id} value={c.id}>
                        {c.name}
                      </option>
                    ))}
                  </select>
                </div>
                <div>
                  <label className="block text-xs text-slate-400 mb-1">SKU Code</label>
                  <input
                    value={newProd.sku}
                    onChange={(e) => setNewProd({ ...newProd, sku: e.target.value })}
                    placeholder="SRV-EDGE-900"
                    className="w-full rounded-xl bg-slate-950 border border-slate-800 px-3 py-2 text-sm"
                    required
                  />
                </div>
                <div>
                  <label className="block text-xs text-slate-400 mb-1">Product Name</label>
                  <input
                    value={newProd.name}
                    onChange={(e) => setNewProd({ ...newProd, name: e.target.value })}
                    placeholder="Edge Inference Appliance"
                    className="w-full rounded-xl bg-slate-950 border border-slate-800 px-3 py-2 text-sm"
                    required
                  />
                </div>
                <div>
                  <label className="block text-xs text-slate-400 mb-1">Unit Price (USD)</label>
                  <input
                    type="number"
                    step="0.01"
                    min="1"
                    value={newProd.unitPrice}
                    onChange={(e) => setNewProd({ ...newProd, unitPrice: e.target.value })}
                    className="w-full rounded-xl bg-slate-950 border border-slate-800 px-3 py-2 text-sm"
                    required
                  />
                </div>
                <div>
                  <label className="block text-xs text-slate-400 mb-1">Initial Warehouse Stock</label>
                  <input
                    type="number"
                    min="0"
                    value={newProd.initialStockQuantity}
                    onChange={(e) => setNewProd({ ...newProd, initialStockQuantity: e.target.value })}
                    className="w-full rounded-xl bg-slate-950 border border-slate-800 px-3 py-2 text-sm"
                    required
                  />
                </div>
                <div>
                  <label className="block text-xs text-slate-400 mb-1">Reorder Threshold</label>
                  <input
                    type="number"
                    min="0"
                    value={newProd.reorderThreshold}
                    onChange={(e) => setNewProd({ ...newProd, reorderThreshold: e.target.value })}
                    className="w-full rounded-xl bg-slate-950 border border-slate-800 px-3 py-2 text-sm"
                    required
                  />
                </div>
                <div className="md:col-span-2">
                  <label className="block text-xs text-slate-400 mb-1">Description</label>
                  <input
                    value={newProd.description}
                    onChange={(e) => setNewProd({ ...newProd, description: e.target.value })}
                    placeholder="Technical specification summary"
                    className="w-full rounded-xl bg-slate-950 border border-slate-800 px-3 py-2 text-sm"
                  />
                </div>
                <div className="flex items-end justify-between gap-3">
                  <label className="inline-flex items-center gap-2 text-xs text-slate-300 cursor-pointer">
                    <input
                      type="checkbox"
                      checked={newProd.publishImmediately}
                      onChange={(e) => setNewProd({ ...newProd, publishImmediately: e.target.checked })}
                      className="rounded border-slate-700"
                    />
                    Publish immediately
                  </label>
                  <button
                    type="submit"
                    className="rounded-xl bg-emerald-600 hover:bg-emerald-500 px-4 py-2 text-sm font-medium text-white cursor-pointer"
                  >
                    Save SKU
                  </button>
                </div>
              </form>
            )}

            <div className="rounded-2xl bg-slate-900/70 border border-slate-800 overflow-hidden">
              <div className="overflow-x-auto">
                <table className="w-full text-left text-sm">
                  <thead className="bg-slate-900/90 text-xs uppercase text-slate-400 border-b border-slate-800">
                    <tr>
                      <th className="px-4 py-3">SKU / Product</th>
                      <th className="px-4 py-3">Category</th>
                      <th className="px-4 py-3">Price</th>
                      <th className="px-4 py-3">Avail Stock</th>
                      <th className="px-4 py-3">Status</th>
                      <th className="px-4 py-3 text-right">Actions</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-800/70">
                    {products.map((p) => {
                      const stk = stockByProduct.get(p.id);
                      return (
                        <tr key={p.id} className="hover:bg-slate-900/40">
                          <td className="px-4 py-3">
                            <div className="font-mono text-xs text-indigo-300">{p.sku}</div>
                            <div className="font-medium text-white">{p.name}</div>
                            <div className="text-xs text-slate-400 line-clamp-1">{p.description}</div>
                          </td>
                          <td className="px-4 py-3 text-slate-300 text-xs">{p.categoryName}</td>
                          <td className="px-4 py-3 font-medium tabular-nums">
                            ${p.unitPrice.toLocaleString('en-US', { minimumFractionDigits: 2 })}
                          </td>
                          <td className="px-4 py-3 tabular-nums text-xs">
                            {stk ? (
                              <span className={stk.isLowStock ? 'text-amber-300 font-medium' : 'text-slate-300'}>
                                {stk.availableQuantity} units
                              </span>
                            ) : (
                              <span className="text-slate-500">Unprovisioned</span>
                            )}
                          </td>
                          <td className="px-4 py-3">
                            <span className={`text-xs px-2.5 py-0.5 rounded-full ${statusBadgeClass(p.status)}`}>
                              {p.status}
                            </span>
                          </td>
                          <td className="px-4 py-3 text-right">
                            {hasPermission('catalog:modify') && p.status !== 'Discontinued' && (
                              <div className="inline-flex items-center gap-1.5">
                                {p.status === 'Draft' && (
                                  <button
                                    onClick={() => void handlePublishProduct(p)}
                                    className="rounded-lg bg-emerald-600/20 hover:bg-emerald-600/30 text-emerald-300 px-2.5 py-1 text-xs cursor-pointer"
                                  >
                                    Publish
                                  </button>
                                )}
                                <input
                                  type="number"
                                  placeholder="New $"
                                  value={priceEdit[p.id] || ''}
                                  onChange={(e) => setPriceEdit({ ...priceEdit, [p.id]: e.target.value })}
                                  className="w-20 rounded-lg bg-slate-950 border border-slate-800 px-2 py-1 text-xs"
                                />
                                <button
                                  onClick={() => void handleUpdatePrice(p)}
                                  className="rounded-lg bg-slate-800 hover:bg-slate-700 px-2.5 py-1 text-xs text-slate-200 cursor-pointer"
                                >
                                  Reprice
                                </button>
                                <button
                                  onClick={() => void handleDiscontinueProduct(p)}
                                  className="rounded-lg bg-rose-500/15 hover:bg-rose-500/25 text-rose-300 px-2.5 py-1 text-xs cursor-pointer"
                                >
                                  Discontinue
                                </button>
                              </div>
                            )}
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            </div>
          </div>
        )}

        {/* TAB 3: INVENTORY */}
        {activeTab === 'inventory' && (
          <div className="grid grid-cols-1 lg:grid-cols-3 gap-6">
            <div className="lg:col-span-2 rounded-2xl bg-slate-900/70 border border-slate-800 overflow-hidden">
              <div className="px-5 py-4 border-b border-slate-800 flex items-center justify-between">
                <h2 className="font-semibold text-white text-sm">
                  Warehouse Stock Levels (<code className="text-indigo-300">inventory.stock_items</code>)
                </h2>
              </div>
              <div className="overflow-x-auto">
                <table className="w-full text-left text-sm">
                  <thead className="bg-slate-900/90 text-xs uppercase text-slate-400 border-b border-slate-800">
                    <tr>
                      <th className="px-4 py-3">SKU</th>
                      <th className="px-4 py-3">On Hand</th>
                      <th className="px-4 py-3">Reserved</th>
                      <th className="px-4 py-3">Available</th>
                      <th className="px-4 py-3 text-right">Restock</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-800/70">
                    {stock.map((item) => (
                      <tr key={item.id} className="hover:bg-slate-900/40">
                        <td className="px-4 py-3">
                          <div className="font-mono text-xs text-indigo-300">{item.sku}</div>
                          <div className="text-white font-medium text-xs">{item.productName}</div>
                        </td>
                        <td className="px-4 py-3 tabular-nums">{item.quantityOnHand}</td>
                        <td className="px-4 py-3 tabular-nums text-amber-300">{item.quantityReserved}</td>
                        <td className="px-4 py-3 tabular-nums">
                          <span
                            className={`px-2 py-0.5 rounded-full text-xs font-medium ${
                              item.isLowStock
                                ? 'bg-amber-500/15 text-amber-300 ring-1 ring-amber-500/30'
                                : 'bg-emerald-500/15 text-emerald-300'
                            }`}
                          >
                            {item.availableQuantity} avail
                          </span>
                        </td>
                        <td className="px-4 py-3 text-right">
                          {hasPermission('inventory:modify') && !item.isDiscontinued && (
                            <div className="inline-flex items-center gap-1.5">
                              <input
                                type="number"
                                min="1"
                                placeholder="10"
                                value={restockQty[item.productId] || ''}
                                onChange={(e) =>
                                  setRestockQty({ ...restockQty, [item.productId]: e.target.value })
                                }
                                className="w-16 rounded-lg bg-slate-950 border border-slate-800 px-2 py-1 text-xs"
                              />
                              <button
                                onClick={() => void handleRestock(item)}
                                className="rounded-lg bg-indigo-600 hover:bg-indigo-500 px-2.5 py-1 text-xs font-medium text-white cursor-pointer"
                              >
                                + Restock
                              </button>
                            </div>
                          )}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>

            <div className="rounded-2xl bg-slate-900/70 border border-slate-800 p-5">
              <h3 className="font-semibold text-white text-sm mb-3">
                Stock Movement Ledger (<code className="text-indigo-300">stock_movements</code>)
              </h3>
              <div className="space-y-2.5 max-h-[520px] overflow-y-auto pr-1">
                {movements.map((m) => (
                  <div
                    key={m.id}
                    className="rounded-xl bg-slate-950/70 border border-slate-800/80 p-3 text-xs space-y-1"
                  >
                    <div className="flex items-center justify-between">
                      <span className="font-mono text-indigo-300">{m.sku}</span>
                      <span
                        className={`font-semibold tabular-nums ${
                          m.quantityDelta >= 0 ? 'text-emerald-400' : 'text-amber-300'
                        }`}
                      >
                        {m.quantityDelta >= 0 ? `+${m.quantityDelta}` : m.quantityDelta} ({m.movementType})
                      </span>
                    </div>
                    <div className="text-slate-400">{m.reference}</div>
                  </div>
                ))}
              </div>
            </div>
          </div>
        )}

        {/* TAB 4: ORDERS */}
        {activeTab === 'orders' && (
          <div className="grid grid-cols-1 lg:grid-cols-3 gap-6">
            {/* Place Order Form */}
            <form
              onSubmit={(e) => void handlePlaceOrder(e)}
              className="rounded-2xl bg-slate-900/70 border border-slate-800 p-5 space-y-4 self-start"
            >
              <div>
                <h2 className="font-semibold text-white text-sm">Submit B2B Purchase Order</h2>
                <p className="text-xs text-slate-400 mt-0.5">
                  Validates SKUs synchronously via <code>ICatalogPublicApi</code>, then reserves stock asynchronously via{' '}
                  <code>OrderPlacedIntegrationEvent</code>.
                </p>
              </div>

              <div className="space-y-2.5">
                <input
                  value={orderForm.recipientName}
                  onChange={(e) => setOrderForm({ ...orderForm, recipientName: e.target.value })}
                  placeholder="Recipient / Company"
                  className="w-full rounded-xl bg-slate-950 border border-slate-800 px-3 py-2 text-xs"
                  required
                />
                <input
                  value={orderForm.shippingStreet}
                  onChange={(e) => setOrderForm({ ...orderForm, shippingStreet: e.target.value })}
                  placeholder="Street Address"
                  className="w-full rounded-xl bg-slate-950 border border-slate-800 px-3 py-2 text-xs"
                  required
                />
                <div className="grid grid-cols-3 gap-2">
                  <input
                    value={orderForm.shippingCity}
                    onChange={(e) => setOrderForm({ ...orderForm, shippingCity: e.target.value })}
                    placeholder="City"
                    className="rounded-xl bg-slate-950 border border-slate-800 px-3 py-2 text-xs"
                    required
                  />
                  <input
                    value={orderForm.shippingCountry}
                    onChange={(e) => setOrderForm({ ...orderForm, shippingCountry: e.target.value })}
                    placeholder="Country"
                    className="rounded-xl bg-slate-950 border border-slate-800 px-3 py-2 text-xs"
                    required
                  />
                  <input
                    value={orderForm.shippingPostalCode}
                    onChange={(e) => setOrderForm({ ...orderForm, shippingPostalCode: e.target.value })}
                    placeholder="Postal"
                    className="rounded-xl bg-slate-950 border border-slate-800 px-3 py-2 text-xs"
                    required
                  />
                </div>
              </div>

              <div className="space-y-2">
                <div className="flex items-center justify-between text-xs text-slate-400">
                  <span>Line Items</span>
                  <button
                    type="button"
                    onClick={() =>
                      activeProducts[0] &&
                      setOrderLines([...orderLines, { productId: activeProducts[0].id, quantity: 1 }])
                    }
                    className="text-indigo-400 hover:text-indigo-300 cursor-pointer"
                  >
                    + Add Line
                  </button>
                </div>

                {orderLines.map((line, idx) => (
                  <div key={idx} className="flex items-center gap-2">
                    <select
                      value={line.productId}
                      onChange={(e) => {
                        const copy = [...orderLines];
                        copy[idx] = { ...copy[idx], productId: e.target.value };
                        setOrderLines(copy);
                      }}
                      className="flex-1 rounded-xl bg-slate-950 border border-slate-800 px-2.5 py-2 text-xs"
                    >
                      {activeProducts.map((p) => {
                        const avail = stockByProduct.get(p.id)?.availableQuantity ?? 0;
                        return (
                          <option key={p.id} value={p.id}>
                            {p.sku} (${p.unitPrice}) · {avail} avail
                          </option>
                        );
                      })}
                    </select>
                    <input
                      type="number"
                      min="1"
                      value={line.quantity}
                      onChange={(e) => {
                        const copy = [...orderLines];
                        copy[idx] = { ...copy[idx], quantity: Number(e.target.value) };
                        setOrderLines(copy);
                      }}
                      className="w-16 rounded-xl bg-slate-950 border border-slate-800 px-2.5 py-2 text-xs tabular-nums"
                    />
                  </div>
                ))}
              </div>

              <button
                type="submit"
                disabled={!hasPermission('orders:create')}
                className="w-full rounded-xl bg-indigo-600 hover:bg-indigo-500 py-2.5 text-sm font-medium text-white transition cursor-pointer disabled:opacity-40"
              >
                {hasPermission('orders:create')
                  ? 'Place Purchase Order'
                  : 'Switch to Admin or Customer Persona to Order'}
              </button>
            </form>

            {/* Orders List */}
            <div className="lg:col-span-2 space-y-3">
              {orders.length === 0 ? (
                <div className="rounded-2xl bg-slate-900/70 border border-slate-800 p-8 text-center text-sm text-slate-400">
                  No orders visible for the current persona yet.
                </div>
              ) : (
                orders.map((o) => (
                  <div
                    key={o.id}
                    className="rounded-2xl bg-slate-900/70 border border-slate-800 p-4 space-y-3"
                  >
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div>
                        <span className="font-mono text-sm font-semibold text-white mr-2">
                          {o.orderNumber}
                        </span>
                        <span className="text-xs text-slate-400">
                          {o.customerName} · {o.shippingCity}, {o.shippingCountry}
                        </span>
                      </div>
                      <div className="flex items-center gap-2">
                        <span className="text-sm font-semibold tabular-nums text-white">
                          ${o.totalAmount.toLocaleString('en-US', { minimumFractionDigits: 2 })}
                        </span>
                        <span className={`text-xs px-2.5 py-0.5 rounded-full ${statusBadgeClass(o.status)}`}>
                          {o.status}
                        </span>
                        {(o.status === 'PendingStock' || o.status === 'Confirmed') &&
                          hasPermission('orders:create') && (
                            <button
                              onClick={() => void handleCancelOrder(o)}
                              className="rounded-lg bg-rose-500/15 hover:bg-rose-500/25 text-rose-300 px-2.5 py-1 text-xs cursor-pointer"
                            >
                              Cancel
                            </button>
                          )}
                      </div>
                    </div>

                    <div className="flex flex-wrap gap-2 text-xs">
                      {o.items.map((item) => (
                        <span
                          key={item.id}
                          className="rounded-lg bg-slate-950 border border-slate-800 px-2.5 py-1 text-slate-300"
                        >
                          <span className="font-mono text-indigo-300">{item.sku}</span> × {item.quantity} ($
                          {item.lineTotal.toLocaleString()})
                        </span>
                      ))}
                    </div>

                    {o.trackingCode && (
                      <div className="text-xs text-sky-300 bg-sky-500/10 border border-sky-500/20 rounded-lg px-3 py-1.5">
                        Carrier: <strong>{o.carrier}</strong> · Tracking: <code className="font-mono">{o.trackingCode}</code>
                      </div>
                    )}

                    {o.rejectionReason && (
                      <div className="text-xs text-rose-300 bg-rose-500/10 border border-rose-500/20 rounded-lg px-3 py-1.5">
                        Saga Compensation Reason: {o.rejectionReason}
                      </div>
                    )}
                  </div>
                ))
              )}
            </div>
          </div>
        )}

        {/* TAB 5: SHIPMENTS & ARCHITECTURE INSPECTOR */}
        {activeTab === 'shipments' && (
          <div className="space-y-6">
            {/* Warehouse Fulfillment Queue */}
            <div className="rounded-2xl bg-slate-900/70 border border-slate-800 p-5 space-y-4">
              <div className="flex items-center justify-between">
                <div>
                  <h2 className="font-semibold text-white text-sm">
                    Warehouse Fulfillment Queue (<code className="text-indigo-300">shipments.shipments</code>)
                  </h2>
                  <p className="text-xs text-slate-400">
                    Automatically created when <code>OrderStockReservedIntegrationEvent</code> is published on the Channels Bus.
                  </p>
                </div>
              </div>

              {shipments.length === 0 ? (
                <p className="text-sm text-slate-400 py-3">
                  No shipments queued yet. Place a confirmed order to watch Shipments react automatically!
                </p>
              ) : (
                <div className="space-y-3">
                  {shipments.map((s) => (
                    <div
                      key={s.id}
                      className="rounded-xl bg-slate-950/80 border border-slate-800 p-4 flex flex-wrap items-center justify-between gap-4"
                    >
                      <div className="space-y-1">
                        <div className="flex items-center gap-2">
                          <span className="font-mono text-sm font-semibold text-white">
                            {s.shipmentNumber}
                          </span>
                          <span className="text-xs text-slate-400">for {s.orderNumber}</span>
                          <span className={`text-xs px-2.5 py-0.5 rounded-full ${statusBadgeClass(s.status)}`}>
                            {s.status}
                          </span>
                        </div>
                        <div className="text-xs text-slate-400">
                          {s.recipientName} — {s.shippingStreet}, {s.shippingCity} ({s.items.length} SKU lines)
                        </div>
                        {s.trackingCode && (
                          <div className="text-xs text-sky-300">
                            {s.carrier} · <span className="font-mono">{s.trackingCode}</span>
                          </div>
                        )}
                      </div>

                      {hasPermission('shipments:manage') && (
                        <div className="flex flex-wrap items-center gap-2">
                          {s.status === 'Pending' && (
                            <button
                              onClick={() => void handleShipmentStep(s, 'pick')}
                              className="rounded-lg bg-amber-500/20 hover:bg-amber-500/30 text-amber-200 px-3 py-1.5 text-xs font-medium cursor-pointer"
                            >
                              1. Start Picking
                            </button>
                          )}
                          {(s.status === 'Pending' || s.status === 'Picking') && (
                            <button
                              onClick={() => void handleShipmentStep(s, 'pack')}
                              className="rounded-lg bg-sky-500/20 hover:bg-sky-500/30 text-sky-200 px-3 py-1.5 text-xs font-medium cursor-pointer"
                            >
                              2. Mark Packed
                            </button>
                          )}
                          {(s.status === 'Pending' || s.status === 'Picking' || s.status === 'Packed') && (
                            <div className="flex items-center gap-1.5">
                              <input
                                placeholder="Carrier (DHL Express)"
                                value={carrierInputs[s.id]?.carrier || ''}
                                onChange={(e) =>
                                  setCarrierInputs({
                                    ...carrierInputs,
                                    [s.id]: {
                                      carrier: e.target.value,
                                      tracking: carrierInputs[s.id]?.tracking || ''
                                    }
                                  })
                                }
                                className="w-36 rounded-lg bg-slate-900 border border-slate-800 px-2.5 py-1.5 text-xs"
                              />
                              <button
                                onClick={() => void handleShipmentStep(s, 'dispatch')}
                                className="rounded-lg bg-indigo-600 hover:bg-indigo-500 text-white px-3 py-1.5 text-xs font-medium cursor-pointer"
                              >
                                3. Dispatch
                              </button>
                            </div>
                          )}
                          {s.status === 'Dispatched' && (
                            <button
                              onClick={() => void handleShipmentStep(s, 'deliver')}
                              className="rounded-lg bg-emerald-600 hover:bg-emerald-500 text-white px-3 py-1.5 text-xs font-medium cursor-pointer"
                            >
                              4. Confirm Delivery
                            </button>
                          )}
                        </div>
                      )}
                    </div>
                  ))}
                </div>
              )}
            </div>

            {/* Architecture & Channels Topic Subscriptions Matrix */}
            {architecture && (
              <div className="rounded-2xl bg-slate-900/70 border border-slate-800 overflow-hidden">
                <div className="px-5 py-4 border-b border-slate-800 flex flex-wrap items-center justify-between gap-2">
                  <div>
                    <h3 className="font-semibold text-white text-sm">
                      Live <code>System.Threading.Channels</code> Topic → Subscription Routing Table
                    </h3>
                    <p className="text-xs text-slate-400">
                      O(1) <code>FrozenDictionary</code> topic router — events deliver exclusively to subscribed module queues (zero broadcast fan-out).
                    </p>
                  </div>
                  <div className="text-xs text-slate-300 tabular-nums">
                    Published: <strong>{architecture.eventBus.totalPublished}</strong> · Delivered:{' '}
                    <strong>{architecture.eventBus.totalDelivered}</strong> · Retried:{' '}
                    <strong>{architecture.eventBus.totalRetried}</strong> · Dead-Lettered:{' '}
                    <strong>{architecture.eventBus.totalDeadLettered}</strong>
                  </div>
                </div>

                <div className="overflow-x-auto">
                  <table className="w-full text-left text-xs">
                    <thead className="bg-slate-900/90 uppercase text-slate-400 border-b border-slate-800">
                      <tr>
                        <th className="px-4 py-2.5">Topic</th>
                        <th className="px-4 py-2.5">Subscription Queue</th>
                        <th className="px-4 py-2.5">Integration Event</th>
                        <th className="px-4 py-2.5">Pending</th>
                        <th className="px-4 py-2.5">Delivered</th>
                        <th className="px-4 py-2.5">Retries</th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-slate-800/70">
                      {architecture.eventBus.subscriptions.map((sub) => (
                        <tr key={sub.subscriptionName} className="hover:bg-slate-900/40">
                          <td className="px-4 py-2.5 font-mono text-indigo-300">{sub.topicName}</td>
                          <td className="px-4 py-2.5 font-mono text-white">{sub.subscriptionName}</td>
                          <td className="px-4 py-2.5 text-slate-300">{sub.eventTypeName}</td>
                          <td className="px-4 py-2.5 tabular-nums">{sub.pendingMessages}</td>
                          <td className="px-4 py-2.5 tabular-nums text-emerald-300 font-medium">
                            {sub.deliveredCount}
                          </td>
                          <td className="px-4 py-2.5 tabular-nums text-slate-400">{sub.retriedCount}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>
            )}
          </div>
        )}
      </main>

      {/* Manual Sign-In Modal */}
      {showLoginModal && (
        <div className="fixed inset-0 z-50 bg-black/70 backdrop-blur-sm flex items-center justify-center p-4">
          <form
            onSubmit={(e) => void handleManualLogin(e)}
            className="w-full max-w-sm rounded-2xl bg-slate-900 border border-slate-800 p-6 space-y-4"
          >
            <div className="flex items-center justify-between">
              <h3 className="font-semibold text-white">
                {isOidc
                  ? 'Sign In with your identity provider'
                  : 'Sign In with JWT'}
              </h3>
              <button
                type="button"
                onClick={() => setShowLoginModal(false)}
                className="text-xs text-slate-400 hover:text-white cursor-pointer"
              >
                Close
              </button>
            </div>
            {!isOidc && <>
            <input
              type="email"
              value={loginEmail}
              onChange={(e) => setLoginEmail(e.target.value)}
              placeholder="admin@orbit.io"
              className="w-full rounded-xl bg-slate-950 border border-slate-800 px-3.5 py-2 text-sm"
              required
            />
            <input
              type="password"
              value={loginPassword}
              onChange={(e) => setLoginPassword(e.target.value)}
              placeholder="Password"
              className="w-full rounded-xl bg-slate-950 border border-slate-800 px-3.5 py-2 text-sm"
              required
            />
            </>}
            <button
              type="submit"
              className="w-full rounded-xl bg-indigo-600 hover:bg-indigo-500 py-2 text-sm font-medium text-white cursor-pointer"
            >
              Sign In
            </button>
          </form>
        </div>
      )}
    </div>
  );
}
