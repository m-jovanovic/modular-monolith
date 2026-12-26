import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, permissionsForRoles } from './api';

function mockResponse(body: unknown, init: { ok?: boolean; status?: number } = {}) {
  const status = init.status ?? 200;
  const ok = init.ok ?? (status >= 200 && status < 300);
  return {
    ok,
    status,
    json: vi.fn().mockResolvedValue(body)
  } as unknown as Response;
}

describe('api client', () => {
  const fetchMock = vi.fn<typeof fetch>();

  beforeEach(() => {
    fetchMock.mockReset();
    vi.stubGlobal('fetch', fetchMock);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.unstubAllEnvs();
  });

  describe('request handling & ProblemDetails error parsing', () => {
    it('omits Content-Type and Authorization on unauthenticated GET requests', async () => {
      fetchMock.mockResolvedValue(mockResponse([]));

      await api.getDemoPersonas();

      expect(fetchMock).toHaveBeenCalledWith('/api/system/demo-personas', {
        headers: { Accept: 'application/json' }
      });
    });

    it('returns undefined on 204 No Content responses', async () => {
      fetchMock.mockResolvedValue(mockResponse(null, { status: 204 }));

      const result = await api.publishProduct('prod-1', 'tok-123');

      expect(result).toBeUndefined();
      expect(fetchMock).toHaveBeenCalledWith('/api/catalog/products/prod-1/publish', {
        method: 'POST',
        headers: {
          Accept: 'application/json',
          Authorization: 'Bearer tok-123'
        }
      });
    });

    it('parses ProblemDetails validation errors array', async () => {
      fetchMock.mockResolvedValue(
        mockResponse(
          {
            title: 'Validation Failed',
            errors: [
              { description: 'SKU is required.' },
              { description: 'Price must be positive.' }
            ]
          },
          { ok: false, status: 400 }
        )
      );

      await expect(api.getCategories()).rejects.toThrow('SKU is required. Price must be positive.');
    });

    it('parses ProblemDetails detail when errors array is absent', async () => {
      fetchMock.mockResolvedValue(
        mockResponse(
          { title: 'Conflict', detail: 'SKU already exists in catalog.' },
          { ok: false, status: 409 }
        )
      );

      await expect(api.getCategories()).rejects.toThrow('SKU already exists in catalog.');
    });

    it('falls back to ProblemDetails title when detail is absent', async () => {
      fetchMock.mockResolvedValue(
        mockResponse({ title: 'Unauthorized' }, { ok: false, status: 401 })
      );

      await expect(api.getCategories()).rejects.toThrow('Unauthorized');
    });

    it('falls back to HTTP status when problem body has no recognized fields', async () => {
      fetchMock.mockResolvedValue(mockResponse({ code: 'UNKNOWN' }, { ok: false, status: 500 }));

      await expect(api.getCategories()).rejects.toThrow('HTTP 500');
    });

    it('falls back to HTTP status when error response is not valid JSON', async () => {
      fetchMock.mockResolvedValue({
        ok: false,
        status: 503,
        json: vi.fn().mockRejectedValue(new SyntaxError('Unexpected token'))
      } as unknown as Response);

      await expect(api.getReadiness()).rejects.toThrow('HTTP 503');
    });

    it('strips trailing slash from VITE_API_BASE_URL', async () => {
      vi.stubEnv('VITE_API_BASE_URL', 'https://app.example.com/');
      vi.resetModules();
      const { api: freshApi } = await import('./api');
      fetchMock.mockResolvedValue(mockResponse({ status: 'Healthy', totalDurationMs: 2, checks: [] }));

      await freshApi.getReadiness();

      expect(fetchMock).toHaveBeenCalledWith('https://app.example.com/ready', {
        headers: { Accept: 'application/json' }
      });
    });
  });

  describe('authentication', () => {
    it('calls login and register with JSON body', async () => {
      fetchMock.mockResolvedValue(mockResponse({ accessToken: 'jwt' }));
      await api.login('admin@example.com', 'secret');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/users/login', {
        method: 'POST',
        body: JSON.stringify({ email: 'admin@example.com', password: 'secret' }),
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json'
        }
      });

      fetchMock.mockResolvedValue(mockResponse({ userId: 'u-1' }));
      await api.register('new@example.com', 'pw123', 'Ada', 'Lovelace');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/users/register', {
        method: 'POST',
        body: JSON.stringify({
          email: 'new@example.com',
          password: 'pw123',
          firstName: 'Ada',
          lastName: 'Lovelace'
        }),
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json'
        }
      });
    });
  });

  describe('catalog endpoints', () => {
    it('builds getProducts query string with and without filters', async () => {
      fetchMock.mockResolvedValue(mockResponse({ items: [] }));
      await api.getProducts();
      expect(fetchMock).toHaveBeenLastCalledWith('/api/catalog/products?pageSize=50', {
        headers: { Accept: 'application/json' }
      });

      await api.getProducts({ search: 'GPU', status: 'Active', categoryId: 'cat-9' });
      expect(fetchMock).toHaveBeenLastCalledWith(
        '/api/catalog/products?search=GPU&status=Active&categoryId=cat-9&pageSize=50',
        { headers: { Accept: 'application/json' } }
      );
    });
  });

  describe('inventory endpoints', () => {
    it('uses the stock and movement paging defaults and supports low stock filtering', async () => {
      fetchMock.mockResolvedValue(mockResponse([]));
      await api.getStock();
      expect(fetchMock).toHaveBeenLastCalledWith('/api/inventory/stock?page=1&pageSize=100', {
        headers: { Accept: 'application/json' }
      });

      await api.getStock({ page: 2, lowStockOnly: true });
      expect(fetchMock).toHaveBeenLastCalledWith('/api/inventory/stock?page=2&pageSize=100&lowStockOnly=true', {
        headers: { Accept: 'application/json' }
      });

      await api.getStockItem('p-1');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/inventory/stock/p-1', {
        headers: { Accept: 'application/json' }
      });

      await api.getMovements('tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/inventory/movements?limit=40', {
        headers: {
          Accept: 'application/json',
          Authorization: 'Bearer tok'
        }
      });
    });
  });

  describe('orders endpoints', () => {
    it('requests orders by status and supplies a checkout key when one is missing', async () => {
      fetchMock.mockResolvedValue(mockResponse({ items: [] }));
      await api.getOrders('tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/orders?pageSize=50', {
        headers: { Accept: 'application/json', Authorization: 'Bearer tok' }
      });

      await api.getOrders('tok', 'Confirmed');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/orders?pageSize=50&status=Confirmed', {
        headers: { Accept: 'application/json', Authorization: 'Bearer tok' }
      });

      fetchMock.mockResolvedValue(mockResponse({ id: 'ord-1' }));
      await api.getOrderById('ord-1', 'tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/orders/ord-1', {
        headers: { Accept: 'application/json', Authorization: 'Bearer tok' }
      });

      fetchMock.mockResolvedValue(mockResponse({ totalOrders: 3 }));
      await api.getOrdersOverview('tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/orders/overview', {
        headers: { Accept: 'application/json', Authorization: 'Bearer tok' }
      });

      fetchMock.mockResolvedValue(mockResponse({ orderId: 'ord-2' }));
      const orderPayload = {
        recipientName: 'Acme Corp',
        shippingStreet: '1 Main St',
        shippingCity: 'Austin',
        shippingCountry: 'USA',
        shippingPostalCode: '78701',
        items: [{ productId: 'p-1', quantity: 2 }]
      };
      await api.placeOrder(orderPayload, 'tok', 'checkout-1');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/orders', {
        method: 'POST',
        body: JSON.stringify(orderPayload),
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json',
          'Idempotency-Key': 'checkout-1',
          Authorization: 'Bearer tok'
        }
      });
      await api.placeOrder(orderPayload, 'tok');
      const generated = (fetchMock.mock.lastCall?.[1]?.headers as Record<string, string>)['Idempotency-Key'];
      expect(generated).toMatch(/^[0-9a-f-]{36}$/);
    });
  });

  describe('shipments endpoints', () => {
    it('encodes shipment filters and sends null for an empty tracking code', async () => {
      fetchMock.mockResolvedValue(mockResponse([]));
      await api.getShipments('tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/shipments?page=1&pageSize=100', {
        headers: { Accept: 'application/json', Authorization: 'Bearer tok' }
      });

      await api.getShipments('tok', 'In Transit', 3);
      expect(fetchMock).toHaveBeenLastCalledWith('/api/shipments?page=3&pageSize=100&status=In+Transit', {
        headers: { Accept: 'application/json', Authorization: 'Bearer tok' }
      });

      fetchMock.mockResolvedValue(mockResponse(null, { status: 204 }));
      await api.dispatchShipment('shp-1', 'DHL Express', '', 'tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/shipments/shp-1/dispatch', {
        method: 'POST',
        body: JSON.stringify({ carrier: 'DHL Express', trackingCode: null }),
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json',
          Authorization: 'Bearer tok'
        }
      });
    });
  });

  describe('OIDC / Keycloak authentication helpers', () => {
    it('maps application roles to RBAC permissions and ignores unknown roles', () => {
      expect(permissionsForRoles(['Admin'])).toContain('catalog:modify');
      expect(permissionsForRoles(['WarehouseOperator', 'UnknownRole'])).toContain('shipments:manage');
      expect(permissionsForRoles(['Customer'])).toContain('orders:create');
      expect(permissionsForRoles(['Customer'])).not.toContain('inventory:read');
      expect(permissionsForRoles(['Admin'])).toContain('system:manage');
    });

    it('hydrates the session from an API-validated access token', async () => {
      fetchMock.mockResolvedValueOnce(mockResponse({
        id: 'usr-1', email: 'buyer@example.com', firstName: 'First', lastName: 'Last', roles: ['Customer']
      }));
      const session = await api.sessionFromAccessToken('access-token');
      expect(fetchMock).toHaveBeenCalledWith('/api/users/me', {
        headers: { Accept: 'application/json', Authorization: 'Bearer access-token' }
      });
      expect(session.permissions).toContain('orders:create');
    });
  });
});
