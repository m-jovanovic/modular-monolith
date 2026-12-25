import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import App from './App';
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
    screen.getByRole('button', { name: 'Load more' }).focus();
    click('Load more');
    expect(await screen.findByText('70 of 70 sales orders')).toHaveFocus();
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

describe('filters that the server does not know', () => {
  const purchases = (count: number, received: (n: number) => boolean) =>
    Array.from({ length: count }, (_, i) => ({
      id: String(i + 1).padStart(8, '0'),
      productId: 'prod-1',
      sku: 'SKU-GPU-1',
      productName: 'Tensor GPU Rack',
      supplier: 'Supplier ' + (i + 1),
      orderedQuantity: 5,
      receivedQuantity: 0,
      status: received(i + 1) ? ('Received' as const) : ('Open' as const),
      createdAtUtc: '2026-01-05T00:00:00Z',
      updatedAtUtc: '2026-01-05T00:00:00Z'
    }));
  const path = '/api/inventory/purchase-orders?';
  const pages = (requests: Requests) =>
    requests.mock.calls
      .filter(([url]) => String(url).startsWith(path))
      .map(([url]) => pageOf(url));
  const received = () =>
    fireEvent.change(screen.getByLabelText('All statuses'), { target: { value: 'Received' } });

  it('finds a row on a page that was not loaded', async () => {
    const answers = gate();
    let hold = false;
    await open('purchasing', (url) => {
      if (!url.startsWith(path)) return undefined;
      const answer = pagedResponse(
        url,
        purchases(350, (n) => n === 333)
      );
      return hold ? answers.pass().then(() => answer) : answer;
    });
    hold = true;
    received();
    expect(screen.getByText('No match so far.')).toBeVisible();
    await waitFor(() => expect(answers.waiting).toHaveLength(3));
    expect(screen.queryByText('No purchase orders match this view.')).toBeNull();
    await answers.open();
    expect(await screen.findByRole('button', { name: 'PO-00000333' })).toBeVisible();
    expect(screen.getByText('1 of 350 purchase orders')).toBeVisible();
    // The filter now applies to the matches of a search, and never to the rows of the list before it.
    fireEvent.change(screen.getByLabelText('Search purchase orders'), {
      target: { value: 'Supplier 34' }
    });
    expect(screen.queryByRole('button', { name: 'PO-00000333' })).toBeNull();
    expect(screen.getByText('Loading purchase orders…')).toBeVisible();
    await waitFor(() => expect(answers.waiting).toHaveLength(1));
    await answers.open();
    expect(await screen.findByText('No purchase orders match this view.')).toBeVisible();
  });

  it('reads a very long list only when asked, four pages at a time, and can stop and go on', async () => {
    const answers = gate();
    let hold = false;
    let down = false;
    const requests = await open('purchasing', (url) => {
      if (!url.startsWith(path)) return undefined;
      if (down) return jsonResponse({}, 503);
      const answer = pagedResponse(
        url,
        purchases(3000, (n) => n === 2468)
      );
      return hold ? answers.pass().then(() => answer) : answer;
    });
    hold = true;
    received();
    expect(screen.getByText('0 found in the first 100 of 3,000 purchase orders')).toBeVisible();
    await act(() => new Promise((resolve) => setTimeout(resolve, 300)));
    expect(pages(requests)).toEqual(['1']);

    click('Search all 3,000');
    expect(pages(requests)).toEqual(['1', '2', '3', '4', '5']);
    await answers.open();
    await waitFor(() => expect(answers.waiting).toHaveLength(4));
    expect(screen.getByRole('progressbar')).toHaveAttribute('value', '500');
    click('Stop');
    await answers.open();
    expect(screen.getByText('0 found in the first 500 of 3,000 purchase orders')).toBeVisible();
    expect(pages(requests)).toHaveLength(9);

    hold = false;
    down = true;
    click('Keep searching');
    expect(await screen.findByRole('alert')).toHaveTextContent('Could not load the next page.');
    down = false;
    click('Retry');
    expect(await screen.findByRole('button', { name: 'PO-00002468' })).toBeVisible();
    expect(await screen.findByText('1 of 3,000 purchase orders')).toBeVisible();
    expect(pages(requests).filter((page) => page === '2')).toHaveLength(1);
  });

  it('pauses when almost everything matches', async () => {
    await open('purchasing', (url) =>
      url.startsWith(path)
        ? pagedResponse(
            url,
            purchases(3000, () => true)
          )
        : undefined
    );
    received();
    click('Search all 3,000');
    expect(
      await screen.findByText('500 found in the first 500 of 3,000 purchase orders')
    ).toBeVisible();
    click('Keep searching');
    expect(
      await screen.findByText('900 found in the first 900 of 3,000 purchase orders')
    ).toBeVisible();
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
    await waitFor(() => expect(units('Available')).toHaveTextContent('5,000'));
    expect(screen.getByText('7,500')).toBeVisible();
    expect(units('Reserved')).toHaveTextContent('2,500');
    expect(units('On order')).toHaveTextContent('34,000');
    expect(screen.getByRole('link', { name: /Awaiting receipt\s*1,200/ })).toBeVisible();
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
