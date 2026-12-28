import { StrictMode } from 'react';
import * as oidc from './oidc';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import App from './App';
import { ADMIN_SESSION, installFetchMock, jsonResponse, SESSION_KEY } from './test/workspace';

const boot = async () => {
  render(<App />);
  await screen.findByRole('heading', { name: 'Warehouse overview' });
};
const click = (name: string) => fireEvent.click(screen.getByRole('button', { name }));
function visit(fragment: string) {
  act(() => {
    window.history.replaceState(null, '', '#' + fragment);
    window.dispatchEvent(new HashChangeEvent('hashchange'));
  });
}
beforeEach(() => {
  localStorage.clear();
  window.history.replaceState(null, '', '/');
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('workspace account and navigation', () => {
  it('opens the seeded workspace, restores a saved account, and supports mobile navigation', async () => {
    const requests = installFetchMock();
    localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
    await boot();
    expect(requests.mock.calls.some(([url]) => url === '/api/users/login')).toBe(false);
    click('Open navigation');
    click('Close menu');
    click('Open navigation');
    click('Close navigation');
    click('Open navigation');
    fireEvent.click(screen.getByRole('link', { name: 'Purchase orders' }));
    expect(screen.queryByRole('button', { name: 'Close menu' })).toBeNull();
    fireEvent.click(screen.getByRole('link', { name: 'Skip to content' }));
    expect(screen.getByRole('main')).toHaveFocus();
    click('Refresh workspace');
    await waitFor(() =>
      expect(screen.getByRole('button', { name: 'Refresh workspace' })).toBeEnabled()
    );
    fireEvent.click(screen.getByRole('button', { name: /Elena Vance/ }));
    expect(screen.getByRole('dialog')).toBeInTheDocument();
  });

  it('switches sample accounts, signs out, and reports login errors without losing form values', async () => {
    let fail = false;
    const requests = installFetchMock((url) =>
      url === '/api/users/login' && fail
        ? jsonResponse({ detail: 'Incorrect credentials' }, 400)
        : undefined
    );
    localStorage.setItem(SESSION_KEY, '{');
    await boot();
    expect(JSON.parse(localStorage.getItem(SESSION_KEY)!)).toEqual(ADMIN_SESSION);
    fireEvent.click(screen.getByRole('button', { name: /Elena Vance/ }));
    fireEvent.click(screen.getByText('Sample accounts'));
    fireEvent.change(screen.getByLabelText('Account'), { target: { value: 'warehouse@example.com' } });
    click('Switch account');
    await screen.findByRole('button', { name: /Marcus Cole/ });
    fireEvent.click(screen.getByRole('button', { name: /Marcus Cole/ }));
    click('Sign out');
    await screen.findByRole('button', { name: /Guest/ });
    expect(screen.queryByRole('link', { name: 'Purchase orders' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /Guest/ }));
    const dialog = within(screen.getByRole('dialog'));
    fireEvent.change(dialog.getByLabelText('Email'), { target: { value: ADMIN_SESSION.email } });
    fireEvent.change(dialog.getByLabelText('Password'), { target: { value: 'EnteredPassword' } });
    fail = true;
    click('Sign in');
    expect(await screen.findByRole('alert')).toHaveTextContent('Incorrect credentials');
    fail = false;
    click('Sign in');
    await screen.findByRole('button', { name: /Elena Vance/ });
    const logins = requests.mock.calls.filter(([url]) => url === '/api/users/login');
    expect(logins).toHaveLength(4);
    const entered = { email: ADMIN_SESSION.email, password: 'EnteredPassword' };
    expect(logins.slice(2).map(([, init]) => JSON.parse(String(init?.body)))).toEqual([entered, entered]);
  });

  it('opens public stock when no sample login is available and retries failed reads', async () => {
    let unavailable = true;
    installFetchMock((url) => {
      if (
        url === '/api/system/demo-personas' ||
        url === '/api/system/architecture' ||
        (unavailable && url.startsWith('/api/inventory/stock'))
      )
        return jsonResponse({}, 503);
      return undefined;
    });
    visit('purchasing');
    render(<App />);
    expect(await screen.findByRole('alert')).toHaveTextContent('Could not load stock items');
    unavailable = false;
    click('Retry');
    await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
    expect(await screen.findByText('Tensor GPU Rack')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: /Guest/ }));
    click('Close dialog');
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('asks for a new sign-in when the session has ended and keeps the open form and its values', async () => {
    let valid = 'first-token';
    const created: string[] = [];
    const requests = installFetchMock((url, init) => {
      const authorization = (init?.headers as Record<string, string>).Authorization;
      if (url === '/api/users/login') {
        valid = 'second-token';
        return jsonResponse({ ...ADMIN_SESSION, accessToken: valid });
      }
      if (authorization && authorization !== 'Bearer ' + valid) return new Response(null, { status: 401 });
      if (url === '/api/catalog/categories' && init?.method === 'POST') {
        created.push(String(init.body));
        return jsonResponse({ categoryId: 'cat-new' }, 201);
      }
      return undefined;
    });
    localStorage.setItem(SESSION_KEY, JSON.stringify({ ...ADMIN_SESSION, accessToken: valid }));
    await boot();
    visit('catalog');
    fireEvent.click(await screen.findByRole('button', { name: 'New category' }));
    const form = within(screen.getByRole('dialog', { name: 'New category' }));
    fireEvent.change(form.getByLabelText('Category name'), { target: { value: 'Cooling' } });
    fireEvent.change(form.getByLabelText('Slug'), { target: { value: 'cooling' } });
    fireEvent.change(form.getByLabelText('Description'), { target: { value: 'Fans and pumps' } });
    valid = 'none';
    fireEvent.click(form.getByRole('button', { name: 'Create category' }));
    expect(await form.findByRole('alert')).toHaveTextContent('Your session has expired. Sign in and try again.');

    // Closing the sign-in leaves the form usable, and the next attempt asks again.
    const findAccount = () => screen.findByRole('dialog', { name: 'Workspace account' });
    const expired = await findAccount();
    expect(within(expired).getByRole('alert')).toHaveTextContent('Your session has expired. Sign in again.');
    fireEvent.click(within(expired).getByRole('button', { name: 'Close dialog' }));
    await waitFor(() => expect(expired).not.toBeInTheDocument());
    fireEvent.click(form.getByRole('button', { name: 'Create category' }));
    const account = within(await findAccount());

    const reads = () => requests.mock.calls.filter(([url]) => String(url).startsWith('/api/catalog/products?')).length;
    const before = reads();
    fireEvent.change(account.getByLabelText('Email'), { target: { value: ADMIN_SESSION.email } });
    fireEvent.change(account.getByLabelText('Password'), { target: { value: 'EnteredPassword' } });
    fireEvent.click(account.getByRole('button', { name: 'Sign in' }));
    await waitFor(() => expect(screen.queryByRole('dialog', { name: 'Workspace account' })).toBeNull());
    await waitFor(() => expect(reads()).toBeGreaterThan(before));
    expect(form.getByLabelText('Category name')).toHaveValue('Cooling');
    fireEvent.click(form.getByRole('button', { name: 'Create category' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(created).toHaveLength(1);
    expect(JSON.parse(created[0])).toMatchObject({ name: 'Cooling', slug: 'cooling' });

    // The message is gone with the session it was about.
    fireEvent.click(screen.getByRole('button', { name: /Elena Vance/ }));
    expect(within(await findAccount()).queryByRole('alert')).toBeNull();
  });

  it('ignores a refused request of an account that is no longer signed in', async () => {
    let answer: (response: Response) => void = () => {};
    installFetchMock((url, init) =>
      url === '/api/inventory/overview' &&
      (init?.headers as Record<string, string>).Authorization === 'Bearer old-token'
        ? new Promise<Response>((resolve) => (answer = resolve))
        : undefined
    );
    localStorage.setItem(SESSION_KEY, JSON.stringify({ ...ADMIN_SESSION, accessToken: 'old-token' }));
    await boot();
    fireEvent.click(screen.getByRole('button', { name: /Elena Vance/ }));
    click('Switch account');
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    await act(async () => answer(new Response(null, { status: 401 })));
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('falls back to guest access for an incomplete saved session', async () => {
    vi.stubEnv('VITE_DEMO_AUTO_LOGIN', '');
    localStorage.setItem(SESSION_KEY, JSON.stringify({ accessToken: 'old', roles: [], permissions: [] }));
    installFetchMock();
    await boot();
    expect(screen.getByRole('button', { name: /Guest/ })).toBeVisible();
  });

  it('opens as a guest unless automatic demo sign-in was explicitly enabled', async () => {
    vi.stubEnv('VITE_DEMO_AUTO_LOGIN', '');
    const requests = installFetchMock();
    await boot();
    expect(screen.getByRole('button', { name: /Guest/ })).toBeVisible();
    expect(requests.mock.calls.some(([url]) => url === '/api/users/login')).toBe(false);
  });

  it('uses the hosted OIDC flow without a password form or automatic persona login', async () => {
    const start = vi.spyOn(oidc, 'beginSignIn').mockResolvedValue();
    const requests = installFetchMock(url => url === '/api/system/architecture'
      ? jsonResponse({ authentication: { mode: 'Oidc', oidcAuthority: 'https://issuer.test' } }) : undefined);
    try {
      await boot();
      fireEvent.click(screen.getByRole('button', { name: /Guest/ }));
      expect(screen.queryByLabelText('Password')).toBeNull();
      expect(screen.queryByText('Sample accounts')).toBeNull();
      click('Sign in');
      await waitFor(() => expect(start).toHaveBeenCalledWith('https://issuer.test'));
      expect(requests.mock.calls.some(([url]) => url === '/api/users/login')).toBe(false);
    } finally {
      start.mockRestore();
    }
  });

  it('finishes a hosted callback once and loads the signed-in account from the API', async () => {
    const finish = vi.spyOn(oidc, 'completeSignIn').mockResolvedValue('hosted-access');
    window.history.replaceState(null, '', '/?code=one-use&state=transaction');
    installFetchMock(url => url === '/api/system/architecture'
      ? jsonResponse({ authentication: { mode: 'Oidc', oidcAuthority: 'https://issuer.test' } })
      : url === '/api/users/me' ? jsonResponse({ ...ADMIN_SESSION, id: ADMIN_SESSION.userId }) : undefined);
    try {
      render(<StrictMode><App /></StrictMode>);
      expect(await screen.findByRole('button', { name: /Elena Vance/ })).toBeVisible();
      expect(JSON.parse(localStorage.getItem(SESSION_KEY)!).accessToken).toBe('hosted-access');
      expect(window.location.search).toBe('');
      expect(finish).toHaveBeenCalledTimes(1);
    } finally {
      finish.mockRestore();
    }
  });

  it('explains a failed hosted callback in the sign-in dialog and clears it on the next attempt', async () => {
    const finish = vi.spyOn(oidc, 'completeSignIn').mockRejectedValue(new Error('access_denied'));
    const start = vi.spyOn(oidc, 'beginSignIn').mockResolvedValue();
    window.history.replaceState(null, '', '/?error=access_denied&state=transaction');
    installFetchMock(url => url === '/api/system/architecture'
      ? jsonResponse({ authentication: { mode: 'Oidc', oidcAuthority: 'https://issuer.test' } }) : undefined);
    try {
      await boot();
      expect(within(await screen.findByRole('dialog')).getByRole('alert')).toHaveTextContent('access_denied');
      expect(localStorage.getItem(SESSION_KEY)).toBeNull();
      // A refresh must not replay the used callback.
      expect(window.location.search).toBe('');
      click('Sign in');
      await waitFor(() => expect(start).toHaveBeenCalledWith('https://issuer.test'));
      expect(screen.queryByText('access_denied')).toBeNull();
    } finally {
      finish.mockRestore();
      start.mockRestore();
    }
  });

  it('reports a hosted sign-in without an authority instead of leaving the page', async () => {
    window.history.replaceState(null, '', '/?code=one-use&state=transaction');
    installFetchMock(url => url === '/api/system/architecture'
      ? jsonResponse({ authentication: { mode: 'Oidc' } }) : undefined);
    await boot();
    const dialog = within(await screen.findByRole('dialog'));
    expect(dialog.getByRole('alert')).toHaveTextContent('Missing identity provider authority.');
    click('Sign in');
    expect(await dialog.findByRole('alert')).toHaveTextContent('Missing identity provider authority.');
    expect(localStorage.getItem(SESSION_KEY)).toBeNull();
  });

  it('keeps the last loaded data on screen when a refresh fails', async () => {
    let unavailable = false;
    installFetchMock((url) =>
      unavailable && url.startsWith('/api/inventory/stock') ? jsonResponse({}, 503) : undefined
    );
    await boot();
    await screen.findByText('Tensor GPU Rack');
    unavailable = true;
    click('Refresh workspace');
    expect(await screen.findByRole('alert')).toHaveTextContent(
      'Could not load stock items, low stock. Showing the last loaded data.'
    );
    expect(screen.getByText('Tensor GPU Rack')).toBeVisible();
  });

  it('drops an expired session, shows public data and asks to sign in again', async () => {
    localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
    installFetchMock((_, init) =>
      new Headers(init?.headers).has('Authorization') ? jsonResponse({}, 401) : undefined
    );
    await boot();
    const dialog = within(await screen.findByRole('dialog'));
    expect(dialog.getByRole('alert')).toHaveTextContent('Your session has expired. Sign in again.');
    expect(localStorage.getItem(SESSION_KEY)).toBeNull();
    expect(screen.getByRole('button', { name: /Guest/ })).toBeVisible();
    expect(screen.queryByText(/Could not load/)).toBeNull();
  });

  it('ignores a slow read of a page the user has already left', async () => {
    let release = () => {};
    const slow = new Promise<void>((resolve) => (release = resolve));
    localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
    installFetchMock((url) =>
      url.startsWith('/api/orders?') ? slow.then(() => jsonResponse({}, 503)) : undefined
    );
    await boot();
    visit('orders');
    await screen.findByText('Loading sales orders…');
    visit('catalog');
    await screen.findByRole('heading', { level: 1, name: /catalog/i });
    await act(async () => {
      release();
      await slow;
    });
    expect(screen.queryByRole('alert')).toBeNull();
    expect(screen.getByRole('heading', { level: 1, name: /catalog/i })).toBeVisible();
  });
});

describe('event delivery and recovery', () => {
  it('reads the view again shortly after a change and dismisses the notification by itself', async () => {
    localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
    const requests = installFetchMock();
    const reads = () => requests.mock.calls.filter(([url, init]) => url === '/api/catalog/categories' && !init?.method).length;
    await boot();
    visit('catalog');
    fireEvent.click(await screen.findByRole('button', { name: 'New category' }));
    fireEvent.change(screen.getByLabelText('Category name'), { target: { value: 'Power' } });
    fireEvent.change(screen.getByLabelText('Slug'), { target: { value: 'power' } });
    fireEvent.change(screen.getByLabelText('Description'), { target: { value: 'Rack power supplies' } });
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'], shouldAdvanceTime: true });
    click('Create category');
    expect(await screen.findByText('Category created.')).toBeVisible();
    // Flush the effect that starts the countdown before moving the clock.
    await act(async () => {});
    const readsAfterTheChange = reads();
    await act(async () => vi.advanceTimersByTime(1000));
    expect(reads()).toBe(readsAfterTheChange + 1);
    act(() => vi.advanceTimersByTime(2000));
    expect(screen.getByText('Category created.')).toBeVisible();
    act(() => vi.advanceTimersByTime(2500));
    expect(screen.queryByText('Category created.')).toBeNull();
  });

  it('loads the catalog on demand, one page at a time', async () => {
    const requests = installFetchMock((url) => {
      if (!url.startsWith('/api/catalog/products?')) return undefined;
      const page = new URL(url, 'http://localhost').searchParams.get('page');
      return jsonResponse({
        page: Number(page),
        pageSize: 1,
        totalCount: 2,
        hasNextPage: page === '1',
        items: [
          {
            id: 'product-' + page,
            sku: 'NET-' + page,
            name: 'Switch ' + page,
            categoryName: 'Network',
            unitPrice: 10,
            currency: 'USD',
            status: 'Active'
          }
        ]
      });
    });
    await boot();
    expect(
      requests.mock.calls.some(([url]) => String(url).startsWith('/api/catalog/products'))
    ).toBe(false);
    visit('catalog');
    expect(await screen.findByText('Switch 1')).toBeVisible();
    expect(screen.queryByText('Switch 2')).toBeNull();
    click('Load more');
    expect(await screen.findByText('Switch 2')).toBeVisible();
    expect(screen.getByText('Switch 1')).toBeVisible();
    expect(screen.queryByRole('button', { name: 'Load more' })).toBeNull();
  });
  it('shows readiness, replays a dead letter and recovers from a failed diagnostics read', async () => {
    let unavailable = false;
    let unreachable = false;
    let badGateway = false;
    let dead = true;
    localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
    const requests = installFetchMock((url) => {
      if (url === '/ready' && badGateway) return jsonResponse({ status: 'Healthy', checks: [] }, 502);
      if (url === '/ready' && unavailable)
        return jsonResponse(
          {
            status: 'Unhealthy',
            totalDurationMs: 4,
            checks: [{ name: 'orders-schema', status: 'Unhealthy', durationMs: 4 }]
          },
          503
        );
      if (url === '/api/system/outbox/failed' && unreachable) return jsonResponse({}, 502);
      if (url === '/api/system/architecture')
        return jsonResponse({
          runtime: 'dotnet',
          messagingTransport: 'Channels',
          eventBus: {
            subscriptions: [
              {
                subscriptionName: 'inventory.order-placed',
                topicName: 'order-placed',
                pendingMessages: 1,
                deliveredCount: 3,
                retriedCount: 1,
                deadLetteredCount: 1
              }
            ]
          }
        });
      if (url === '/api/system/event-bus/dead-letters')
        return jsonResponse(
          dead
            ? [{ id: 'evt-1', subscriptionName: 'shipments', errorMessage: 'Handler failed' }]
            : []
        );
      if (url.endsWith('/replay')) {
        dead = false;
        return jsonResponse(null, 204);
      }
      return undefined;
    });
    await boot();
    visit('system');
    await screen.findByText('inventory.order-placed');
    click('Replay message');
    await screen.findByText('No messages awaiting replay.');
    expect(requests).toHaveBeenCalledWith(
      '/api/system/event-bus/dead-letters/evt-1/replay',
      expect.objectContaining({
        method: 'POST',
        headers: expect.objectContaining({ Authorization: 'Bearer ' + ADMIN_SESSION.accessToken })
      })
    );
    click('Dismiss notification');
    unavailable = true;
    click('Refresh diagnostics');
    expect(await screen.findByText('orders-schema')).toBeVisible();
    expect(screen.getByText('Unhealthy')).toBeVisible();
    expect(screen.getByText('No failed events.')).toBeVisible();
    expect(screen.getByText('inventory.order-placed')).toBeVisible();
    expect(screen.queryByRole('alert')).toBeNull();
    unavailable = false;
    unreachable = true;
    click('Refresh diagnostics');
    expect(await screen.findByRole('alert')).toHaveTextContent('HTTP 502');
    expect(screen.getByText('Healthy')).toBeVisible();
    expect(screen.queryByText('Unhealthy')).toBeNull();
    expect(screen.queryByText('No failed events.')).toBeNull();
    expect(screen.getByText('inventory.order-placed')).toBeVisible();
    unreachable = false;
    badGateway = true;
    click('Refresh diagnostics');
    expect(await screen.findByText('No failed events.')).toBeVisible();
    expect(screen.getByRole('alert')).toHaveTextContent('HTTP 502');
    expect(screen.queryByText('Healthy')).toBeNull();
    badGateway = false;
    click('Refresh diagnostics');
    await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
  });

  it('retries a parked event, moves broker dead letters back and shows why a replay failed again', async () => {
    let parked = true;
    let queued = 2;
    localStorage.setItem(SESSION_KEY, JSON.stringify(ADMIN_SESSION));
    const requests = installFetchMock((url) => {
      if (url === '/api/system/architecture')
        return jsonResponse({
          runtime: 'go',
          messagingTransport: 'rabbitmq',
          eventBus: {
            subscriptions: [
              {
                subscriptionName: 'orders.user-registered',
                topicName: 'user-registered',
                pendingMessages: 0,
                deliveredCount: 0,
                retriedCount: 0,
                deadLetteredCount: 2,
                deadLetterQueueMessages: queued
              }
            ]
          }
        });
      if (url === '/api/system/event-bus/dead-letters')
        return jsonResponse([
          { id: 'evt-1', subscriptionName: 'shipments', errorMessage: 'Handler failed' }
        ]);
      if (url.endsWith('/replay'))
        return jsonResponse({ detail: 'The handler failed again: still broken' }, 409);
      if (url === '/api/system/outbox/failed')
        return jsonResponse([
          ...(parked
            ? [{ id: 'msg-1', module: 'Orders', type: 'OrderPlacedDomainEvent.v1', attempts: 10, isParked: true, error: 'Outage' }]
            : []),
          { id: 'msg-2', module: 'Users', type: 'UserRegisteredDomainEvent.v1', attempts: 2, isParked: false, error: 'Timeout' }
        ]);
      if (url === '/api/system/outbox/Orders/msg-1/retry') {
        parked = false;
        return jsonResponse(null, 204);
      }
      if (url === '/api/system/event-bus/subscriptions/orders.user-registered/redrive') {
        queued = 0;
        return jsonResponse({ moved: 2 });
      }
      return undefined;
    });
    await boot();
    visit('system');
    await screen.findByText('Orders · OrderPlacedDomainEvent.v1');
    expect(screen.getByText(/Stopped until someone retries it/)).toBeVisible();
    expect(screen.getByText(/Will be retried automatically/)).toBeVisible();

    click('Replay message');
    await screen.findByText('The handler failed again: still broken');

    fireEvent.click(screen.getAllByRole('button', { name: 'Retry event' })[0]);
    await screen.findByText('Event queued for another attempt.');
    await waitFor(() => expect(screen.queryByText('Orders · OrderPlacedDomainEvent.v1')).toBeNull(), {
      timeout: 3000
    });

    click('Move back to queue');
    await screen.findByText('Messages moved back to the queue: 2.');
    await waitFor(
      () => expect(screen.queryByRole('button', { name: 'Move back to queue' })).toBeNull(),
      { timeout: 3000 }
    );
    const posts = requests.mock.calls.filter(([, init]) => init?.method === 'POST').map(([url]) => url);
    expect(posts).toContain('/api/system/outbox/Orders/msg-1/retry');
    expect(posts).toContain('/api/system/event-bus/subscriptions/orders.user-registered/redrive');
  });

  it('rechecks pending checkout results without submitting another order', async () => {
    let placed = 0;
    let settled = false;
    installFetchMock((url, init) => {
      if (url === '/api/inventory/stock/prod-new-1') return jsonResponse({ id: 'stock' });
      if (url === '/api/orders' && init?.method === 'POST') return jsonResponse({ orderId: String(++placed) }, 201);
      if (/^\/api\/orders\/\d+$/.test(url)) {
        const id = url.split('/').pop();
        const status = settled ? (id === '1' ? 'Confirmed' : 'StockRejected') : 'PendingStock';
        return jsonResponse({ id, orderNumber: 'Order ' + id, status });
      }
    });
    await boot();
    visit('system');
    fireEvent.click(await screen.findByText('Concurrent checkout test'));
    vi.useFakeTimers();
    click('Run checkout test');
    await act(() => vi.advanceTimersByTimeAsync(3100));
    expect(screen.getByText(/Checkout test inconclusive/)).toBeVisible();
    expect(screen.queryByText('Checkout test finished.')).toBeNull();
    settled = true;
    click('Check orders again');
    await act(() => vi.advanceTimersByTimeAsync(0));
    expect(screen.getByText('Checkout test finished.')).toBeVisible();
    expect(screen.getAllByText('Stock Rejected')).toHaveLength(3);
    expect(placed).toBe(4);
  });

  it('runs a single-unit allocation test only from the seeded diagnostics view', async () => {
    let poll = 0;
    let created = 0;
    let stockReads = 0;
    installFetchMock((url, init) => {
      if (url === '/api/inventory/stock/prod-new-1')
        // Inventory provisions the item from an event, so the first read can come too early.
        return stockReads++ === 0 ? jsonResponse({ detail: 'Not found' }, 404) : jsonResponse(
          {
            id: 'stock',
            productId: 'prod-new-1',
            sku: 'RACE-SKU',
            productName: 'Allocation test',
            quantityOnHand: 1,
            quantityReserved: 0,
            availableQuantity: 1,
            isLowStock: true
          }
        );
      if (url === '/api/orders' && init?.method === 'POST')
        return jsonResponse({ orderId: String(++created) }, 201);
      if (/^\/api\/orders\/\d+$/.test(url)) {
        const id = url.split('/').pop();
        return jsonResponse({
          id,
          orderNumber: 'Test order ' + id,
          status: ++poll <= 4 ? 'PendingStock' : id === '1' ? 'Confirmed' : 'StockRejected'
        });
      }
      return undefined;
    });
    await boot();
    visit('system');
    fireEvent.click(await screen.findByText('Concurrent checkout test'));
    click('Run checkout test');
    await screen.findByText('Checkout test finished.');
    expect(stockReads).toBe(2);
    expect(created).toBe(4);
    expect(screen.getAllByText('Stock Rejected')).toHaveLength(3);
  });
});
