import { fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import App from './App';
import { ADMIN_SESSION, installFetchMock, jsonResponse, SESSION_KEY } from './test/workspace';

const USER_ADMIN = { ...ADMIN_SESSION, permissions: [...ADMIN_SESSION.permissions, 'users:modify'] };

const click = (name: string | RegExp) => fireEvent.click(screen.getByRole('button', { name }));
const open = async (session = USER_ADMIN) => {
  localStorage.setItem(SESSION_KEY, JSON.stringify(session));
  window.history.replaceState(null, '', '/#users');
  render(<App />);
  await screen.findByRole('heading', { level: 1 });
  if (session === USER_ADMIN) await screen.findByRole('table');
};

beforeEach(() => localStorage.clear());
afterEach(() => vi.unstubAllGlobals());

describe('users', () => {
  it('lists everybody and filters by name, role and status', async () => {
    const requests = installFetchMock();
    await open();
    const names = () => screen.getAllByRole('row').slice(1).map((row) => within(row).getByRole('button').textContent);
    expect(names()).toHaveLength(3);
    fireEvent.change(screen.getByLabelText('Search by name or email'), { target: { value: 'marcus' } });
    expect(names()).toEqual(['Marcus Colewarehouse@example.com']);
    fireEvent.change(screen.getByLabelText('Search by name or email'), { target: { value: '' } });
    fireEvent.change(screen.getByLabelText('All statuses'), { target: { value: 'Deactivated' } });
    expect(names()).toEqual(['Ada Byronformer@example.com']);
    fireEvent.change(screen.getByLabelText('All roles'), { target: { value: 'Admin' } });
    expect(await screen.findByText('No users match this view.')).toBeInTheDocument();
    expect(requests).toHaveBeenLastCalledWith(
      '/api/users?page=1&pageSize=100&role=Admin&status=Deactivated',
      expect.anything()
    );
  });

  it('changes a role, deactivates, reactivates and shows why a change was refused', async () => {
    let refuse = true;
    const requests = installFetchMock((url) =>
      refuse && url.endsWith('/status')
        ? jsonResponse({ detail: 'At least one active administrator must remain.' }, 409)
        : undefined
    );
    await open();
    const sent = () =>
      requests.mock.calls
        .filter(([, init]) => init?.method === 'PUT')
        .map(([url, init]) => [url, JSON.parse(String(init!.body))]);

    click(/Marcus Cole/);
    fireEvent.change(within(screen.getByRole('dialog')).getByLabelText('Role'), { target: { value: 'CatalogManager' } });
    click('Change role');
    expect(await screen.findByText('Marcus Cole now has the Catalog Manager role.')).toBeInTheDocument();

    click(/Marcus Cole/);
    fireEvent.click(screen.getByText('Deactivate user'));
    click('Confirm deactivation');
    expect(await screen.findByRole('alert')).toHaveTextContent('At least one active administrator must remain.');
    refuse = false;
    click('Confirm deactivation');
    expect(await screen.findByText('Marcus Cole no longer has access.')).toBeInTheDocument();

    click(/Ada Byron/);
    click('Reactivate user');
    expect(await screen.findByText('Ada Byron has access again.')).toBeInTheDocument();
    expect(sent()).toEqual([
      ['/api/users/usr-warehouse/role', { roleName: 'CatalogManager' }],
      ['/api/users/usr-warehouse/status', { isActive: false }],
      ['/api/users/usr-warehouse/status', { isActive: false }],
      ['/api/users/usr-former/status', { isActive: true }]
    ]);
  });

  it('offers no change to your own account', async () => {
    installFetchMock();
    await open();
    click(/Elena Vance.*admin@example.com/);
    expect(screen.getByText(/This is your own account/)).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Change role' })).toBeNull();
    click('Close dialog');
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('is hidden from people who cannot manage users', async () => {
    installFetchMock();
    await open({ ...ADMIN_SESSION, permissions: ['system:read'] });
    expect(screen.getByRole('heading', { name: 'Warehouse overview' })).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'Users' })).toBeNull();
    expect(screen.getByRole('link', { name: 'System diagnostics' })).toBeInTheDocument();
  });
});
