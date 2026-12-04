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
      vi.stubEnv('VITE_API_BASE_URL', 'https://orbit.example.com/');
      vi.resetModules();
      const { api: freshApi } = await import('./api');
      fetchMock.mockResolvedValue(mockResponse({ status: 'Healthy', totalDurationMs: 2, checks: [] }));

      await freshApi.getReadiness();

      expect(fetchMock).toHaveBeenCalledWith('https://orbit.example.com/ready', {
        headers: { Accept: 'application/json' }
      });
    });
  });

  describe('system & auth endpoints', () => {
    it('calls system endpoints', async () => {
      fetchMock.mockResolvedValue(mockResponse({ service: 'Orbit' }));
      await api.getArchitecture();
      expect(fetchMock).toHaveBeenLastCalledWith('/api/system/architecture', {
        headers: { Accept: 'application/json' }
      });

      fetchMock.mockResolvedValue(mockResponse({ status: 'Healthy', totalDurationMs: 5, checks: [] }));
      await api.getReadiness();
      expect(fetchMock).toHaveBeenLastCalledWith('/ready', {
        headers: { Accept: 'application/json' }
      });

      fetchMock.mockResolvedValue(mockResponse(null, { status: 204 }));
      await api.replayDeadLetter('dl-42', 'admin-tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/system/event-bus/dead-letters/dl-42/replay', {
        method: 'POST',
        headers: {
          Accept: 'application/json',
          Authorization: 'Bearer admin-tok'
        }
      });
    });

    it('calls login and register with JSON body', async () => {
      fetchMock.mockResolvedValue(mockResponse({ accessToken: 'jwt' }));
      await api.login('admin@orbit.io', 'secret');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/users/login', {
        method: 'POST',
        body: JSON.stringify({ email: 'admin@orbit.io', password: 'secret' }),
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json'
        }
      });

      fetchMock.mockResolvedValue(mockResponse({ userId: 'u-1' }));
      await api.register('new@orbit.io', 'pw123', 'Ada', 'Lovelace');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/users/register', {
        method: 'POST',
        body: JSON.stringify({
          email: 'new@orbit.io',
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
    it('calls getCategories and createCategory', async () => {
      fetchMock.mockResolvedValue(mockResponse([]));
      await api.getCategories();
      expect(fetchMock).toHaveBeenLastCalledWith('/api/catalog/categories', {
        headers: { Accept: 'application/json' }
      });

      fetchMock.mockResolvedValue(mockResponse({ categoryId: 'cat-1' }));
      const payload = { slug: 'edge', name: 'Edge', description: 'Edge nodes' };
      await api.createCategory(payload, 'tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/catalog/categories', {
        method: 'POST',
        body: JSON.stringify(payload),
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json',
          Authorization: 'Bearer tok'
        }
      });
    });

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

    it('calls createProduct, updateProductPrice, and discontinueProduct', async () => {
      fetchMock.mockResolvedValue(mockResponse({ productId: 'p-1' }));
      const prodPayload = {
        categoryId: 'c-1',
        sku: 'SKU-1',
        name: 'Server',
        description: 'Fast',
        unitPrice: 1200,
        currency: 'USD',
        weightGrams: 4000,
        initialStockQuantity: 10,
        reorderThreshold: 2,
        publishImmediately: true
      };
      await api.createProduct(prodPayload, 'tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/catalog/products', {
        method: 'POST',
        body: JSON.stringify(prodPayload),
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json',
          Authorization: 'Bearer tok'
        }
      });

      fetchMock.mockResolvedValue(mockResponse(null, { status: 204 }));
      await api.updateProductPrice('p-1', 1499.99, 'tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/catalog/products/p-1/price', {
        method: 'PUT',
        body: JSON.stringify({ unitPrice: 1499.99 }),
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json',
          Authorization: 'Bearer tok'
        }
      });

      await api.discontinueProduct('p-1', 'tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/catalog/products/p-1/discontinue', {
        method: 'POST',
        headers: {
          Accept: 'application/json',
          Authorization: 'Bearer tok'
        }
      });
    });
  });

  describe('inventory endpoints', () => {
    it('calls getStock, restock, and getMovements', async () => {
      fetchMock.mockResolvedValue(mockResponse([]));
      await api.getStock();
      expect(fetchMock).toHaveBeenLastCalledWith('/api/inventory/stock?lowStockOnly=false', {
        headers: { Accept: 'application/json' }
      });

      await api.getStock(true);
      expect(fetchMock).toHaveBeenLastCalledWith('/api/inventory/stock?lowStockOnly=true', {
        headers: { Accept: 'application/json' }
      });

      fetchMock.mockResolvedValue(mockResponse(null, { status: 204 }));
      await api.restock('p-1', 25, 'PO-900', 'tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/inventory/stock/p-1/restock', {
        method: 'POST',
        body: JSON.stringify({ quantity: 25, reference: 'PO-900' }),
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json',
          Authorization: 'Bearer tok'
        }
      });

      fetchMock.mockResolvedValue(mockResponse([]));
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
    it('calls getOrders (with/without status), getOrderById, getOrdersOverview, placeOrder, cancelOrder', async () => {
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
      await api.placeOrder(orderPayload, 'tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/orders', {
        method: 'POST',
        body: JSON.stringify(orderPayload),
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json',
          Authorization: 'Bearer tok'
        }
      });

      fetchMock.mockResolvedValue(mockResponse(null, { status: 204 }));
      await api.cancelOrder('ord-2', 'Changed mind', 'tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/orders/ord-2/cancel', {
        method: 'POST',
        body: JSON.stringify({ reason: 'Changed mind' }),
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json',
          Authorization: 'Bearer tok'
        }
      });
    });
  });

  describe('shipments endpoints', () => {
    it('calls getShipments (with/without status), startPicking, packShipment, dispatchShipment, deliverShipment', async () => {
      fetchMock.mockResolvedValue(mockResponse([]));
      await api.getShipments('tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/shipments', {
        headers: { Accept: 'application/json', Authorization: 'Bearer tok' }
      });

      await api.getShipments('tok', 'In Transit');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/shipments?status=In%20Transit', {
        headers: { Accept: 'application/json', Authorization: 'Bearer tok' }
      });

      fetchMock.mockResolvedValue(mockResponse(null, { status: 204 }));
      await api.startPicking('shp-1', 'tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/shipments/shp-1/start-picking', {
        method: 'POST',
        headers: { Accept: 'application/json', Authorization: 'Bearer tok' }
      });

      await api.packShipment('shp-1', 'tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/shipments/shp-1/pack', {
        method: 'POST',
        headers: { Accept: 'application/json', Authorization: 'Bearer tok' }
      });

      await api.dispatchShipment('shp-1', 'FedEx', 'TRK-999', 'tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/shipments/shp-1/dispatch', {
        method: 'POST',
        body: JSON.stringify({ carrier: 'FedEx', trackingCode: 'TRK-999' }),
        headers: {
          Accept: 'application/json',
          'Content-Type': 'application/json',
          Authorization: 'Bearer tok'
        }
      });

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

      await api.deliverShipment('shp-1', 'tok');
      expect(fetchMock).toHaveBeenLastCalledWith('/api/shipments/shp-1/deliver', {
        method: 'POST',
        headers: { Accept: 'application/json', Authorization: 'Bearer tok' }
      });
    });
  });

  describe('OIDC / Keycloak authentication helpers', () => {
    it('maps Orbit roles to RBAC permissions and ignores unknown roles', () => {
      expect(permissionsForRoles(['Admin'])).toContain('catalog:modify');
      expect(permissionsForRoles(['WarehouseOperator', 'UnknownRole'])).toContain('shipments:manage');
      expect(permissionsForRoles(['Customer'])).toContain('orders:create');
    });

    it('authenticates against Keycloak token endpoint and hydrates profile via /api/users/me', async () => {
      fetchMock
        .mockResolvedValueOnce(mockResponse({ access_token: 'kc-access-token' }))
        .mockResolvedValueOnce(
          mockResponse({
            id: 'usr-1',
            email: 'admin@orbit.io',
            firstName: 'Elena',
            lastName: 'Vance',
            isActive: true,
            createdAtUtc: '2026-01-01T00:00:00Z',
            roles: ['Admin']
          })
        );

      const session = await api.loginWithKeycloak(
        'http://localhost:8081/realms/orbit/',
        'admin@orbit.io',
        'Orbit!Admin123'
      );

      expect(fetchMock).toHaveBeenNthCalledWith(
        1,
        'http://localhost:8081/realms/orbit/protocol/openid-connect/token',
        expect.objectContaining({ method: 'POST' })
      );
      expect(fetchMock).toHaveBeenNthCalledWith(2, '/api/users/me', {
        headers: { Accept: 'application/json', Authorization: 'Bearer kc-access-token' }
      });
      expect(session.accessToken).toBe('kc-access-token');
      expect(session.permissions).toContain('catalog:modify');
    });

    it('surfaces Keycloak token errors and missing access_token responses', async () => {
      fetchMock.mockResolvedValueOnce(
        mockResponse({ error: 'invalid_grant', error_description: 'Invalid user credentials' }, { ok: false, status: 401 })
      );
      await expect(
        api.loginWithKeycloak('http://localhost:8081/realms/orbit', 'a@b.io', 'bad')
      ).rejects.toThrow('Invalid user credentials');

      fetchMock.mockResolvedValueOnce({
        ok: false,
        status: 502,
        json: vi.fn().mockRejectedValue(new Error('not json'))
      } as unknown as Response);
      await expect(
        api.loginWithKeycloak('http://localhost:8081/realms/orbit', 'a@b.io', 'bad')
      ).rejects.toThrow('OIDC token request failed (HTTP 502)');

      fetchMock.mockResolvedValueOnce(mockResponse({}));
      await expect(
        api.loginWithKeycloak('http://localhost:8081/realms/orbit', 'a@b.io', 'bad')
      ).rejects.toThrow('OIDC token response did not include an access_token.');
    });
  });
});
