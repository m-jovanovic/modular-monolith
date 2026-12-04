import { useCallback, useEffect, useRef, useState } from 'react';
import { api, type AuthSession, type Category, type Order, type PagedList, type Product,
  type PurchaseOrder, type Shipment, type StockItem, type StockMovement } from './api';

export interface WorkspaceData {
  categories: Category[];
  products: Product[];
  stock: StockItem[];
  movements: StockMovement[];
  purchases: PurchaseOrder[];
  orders: Order[];
  shipments: Shipment[];
}

const empty: WorkspaceData = { categories: [], products: [], stock: [], movements: [], purchases: [], orders: [], shipments: [] };

async function allPages<T>(read: (page: number) => Promise<PagedList<T>>) {
  let page = 1;
  const rows: T[] = [];
  while (true) {
    const result = await read(page);
    rows.push(...result.items);
    if (!result.hasNextPage) return rows;
    page++;
  }
}

export function useWorkspace(session: AuthSession | null) {
  const [data, setData] = useState<WorkspaceData>(empty);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const generation = useRef(0);
  const refresh = useCallback(async () => {
    const current = ++generation.current;
    setLoading(true);
    const token = session?.accessToken;
    const permissions = session?.permissions ?? [];
    const failures: string[] = [];
    async function read<T>(name: string, request: Promise<T[]>): Promise<T[]> {
      try { return await request; }
      catch { failures.push(name); return []; }
    }
    const [categories, products, stock, movements, purchases, orders, shipments] = await Promise.all([
      read('categories', api.getCategories()),
      read('products', allPages(page => api.getProducts({ page }))),
      read('stock', api.getStock()),
      token && permissions.includes('inventory:read') ? read('stock movements', api.getMovements(token)) : [],
      token && permissions.includes('inventory:modify') ? read('purchase orders', api.getPurchaseOrders(token)) : [],
      token && permissions.includes('orders:read') ? read('orders', allPages(page => api.getOrders(token, undefined, page))) : [],
      token && permissions.includes('shipments:read') ? read('shipments', api.getShipments(token)) : []
    ]);
    if (current !== generation.current) return;
    setData({ categories, products, stock, movements, purchases, orders, shipments });
    setError(failures.length ? 'Could not load ' + failures.join(', ') + '.' : '');
    setLoading(false);
  }, [session]);

  useEffect(() => {
    void refresh();
    return () => { generation.current++; };
  }, [refresh]);
  return { data, refresh, loading, error };
}

export function isOutstanding(order: PurchaseOrder) {
  return order.status === 'Open' || order.status === 'PartiallyReceived';
}

export function onOrder(purchases: PurchaseOrder[], productId?: string) {
  return purchases.filter(p => isOutstanding(p) && (!productId || p.productId === productId))
    .reduce((units, p) => units + p.orderedQuantity - p.receivedQuantity, 0);
}
