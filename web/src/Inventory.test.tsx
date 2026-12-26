import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { Inventory, Overview, Purchasing } from './Inventory';
import type { PurchaseOrder, StockItem, StockMovement } from './api';
import {
  ADMIN_SESSION,
  installFetchMock,
  jsonResponse,
  pagedResponse,
  PRODUCTS,
  productsResponse,
  purchasesResponse,
  stockResponse
} from './test/workspace';
import type { ScreenProps } from './ui';

const date = '2026-12-02T10:30:00Z';
const cable: StockItem = {
  id: 'stock-1',
  productId: '1',
  sku: 'NET-10',
  productName: 'Network cable',
  quantityOnHand: 4,
  quantityReserved: 1,
  availableQuantity: 3,
  reorderThreshold: 4,
  isLowStock: true,
  isDiscontinued: false,
  updatedAtUtc: date
};
const active: PurchaseOrder = {
  id: 'a0000001-0123-7000-8999-1010aaaabbbb',
  productId: cable.productId,
  sku: cable.sku,
  productName: cable.productName,
  supplier: 'Allied Electric',
  orderedQuantity: 12,
  receivedQuantity: 4,
  status: 'PartiallyReceived',
  createdAtUtc: date,
  updatedAtUtc: date
};
const data: { stock: StockItem[]; movements: StockMovement[]; purchases: PurchaseOrder[] } = {
  stock: [
    {
      ...cable,
      id: 'stock-2',
      productId: '2',
      sku: 'SRV-11',
      productName: 'Rack kit',
      isLowStock: false
    },
    cable,
    {
      ...cable,
      id: 'stock-3',
      productId: '3',
      sku: 'EDG-01',
      productName: 'Edge switch',
      availableQuantity: 0
    },
    {
      ...cable,
      id: 'stock-4',
      productId: '4',
      sku: 'GPU-02',
      productName: 'Legacy card',
      isLowStock: false,
      isDiscontinued: true
    }
  ],
  movements: [
    {
      id: 'm1',
      productId: '1',
      sku: cable.sku,
      reference: 'Receipt 42',
      quantityDelta: 4,
      occurredAtUtc: date,
      movementType: 'Restock'
    },
    {
      id: 'm2',
      productId: '1',
      sku: cable.sku,
      reference: 'Order 88',
      quantityDelta: -1,
      occurredAtUtc: date,
      movementType: 'Reserved'
    }
  ],
  purchases: [
    active,
    { ...active, id: 'a0000001-0456-7000-8999-1010ccccdddd', status: 'Cancelled', supplier: 'City Supply' },
    { ...active, id: 'c0000003-003', status: 'Received', supplier: 'Depot', receivedQuantity: 12 }
  ]
};
const props = (overrides: Partial<ScreenProps> = {}): ScreenProps => ({
  version: 0,
  filter: '',
  can: (perm) => ADMIN_SESSION.permissions.includes(perm),
  done: vi.fn(),
  token: ADMIN_SESSION.accessToken,
  ...overrides
});

function warehouse(url: string) {
  if (url.startsWith('/api/inventory/stock?')) return stockResponse(url, data.stock);
  if (url.startsWith('/api/inventory/purchase-orders?')) return purchasesResponse(url, data.purchases);
  if (url === '/api/inventory/overview')
    return jsonResponse({
      quantityOnHand: 1600,
      quantityReserved: 4,
      availableQuantity: 1596,
      outstandingPurchaseOrderCount: 1,
      quantityOnOrder: 8
    });
  if (url.startsWith('/api/shipments?')) return pagedResponse(url, []);
  if (url.startsWith('/api/catalog/products?'))
    return productsResponse(
      url,
      data.stock.map((s) => ({
        ...PRODUCTS[0],
        id: s.productId,
        sku: s.sku,
        name: s.productName,
        status: s.isDiscontinued ? 'Discontinued' : 'Active'
      }))
    );
  if (!url.startsWith('/api/inventory/movements')) return undefined;
  const id = new URL(url, 'http://localhost').searchParams.get('productId');
  return jsonResponse(data.movements.filter((m) => !id || m.productId === id));
}

beforeEach(() => {
  installFetchMock(warehouse);
});
afterEach(() => vi.unstubAllGlobals());

describe('Inventory and supplier receiving', () => {
  it('links the work queue to the matching filters and shows outstanding units only to warehouse staff', async () => {
    const { rerender } = render(<Overview {...props()} />);
    expect(await screen.findByRole('link', { name: /Needs replenishment\s*2/ })).toHaveAttribute(
      'href',
      '#inventory/low'
    );
    expect(await screen.findByRole('link', { name: /Awaiting receipt\s*1/ })).toHaveAttribute(
      'href',
      '#purchasing/outstanding'
    );
    expect(await screen.findByRole('link', { name: /Ready to pick\s*0/ })).toHaveAttribute(
      'href',
      '#shipments/Pending'
    );
    expect(screen.getByText('On order').nextElementSibling).toHaveTextContent('8');
    expect(screen.getByRole('link', { name: /View inventory/ })).toHaveAttribute(
      'href',
      '#inventory'
    );

    rerender(<Overview {...props({ can: () => false })} />);
    expect(screen.queryByText('On order')).not.toBeInTheDocument();
    expect(
      screen.queryByRole('link', { name: /Awaiting receipt|Ready to pick/ })
    ).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Purchase order' })).not.toBeInTheDocument();
  });

  it('adds up the units on order of one product, without those of a similar SKU', async () => {
    const other = { ...active, id: 'd0000004-004', productId: '9', sku: 'NET-100' };
    const requests = installFetchMock((url) =>
      url.startsWith('/api/inventory/purchase-orders?')
        ? purchasesResponse(url, [...data.purchases, other])
        : warehouse(url)
    );
    const user = userEvent.setup();
    render(<Inventory {...props()} />);
    await user.click(await screen.findByRole('button', { name: /Network cable/ }));
    const onOrder = screen.getByText('On order').nextElementSibling;
    await waitFor(() => expect(onOrder).toHaveTextContent('8'));
    expect(requests).toHaveBeenCalledWith(
      '/api/inventory/purchase-orders?page=1&pageSize=100&status=Outstanding&search=NET-10',
      expect.anything()
    );
  });

  it('filters the ledger and keeps discontinued items and empty movement history read-only', async () => {
    const user = userEvent.setup();
    render(<Inventory {...props({ filter: 'low' })} />);
    expect(await screen.findByText('2 of 2 stock items')).toBeVisible();
    const status = screen.getByRole('combobox', { name: 'All stock statuses' });
    await user.selectOptions(status, 'Out of stock');
    expect(await screen.findByText('1 of 1 stock items')).toBeVisible();
    await user.type(screen.getByRole('textbox', { name: 'Search products or SKUs' }), 'unknown');
    expect(await screen.findByText('No stock items match this view.')).toBeVisible();
    await user.clear(screen.getByRole('textbox', { name: 'Search products or SKUs' }));
    await user.selectOptions(status, 'Discontinued');
    await user.click(await screen.findByRole('button', { name: /Legacy card/ }));
    const dialog = within(screen.getByRole('dialog'));
    expect(await dialog.findByText('No recent movements for this SKU.')).toBeVisible();
    expect(dialog.queryByRole('button', { name: 'Order stock' })).not.toBeInTheDocument();
    await user.click(dialog.getByRole('button', { name: 'Close dialog' }));
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('tells a failed movement history apart from an empty one', async () => {
    installFetchMock((url) =>
      url.startsWith('/api/inventory/movements') ? jsonResponse({}, 503) : warehouse(url)
    );
    const user = userEvent.setup();
    render(<Inventory {...props()} />);
    expect(await screen.findByText(/Could not load stock movements/)).toBeInTheDocument();
    expect(screen.queryByText('No stock movements recorded.')).toBeNull();
    await user.click(await screen.findByRole('button', { name: /Legacy card/ }));
    const dialog = within(screen.getByRole('dialog'));
    expect(await dialog.findByText('Could not load recent movements.')).toBeVisible();
    expect(dialog.queryByText('No recent movements for this SKU.')).toBeNull();
  });

  it('does not call a movement history empty while it is loading', async () => {
    installFetchMock((url) =>
      url.startsWith('/api/inventory/movements') ? new Promise<Response>(() => {}) : warehouse(url)
    );
    const user = userEvent.setup();
    render(<Inventory {...props()} />);
    await user.click(await screen.findByRole('button', { name: /Legacy card/ }));
    const dialog = within(screen.getByRole('dialog'));
    expect(dialog.getByText('Loading recent movements…')).toBeVisible();
    expect(dialog.queryByText('No recent movements for this SKU.')).toBeNull();
  });

  it('opens a purchase order for a selected SKU and submits the supplier and quantity', async () => {
    const user = userEvent.setup();
    const fetch = installFetchMock((url, init) =>
      init?.method === 'POST'
        ? jsonResponse({ purchaseOrderId: active.id }, 201)
        : warehouse(url)
    );
    const screenProps = props();
    render(<Inventory {...screenProps} />);
    await user.click(await screen.findByRole('button', { name: 'View NET-10' }));
    const dialog = within(screen.getByRole('dialog'));
    expect(await dialog.findByText('+4')).toBeVisible();
    expect(dialog.getByText('-1')).toBeVisible();
    await user.click(dialog.getByRole('button', { name: 'Order stock' }));
    expect(dialog.getByLabelText('Product')).toHaveValue('1');
    expect(dialog.queryByRole('option', { name: /Legacy card/ })).not.toBeInTheDocument();
    await user.type(dialog.getByLabelText('Supplier'), 'Allied Electric');
    await user.type(dialog.getByLabelText('Quantity ordered'), '12');
    await user.click(dialog.getByRole('button', { name: 'Create purchase order' }));
    await waitFor(() => expect(screenProps.done).toHaveBeenCalledWith('PO-A0000001-AAAABBBB created.'));
    expect(fetch).toHaveBeenCalledWith(
      '/api/inventory/purchase-orders',
      expect.objectContaining({
        method: 'POST',
        body: JSON.stringify({ productId: '1', supplier: 'Allied Electric', quantity: 12 })
      })
    );
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Purchase order' }));
    expect(screen.getByLabelText('Product')).toHaveValue('');
  });

  it('records a direct stock receipt with a reference and keeps adjustment controls out of the read-only view', async () => {
    const user = userEvent.setup();
    const fetch = installFetchMock(warehouse);
    const screenProps = props();
    const { rerender } = render(<Inventory {...screenProps} />);
    await user.click(await screen.findByRole('button', { name: 'View NET-10' }));
    await user.click(screen.getByRole('button', { name: 'Add stock directly' }));
    await user.type(screen.getByLabelText('Quantity received'), '3');
    await user.type(screen.getByLabelText('Reference'), 'Count 19');
    await user.click(screen.getByRole('button', { name: 'Add stock' }));
    await waitFor(() => expect(screenProps.done).toHaveBeenCalledWith('Stock added to NET-10.'));
    expect(fetch).toHaveBeenCalledWith(
      '/api/inventory/stock/1/restock',
      expect.objectContaining({
        method: 'POST',
        body: JSON.stringify({ quantity: 3, reference: 'Count 19' })
      })
    );

    rerender(<Inventory {...props({ can: () => false })} />);
    await user.click(await screen.findByRole('button', { name: 'View NET-10' }));
    expect(screen.queryByText('Recent movements')).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Add stock directly' })).not.toBeInTheDocument();
  });

  it('corrects the on-hand count and reorder point with a reason', async () => {
    const user = userEvent.setup();
    const fetch = installFetchMock(warehouse);
    const screenProps = props();
    render(<Inventory {...screenProps} />);
    await user.click(await screen.findByRole('button', { name: 'View NET-10' }));
    await user.click(screen.getByRole('button', { name: 'Correct count' }));
    expect(screen.getByLabelText('Reorder point')).toHaveValue(4);
    await user.clear(screen.getByLabelText('Change on hand by'));
    await user.type(screen.getByLabelText('Change on hand by'), '-2');
    await user.clear(screen.getByLabelText('Reorder point'));
    await user.type(screen.getByLabelText('Reorder point'), '6');
    await user.type(screen.getByLabelText('Reason'), 'Cycle count');
    await user.click(screen.getByRole('button', { name: 'Save count' }));
    await waitFor(() => expect(screenProps.done).toHaveBeenCalledWith('Count updated for NET-10.'));
    expect(fetch).toHaveBeenCalledWith(
      '/api/inventory/stock/1/adjust',
      expect.objectContaining({
        method: 'PUT',
        body: JSON.stringify({ quantityDelta: -2, reorderThreshold: 6, reason: 'Cycle count' })
      })
    );
  });

  it('filters purchase orders by outstanding balance, supplier and lifecycle status', async () => {
    const user = userEvent.setup();
    render(<Purchasing {...props({ filter: 'outstanding' })} />);
    expect(await screen.findByText('Allied Electric')).toBeVisible();
    expect(screen.queryByText('City Supply')).not.toBeInTheDocument();
    await user.selectOptions(screen.getByLabelText('All statuses'), 'Cancelled');
    await user.click(screen.getByRole('button', { name: 'PO-A0000001-CCCCDDDD' }));
    const dialog = within(screen.getByRole('dialog'));
    expect(dialog.getByText('Cancelled units').nextElementSibling).toHaveTextContent('8');
    expect(dialog.queryByRole('button', { name: 'Record receipt' })).not.toBeInTheDocument();
    await user.click(dialog.getByRole('button', { name: 'Close dialog' }));
    await user.selectOptions(screen.getByLabelText('All statuses'), '');
    await user.type(screen.getByLabelText('Search purchase orders'), 'Depot');
    expect(screen.getByText('Depot')).toBeVisible();
    expect(screen.queryByText('Allied Electric')).not.toBeInTheDocument();
    await user.type(screen.getByLabelText('Search purchase orders'), 'xyz');
    expect(await screen.findByText('No purchase orders match this view.')).toBeVisible();
    await user.click(screen.getByRole('button', { name: 'Purchase order' }));
    await user.click(
      within(screen.getByRole('dialog')).getByRole('button', { name: 'Close dialog' })
    );
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('keeps a rejected delivery reference editable so the operator can retry the receipt', async () => {
    const user = userEvent.setup();
    const fetch = installFetchMock((url, init) => {
      if (!init?.method) return warehouse(url);
      const { receiptReference } = JSON.parse(String(init?.body));
      return receiptReference === 'Used'
        ? jsonResponse({ detail: 'Reference already used.' }, 409)
        : jsonResponse(null, 204);
    });
    const screenProps = props();
    render(<Purchasing {...screenProps} />);
    await user.click(await screen.findByRole('button', { name: 'PO-A0000001-AAAABBBB' }));
    const dialog = within(screen.getByRole('dialog'));
    expect(dialog.getByLabelText('Quantity received')).toHaveAttribute('max', '8');
    await user.type(dialog.getByLabelText('Quantity received'), '5');
    await user.type(dialog.getByLabelText('Delivery reference'), 'Used');
    await user.click(dialog.getByRole('button', { name: 'Record receipt' }));
    expect(await dialog.findByRole('alert')).toHaveTextContent('Reference already used.');
    expect(screenProps.done).not.toHaveBeenCalled();
    expect(dialog.getByLabelText('Quantity received')).toHaveValue(5);
    await user.clear(dialog.getByLabelText('Delivery reference'));
    await user.type(dialog.getByLabelText('Delivery reference'), 'Note 33');
    await user.click(dialog.getByRole('button', { name: 'Record receipt' }));
    await waitFor(() =>
      expect(screenProps.done).toHaveBeenCalledWith('Receipt recorded for PO-A0000001-AAAABBBB.')
    );
    expect(fetch).toHaveBeenLastCalledWith(
      '/api/inventory/purchase-orders/a0000001-0123-7000-8999-1010aaaabbbb/receive',
      expect.objectContaining({
        method: 'POST',
        body: JSON.stringify({ quantity: 5, receiptReference: 'Note 33' })
      })
    );
  });

  it('requires confirmation before cancelling only the outstanding balance', async () => {
    const user = userEvent.setup();
    const fetch = installFetchMock((url, init) =>
      init?.method ? jsonResponse(null, 204) : warehouse(url)
    );
    const screenProps = props();
    const { rerender } = render(<Purchasing {...screenProps} />);
    await user.click(await screen.findByRole('button', { name: 'PO-A0000001-AAAABBBB' }));
    await user.click(screen.getByRole('button', { name: 'Cancel outstanding balance' }));
    expect(screen.getByText(/Cancel the remaining 8 units/)).toBeVisible();
    expect(fetch.mock.calls.some(([, init]) => init?.method === 'POST')).toBe(false);
    await user.click(screen.getByRole('button', { name: 'Confirm cancellation' }));
    await waitFor(() =>
      expect(screenProps.done).toHaveBeenCalledWith('Outstanding balance cancelled.')
    );
    expect(fetch).toHaveBeenCalledWith(
      '/api/inventory/purchase-orders/a0000001-0123-7000-8999-1010aaaabbbb/cancel',
      expect.objectContaining({ method: 'POST' })
    );

    rerender(<Purchasing {...props({ can: () => false })} />);
    expect(screen.queryByRole('button', { name: 'Purchase order' })).not.toBeInTheDocument();
    await user.click(await screen.findByRole('button', { name: 'PO-A0000001-AAAABBBB' }));
    expect(screen.queryByRole('button', { name: 'Record receipt' })).not.toBeInTheDocument();
  });
});
