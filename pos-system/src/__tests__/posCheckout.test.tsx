// @vitest-environment jsdom
/**
 * The till itself, rendered and driven, rather than the rules it calls.
 *
 * Every test before these exercised functions; none mounted a screen. That is
 * how a hook placed after the till's early return reached a shop and crashed
 * the POS on opening, and how Enter on the payment step stopped finishing a
 * sale without anything failing.
 */
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ComponentProps } from 'react';

vi.mock('../receiptsApi', () => ({
  receiptsApi: {
    forSale: vi.fn(async () => ({ receiptNumber: 'T01-000001', width: '80mm', escPos: '' })),
    reprint: vi.fn(async () => ({ receiptNumber: 'T01-000001', width: '80mm', escPos: '' })),
  },
}));
vi.mock('../printService', () => ({ printReceipt: vi.fn(async () => ({ ok: true })) }));
vi.mock('../heldSalesApi', () => ({
  heldSalesApi: { list: vi.fn(async () => []), hold: vi.fn(), resume: vi.fn(), discard: vi.fn() },
}));
vi.mock('../catalogueApi', () => ({
  catalogueApi: new Proxy({}, { get: () => vi.fn(async () => []) }),
}));
vi.mock('../productsApi', () => ({
  pricingApi: new Proxy({}, { get: () => vi.fn(async () => []) }),
}));

import { PosModal } from '../components/PosModal';
import { receiptsApi } from '../receiptsApi';
import { createPermissionSet, PERMISSION_CODES } from '../permissions';
import type { CompletedSale, Outlet, Product } from '../types';

const outlet = {
  id: 'outlet-1',
  name: 'Test Shop',
  code: 'TST',
} as unknown as Outlet;

const product = {
  id: 'product-1',
  name: 'Socket Outlet 13A',
  sku: 'SOC-13A',
  category: 'Sockets',
  brand: 'Test',
  barcodes: [],
  baseUnit: 'pc',
  sellingUnits: [{ name: 'pc', conversionFactor: 1, price: 25 }],
  retailPrice: 25,
  tradePrice: 20,
  floorPrice: 15,
  costPrice: { 'outlet-1': 10 },
  stock: { 'outlet-1': 50 },
  minStockAlert: { 'outlet-1': 0 },
  imageUrl: '',
  active: true,
} as unknown as Product;

type Props = ComponentProps<typeof PosModal>;

const props = (overrides: Partial<Props> = {}): Props => ({
  isOpen: true,
  onClose: vi.fn(),
  products: [product],
  currentOutlet: outlet,
  customers: [],
  shiftInfo: {
    id: 'shift-1',
    outletId: 'outlet-1',
    terminalId: 'T01',
    cashier: 'Ama',
    isOpen: true,
    openedAt: new Date().toISOString(),
    openingFloat: 100,
    expectedCash: 100,
  } as Props['shiftInfo'],
  onOpenShift: vi.fn(),
  onAddCustomer: vi.fn(),
  onSaleCompleted: vi.fn(async (sale: CompletedSale) => ({ ...sale, id: 'sale-1', receiptNumber: 'T01-000001' })),
  permissions: createPermissionSet(PERMISSION_CODES),
  discountCeilingPercent: 10,
  currencyCode: 'GHS',
  currencySymbol: 'GH₵',
  taxRatePercent: 0,
  receiptBranding: {},
  currentUserName: 'Ama',
  autoPrintReceipt: true,
  receiptPrintMinimum: 0,
  receiptPrinterWidth: '80mm',
  ...overrides,
});

/** Rings up one socket and opens the payment step with the cash in. */
const ringUpAndPay = async (cash: string) => {
  fireEvent.click((await screen.findAllByText('Socket Outlet 13A'))[0]);
  const pay = screen.getByText('Pay (F2)').closest('button')!;
  await waitFor(() => expect((pay as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(pay);
  const field = await waitFor(() => {
    const input = document.querySelector<HTMLInputElement>('input[placeholder^="e.g."]');
    if (!input) throw new Error('no cash field yet');
    return input;
  });
  fireEvent.change(field, { target: { value: cash } });
};

beforeEach(() => {
  vi.clearAllMocks();
  // jsdom has neither; the till measures itself and scrolls its cart.
  window.HTMLElement.prototype.scrollIntoView = vi.fn();
  globalThis.ResizeObserver ??= class { observe() {} unobserve() {} disconnect() {} } as never;
});

afterEach(cleanup);

describe('the till', () => {
  it('opens after being closed without a hooks error', () => {
    const { rerender } = render(<PosModal {...props({ isOpen: false })} />);
    expect(() => rerender(<PosModal {...props({ isOpen: true })} />)).not.toThrow();
    expect(screen.getByText('Pay (F2)')).toBeTruthy();
  });

  it('finishes the sale on Enter, and prints when the bill is over the minimum', async () => {
    const onSaleCompleted = vi.fn(async (sale: CompletedSale) => ({ ...sale, id: 'sale-1' }));
    render(<PosModal {...props({ onSaleCompleted, receiptPrintMinimum: 10 })} />);
    await ringUpAndPay('30');

    await act(async () => {
      fireEvent.keyDown(window, { key: 'Enter' });
    });

    await waitFor(() => expect(onSaleCompleted).toHaveBeenCalledTimes(1));
    await waitFor(() => expect(receiptsApi.forSale).toHaveBeenCalledWith('sale-1', '80mm'));
  });

  it('keeps the receipt but saves the paper below the minimum', async () => {
    const onSaleCompleted = vi.fn(async (sale: CompletedSale) => ({ ...sale, id: 'sale-2' }));
    render(<PosModal {...props({ onSaleCompleted, receiptPrintMinimum: 100 })} />);
    await ringUpAndPay('30');

    await act(async () => {
      fireEvent.keyDown(window, { key: 'Enter' });
    });

    await waitFor(() => expect(onSaleCompleted).toHaveBeenCalledTimes(1));
    expect(await screen.findByText(/Receipt saved, not printed/)).toBeTruthy();
    expect(receiptsApi.forSale).not.toHaveBeenCalled();
  });

  it('lets the cashier print a small sale anyway', async () => {
    const onSaleCompleted = vi.fn(async (sale: CompletedSale) => ({ ...sale, id: 'sale-3' }));
    render(<PosModal {...props({ onSaleCompleted, receiptPrintMinimum: 100 })} />);
    await ringUpAndPay('30');

    fireEvent.click(screen.getByText('Complete & Print'));

    await waitFor(() => expect(receiptsApi.forSale).toHaveBeenCalledWith('sale-3', '80mm'));
  });

  it('refuses short cash in plain view instead of doing nothing', async () => {
    const onSaleCompleted = vi.fn();
    render(<PosModal {...props({ onSaleCompleted })} />);
    await ringUpAndPay('5');

    await act(async () => {
      fireEvent.keyDown(window, { key: 'Enter' });
    });

    expect(onSaleCompleted).not.toHaveBeenCalled();
    // Inside the payment panel, where the cashier is looking — not only behind it.
    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain('Cash is short');
  });
});
