import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type {
  ArchitectureSnapshot,
  AuthSession,
  Category,
  DemoPersona,
  Order,
  OrdersOverview,
  Product,
  ReadinessReport,
  Shipment,
  StockItem,
  StockMovement
} from './api';
import App from './App';
import * as oidc from './oidc';

const SESSION_KEY = 'orbit_auth_session_v1';

const DEMO_PERSONAS: DemoPersona[] = [
  {
    label: 'Ops Admin',
    role: 'Admin',
    email: 'admin@orbit.io',
    password: 'AdminPassword123!',
    firstName: 'Elena',
    lastName: 'Vance',
    summary: 'Full platform administrator'
  },
  {
    label: 'Warehouse Lead',
    role: 'Warehouse',
    email: 'warehouse@orbit.io',
    password: 'WarehousePassword123!',
    firstName: 'Marcus',
    lastName: 'Cole',
    summary: 'Inventory & shipments operations'
  },
  {
    label: 'B2B Buyer',
    role: 'Customer',
    email: 'customer@orbit.io',
    password: 'CustomerPassword123!',
    firstName: 'Liam',
    lastName: 'OConnor',
    summary: 'B2B order placement'
  }
];

const ADMIN_SESSION: AuthSession = {
  accessToken: 'admin-jwt-token',
  userId: 'usr-admin',
  email: 'admin@orbit.io',
  firstName: 'Elena',
  lastName: 'Vance',
  roles: ['Admin'],
  permissions: ['catalog:modify', 'inventory:modify', 'orders:create', 'shipments:manage']
};

const WAREHOUSE_SESSION: AuthSession = {
  accessToken: 'warehouse-jwt-token',
  userId: 'usr-warehouse',
  email: 'warehouse@orbit.io',
  firstName: 'Marcus',
  lastName: 'Cole',
  roles: ['Warehouse'],
  permissions: ['inventory:modify', 'shipments:manage']
};

const CUSTOMER_SESSION: AuthSession = {
  accessToken: 'customer-jwt-token',
  userId: 'usr-customer',
  email: 'customer@orbit.io',
  firstName: 'Liam',
  lastName: 'OConnor',
  roles: ['Customer'],
  permissions: ['orders:create']
};

const CATEGORIES: Category[] = [
  {
    id: 'cat-1',
    slug: 'compute',
    name: 'Compute Nodes',
    description: 'Edge and rack servers',
    productCount: 3,
    createdAtUtc: '2026-01-01T00:00:00Z'
  },
  {
    id: 'cat-2',
    slug: 'networking',
    name: 'Networking',
    description: 'High-speed switches',
    productCount: 1,
    createdAtUtc: '2026-01-02T00:00:00Z'
  }
];

const PRODUCTS: Product[] = [
  {
    id: 'prod-1',
    categoryId: 'cat-1',
    categoryName: 'Compute Nodes',
    sku: 'SKU-GPU-1',
    name: 'Tensor GPU Rack',
    description: '8x H200 cluster node',
    unitPrice: 4500,
    currency: 'USD',
    weightGrams: 9000,
    initialStockQuantity: 10,
    reorderThreshold: 5,
    status: 'Active',
    createdAtUtc: '2026-01-01T00:00:00Z',
    updatedAtUtc: '2026-01-01T00:00:00Z'
  },
  {
    id: 'prod-2',
    categoryId: 'cat-1',
    categoryName: 'Compute Nodes',
    sku: 'SKU-DRAFT-2',
    name: 'Quantum Prototype',
    description: 'Unpublished draft hardware',
    unitPrice: 1200,
    currency: 'USD',
    weightGrams: 3000,
    initialStockQuantity: 5,
    reorderThreshold: 2,
    status: 'Draft',
    createdAtUtc: '2026-01-02T00:00:00Z',
    updatedAtUtc: '2026-01-02T00:00:00Z'
  },
  {
    id: 'prod-3',
    categoryId: 'cat-1',
    categoryName: 'Compute Nodes',
    sku: 'SKU-OLD-3',
    name: 'Legacy Blade G1',
    description: 'End of life blade',
    unitPrice: 800,
    currency: 'USD',
    weightGrams: 4000,
    initialStockQuantity: 2,
    reorderThreshold: 1,
    status: 'Discontinued',
    createdAtUtc: '2026-01-03T00:00:00Z',
    updatedAtUtc: '2026-01-03T00:00:00Z'
  },
  {
    id: 'prod-4',
    categoryId: 'cat-2',
    categoryName: 'Networking',
    sku: 'SKU-NET-4',
    name: '400G Leaf Switch',
    description: 'Low-latency ToR switch',
    unitPrice: 2200,
    currency: 'USD',
    weightGrams: 5500,
    initialStockQuantity: 25,
    reorderThreshold: 5,
    status: 'Active',
    createdAtUtc: '2026-01-04T00:00:00Z',
    updatedAtUtc: '2026-01-04T00:00:00Z'
  }
];

const STOCK_ITEMS: StockItem[] = [
  {
    id: 'stk-1',
    productId: 'prod-1',
    sku: 'SKU-GPU-1',
    productName: 'Tensor GPU Rack',
    quantityOnHand: 4,
    quantityReserved: 1,
    availableQuantity: 3,
    reorderThreshold: 5,
    isLowStock: true,
    isDiscontinued: false,
    updatedAtUtc: '2026-01-05T00:00:00Z'
  },
  {
    id: 'stk-3',
    productId: 'prod-3',
    sku: 'SKU-OLD-3',
    productName: 'Legacy Blade G1',
    quantityOnHand: 2,
    quantityReserved: 0,
    availableQuantity: 2,
    reorderThreshold: 1,
    isLowStock: false,
    isDiscontinued: true,
    updatedAtUtc: '2026-01-05T00:00:00Z'
  },
  {
    id: 'stk-4',
    productId: 'prod-4',
    sku: 'SKU-NET-4',
    productName: '400G Leaf Switch',
    quantityOnHand: 25,
    quantityReserved: 2,
    availableQuantity: 23,
    reorderThreshold: 5,
    isLowStock: false,
    isDiscontinued: false,
    updatedAtUtc: '2026-01-05T00:00:00Z'
  }
];

const STOCK_MOVEMENTS: StockMovement[] = [
  {
    id: 'mov-1',
    productId: 'prod-1',
    sku: 'SKU-GPU-1',
    movementType: 'Restock',
    quantityDelta: 10,
    reference: 'Initial warehouse load',
    occurredAtUtc: '2026-01-05T01:00:00Z'
  },
  {
    id: 'mov-2',
    productId: 'prod-1',
    sku: 'SKU-GPU-1',
    movementType: 'Reservation',
    quantityDelta: -2,
    reference: 'ORD-1001',
    occurredAtUtc: '2026-01-05T02:00:00Z'
  }
];

const ORDERS: Order[] = [
  {
    id: 'ord-1',
    orderNumber: 'ORD-1001',
    customerId: 'usr-customer',
    customerName: 'Acme Corp',
    customerEmail: 'customer@orbit.io',
    shippingStreet: '100 Main St',
    shippingCity: 'Austin',
    shippingCountry: 'USA',
    shippingPostalCode: '78701',
    currency: 'USD',
    totalAmount: 9000,
    status: 'Confirmed',
    createdAtUtc: '2026-01-06T00:00:00Z',
    updatedAtUtc: '2026-01-06T00:01:00Z',
    items: [
      {
        id: 'oi-1',
        productId: 'prod-1',
        sku: 'SKU-GPU-1',
        productName: 'Tensor GPU Rack',
        quantity: 2,
        unitPrice: 4500,
        lineTotal: 9000
      }
    ]
  },
  {
    id: 'ord-2',
    orderNumber: 'ORD-1002',
    customerId: 'usr-customer',
    customerName: 'Orbit Labs',
    customerEmail: 'customer@orbit.io',
    shippingStreet: '200 Congress Ave',
    shippingCity: 'Seattle',
    shippingCountry: 'USA',
    shippingPostalCode: '98101',
    currency: 'USD',
    totalAmount: 2200,
    status: 'Shipped',
    carrier: 'FedEx',
    trackingCode: 'FX-88291',
    createdAtUtc: '2026-01-06T01:00:00Z',
    updatedAtUtc: '2026-01-06T02:00:00Z',
    items: [
      {
        id: 'oi-2',
        productId: 'prod-4',
        sku: 'SKU-NET-4',
        productName: '400G Leaf Switch',
        quantity: 1,
        unitPrice: 2200,
        lineTotal: 2200
      }
    ]
  },
  {
    id: 'ord-3',
    orderNumber: 'ORD-1003',
    customerId: 'usr-customer',
    customerName: 'Nova AI',
    customerEmail: 'customer@orbit.io',
    shippingStreet: '300 Market St',
    shippingCity: 'San Francisco',
    shippingCountry: 'USA',
    shippingPostalCode: '94105',
    currency: 'USD',
    totalAmount: 4500,
    status: 'StockRejected',
    rejectionReason: 'Insufficient inventory for SKU-GPU-1',
    createdAtUtc: '2026-01-06T02:00:00Z',
    updatedAtUtc: '2026-01-06T02:05:00Z',
    items: [
      {
        id: 'oi-3',
        productId: 'prod-1',
        sku: 'SKU-GPU-1',
        productName: 'Tensor GPU Rack',
        quantity: 1,
        unitPrice: 4500,
        lineTotal: 4500
      }
    ]
  },
  {
    id: 'ord-4',
    orderNumber: 'ORD-1004',
    customerId: 'usr-customer',
    customerName: 'Helios',
    customerEmail: 'customer@orbit.io',
    shippingStreet: '400 First St',
    shippingCity: 'Denver',
    shippingCountry: 'USA',
    shippingPostalCode: '80202',
    currency: 'USD',
    totalAmount: 2200,
    status: 'PendingStock',
    createdAtUtc: '2026-01-06T03:00:00Z',
    updatedAtUtc: '2026-01-06T03:00:00Z',
    items: []
  },
  {
    id: 'ord-5',
    orderNumber: 'ORD-1005',
    customerId: 'usr-customer',
    customerName: 'Vertex',
    customerEmail: 'customer@orbit.io',
    shippingStreet: '500 Pine St',
    shippingCity: 'Boston',
    shippingCountry: 'USA',
    shippingPostalCode: '02108',
    currency: 'USD',
    totalAmount: 4400,
    status: 'Delivered',
    createdAtUtc: '2026-01-06T04:00:00Z',
    updatedAtUtc: '2026-01-06T05:00:00Z',
    items: []
  },
  {
    id: 'ord-6',
    orderNumber: 'ORD-1006',
    customerId: 'usr-customer',
    customerName: 'Echo Systems',
    customerEmail: 'customer@orbit.io',
    shippingStreet: '600 Oak St',
    shippingCity: 'Chicago',
    shippingCountry: 'USA',
    shippingPostalCode: '60601',
    currency: 'USD',
    totalAmount: 2200,
    status: 'Cancelled',
    createdAtUtc: '2026-01-06T05:00:00Z',
    updatedAtUtc: '2026-01-06T05:10:00Z',
    items: []
  }
];

const ORDERS_OVERVIEW: OrdersOverview = {
  totalOrders: 6,
  pendingStockCount: 1,
  confirmedCount: 1,
  shippedCount: 1,
  deliveredCount: 1,
  rejectedOrCancelledCount: 2,
  confirmedRevenue: 15600
};

const SHIPMENTS: Shipment[] = [
  {
    id: 'shp-1',
    shipmentNumber: 'SHP-5001',
    orderId: 'ord-1',
    orderNumber: 'ORD-1001',
    recipientName: 'Acme Corp',
    shippingStreet: '100 Main St',
    shippingCity: 'Austin',
    shippingCountry: 'USA',
    shippingPostalCode: '78701',
    status: 'Pending',
    createdAtUtc: '2026-01-06T00:02:00Z',
    items: [
      { id: 'si-1', productId: 'prod-1', sku: 'SKU-GPU-1', productName: 'Tensor GPU Rack', quantity: 2 }
    ]
  },
  {
    id: 'shp-2',
    shipmentNumber: 'SHP-5002',
    orderId: 'ord-2',
    orderNumber: 'ORD-1002',
    recipientName: 'Orbit Labs',
    shippingStreet: '200 Congress Ave',
    shippingCity: 'Seattle',
    shippingCountry: 'USA',
    shippingPostalCode: '98101',
    status: 'Picking',
    createdAtUtc: '2026-01-06T00:05:00Z',
    items: []
  },
  {
    id: 'shp-3',
    shipmentNumber: 'SHP-5003',
    orderId: 'ord-4',
    orderNumber: 'ORD-1004',
    recipientName: 'Helios',
    shippingStreet: '400 First St',
    shippingCity: 'Denver',
    shippingCountry: 'USA',
    shippingPostalCode: '80202',
    status: 'Packed',
    createdAtUtc: '2026-01-06T00:10:00Z',
    items: []
  },
  {
    id: 'shp-4',
    shipmentNumber: 'SHP-5004',
    orderId: 'ord-5',
    orderNumber: 'ORD-1005',
    recipientName: 'Vertex',
    shippingStreet: '500 Pine St',
    shippingCity: 'Boston',
    shippingCountry: 'USA',
    shippingPostalCode: '02108',
    status: 'Dispatched',
    carrier: 'UPS Air',
    trackingCode: 'UPS-7712',
    createdAtUtc: '2026-01-06T00:15:00Z',
    items: []
  },
  {
    id: 'shp-5',
    shipmentNumber: 'SHP-5005',
    orderId: 'ord-6',
    orderNumber: 'ORD-1006',
    recipientName: 'Echo Systems',
    shippingStreet: '600 Oak St',
    shippingCity: 'Chicago',
    shippingCountry: 'USA',
    shippingPostalCode: '60601',
    status: 'Delivered',
    carrier: 'DHL Express',
    trackingCode: 'DHL-3301',
    createdAtUtc: '2026-01-06T00:20:00Z',
    items: []
  }
];

const ARCHITECTURE: ArchitectureSnapshot = {
  service: 'Orbit.Api',
  runtime: 'Rust 1.90',
  databaseEngine: 'PostgreSQL 18',
  messagingTransport: 'Bounded Channels',
  modules: [
    { moduleName: 'Users', schemaName: 'users', dbContext: 'UsersDbContext' },
    { moduleName: 'Catalog', schemaName: 'catalog', dbContext: 'CatalogDbContext' }
  ],
  eventBus: {
    totalPublished: 42,
    totalDelivered: 40,
    totalRetried: 1,
    totalDeadLettered: 0,
    activeInFlight: 0,
    subscriptions: [
      {
        topicName: 'order-placed',
        eventTypeName: 'OrderPlacedIntegrationEvent',
        subscriptionName: 'inventory.order-placed',
        handlerTypeName: 'OrderPlacedHandler',
        pendingMessages: 0,
        deliveredCount: 18,
        retriedCount: 0,
        deadLetteredCount: 0
      }
    ],
    deadLetters: []
  }
};

const READINESS: ReadinessReport = {
  status: 'Healthy',
  totalDurationMs: 12,
  checks: [
    { name: 'users', status: 'Healthy', durationMs: 2 },
    { name: 'catalog', status: 'Healthy', durationMs: 2 },
    { name: 'inventory', status: 'Healthy', durationMs: 2 },
    { name: 'orders', status: 'Healthy', durationMs: 3 },
    { name: 'shipments', status: 'Healthy', durationMs: 3 }
  ]
};

function jsonResponse(body: unknown, status = 200): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: vi.fn().mockResolvedValue(body)
  } as unknown as Response;
}

type RouteOverride = (url: string, init?: RequestInit) => Response | Promise<Response> | undefined;

function installFetchMock(override?: RouteOverride) {
  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
    const url = String(input);
    const method = init?.method ?? 'GET';

    if (override) {
      const custom = await override(url, init);
      if (custom) return custom;
    }

    if (url === '/api/system/demo-personas') return jsonResponse(DEMO_PERSONAS);
    if (url === '/api/system/architecture') return jsonResponse(ARCHITECTURE);
    if (url === '/ready') return jsonResponse(READINESS);

    if (url === '/api/users/login' && method === 'POST') {
      const body = JSON.parse(String(init?.body ?? '{}')) as { email?: string };
      if (body.email === WAREHOUSE_SESSION.email) return jsonResponse(WAREHOUSE_SESSION);
      if (body.email === CUSTOMER_SESSION.email) return jsonResponse(CUSTOMER_SESSION);
      return jsonResponse(ADMIN_SESSION);
    }

    if (url === '/api/catalog/categories') return jsonResponse(CATEGORIES);
    if (url.startsWith('/api/catalog/products?')) {
      return jsonResponse({
        items: PRODUCTS,
        page: 1,
        pageSize: 50,
        totalCount: PRODUCTS.length,
        hasNextPage: false,
        hasPreviousPage: false
      });
    }
    if (url === '/api/catalog/products' && method === 'POST') {
      return jsonResponse({ productId: 'prod-new-1' }, 201);
    }
    if (url.match(/^\/api\/catalog\/products\/[^/]+\/(publish|price|discontinue)$/)) {
      return jsonResponse(null, 204);
    }

    if (url.startsWith('/api/inventory/stock?')) return jsonResponse(STOCK_ITEMS);
    if (url.match(/^\/api\/inventory\/stock\/[^/]+\/restock$/) && method === 'POST') {
      return jsonResponse(null, 204);
    }
    if (url.startsWith('/api/inventory/movements')) return jsonResponse(STOCK_MOVEMENTS);

    if (url.startsWith('/api/orders?')) {
      return jsonResponse({
        items: ORDERS,
        page: 1,
        pageSize: 50,
        totalCount: ORDERS.length,
        hasNextPage: false,
        hasPreviousPage: false
      });
    }
    if (url === '/api/orders/overview') return jsonResponse(ORDERS_OVERVIEW);
    if (url === '/api/orders' && method === 'POST') {
      return jsonResponse({ orderId: 'ord-created-1' }, 201);
    }
    if (url.match(/^\/api\/orders\/[^/]+\/cancel$/) && method === 'POST') {
      return jsonResponse(null, 204);
    }
    if (url.match(/^\/api\/orders\/[^/]+$/) && method === 'GET') {
      return jsonResponse({
        ...ORDERS[0],
        id: url.split('/').pop()!,
        orderNumber: 'ORD-NEW-1',
        status: 'Confirmed'
      });
    }

    if (url.startsWith('/api/shipments') && method === 'GET') return jsonResponse(SHIPMENTS);
    if (url.match(/^\/api\/shipments\/[^/]+\/(start-picking|pack|dispatch|deliver)$/)) {
      return jsonResponse(null, 204);
    }

    return jsonResponse({ detail: `Unhandled mock route: ${method} ${url}` }, 404);
  });

  vi.stubGlobal('fetch', fetchMock);
  return fetchMock;
}

describe('Orbit Operations Console (App)', () => {
  beforeEach(() => {
    localStorage.clear();
    vi.stubEnv('VITE_DEMO_AUTO_LOGIN', 'true');
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
    vi.unstubAllEnvs();
    localStorage.clear();
  });

  describe('bootstrap, session persistence & authentication', () => {
    it('auto-logs in the first demo persona, persists session, and renders Overview KPIs', async () => {
      installFetchMock();
      render(<App />);

      expect(await screen.findByText('admin@orbit.io')).toBeInTheDocument();
      expect(screen.getByText('Rust 1.90 · Modular Monolith')).toBeInTheDocument();
      expect(screen.getByText('$15,600.00')).toBeInTheDocument();
      expect(screen.getByText('5/5')).toBeInTheDocument();
      expect(screen.getByText('Healthy')).toBeInTheDocument();
      expect(screen.getByText('3 avail (min 5)')).toBeInTheDocument();
      // Only first 5 orders are shown in Recent Orders panel
      expect(screen.getByText('ORD-1001')).toBeInTheDocument();
      expect(screen.getByText('ORD-1005')).toBeInTheDocument();
      expect(screen.queryByText('ORD-1006')).not.toBeInTheDocument();

      const stored = JSON.parse(localStorage.getItem(SESSION_KEY) || '{}') as AuthSession;
      expect(stored.email).toBe('admin@orbit.io');
    });

    it('restores saved session from localStorage without calling auto-login', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(WAREHOUSE_SESSION));
      const fetchMock = installFetchMock();
      render(<App />);

      expect(await screen.findByText('warehouse@orbit.io')).toBeInTheDocument();
      const loginCalls = fetchMock.mock.calls.filter(([url]) => String(url) === '/api/users/login');
      expect(loginCalls).toHaveLength(0);
    });

    it('recovers gracefully from malformed JSON in localStorage', async () => {
      localStorage.setItem(SESSION_KEY, '{not-valid-json');
      installFetchMock();
      render(<App />);

      expect(await screen.findByText('admin@orbit.io')).toBeInTheDocument();
    });

    it('renders unauthenticated state, default runtime badge, and non-healthy status badge when personas are unavailable', async () => {
      installFetchMock((url) => {
        if (url === '/api/system/demo-personas') return jsonResponse({ detail: 'Disabled' }, 404);
        if (url === '/api/system/architecture') {
          return jsonResponse({ ...ARCHITECTURE, runtime: undefined });
        }
        if (url === '/ready') {
          return jsonResponse({
            status: 'Degraded',
            totalDurationMs: 25,
            checks: [{ name: 'users', status: 'Healthy', durationMs: 5 }]
          });
        }
        if (url.startsWith('/api/inventory/stock?')) return jsonResponse([]);
        return undefined;
      });

      render(<App />);

      expect(await screen.findByText('Sign In')).toBeInTheDocument();
      expect(screen.getByText('.NET 11 Modular Monolith')).toBeInTheDocument();
      expect(screen.getByText('Degraded')).toBeInTheDocument();
      expect(
        screen.getByText('All active SKUs are currently above their reorder thresholds.')
      ).toBeInTheDocument();
      expect(
        screen.getByText(
          'No orders placed yet. Submit an order in the Orders tab or run the Concurrency Race above!'
        )
      ).toBeInTheDocument();
    });

    it('handles initial auto-login failure silently and still refreshes public data', async () => {
      installFetchMock((url) => {
        if (url === '/api/users/login') return jsonResponse({ detail: 'Warming up' }, 503);
        return undefined;
      });

      render(<App />);

      expect(await screen.findByText('Sign In')).toBeInTheDocument();
      expect(await screen.findByText('Healthy')).toBeInTheDocument();
    });

    it('handles protected endpoint failures gracefully and shows error toast when public refresh fails', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
      let failPublic = false;

      installFetchMock((url) => {
        if (failPublic && url === '/api/catalog/categories') {
          return jsonResponse({ detail: 'Database temporarily unavailable' }, 500);
        }
        if (
          url.startsWith('/api/orders') ||
          url.startsWith('/api/shipments') ||
          url.startsWith('/api/inventory/movements')
        ) {
          return jsonResponse({ detail: 'Forbidden' }, 403);
        }
        return undefined;
      });

      const user = userEvent.setup();
      render(<App />);

      expect(await screen.findByText('admin@orbit.io')).toBeInTheDocument();
      expect(
        screen.getByText(
          'No orders placed yet. Submit an order in the Orders tab or run the Concurrency Race above!'
        )
      ).toBeInTheDocument();

      failPublic = true;
      await user.click(screen.getByRole('button', { name: /Sync/i }));
      expect(await screen.findByText('Database temporarily unavailable')).toBeInTheDocument();
    });

    it('switches personas via header buttons and surfaces persona login failures', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
      let failLogin = false;

      installFetchMock((url) => {
        if (failLogin && url === '/api/users/login') {
          return jsonResponse({ detail: 'Account locked' }, 403);
        }
        return undefined;
      });

      const user = userEvent.setup();
      render(<App />);

      await screen.findByText('admin@orbit.io');

      await user.click(screen.getByRole('button', { name: 'Warehouse' }));
      expect(await screen.findByText('warehouse@orbit.io')).toBeInTheDocument();
      expect(
        screen.getByText('Signed in as Warehouse Lead (Warehouse)')
      ).toBeInTheDocument();

      failLogin = true;
      await user.click(screen.getByRole('button', { name: 'Customer' }));
      expect(await screen.findByText('Account locked')).toBeInTheDocument();
    });

    it('opens and closes manual login modal, handles login failure and success', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
      let failManual = true;

      installFetchMock((url) => {
        if (url === '/api/users/login' && failManual) {
          return jsonResponse({ detail: 'Invalid credentials' }, 401);
        }
        return undefined;
      });

      const user = userEvent.setup();
      render(<App />);

      await screen.findByText('admin@orbit.io');

      await user.click(screen.getByRole('button', { name: /admin@orbit\.io/i }));
      expect(screen.getByText('Sign In with JWT')).toBeInTheDocument();

      await user.click(screen.getByRole('button', { name: 'Close' }));
      expect(screen.queryByText('Sign In with JWT')).not.toBeInTheDocument();

      await user.click(screen.getByRole('button', { name: /admin@orbit\.io/i }));
      await user.type(screen.getByPlaceholderText('admin@orbit.io'), 'customer@orbit.io');
      await user.type(screen.getByPlaceholderText('Password'), 'wrongpass');
      await user.click(screen.getByRole('button', { name: 'Sign In' }));
      expect(await screen.findByText('Invalid credentials')).toBeInTheDocument();

      failManual = false;
      await user.click(screen.getByRole('button', { name: 'Sign In' }));
      expect(await screen.findByText('Signed in as customer@orbit.io')).toBeInTheDocument();
      expect(screen.queryByText('Sign In with JWT')).not.toBeInTheDocument();
    });

    it('auto-dismisses toast notifications after 4500ms', async () => {
      vi.useFakeTimers({ shouldAdvanceTime: true });
      localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
      installFetchMock();

      const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
      render(<App />);

      await screen.findByText('admin@orbit.io');
      await user.click(screen.getByRole('button', { name: 'Customer' }));
      expect(await screen.findByText('Signed in as B2B Buyer (Customer)')).toBeInTheDocument();

      await act(async () => {
        vi.advanceTimersByTime(4600);
      });

      expect(screen.queryByText('Signed in as B2B Buyer (Customer)')).not.toBeInTheDocument();
    });
  });

  describe('overview quick navigation & 4-way concurrency race lab', () => {
    it('navigates from Overview quick links to Inventory and Orders tabs', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
      installFetchMock();
      const user = userEvent.setup();
      render(<App />);

      await screen.findByText('Low-Stock Warehouse Watchlist');
      await user.click(screen.getByRole('button', { name: /Manage Inventory/i }));
      expect(screen.getByText(/Warehouse Stock Levels/i)).toBeInTheDocument();

      await user.click(screen.getByRole('button', { name: /Overview & Race Lab/i }));
      await user.click(screen.getByRole('button', { name: /Open Orders/i }));
      expect(screen.getByText('Submit B2B Purchase Order')).toBeInTheDocument();
    });

    it('runs the 4-way concurrency race as Admin and renders 1 Confirmed + 3 StockRejected', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
      let placeIdx = 0;
      const pollCounts = new Map<string, number>();

      installFetchMock((url, init) => {
        if (url === '/api/orders' && init?.method === 'POST') {
          placeIdx += 1;
          return jsonResponse({ orderId: `race-ord-${placeIdx}` }, 201);
        }
        if (url.startsWith('/api/orders/race-ord-')) {
          const id = url.split('/').pop()!;
          const seen = (pollCounts.get(id) ?? 0) + 1;
          pollCounts.set(id, seen);
          if (seen === 1) {
            return jsonResponse({
              ...ORDERS[0],
              id,
              orderNumber: `RACE-${id}`,
              status: 'PendingStock'
            });
          }
          const isWinner = id === 'race-ord-1';
          return jsonResponse({
            ...ORDERS[0],
            id,
            orderNumber: `RACE-${id}`,
            status: isWinner ? 'Confirmed' : 'StockRejected',
            rejectionReason: id === 'race-ord-2' ? 'Lock lost: 0 available' : null
          });
        }
        return undefined;
      });

      const user = userEvent.setup();
      render(<App />);

      await screen.findByText('admin@orbit.io');
      await user.click(screen.getByRole('button', { name: /Run Concurrency Race/i }));

      expect(await screen.findByText('Won lock & reserved sole unit')).toBeInTheDocument();
      expect(screen.getByText('Lock lost: 0 available')).toBeInTheDocument();
      expect(screen.getAllByText('Compensated: 0 units remaining')).toHaveLength(2);
      expect(
        screen.getByText(/1 Confirmed winner, 3 StockRejected!/i)
      ).toBeInTheDocument();
    });

    it('keeps the race disabled for a customer without catalog write access', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(CUSTOMER_SESSION));
      const requests = installFetchMock();
      const user = userEvent.setup();
      render(<App />);
      await screen.findByText('customer@orbit.io');
      const button = screen.getByRole('button', { name: /Run Concurrency Race/i });
      expect(button).toBeDisabled();
      await user.click(button);
      expect(requests.mock.calls.some(([url, options]) => String(url) === '/api/catalog/products' && options?.method === 'POST')).toBe(false);
    });

    it('runs the race under the signed-in identity and handles API errors', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify({
        ...CUSTOMER_SESSION, permissions: [...CUSTOMER_SESSION.permissions, 'catalog:modify']
      }));
      let failCreate = false;
      let custRaceIdx = 0;

      const fetchMock = installFetchMock((url, init) => {
        if (url === '/api/catalog/products' && init?.method === 'POST' && failCreate) {
          return jsonResponse({ detail: 'Catalog offline' }, 503);
        }
        if (url === '/api/orders' && init?.method === 'POST') {
          custRaceIdx += 1;
          return jsonResponse({ orderId: `race-cust-${custRaceIdx}` }, 201);
        }
        if (url.startsWith('/api/orders/race-cust-')) {
          const id = url.split('/').pop()!;
          return jsonResponse({ ...ORDERS[0], id, orderNumber: `RACE-${id}`, status: 'Confirmed' });
        }
        return undefined;
      });

      const user = userEvent.setup();
      render(<App />);

      await screen.findByText('customer@orbit.io');
      await user.click(screen.getByRole('button', { name: /Run Concurrency Race/i }));

      await waitFor(() => {
        const loginCalls = fetchMock.mock.calls.filter(([u]) => String(u) === '/api/users/login');
        expect(loginCalls).toHaveLength(0);
      });
      await screen.findByText(/Race complete on RACE-/i);

      failCreate = true;
      await user.click(screen.getByRole('button', { name: /Run Concurrency Race/i }));
      expect(await screen.findByText('Catalog offline')).toBeInTheDocument();
    });
  });

  describe('catalog tab (search, RBAC, create, publish, reprice, discontinue)', () => {
    it('filters catalog, toggles New SKU form, creates published and draft SKUs, and handles create errors', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
      let failCreate = false;

      const fetchMock = installFetchMock((url, init) => {
        if (url === '/api/catalog/products' && init?.method === 'POST' && failCreate) {
          return jsonResponse({ detail: 'Duplicate SKU' }, 409);
        }
        return undefined;
      });

      const user = userEvent.setup();
      render(<App />);

      await screen.findByText('admin@orbit.io');
      await user.click(screen.getByRole('button', { name: /Catalog \(catalog\)/i }));

      expect(screen.getByText('SKU-GPU-1')).toBeInTheDocument();
      expect(screen.getByText('Unprovisioned')).toBeInTheDocument();

      // Search & status filters
      await user.type(screen.getByPlaceholderText('Search SKU or name...'), 'Tensor');
      await user.selectOptions(screen.getByDisplayValue('All Statuses'), 'Active');
      await waitFor(() => {
        expect(
          fetchMock.mock.calls.some(([u]) =>
            String(u).includes('/api/catalog/products?search=Tensor&status=Active')
          )
        ).toBe(true);
      });

      // Open New Catalog SKU form and submit published SKU
      await user.click(screen.getByRole('button', { name: /New Catalog SKU/i }));
      const form = screen.getByRole('button', { name: 'Save SKU' }).closest('form')!;
      const categorySelect = within(form).getByRole('combobox');
      await user.selectOptions(categorySelect, 'cat-2');
      await user.type(screen.getByPlaceholderText('SRV-EDGE-900'), 'srv-edge-99');
      await user.type(screen.getByPlaceholderText('Edge Inference Appliance'), 'Edge Box 99');
      await user.type(screen.getByPlaceholderText('Technical specification summary'), 'Low power node');

      const spinbuttons = within(form).getAllByRole('spinbutton');
      fireEvent.change(spinbuttons[0], { target: { value: '1250' } });
      fireEvent.change(spinbuttons[1], { target: { value: '15' } });
      fireEvent.change(spinbuttons[2], { target: { value: '3' } });

      await user.click(screen.getByRole('button', { name: 'Save SKU' }));
      expect(
        await screen.findByText(/Published SKU SRV-EDGE-99 — Inventory stock provisioned/i)
      ).toBeInTheDocument();

      // Create draft SKU (publishImmediately = false)
      await user.click(screen.getByRole('button', { name: /New Catalog SKU/i }));
      await user.type(screen.getByPlaceholderText('SRV-EDGE-900'), 'draft-01');
      await user.type(screen.getByPlaceholderText('Edge Inference Appliance'), 'Draft Box');
      await user.click(screen.getByLabelText(/Publish immediately/i));
      await user.click(screen.getByRole('button', { name: 'Save SKU' }));
      expect(await screen.findByText('Saved draft SKU DRAFT-01.')).toBeInTheDocument();

      // Create error path
      failCreate = true;
      await user.click(screen.getByRole('button', { name: /New Catalog SKU/i }));
      await user.type(screen.getByPlaceholderText('SRV-EDGE-900'), 'dup-01');
      await user.type(screen.getByPlaceholderText('Edge Inference Appliance'), 'Dup Box');
      await user.click(screen.getByRole('button', { name: 'Save SKU' }));
      expect(await screen.findByText('Duplicate SKU')).toBeInTheDocument();
    });

    it('handles publish, price validation/update, discontinue, and error paths; enforces RBAC for non-admin', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
      let failMutations = false;

      installFetchMock((url) => {
        if (failMutations && url.match(/^\/api\/catalog\/products\/[^/]+\/(publish|price|discontinue)$/)) {
          return jsonResponse({ detail: 'Catalog mutation rejected' }, 400);
        }
        return undefined;
      });

      const user = userEvent.setup();
      render(<App />);

      await screen.findByText('admin@orbit.io');
      await user.click(screen.getByRole('button', { name: /Catalog \(catalog\)/i }));

      const draftRow = screen.getByText('SKU-DRAFT-2').closest('tr')!;
      const activeRow = screen.getByText('SKU-GPU-1').closest('tr')!;
      const discRow = screen.getByText('SKU-OLD-3').closest('tr')!;

      // Discontinued row has no action buttons
      expect(within(discRow).queryByRole('button', { name: 'Discontinue' })).not.toBeInTheDocument();

      // Publish draft
      await user.click(within(draftRow).getByRole('button', { name: 'Publish' }));
      expect(
        await screen.findByText('SKU-DRAFT-2 published -> ProductPublishedIntegrationEvent dispatched.')
      ).toBeInTheDocument();

      // Reprice validation error (empty / invalid)
      await user.click(within(activeRow).getByRole('button', { name: 'Reprice' }));
      expect(await screen.findByText('Enter a valid positive unit price.')).toBeInTheDocument();

      // Reprice success
      await user.type(within(activeRow).getByPlaceholderText('New $'), '4999.5');
      await user.click(within(activeRow).getByRole('button', { name: 'Reprice' }));
      expect(await screen.findByText('Updated SKU-GPU-1 price to $4999.50.')).toBeInTheDocument();

      // Discontinue success
      await user.click(within(activeRow).getByRole('button', { name: 'Discontinue' }));
      expect(await screen.findByText('Discontinued SKU-GPU-1.')).toBeInTheDocument();

      // Error paths
      failMutations = true;
      await user.click(within(draftRow).getByRole('button', { name: 'Publish' }));
      await user.type(within(activeRow).getByPlaceholderText('New $'), '5000');
      await user.click(within(activeRow).getByRole('button', { name: 'Reprice' }));
      await user.click(within(activeRow).getByRole('button', { name: 'Discontinue' }));
      expect((await screen.findAllByText('Catalog mutation rejected')).length).toBeGreaterThanOrEqual(1);

      // Switch to Customer (no catalog:modify) -> actions & New Catalog SKU hidden
      await user.click(screen.getByRole('button', { name: 'Customer' }));
      await screen.findByText('customer@orbit.io');
      expect(screen.queryByRole('button', { name: /New Catalog SKU/i })).not.toBeInTheDocument();
      expect(screen.queryByRole('button', { name: 'Reprice' })).not.toBeInTheDocument();
    });
  });

  describe('inventory tab (stock levels, movements, restock & RBAC)', () => {
    it('renders stock and movements, handles default/custom/invalid/failed restocks, and enforces RBAC', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(WAREHOUSE_SESSION));
      let failRestock = false;

      const fetchMock = installFetchMock((url, init) => {
        if (failRestock && url.includes('/restock') && init?.method === 'POST') {
          return jsonResponse({ detail: 'Warehouse locked' }, 409);
        }
        return undefined;
      });

      const user = userEvent.setup();
      render(<App />);

      await screen.findByText('warehouse@orbit.io');
      await user.click(screen.getByRole('button', { name: /Inventory \(inventory\)/i }));

      expect(screen.getByText('+10 (Restock)')).toBeInTheDocument();
      expect(screen.getByText('-2 (Reservation)')).toBeInTheDocument();

      const lowStockRow = screen.getByText('Tensor GPU Rack').closest('tr')!;
      const discRow = screen.getByText('Legacy Blade G1').closest('tr')!;

      // Discontinued item has no restock button
      expect(within(discRow).queryByRole('button', { name: '+ Restock' })).not.toBeInTheDocument();

      // Default quantity (10) when input is blank
      await user.click(within(lowStockRow).getByRole('button', { name: '+ Restock' }));
      expect(await screen.findByText('Restocked +10 units of SKU-GPU-1.')).toBeInTheDocument();

      // Invalid quantity (0)
      const qtyInput = within(lowStockRow).getByPlaceholderText('10');
      fireEvent.change(qtyInput, { target: { value: '0' } });
      await user.click(within(lowStockRow).getByRole('button', { name: '+ Restock' }));
      expect(await screen.findByText('Restock quantity must be positive.')).toBeInTheDocument();

      // Custom valid quantity (25)
      fireEvent.change(qtyInput, { target: { value: '25' } });
      await user.click(within(lowStockRow).getByRole('button', { name: '+ Restock' }));
      expect(await screen.findByText('Restocked +25 units of SKU-GPU-1.')).toBeInTheDocument();
      expect(
        fetchMock.mock.calls.some(
          ([u, init]) =>
            String(u) === '/api/inventory/stock/prod-1/restock' &&
            String(init?.body).includes('"quantity":25')
        )
      ).toBe(true);

      // Restock API failure
      failRestock = true;
      await user.click(within(lowStockRow).getByRole('button', { name: '+ Restock' }));
      expect(await screen.findByText('Warehouse locked')).toBeInTheDocument();

      // Customer has no inventory:modify permission
      await user.click(screen.getByRole('button', { name: 'Customer' }));
      await screen.findByText('customer@orbit.io');
      expect(screen.queryByRole('button', { name: '+ Restock' })).not.toBeInTheDocument();
    });
  });

  describe('orders tab (order builder, polling outcomes, cancellation & RBAC)', () => {
    it('places orders with Confirmed, StockRejected, PendingStock timeout, validation, and API errors', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
      let pollOutcome: 'Confirmed' | 'StockRejected' | 'PendingStock' = 'Confirmed';
      let failPlace = false;

      installFetchMock((url, init) => {
        if (url === '/api/orders' && init?.method === 'POST') {
          if (failPlace) return jsonResponse({ detail: 'Catalog validation failed' }, 400);
          return jsonResponse({ orderId: 'ord-poll-1' }, 201);
        }
        if (url === '/api/orders/ord-poll-1') {
          return jsonResponse({
            ...ORDERS[0],
            id: 'ord-poll-1',
            orderNumber: 'ORD-POLL-1',
            status: pollOutcome,
            rejectionReason: pollOutcome === 'StockRejected' ? 'Out of stock' : null
          });
        }
        return undefined;
      });

      const user = userEvent.setup();
      render(<App />);

      await screen.findByText('admin@orbit.io');
      await user.click(screen.getByRole('button', { name: /Orders \(orders\)/i }));

      // Existing order decorations
      expect(screen.getByText('FX-88291')).toBeInTheDocument();
      expect(
        screen.getByText('Saga Compensation Reason: Insufficient inventory for SKU-GPU-1')
      ).toBeInTheDocument();

      // Edit shipping inputs & add a line item
      const recipientInput = screen.getByPlaceholderText('Recipient / Company');
      await user.clear(recipientInput);
      await user.type(recipientInput, 'Starlight Industries');
      fireEvent.change(screen.getByPlaceholderText('Street Address'), {
        target: { value: '777 Orbit Way' }
      });
      fireEvent.change(screen.getByPlaceholderText('City'), { target: { value: 'New York' } });
      fireEvent.change(screen.getByPlaceholderText('Country'), { target: { value: 'Canada' } });
      fireEvent.change(screen.getByPlaceholderText('Postal'), { target: { value: '10001' } });

      await user.click(screen.getByRole('button', { name: '+ Add Line' }));
      const selects = screen.getAllByRole('combobox');
      await user.selectOptions(selects[1], 'prod-4');
      const qtyInputs = screen.getAllByRole('spinbutton');
      fireEvent.change(qtyInputs[1], { target: { value: '3' } });

      // Confirmed settlement
      await user.click(screen.getByRole('button', { name: 'Place Purchase Order' }));
      expect(
        await screen.findByText('Order ORD-POLL-1 Confirmed! Stock reserved & Shipment created.')
      ).toBeInTheDocument();

      // StockRejected settlement
      pollOutcome = 'StockRejected';
      await user.click(screen.getByRole('button', { name: 'Place Purchase Order' }));
      expect(
        await screen.findByText('Order ORD-POLL-1 Compensated (StockRejected): Out of stock')
      ).toBeInTheDocument();

      // API failure on placeOrder
      failPlace = true;
      await user.click(screen.getByRole('button', { name: 'Place Purchase Order' }));
      expect(await screen.findByText('Catalog validation failed')).toBeInTheDocument();

      // Validation error when all line quantities <= 0
      failPlace = false;
      fireEvent.change(qtyInputs[0], { target: { value: '0' } });
      fireEvent.change(qtyInputs[1], { target: { value: '0' } });
      const form = screen.getByRole('button', { name: 'Place Purchase Order' }).closest('form')!;
      fireEvent.submit(form);
      expect(await screen.findByText('Select at least one active product.')).toBeInTheDocument();
    });

    it('cancels eligible orders, handles cancel error, and enforces RBAC & empty state', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
      let failCancel = false;
      let emptyOrders = false;

      installFetchMock((url) => {
        if (url.startsWith('/api/orders?') && emptyOrders) {
          return jsonResponse({
            items: [],
            page: 1,
            pageSize: 50,
            totalCount: 0,
            hasNextPage: false,
            hasPreviousPage: false
          });
        }
        if (url.includes('/cancel') && failCancel) {
          return jsonResponse({ detail: 'Order already dispatched' }, 409);
        }
        return undefined;
      });

      const user = userEvent.setup();
      render(<App />);

      await screen.findByText('admin@orbit.io');
      await user.click(screen.getByRole('button', { name: /Orders \(orders\)/i }));

      const cancelButtons = screen.getAllByRole('button', { name: 'Cancel' });
      expect(cancelButtons).toHaveLength(2); // ORD-1001 (Confirmed) + ORD-1004 (PendingStock)

      await user.click(cancelButtons[0]);
      expect(
        await screen.findByText(
          'Cancelled ORD-1001 — Inventory & Shipments notified asynchronously.'
        )
      ).toBeInTheDocument();

      failCancel = true;
      await user.click(cancelButtons[1]);
      expect(await screen.findByText('Order already dispatched')).toBeInTheDocument();

      // Switch to Warehouse (no orders:create) + empty orders
      emptyOrders = true;
      await user.click(screen.getByRole('button', { name: 'Warehouse' }));
      await screen.findByText('warehouse@orbit.io');
      const submitBtn = screen.getByRole('button', {
        name: 'Switch to Admin or Customer Persona to Order'
      });
      expect(submitBtn).toBeDisabled();
      expect(screen.getByText('No orders visible for the current persona yet.')).toBeInTheDocument();
    });
  });

  describe('shipments & architecture inspector tab', () => {
    it('executes picking, packing, dispatching (default & custom carrier), delivery, error handling, and displays routing table', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(WAREHOUSE_SESSION));
      let failTransition = false;

      const fetchMock = installFetchMock((url) => {
        if (failTransition && url.match(/^\/api\/shipments\/[^/]+\/(start-picking|pack|dispatch|deliver)$/)) {
          return jsonResponse({ detail: 'Invalid shipment state' }, 409);
        }
        return undefined;
      });

      const user = userEvent.setup();
      render(<App />);

      await screen.findByText('warehouse@orbit.io');
      await user.click(screen.getByRole('button', { name: /Shipments & EventBus/i }));

      // EventBus routing table
      expect(screen.getByText('inventory.order-placed')).toBeInTheDocument();
      expect(screen.getByText('OrderPlacedIntegrationEvent')).toBeInTheDocument();

      // Tracking banner on dispatched shipment
      expect(screen.getByText('UPS-7712')).toBeInTheDocument();

      const pendingCard = screen.getByText('SHP-5001').closest('.rounded-xl')! as HTMLElement;
      const pickingCard = screen.getByText('SHP-5002').closest('.rounded-xl')! as HTMLElement;
      const packedCard = screen.getByText('SHP-5003').closest('.rounded-xl')! as HTMLElement;
      const dispatchedCard = screen.getByText('SHP-5004').closest('.rounded-xl')! as HTMLElement;

      // 1. Start Picking
      await user.click(within(pendingCard).getByRole('button', { name: '1. Start Picking' }));
      expect(await screen.findByText('Shipment SHP-5001 moved to Picking.')).toBeInTheDocument();

      // 2. Mark Packed
      await user.click(within(pickingCard).getByRole('button', { name: '2. Mark Packed' }));
      expect(await screen.findByText('Shipment SHP-5002 Packed.')).toBeInTheDocument();

      // 3a. Dispatch with default carrier
      await user.click(within(pendingCard).getByRole('button', { name: '3. Dispatch' }));
      expect(
        await screen.findByText('Dispatched SHP-5001 — Orders & Inventory updated via Pub/Sub!')
      ).toBeInTheDocument();
      expect(
        fetchMock.mock.calls.some(
          ([u, init]) =>
            String(u) === '/api/shipments/shp-1/dispatch' &&
            String(init?.body).includes('"carrier":"DHL Express"')
        )
      ).toBe(true);

      // 3b. Dispatch with custom carrier
      const carrierInput = within(packedCard).getByPlaceholderText('Carrier (DHL Express)');
      await user.type(carrierInput, 'FedEx Priority');
      await user.click(within(packedCard).getByRole('button', { name: '3. Dispatch' }));
      expect(
        await screen.findByText('Dispatched SHP-5003 — Orders & Inventory updated via Pub/Sub!')
      ).toBeInTheDocument();
      expect(
        fetchMock.mock.calls.some(
          ([u, init]) =>
            String(u) === '/api/shipments/shp-3/dispatch' &&
            String(init?.body).includes('"carrier":"FedEx Priority"')
        )
      ).toBe(true);

      // 4. Confirm Delivery
      await user.click(within(dispatchedCard).getByRole('button', { name: '4. Confirm Delivery' }));
      expect(await screen.findByText('Confirmed delivery of SHP-5004!')).toBeInTheDocument();

      // Error handling
      failTransition = true;
      await user.click(within(dispatchedCard).getByRole('button', { name: '4. Confirm Delivery' }));
      expect(await screen.findByText('Invalid shipment state')).toBeInTheDocument();

      // RBAC: Customer lacks shipments:manage
      await user.click(screen.getByRole('button', { name: 'Customer' }));
      await screen.findByText('customer@orbit.io');
      expect(screen.queryByRole('button', { name: '1. Start Picking' })).not.toBeInTheDocument();
    });

    it('renders empty state when no shipments are queued', async () => {
      localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
      installFetchMock((url, init) => {
        if (url.startsWith('/api/shipments') && (init?.method ?? 'GET') === 'GET') {
          return jsonResponse([]);
        }
        return undefined;
      });

      const user = userEvent.setup();
      render(<App />);

      await screen.findByText('admin@orbit.io');
      await user.click(screen.getByRole('button', { name: /Shipments & EventBus/i }));
      expect(
        screen.getByText(
          'No shipments queued yet. Place a confirmed order to watch Shipments react automatically!'
        )
      ).toBeInTheDocument();
    });

    it('uses hosted sign-in for OIDC without collecting or submitting a password', async () => {
      const fetchMock = installFetchMock(url => url === '/api/system/architecture'
        ? jsonResponse({ ...ARCHITECTURE, authentication: { mode: 'Oidc', oidcAuthority: 'https://issuer.example' } })
        : undefined);
      const user = userEvent.setup();
      render(<App />);
      await screen.findByText('Healthy');
      await user.click(screen.getByRole('button', {name: 'Sign In'}));
      expect(screen.getByText('Sign In with your identity provider')).toBeInTheDocument();
      expect(screen.queryByPlaceholderText('Password')).not.toBeInTheDocument();
      expect(fetchMock.mock.calls.some(([url]) => String(url).includes('/login'))).toBe(false);
      const start = vi.spyOn(oidc, 'beginSignIn').mockResolvedValue();
      try {
        const form = screen.getByText('Sign In with your identity provider').closest('form')!;
        await user.click(within(form).getByRole('button', {name: 'Sign In'}));
        expect(start).toHaveBeenCalledWith('https://issuer.example');
      } finally {
        start.mockRestore();
      }

    });

    it('completes a hosted callback once, clears the authorization code, and uses the API profile', async () => {
      const finish = vi.spyOn(oidc, 'completeSignIn').mockResolvedValue('hosted-access');
      window.history.replaceState(null, '', '/?state=transaction&code=one-use-code');
      installFetchMock(url => url === '/api/system/architecture'
        ? jsonResponse({ ...ARCHITECTURE, authentication: { mode: 'Oidc', oidcAuthority: 'https://issuer.example' } })
        : url === '/api/users/me' ? jsonResponse({ ...CUSTOMER_SESSION, id: CUSTOMER_SESSION.userId }) : undefined);
      try {
        render(<App />);
        expect(await screen.findByText(CUSTOMER_SESSION.email)).toBeInTheDocument();
        expect(window.location.search).toBe('');
        expect(finish).toHaveBeenCalledTimes(1);
        expect(JSON.parse(localStorage.getItem(SESSION_KEY)!).accessToken).toBe('hosted-access');
      } finally {
        finish.mockRestore();
        window.history.replaceState(null, '', '/');
      }
    });

    it('leaves visitors signed out unless development auto-login is explicitly enabled', async () => {
      vi.stubEnv('VITE_DEMO_AUTO_LOGIN', '');
      const fetchMock = installFetchMock();
      render(<App />);
      await screen.findByText('Healthy');
      expect(localStorage.getItem(SESSION_KEY)).toBeNull();
      expect(fetchMock.mock.calls.some(([url]) => String(url).includes('/login'))).toBe(false);
    });
  });
});
