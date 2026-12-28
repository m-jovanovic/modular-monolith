import { act, fireEvent, render, renderHook, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { useLayoutEffect } from 'react';
import App from './App';
import { useList } from './workspace';
import {
  ADMIN_SESSION,
  installFetchMock,
  jsonResponse,
  ORDERS,
  pagedResponse,
  PRODUCTS,
  productsResponse,
  SESSION_KEY,
  SHIPMENTS,
  STOCK_ITEMS,
  stockResponse,
  USERS,
  withStatus
} from './test/workspace';

type Requests = ReturnType<typeof installFetchMock>;

afterEach(() => {
  localStorage.clear();
  window.history.replaceState(null, '', '/');
  vi.unstubAllGlobals();
});

const orders = (count: number) =>
  Array.from({ length: count }, (_, i) => ({
    ...ORDERS[0],
    id: 'order-' + (i + 1),
    orderNumber: 'ORD-' + (i + 1),
    customerName: 'Customer ' + (i + 1),
    status: i % 2 ? ('Shipped' as const) : ('Confirmed' as const)
  }));

async function open(page: string, override: Parameters<typeof installFetchMock>[0]) {
  const requests = installFetchMock(override);
  const permissions = [...ADMIN_SESSION.permissions, 'users:modify'];
  localStorage.setItem(SESSION_KEY, JSON.stringify({ ...ADMIN_SESSION, permissions }));
  window.history.replaceState(null, '', '/#' + page);
  render(<App />);
  await screen.findAllByRole('table');
  return requests;
}

function visit(page: string) {
  act(() => {
    window.history.replaceState(null, '', '#' + page);
    window.dispatchEvent(new HashChangeEvent('hashchange'));
  });
}
const pageOf = (url: unknown) => new URL(String(url), 'http://localhost').searchParams.get('page');
const orderPages = (requests: Requests) =>
  requests.mock.calls
    .filter(([url]) => String(url).startsWith('/api/orders?'))
    .map(([url]) => pageOf(url));
const click = (name: string | RegExp) => fireEvent.click(screen.getByRole('button', { name }));
const search = (value: string) =>
  fireEvent.change(screen.getByLabelText('Search sales orders'), { target: { value } });
const rows = () => within(screen.getAllByRole('table')[0]).getAllByRole('row').length - 1;

/** Holds back answers until the test releases them. */
function gate() {
  const waiting: (() => void)[] = [];
  return {
    waiting,
    pass: () => new Promise<void>((resolve) => waiting.push(resolve)),
    open: () => act(async () => waiting.splice(0).forEach((resolve) => resolve()))
  };
}

describe('long lists', () => {
  it('opens with one page, loads one more on request, and reads only those again after a refresh', async () => {
    const requests = await open('orders', (url) =>
      url.startsWith('/api/orders?') ? withStatus(url, orders(170)) : undefined
    );
    expect(screen.getByText('50 of 170 sales orders')).toBeVisible();
    expect(orderPages(requests)).toEqual(['1']);
    click('Load more');
    expect(await screen.findByText('100 of 170 sales orders')).toBeVisible();
    expect(orderPages(requests)).toEqual(['1', '2']);
    click('Refresh workspace');
    await waitFor(() => expect(orderPages(requests)).toEqual(['1', '2', '1', '2']));
    expect(rows()).toBe(100);
  });

  it('shows a row once when a new order moved it to the next page', async () => {
    const all = orders(100);
    let placed = false;
    await open('orders', (url) =>
      url.startsWith('/api/orders?')
        ? pagedResponse(
            url,
            placed ? [{ ...all[0], id: 'new', orderNumber: 'ORD-NEW' }, ...all] : all
          )
        : undefined
    );
    placed = true;
    click('Load more');
    await waitFor(() => expect(rows()).toBe(99));
    expect(screen.getAllByRole('button', { name: 'ORD-50' })).toHaveLength(1);
  });

  it('deduplicates pages read together when an order arrives during refresh', async () => {
    const all = orders(100);
    let refreshing = false;
    await open('orders', (url) => {
      if (!url.startsWith('/api/orders?')) return undefined;
      const inserted = refreshing && pageOf(url) === '2';
      return pagedResponse(url, inserted ? [{ ...all[0], id: 'new', orderNumber: 'ORD-NEW' }, ...all] : all);
    });
    click('Load more');
    await screen.findByText('100 of 100 sales orders');
    refreshing = true;
    click('Refresh workspace');
    await screen.findByText('99 of 101 sales orders');
    expect(screen.getAllByRole('button', { name: 'ORD-50' })).toHaveLength(1);
  });

  it('misses no row when others leave the list between two pages', async () => {
    const all = orders(170);
    let left = 0;
    await open('orders', (url) =>
      url.startsWith('/api/orders?') ? pagedResponse(url, all.slice(left)) : undefined
    );
    // The first two orders no longer match, so the first two rows of page 2 are now at the end of page 1.
    left = 2;
    click('Load more');
    expect(await screen.findByRole('button', { name: 'ORD-51' })).toBeVisible();
    expect(screen.getByRole('button', { name: 'ORD-52' })).toBeVisible();
    expect(screen.getAllByRole('button', { name: 'ORD-50' })).toHaveLength(1);
  });

  it('keeps the focus at the end of the table when there is nothing more to load', async () => {
    await open('orders', (url) =>
      url.startsWith('/api/orders?') ? pagedResponse(url, orders(70)) : undefined
    );
    const more = screen.getByRole('button', { name: 'Load more' });
    more.focus();
    await act(async () => {
      fireEvent.click(more);
    });
    await waitFor(() => expect(screen.getByText('70 of 70 sales orders')).toHaveFocus());
  });

  it('keeps the new focus if the user moves away while the last page is loading', async () => {
    const lastPage = gate();
    await open('orders', (url) => {
      if (!url.startsWith('/api/orders?')) return undefined;
      const answer = pagedResponse(url, orders(70));
      return pageOf(url) === '2' ? lastPage.pass().then(() => answer) : answer;
    });
    const more = screen.getByRole('button', { name: 'Load more' });
    more.focus();
    fireEvent.click(more);
    const filter = screen.getByLabelText('Search sales orders');
    filter.focus();
    await lastPage.open();
    expect(await screen.findByText('70 of 70 sales orders')).toBeVisible();
    expect(filter).toHaveFocus();
  });

  it('keeps the loaded rows when a page fails and retries that page only', async () => {
    let down = true;
    const requests = await open('orders', (url) => {
      if (!url.startsWith('/api/orders?')) return undefined;
      return down && pageOf(url) === '2' ? jsonResponse({}, 503) : pagedResponse(url, orders(170));
    });
    click('Load more');
    expect(await screen.findByRole('alert')).toHaveTextContent('Could not load the next page.');
    expect(rows()).toBe(50);
    down = false;
    click('Retry');
    expect(await screen.findByText('100 of 170 sales orders')).toBeVisible();
    expect(orderPages(requests)).toEqual(['1', '2', '2']);
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('ignores the slow answer to a filter the user has already changed', async () => {
    const slow = gate();
    await open('orders', (url) => {
      if (!url.startsWith('/api/orders?')) return undefined;
      const answer = withStatus(url, orders(20));
      return url.includes('status=Confirmed') ? slow.pass().then(() => answer) : answer;
    });
    const status = screen.getByLabelText('All statuses');
    fireEvent.change(status, { target: { value: 'Confirmed' } });
    fireEvent.change(status, { target: { value: 'Shipped' } });
    expect(await screen.findByText('10 of 10 sales orders')).toBeVisible();
    await slow.open();
    expect(screen.getByRole('button', { name: 'ORD-2' })).toBeVisible();
    expect(screen.queryByRole('button', { name: 'ORD-1' })).toBeNull();
  });

  it('shows the first page of a visited list at once and reads it again', async () => {
    const all = orders(120);
    const slow = gate();
    let visits = 0;
    const requests = await open('orders', (url) => {
      if (!url.startsWith('/api/orders?')) return undefined;
      const answer = pagedResponse(url, all);
      return ++visits > 2 ? slow.pass().then(() => pagedResponse(url, orders(3))) : answer;
    });
    click('Load more');
    await screen.findByText('100 of 120 sales orders');
    visit('catalog');
    await screen.findByText(/ products$/);
    visit('orders');
    expect(screen.getByText('50 of 120 sales orders')).toBeVisible();
    await slow.open();
    expect(await screen.findByText('3 of 3 sales orders')).toBeVisible();
    expect(orderPages(requests)).toEqual(['1', '2', '1']);
  });

  it('never keeps the lists of one account for the next', async () => {
    const slow = gate();
    let signedIn = 0;
    await open('orders', (url) => {
      if (url === '/api/users/login') signedIn++;
      if (!url.startsWith('/api/orders?')) return undefined;
      return signedIn ? slow.pass().then(() => pagedResponse(url, [])) : pagedResponse(url, orders(5));
    });
    fireEvent.click(screen.getByRole('button', { name: /Elena Vance/ }));
    fireEvent.click(await screen.findByText('Sample accounts'));
    fireEvent.change(screen.getByLabelText('Account'), { target: { value: 'customer@example.com' } });
    click('Switch account');
    await screen.findByRole('button', { name: /Liam OConnor/ });
    expect(screen.queryByRole('button', { name: 'ORD-1' })).toBeNull();
    expect(screen.getByText('Loading sales orders…')).toBeVisible();
    await slow.open();
  });

  it('can reconnect in the same commit that displays the failure', async () => {
    const read = vi.fn()
      .mockRejectedValueOnce(new TypeError('offline'))
      .mockResolvedValueOnce({
        items: [{ id: 'restored' }], page: 1, pageSize: 1, totalCount: 1,
        hasNextPage: false, hasPreviousPage: false
      });
    const { result } = renderHook(() => {
      const list = useList('reconnect', 0, read);
      useLayoutEffect(() => {
        if (list.failed) window.dispatchEvent(new Event('online'));
      }, [list.failed]);
      return list;
    });
    await waitFor(() => expect(result.current.loaded?.rows).toEqual([{ id: 'restored' }]));
    expect(read).toHaveBeenCalledTimes(2);
  });

  it('reads a failed list again when the connection returns', async () => {
    let down = false;
    const requests = await open('orders', (url) =>
      down && url.startsWith('/api/shipments?') ? Promise.reject(new TypeError('offline')) : undefined
    );
    down = true;
    visit('shipments');
    expect(await screen.findByRole('alert')).toHaveTextContent('Could not load shipments.');
    down = false;
    act(() => void window.dispatchEvent(new Event('online')));
    await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
    expect(requests.mock.calls.filter(([url]) => String(url).startsWith('/api/shipments?'))).toHaveLength(2);
    expect(await screen.findByRole('table')).toBeVisible();
  });

  it('never says that nothing matches while a new filter is loading or has failed', async () => {
    const slow = gate();
    await open('orders', (url) => {
      if (!url.startsWith('/api/orders?')) return undefined;
      return url.includes('status=Delivered')
        ? slow.pass().then(() => jsonResponse({}, 503))
        : withStatus(url, orders(20));
    });
    fireEvent.change(screen.getByLabelText('All statuses'), { target: { value: 'Delivered' } });
    expect(screen.getByText('Loading sales orders…')).toBeVisible();
    await slow.open();
    expect(await screen.findByRole('alert')).toHaveTextContent('Could not load sales orders.');
    expect(screen.queryByText('No sales orders match this view.')).toBeNull();
  });
});

describe('search', () => {
  const searches = (requests: Requests) =>
    requests.mock.calls
      .map(([url]) => new URL(String(url), 'http://localhost'))
      .filter((url) => url.pathname === '/api/orders' && url.searchParams.has('search'))
      .map((url) => url.searchParams.get('search') + ':' + url.searchParams.get('page'));

  it('asks the server once for what was typed, and loads more of its matches', async () => {
    const requests = await open('orders', (url) =>
      url.startsWith('/api/orders?') ? withStatus(url, orders(1500)) : undefined
    );
    search('customer 1');
    search(' customer 14 ');
    expect(await screen.findByText('50 of 111 sales orders')).toBeVisible();
    click('Load more');
    expect(await screen.findByText('100 of 111 sales orders')).toBeVisible();
    fireEvent.change(screen.getByLabelText('All statuses'), { target: { value: 'Shipped' } });
    expect(await screen.findByText('50 of 56 sales orders')).toBeVisible();
    expect(searches(requests)).toEqual(['customer 14:1', 'customer 14:2', 'customer 14:1']);
    search('nobody');
    expect(await screen.findByText('No sales orders match this view.')).toBeVisible();
  });

  it('ignores the slow answer to an earlier search', async () => {
    const slow = gate();
    await open('orders', (url) => {
      if (!url.startsWith('/api/orders?')) return undefined;
      const answer = pagedResponse(url, orders(170));
      return url.includes('163') ? slow.pass().then(() => answer) : answer;
    });
    search('Customer 163');
    expect(screen.getByText('Loading sales orders…')).toBeVisible();
    expect(screen.queryByText('No sales orders match this view.')).toBeNull();
    await waitFor(() => expect(slow.waiting).toHaveLength(1));
    search('Customer 164');
    expect(await screen.findByRole('button', { name: 'ORD-164' })).toBeVisible();
    await slow.open();
    expect(screen.getByRole('button', { name: 'ORD-164' })).toBeVisible();
    expect(screen.queryByRole('button', { name: 'ORD-163' })).toBeNull();
  });

  it('says so when the connection drops, and searches again on request', async () => {
    let down = false;
    await open('orders', (url) => {
      if (!url.startsWith('/api/orders?')) return undefined;
      return down
        ? Promise.reject(new TypeError('Failed to fetch'))
        : pagedResponse(url, orders(170));
    });
    down = true;
    search('Customer 163');
    expect(await screen.findByRole('alert')).toHaveTextContent('Could not load sales orders.');
    expect(screen.queryByText('No sales orders match this view.')).toBeNull();
    down = false;
    click('Retry');
    expect(await screen.findByRole('button', { name: 'ORD-163' })).toBeVisible();
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it.each([
    ['shipments', 'Search shipments', '/api/shipments?', SHIPMENTS],
    ['inventory', 'Search products or SKUs', '/api/inventory/stock?', STOCK_ITEMS],
    ['users', 'Search by name or email', '/api/users?', USERS]
  ])('shows every match that the server found in %s', async (page, label, path, all) => {
    // The server reads % and _ as wildcards, so a match need not contain the text.
    let asked: string | null = null;
    await open(page, (url) => {
      if (!url.startsWith(path)) return undefined;
      asked = new URL(url, 'http://localhost').searchParams.get('search');
      return pagedResponse<object>(url.replace(/&search=.*/, ''), asked ? all.slice(0, 2) : all);
    });
    fireEvent.change(screen.getByLabelText(label), { target: { value: 'a%b & c' } });
    await waitFor(() => expect(asked).toBe('a%b & c'));
    expect(await screen.findByText(/^2 of 2 /)).toBeVisible();
    expect(rows()).toBe(2);
  });
});

describe('filters of a long list', () => {
  const stock = Array.from({ length: 350 }, (_, i) => ({
    ...STOCK_ITEMS[2],
    id: 's' + i,
    productId: 'p' + i,
    sku: 'SKU-' + String(i).padStart(3, '0'),
    productName: 'Part ' + i,
    availableQuantity: i === 333 ? 0 : 23,
    isLowStock: i === 333 || i === 340
  }));
  const path = '/api/inventory/stock?';

  it('puts low stock first and finds every status in one request', async () => {
    const requests = await open('inventory', (url) =>
      url.startsWith(path) ? stockResponse(url, stock) : undefined
    );
    const first = () => within(screen.getAllByRole('table')[0]).getAllByRole('row')[1];
    expect(first()).toHaveTextContent('Part 333');
    expect(screen.getByText('100 of 350 stock items')).toBeVisible();
    for (const [status, sent, part, count] of [
      ['Low stock', 'status=LowStock', 'Part 340', '1 of 1'],
      ['Out of stock', 'status=OutOfStock', 'Part 333', '1 of 1'],
      ['Needs replenishment', 'lowStockOnly=true', 'Part 333', '2 of 2'],
      ['In stock', 'status=InStock', 'Part 0', '100 of 348']
    ]) {
      requests.mockClear();
      fireEvent.change(screen.getByLabelText('All stock statuses'), { target: { value: status } });
      expect(await screen.findByText(count + ' stock items')).toBeVisible();
      expect(first()).toHaveTextContent(part);
      const asked = requests.mock.calls.map(([url]) => String(url)).filter((url) => url.startsWith(path));
      expect(asked).toHaveLength(1);
      expect(asked[0]).toContain(sent);
    }
  });

  it('shows only what matches the new filter while it loads', async () => {
    const slow = gate();
    await open('inventory', (url) => {
      if (!url.startsWith(path)) return undefined;
      const answer = stockResponse(url, stock);
      return url.includes('status=') ? slow.pass().then(() => answer) : answer;
    });
    fireEvent.change(screen.getByLabelText('All stock statuses'), { target: { value: 'Out of stock' } });
    expect(rows()).toBe(1);
    fireEvent.change(screen.getByLabelText('All stock statuses'), { target: { value: 'Discontinued' } });
    expect(screen.getByText('Loading stock items…')).toBeVisible();
    await slow.open();
    expect(await screen.findByText('No stock items match this view.')).toBeVisible();
  });
});

describe('overview totals', () => {
  it('shows them without reading the lists, and keeps the rest of the page when they fail', async () => {
    let down = true;
    const requests = await open('overview', (url) =>
      url === '/api/inventory/overview'
        ? down
          ? jsonResponse({}, 503)
          : jsonResponse({
              quantityOnHand: 7500,
              quantityReserved: 2500,
              availableQuantity: 5000,
              outstandingPurchaseOrderCount: 1200,
              quantityOnOrder: 34000
            })
        : undefined
    );
    expect(await screen.findByRole('alert')).toHaveTextContent('Could not load stock totals.');
    const units = (label: string) => screen.getByText(label, { selector: 'dt' }).nextElementSibling;
    expect(units('Available')).toHaveTextContent('–');
    down = false;
    click('Retry');
    await waitFor(() => expect(units('Available')?.textContent).toContain((5000).toLocaleString()));
    expect(screen.getByText((7500).toLocaleString(), { normalizer: text => text })).toBeVisible();
    expect(units('Reserved')?.textContent).toContain((2500).toLocaleString());
    expect(units('On order')?.textContent).toContain((34000).toLocaleString());
    expect(screen.getByRole('link', { name: name => name.replace(/\s/g, '') === 'Awaitingreceipt' + (1200).toLocaleString().replace(/\s/g, '') })).toBeVisible();
    expect(requests.mock.calls.some(([url]) => String(url).includes('/purchase-orders?'))).toBe(
      false
    );
  });
});

describe('product picker', () => {
  it('finds a product beyond the first page and keeps the choice during the next search', async () => {
    const products = Array.from({ length: 120 }, (_, i) => ({
      ...PRODUCTS[0],
      id: 'p' + (i + 1),
      sku: 'SKU-' + (i + 1),
      name: 'Part ' + (i + 1)
    }));
    let down = false;
    const requests = await open('orders', (url) => {
      if (!url.startsWith('/api/catalog/products?')) return undefined;
      return down ? jsonResponse({}, 503) : productsResponse(url, products);
    });
    click('Sales order');
    const dialog = within(screen.getByRole('dialog'));
    const find = await dialog.findByLabelText(/Find product/);
    expect(dialog.getByText('50 of 120 products listed')).toBeVisible();
    fireEvent.change(find, { target: { value: 'part 117' } });
    expect(await dialog.findByText('1 of 1 products listed')).toBeVisible();
    fireEvent.change(dialog.getByLabelText('Product'), { target: { value: 'p117' } });
    fireEvent.change(find, { target: { value: 'part 118' } });
    expect(await dialog.findByRole('option', { name: /Part 118/ })).toBeInTheDocument();
    expect(dialog.getByLabelText('Product')).toHaveValue('p117');
    // Enter in the search box must not place the order.
    expect(fireEvent.keyDown(find, { key: 'Enter' })).toBe(false);
    expect(requests.mock.calls.some(([, init]) => init?.method === 'POST')).toBe(false);
    down = true;
    fireEvent.change(find, { target: { value: 'part 119' } });
    expect(await dialog.findByRole('alert')).toHaveTextContent('Could not load products.');
    down = false;
    fireEvent.click(dialog.getByRole('button', { name: 'Retry' }));
    expect(await dialog.findByRole('option', { name: /Part 119/ })).toBeInTheDocument();
  });
});
