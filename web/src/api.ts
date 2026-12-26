export interface AuthSession {
  accessToken: string;
  userId: string;
  email: string;
  firstName: string;
  lastName: string;
  roles: string[];
  permissions: string[];
}

export interface UserProfile {
  id: string;
  email: string;
  firstName: string;
  lastName: string;
  isActive: boolean;
  createdAtUtc: string;
  roles: string[];
}

export interface DemoPersona {
  label: string;
  role: string;
  email: string;
  password: string;
  firstName: string;
  lastName: string;
  summary: string;
}

export interface Category {
  id: string;
  slug: string;
  name: string;
  description: string;
  productCount: number;
  createdAtUtc: string;
}

export interface Product {
  id: string;
  categoryId: string;
  categoryName: string;
  sku: string;
  name: string;
  description: string;
  unitPrice: number;
  currency: string;
  weightGrams: number;
  status: 'Draft' | 'Active' | 'Discontinued';
  createdAtUtc: string;
  updatedAtUtc: string;
}

export interface PagedList<T> {
  items: T[];
  page: number;
  pageSize: number;
  totalCount: number;
  hasNextPage: boolean;
  hasPreviousPage: boolean;
}

export interface StockItem {
  id: string;
  productId: string;
  sku: string;
  productName: string;
  quantityOnHand: number;
  quantityReserved: number;
  availableQuantity: number;
  reorderThreshold: number;
  isLowStock: boolean;
  isDiscontinued: boolean;
  updatedAtUtc: string;
}

export interface StockMovement {
  id: string;
  productId: string;
  sku: string;
  movementType: string;
  quantityDelta: number;
  reference: string;
  occurredAtUtc: string;
}

export interface PurchaseOrder {
  id: string;
  productId: string;
  sku: string;
  productName: string;
  supplier: string;
  orderedQuantity: number;
  receivedQuantity: number;
  status: 'Open' | 'PartiallyReceived' | 'Received' | 'Cancelled';
  createdAtUtc: string;
  updatedAtUtc: string;
}

export interface OrderItem {
  id: string;
  productId: string;
  sku: string;
  productName: string;
  quantity: number;
  unitPrice: number;
  lineTotal: number;
}

export interface Order {
  id: string;
  orderNumber: string;
  customerId: string;
  customerName: string;
  customerEmail: string;
  shippingStreet: string;
  shippingCity: string;
  shippingCountry: string;
  shippingPostalCode: string;
  currency: string;
  totalAmount: number;
  status:
    | 'PendingStock'
    | 'Confirmed'
    | 'Shipped'
    | 'Delivered'
    | 'StockRejected'
    | 'CancellationPending'
    | 'Cancelled';
  carrier?: string | null;
  trackingCode?: string | null;
  rejectionReason?: string | null;
  cancellationReason?: string | null;
  createdAtUtc: string;
  updatedAtUtc: string;
  items: OrderItem[];
}

export interface InventoryOverview {
  quantityOnHand: number;
  quantityReserved: number;
  availableQuantity: number;
  /** Only for callers who may read purchase orders. */
  outstandingPurchaseOrderCount: number | null;
  quantityOnOrder: number | null;
}

export interface OrdersOverview {
  totalOrders: number;
  pendingStockCount: number;
  confirmedCount: number;
  shippedCount: number;
  deliveredCount: number;
  rejectedOrCancelledCount: number;
  /** Revenue of confirmed, shipped and delivered orders, one entry per currency (never summed across currencies). */
  confirmedRevenueByCurrency: { currency: string; amount: number }[];
}

export interface ShipmentItem {
  id: string;
  productId: string;
  sku: string;
  productName: string;
  quantity: number;
}

export interface Shipment {
  id: string;
  shipmentNumber: string;
  orderId: string;
  orderNumber: string;
  recipientName: string;
  shippingStreet: string;
  shippingCity: string;
  shippingCountry: string;
  shippingPostalCode: string;
  status: 'Pending' | 'Picking' | 'Packed' | 'Dispatched' | 'Delivered' | 'Cancelled';
  carrier?: string | null;
  trackingCode?: string | null;
  createdAtUtc: string;
  dispatchedAtUtc?: string | null;
  deliveredAtUtc?: string | null;
  items: ShipmentItem[];
}

export interface TopicSubscriptionTelemetry {
  topicName: string;
  eventTypeName: string;
  subscriptionName: string;
  handlerTypeName: string;
  pendingMessages: number;
  deliveredCount: number;
  retriedCount: number;
  deadLetteredCount: number;
  deadLetterQueueMessages: number;
}

export interface FailedOutboxMessage {
  id: string;
  module: string;
  type: string;
  occurredOnUtc: string;
  attempts: number;
  isParked: boolean;
  nextAttemptOnUtc: string | null;
  error: string;
}

export interface DeadLetterItem {
  id: string;
  eventId: string;
  topicName: string;
  subscriptionName: string;
  errorMessage: string;
  attempts: number;
  failedAtUtc: string;
}

export interface ArchitectureSnapshot {
  service: string;
  runtime?: string;
  databaseEngine: string;
  messagingTransport: string;
  authentication?: {
    mode: string;
    authorizationModel: string;
    oidcAuthority?: string | null;
  };
  modules: { moduleName: string; schemaName: string; dbContext: string }[];
  eventBus: {
    totalPublished: number;
    totalDelivered: number;
    totalRetried: number;
    totalDeadLettered: number;
    activeInFlight: number;
    subscriptions: TopicSubscriptionTelemetry[];
  };
}

export interface ReadinessReport {
  status: string;
  totalDurationMs: number;
  checks: { name: string; status: string; durationMs: number; error?: string | null }[];
}

const API_BASE = (import.meta.env.VITE_API_BASE_URL || '').replace(/\/$/, '');

// Fired with the rejected token when the API answers 401 to an authenticated request.
export const sessionRejected = 'session-rejected';

class ApiError extends Error {
  readonly status: number;
  readonly body: unknown;
  constructor(message: string, status: number, body: unknown) {
    super(message);
    this.status = status;
    this.body = body;
  }
}

async function request<T>(
  path: string,
  options: RequestInit = {},
  token?: string | null
): Promise<T> {
  const headers: Record<string, string> = {
    Accept: 'application/json',
    ...(options.body ? { 'Content-Type': 'application/json' } : {}),
    ...((options.headers as Record<string, string>) || {})
  };

  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }

  const response = await fetch(`${API_BASE}${path}`, {
    ...options,
    headers
  });

  if (!response.ok) {
    if (response.status === 401 && token) {
      window.dispatchEvent(new CustomEvent(sessionRejected, { detail: token }));
      throw new ApiError('Your session has expired. Sign in and try again.', response.status, undefined);
    }
    let message = `HTTP ${response.status}`;
    let problem;
    try {
      problem = await response.json();
      if (problem?.errors && Array.isArray(problem.errors)) {
        message = problem.errors.map((e: { description?: string }) => e.description).join(' ');
      } else if (problem?.detail) {
        message = problem.detail;
      } else if (problem?.title) {
        message = problem.title;
      }
    } catch {
      // Fallback to HTTP status message
    }
    throw new ApiError(message, response.status, problem);
  }

  if (response.status === 204) {
    return undefined as T;
  }

  return (await response.json()) as T;
}

const ROLE_PERMISSIONS: Record<string, string[]> = {
  Admin: [
    'users:read',
    'users:modify',
    'catalog:read',
    'catalog:modify',
    'inventory:read',
    'inventory:modify',
    'orders:read',
    'orders:create',
    'orders:manage',
    'shipments:read',
    'shipments:manage',
    'system:read',
    'system:manage'
  ],
  CatalogManager: ['users:read', 'catalog:read', 'catalog:modify', 'inventory:read', 'orders:read', 'system:read'],
  WarehouseOperator: ['users:read', 'catalog:read', 'inventory:read', 'inventory:modify', 'orders:read', 'shipments:read', 'shipments:manage', 'system:read'],
  Customer: ['users:read', 'catalog:read', 'orders:read', 'orders:create', 'shipments:read']
};

export const roleNames = Object.keys(ROLE_PERMISSIONS);

export function permissionsForRoles(roles: string[]): string[] {
  const perms = new Set<string>();
  for (const role of roles) {
    for (const perm of ROLE_PERMISSIONS[role] ?? []) {
      perms.add(perm);
    }
  }
  return Array.from(perms);
}

/** The query of one page of a list, without the filters that are not set. */
function listQuery(params: Record<string, string | number | boolean | undefined>) {
  const query = new URLSearchParams();
  for (const [name, value] of Object.entries({ page: 1, pageSize: 100, ...params }))
    if (value) query.set(name, String(value));
  return query.toString();
}

export const api = {
  getDemoPersonas: () => request<DemoPersona[]>('/api/system/demo-personas'),
  getArchitecture: () => request<ArchitectureSnapshot>('/api/system/architecture'),
  // A failing check answers 503 with the same report.
  getReadiness: () =>
    request<ReadinessReport>('/ready').catch((error) => {
      const report = error instanceof ApiError && (error.body as ReadinessReport | undefined);
      if (report && report.checks) return report;
      throw error;
    }),
  getDeadLetters: (token: string) =>
    request<DeadLetterItem[]>('/api/system/event-bus/dead-letters', {}, token),
  replayDeadLetter: (id: string, token: string) =>
    request<void>(`/api/system/event-bus/dead-letters/${id}/replay`, { method: 'POST' }, token),
  redriveSubscription: (name: string, token: string) =>
    request<{ moved: number }>(
      `/api/system/event-bus/subscriptions/${encodeURIComponent(name)}/redrive`,
      { method: 'POST' },
      token
    ),
  getFailedOutbox: (token: string) =>
    request<FailedOutboxMessage[]>('/api/system/outbox/failed', {}, token),
  retryOutboxMessage: (module: string, id: string, token: string) =>
    request<void>(`/api/system/outbox/${module}/${id}/retry`, { method: 'POST' }, token),

  login: (email: string, password: string) =>
    request<AuthSession>('/api/users/login', {
      method: 'POST',
      body: JSON.stringify({ email, password })
    }),

  getMe: (token: string) => request<UserProfile>('/api/users/me', {}, token),

  sessionFromAccessToken: async (accessToken: string): Promise<AuthSession> => {
    const profile = await api.getMe(accessToken);
    return {
      accessToken,
      userId: profile.id,
      email: profile.email,
      firstName: profile.firstName,
      lastName: profile.lastName,
      roles: profile.roles,
      permissions: permissionsForRoles(profile.roles)
    };
  },

  register: (email: string, password: string, firstName: string, lastName: string) =>
    request<{ userId: string }>('/api/users/register', {
      method: 'POST',
      body: JSON.stringify({ email, password, firstName, lastName })
    }),

  getUsers: (
    token: string,
    params: { page?: number; search?: string; role?: string; status?: string } = {},
    signal?: AbortSignal
  ) => request<PagedList<UserProfile>>('/api/users?' + listQuery(params), { signal }, token),

  changeUserRole: (id: string, roleName: string, token: string) =>
    request<void>(`/api/users/${id}/role`, { method: 'PUT', body: JSON.stringify({ roleName }) }, token),

  setUserActive: (id: string, isActive: boolean, token: string) =>
    request<void>(`/api/users/${id}/status`, { method: 'PUT', body: JSON.stringify({ isActive }) }, token),

  getCategories: () => request<Category[]>('/api/catalog/categories'),
  createCategory: (payload: { slug: string; name: string; description: string }, token: string) =>
    request<{ categoryId: string }>(
      '/api/catalog/categories',
      { method: 'POST', body: JSON.stringify(payload) },
      token
    ),

  getProducts: (
    params?: { search?: string; status?: string; categoryId?: string; page?: number },
    signal?: AbortSignal
  ) => {
    const qs = new URLSearchParams();
    if (params?.search) qs.set('search', params.search);
    if (params?.status) qs.set('status', params.status);
    if (params?.categoryId) qs.set('categoryId', params.categoryId);
    if (params?.page) qs.set('page', String(params.page));
    qs.set('pageSize', '50');
    return request<PagedList<Product>>(`/api/catalog/products?${qs.toString()}`, { signal });
  },

  createProduct: (
    payload: {
      categoryId: string;
      sku: string;
      name: string;
      description: string;
      unitPrice: number;
      currency: string;
      weightGrams: number;
      publishImmediately: boolean;
    },
    token: string
  ) =>
    request<{ productId: string }>(
      '/api/catalog/products',
      { method: 'POST', body: JSON.stringify(payload) },
      token
    ),

  publishProduct: (id: string, token: string) =>
    request<void>(`/api/catalog/products/${id}/publish`, { method: 'POST' }, token),

  updateProductPrice: (id: string, unitPrice: number, token: string) =>
    request<void>(
      `/api/catalog/products/${id}/price`,
      { method: 'PUT', body: JSON.stringify({ unitPrice }) },
      token
    ),

  discontinueProduct: (id: string, token: string) =>
    request<void>(`/api/catalog/products/${id}/discontinue`, { method: 'POST' }, token),

  getInventoryOverview: (token: string) =>
    request<InventoryOverview>('/api/inventory/overview', {}, token),

  getStock: (
    params: {
      page?: number;
      pageSize?: number;
      lowStockOnly?: boolean;
      lowStockFirst?: boolean;
      status?: string;
      search?: string;
    } = {},
    signal?: AbortSignal
  ) => request<PagedList<StockItem>>('/api/inventory/stock?' + listQuery(params), { signal }),

  getStockItem: (productId: string) => request<StockItem>(`/api/inventory/stock/${productId}`),

  adjustStock: (
    productId: string,
    payload: { quantityDelta: number; reorderThreshold: number | null; reason: string },
    token: string
  ) =>
    request<void>(
      `/api/inventory/stock/${productId}/adjust`,
      { method: 'PUT', body: JSON.stringify(payload) },
      token
    ),

  restock: (productId: string, quantity: number, reference: string, token: string) =>
    request<void>(
      `/api/inventory/stock/${productId}/restock`,
      { method: 'POST', body: JSON.stringify({ quantity, reference }) },
      token
    ),

  getMovements: (token: string, productId?: string) =>
    request<StockMovement[]>('/api/inventory/movements?limit=40' + (productId ? '&productId=' + encodeURIComponent(productId) : ''), {}, token),

  getPurchaseOrders: (
    token: string,
    params: { page?: number; search?: string; status?: string } = {},
    signal?: AbortSignal
  ) =>
    request<PagedList<PurchaseOrder>>('/api/inventory/purchase-orders?' + listQuery(params), { signal }, token),

  createPurchaseOrder: (productId: string, supplier: string, quantity: number, token: string) =>
    request<{ purchaseOrderId: string }>('/api/inventory/purchase-orders', {
      method: 'POST', body: JSON.stringify({ productId, supplier, quantity })
    }, token),

  receivePurchaseOrder: (id: string, quantity: number, receiptReference: string, token: string) =>
    request<void>(`/api/inventory/purchase-orders/${id}/receive`, {
      method: 'POST', body: JSON.stringify({ quantity, receiptReference })
    }, token),

  cancelPurchaseOrder: (id: string, token: string) =>
    request<void>(`/api/inventory/purchase-orders/${id}/cancel`, { method: 'POST' }, token),

  getOrders: (token: string, status?: string, page?: number, signal?: AbortSignal, search?: string) => {
    const qs = new URLSearchParams({ pageSize: '50' });
    if (status) qs.set('status', status);
    if (page) qs.set('page', String(page));
    if (search) qs.set('search', search);
    return request<PagedList<Order>>(`/api/orders?${qs.toString()}`, { signal }, token);
  },

  getOrderById: (id: string, token: string) => request<Order>(`/api/orders/${id}`, {}, token),

  getOrdersOverview: (token: string) =>
    request<OrdersOverview>('/api/orders/overview', {}, token),

  placeOrder: (
    payload: {
      recipientName: string;
      shippingStreet: string;
      shippingCity: string;
      shippingCountry: string;
      shippingPostalCode: string;
      items: { productId: string; quantity: number }[];
    },
    token: string,
    idempotencyKey: string = crypto.randomUUID()
  ) =>
    request<{ orderId: string }>(
      '/api/orders',
      // A retried submission (double click, flaky network) with the same key returns the first order.
      { method: 'POST', body: JSON.stringify(payload), headers: { 'Idempotency-Key': idempotencyKey } },
      token
    ),

  cancelOrder: (id: string, reason: string, token: string) =>
    request<void>(
      `/api/orders/${id}/cancel`,
      { method: 'POST', body: JSON.stringify({ reason }) },
      token
    ),

  getShipments: (token: string, status?: string, page = 1, signal?: AbortSignal, pageSize = 100, search?: string) => {
    const qs = new URLSearchParams({ page: String(page), pageSize: String(pageSize) });
    if (status) qs.set('status', status);
    if (search) qs.set('search', search);
    return request<PagedList<Shipment>>(`/api/shipments?${qs.toString()}`, { signal }, token);
  },

  startPicking: (id: string, token: string) =>
    request<void>(`/api/shipments/${id}/start-picking`, { method: 'POST' }, token),

  packShipment: (id: string, token: string) =>
    request<void>(`/api/shipments/${id}/pack`, { method: 'POST' }, token),

  dispatchShipment: (id: string, carrier: string, trackingCode: string, token: string) =>
    request<void>(
      `/api/shipments/${id}/dispatch`,
      { method: 'POST', body: JSON.stringify({ carrier, trackingCode: trackingCode || null }) },
      token
    ),

  deliverShipment: (id: string, token: string) =>
    request<void>(`/api/shipments/${id}/deliver`, { method: 'POST' }, token)
};
