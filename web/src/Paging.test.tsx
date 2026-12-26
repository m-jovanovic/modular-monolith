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
  localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
  window.history.replaceState(null, '', '/#' + page);
  render(<App />);
  await screen.findByRole('table');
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
const rows = () => screen.getAllByRole('row').length - 1;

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

describe('search without a server filter', () => {
  it('finds a row on a page that was not loaded', async () => {
    const answers = gate();
    let hold = false;
    await open('orders', (url) => {
      if (!url.startsWith('/api/orders?')) return undefined;
      const answer = pagedResponse(url, orders(170));
      return hold ? answers.pass().then(() => answer) : answer;
    });
    hold = true;
    search('Customer 163');
    expect(screen.getByText('No match so far.')).toBeVisible();
    await waitFor(() => expect(answers.waiting).toHaveLength(3));
    expect(screen.queryByText('No sales orders match this view.')).toBeNull();
    await answers.open();
    expect(await screen.findByRole('button', { name: 'ORD-163' })).toBeVisible();
    expect(screen.getByText('1 of 170 sales orders')).toBeVisible();
    search('nobody');
    await waitFor(() => expect(answers.waiting).toHaveLength(3));
    await answers.open();
    expect(await screen.findByText('No sales orders match this view.')).toBeVisible();
  });

  it('reads a very long list only when asked, four pages at a time, and can stop and go on', async () => {
    const answers = gate();
    let hold = false;
    let down = false;
    const requests = await open('orders', (url) => {
      if (!url.startsWith('/api/orders?')) return undefined;
      if (down) return jsonResponse({}, 503);
      const answer = pagedResponse(url, orders(1500));
      return hold ? answers.pass().then(() => answer) : answer;
    });
    hold = true;
    search('Customer 1234');
    expect(screen.getByText('0 found in the first 50 of 1,500 sales orders')).toBeVisible();
    await act(() => new Promise((resolve) => setTimeout(resolve, 300)));
    expect(orderPages(requests)).toEqual(['1']);

    click('Search all 1,500');
    expect(orderPages(requests)).toEqual(['1', '2', '3', '4', '5']);
    await answers.open();
    await waitFor(() => expect(answers.waiting).toHaveLength(4));
    expect(screen.getByRole('progressbar')).toHaveAttribute('value', '250');
    click('Stop');
    await answers.open();
    expect(screen.getByText('0 found in the first 250 of 1,500 sales orders')).toBeVisible();
    expect(orderPages(requests)).toHaveLength(9);

    hold = false;
    down = true;
    click('Keep searching');
    expect(await screen.findByRole('alert')).toHaveTextContent('Could not load the next page.');
    down = false;
    click('Retry');
    expect(await screen.findByRole('button', { name: 'ORD-1234' })).toBeVisible();
    expect(await screen.findByText('1 of 1,500 sales orders')).toBeVisible();
    expect(orderPages(requests).filter((page) => page === '2')).toHaveLength(1);
  });

  it('does not show matches of the previous status while the next one loads', async () => {
    const slow = gate();
    await open('orders', (url) => {
      if (!url.startsWith('/api/orders?')) return undefined;
      const answer = withStatus(url, orders(170));
      return url.includes('status=Shipped') ? slow.pass().then(() => answer) : answer;
    });
    search('Customer 163');
    expect(await screen.findByRole('button', { name: 'ORD-163' })).toBeVisible();
    fireEvent.change(screen.getByLabelText('All statuses'), { target: { value: 'Shipped' } });
    expect(screen.queryByRole('button', { name: 'ORD-163' })).toBeNull();
    expect(screen.getByText('Loading sales orders…')).toBeVisible();
    await slow.open();
    await waitFor(() => expect(slow.waiting).toHaveLength(1));
    await slow.open();
    expect(await screen.findByText('No sales orders match this view.')).toBeVisible();
  });

  it('pauses a search that matches almost everything', async () => {
    await open('orders', (url) =>
      url.startsWith('/api/orders?') ? pagedResponse(url, orders(1500)) : undefined
    );
    search('customer');
    click('Search all 1,500');
    expect(
      await screen.findByText('250 found in the first 250 of 1,500 sales orders')
    ).toBeVisible();
    click('Keep searching');
    expect(
      await screen.findByText('450 found in the first 450 of 1,500 sales orders')
    ).toBeVisible();
  });
});

describe('overview totals', () => {
  const stock = (count: number) =>
    Array.from({ length: count }, (_, i) => ({
      id: 's' + i,
      productId: 'p' + i,
      sku: 'SKU-' + i,
      productName: 'Part ' + i,
      quantityOnHand: 3,
      quantityReserved: 1,
      availableQuantity: 2,
      reorderThreshold: 0,
      isLowStock: false,
      isDiscontinued: false,
      updatedAtUtc: '2026-01-05T00:00:00Z'
    }));
  const units = () => screen.getByText('Available', { selector: 'dt' }).nextElementSibling;

  it('shows a sum only when every page is in it', async () => {
    const answers = gate();
    await open('overview', (url) => {
      if (!url.startsWith('/api/inventory/stock?')) return undefined;
      if (url.includes('lowStockOnly=true')) return pagedResponse(url, []);
      const answer = pagedResponse(url, stock(250));
      return pageOf(url) === '3' ? answers.pass().then(() => answer) : answer;
    });
    expect(screen.getByText('6 of 250 stock items')).toBeVisible();
    await waitFor(() => expect(answers.waiting).toHaveLength(1));
    expect(units()).toHaveTextContent('–');
    await answers.open();
    await waitFor(() => expect(units()).toHaveTextContent('500'));
    expect(screen.getByText('750')).toBeVisible();
  });

  it('adds every row up once when rows move between the pages', async () => {
    let all = stock(250);
    await open('overview', (url) => {
      if (!url.startsWith('/api/inventory/stock?')) return undefined;
      if (url.includes('lowStockOnly=true')) return pagedResponse(url, []);
      const answer = pagedResponse(url, all);
      // A new first row moves one row of page 1 to page 2.
      if (all.length === 250) all = [{ ...stock(1)[0], id: 'new' }, ...all];
      return answer;
    });
    await waitFor(() => expect(units()).toHaveTextContent('500'));
  });

  it('adds up a large warehouse only when asked', async () => {
    const requests = await open('overview', (url) =>
      url.startsWith('/api/inventory/stock?')
        ? pagedResponse(url, url.includes('lowStockOnly=true') ? [] : stock(2500))
        : undefined
    );
    await act(() => new Promise((resolve) => setTimeout(resolve, 300)));
    expect(units()).toHaveTextContent('–');
    expect(requests.mock.calls.filter(([url]) => String(url).includes('/stock?'))).toHaveLength(2);
    click('Add up all 2,500 stock items');
    await waitFor(() => expect(units()).toHaveTextContent('5,000'));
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
