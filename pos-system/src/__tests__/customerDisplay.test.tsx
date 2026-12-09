// @vitest-environment jsdom
/**
 * The customer screen, rendered: what the person at the counter reads while the
 * cashier rings them up, and that it never sends the cashier's session.
 */
import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { CustomerDisplay } from '../components/CustomerDisplay';
import { describeCart } from '../customerDisplayApi';
import type { CartItem } from '../types';

const wire = (state: Record<string, unknown>) => ({
  ok: true,
  status: 200,
  json: async () => ({ version: 1, state }),
});

let fetchMock: ReturnType<typeof vi.fn>;

beforeEach(() => {
  fetchMock = vi.fn();
  globalThis.fetch = fetchMock as never;
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

describe('the customer screen', () => {
  it('shows the lines, the total, the saving and the change', async () => {
    fetchMock.mockResolvedValue(wire({
      phase: 'PAYMENT', shopName: 'Inco Hardware', currencySymbol: 'GH₵',
      lines: [{ name: 'Socket Outlet 13A', quantity: 2, unit: 'pc', unitPrice: 2500, lineTotal: 5000 }],
      total: 5000, saving: 750, paid: 10000, change: 5000,
    }));
    render(<CustomerDisplay />);

    expect(await screen.findByText('Socket Outlet 13A')).toBeTruthy();
    expect(screen.getByText('Inco Hardware')).toBeTruthy();
    expect(screen.getByText(/You saved GH₵ 7\.50/)).toBeTruthy();
    expect(screen.getByText('Your change')).toBeTruthy();
    expect(screen.getAllByText('GH₵ 50.00').length).toBeGreaterThan(0);
  });

  it('holds an empty placeholder between customers', async () => {
    fetchMock.mockResolvedValue(wire({ phase: 'IDLE', shopName: 'Inco Hardware', lines: [] }));
    render(<CustomerDisplay />);

    expect(await screen.findByText('Your items will appear here')).toBeTruthy();
    expect(screen.getByText('Inco Hardware')).toBeTruthy();
    expect(screen.getByText('0 items')).toBeTruthy();
  });

  it('polls without the cashier\'s session cookie', async () => {
    fetchMock.mockResolvedValue(wire({ phase: 'IDLE', lines: [] }));
    render(<CustomerDisplay />);

    await screen.findByText('Your items will appear here');
    expect(fetchMock.mock.calls[0][1]).toMatchObject({ credentials: 'omit' });
  });

  it('describes a cart without the customer or the cost', () => {
    const item = {
      product: { id: 'p1', name: 'Cable 2.5mm' },
      quantity: 3, selectedUnit: 'm', conversionFactor: 1,
      unitPrice: 12, frozenCostPrice: 8, discount: 0, lineTotal: 36,
    } as unknown as CartItem;
    const state = describeCart([item], { total: 36 });

    expect(state.phase).toBe('SALE');
    expect(state.lines).toEqual([{ name: 'Cable 2.5mm', quantity: 3, unit: 'm', unitPrice: 12, lineTotal: 36 }]);
    expect(JSON.stringify(state)).not.toContain('8');
  });
});
