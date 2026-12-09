import { BACKGROUND, request } from './apiClient';
import { toPesewas } from './money';
import type { CartItem } from './types';

/**
 * The customer screen: the second monitor facing the customer.
 *
 * The till describes the sale in hand; the screen, a kiosk window that never
 * signs in, polls for it. Figures here are in cedis and cross the wire in
 * pesewas like every other amount.
 */
export type CustomerDisplayPhase = 'IDLE' | 'SALE' | 'PAYMENT' | 'DONE';

export interface CustomerDisplayLine {
  name: string;
  quantity: number;
  unit?: string;
  unitPrice: number;
  lineTotal: number;
}

export interface CustomerDisplayState {
  phase: CustomerDisplayPhase;
  shopName?: string;
  currencySymbol?: string;
  lines: CustomerDisplayLine[];
  subtotal?: number;
  discount?: number;
  tax?: number;
  total?: number;
  saving?: number;
  paid?: number;
  change?: number;
}

const MONEY_FIELDS = ['subtotal', 'discount', 'tax', 'total', 'saving', 'paid', 'change'] as const;

const toWire = (state: CustomerDisplayState) => {
  const wire: Record<string, unknown> = {
    phase: state.phase,
    shopName: state.shopName?.slice(0, 120),
    currencySymbol: state.currencySymbol,
    lines: state.lines.slice(-300).map((line) => ({
      name: line.name.slice(0, 200),
      quantity: Math.max(0, line.quantity),
      unit: line.unit?.slice(0, 40),
      unitPrice: Math.max(0, toPesewas(line.unitPrice)),
      lineTotal: Math.max(0, toPesewas(line.lineTotal)),
    })),
  };
  MONEY_FIELDS.forEach((field) => {
    const value = state[field];
    if (value !== undefined) wire[field] = Math.max(0, toPesewas(value));
  });
  return wire;
};

const fromWire = (wire: Record<string, unknown>): CustomerDisplayState => {
  const state = { ...(wire as unknown as CustomerDisplayState) };
  MONEY_FIELDS.forEach((field) => {
    const value = wire[field];
    if (typeof value === 'number') state[field] = value / 100;
  });
  state.lines = ((wire.lines as CustomerDisplayLine[]) ?? []).map((line) => ({
    ...line,
    unitPrice: (line.unitPrice ?? 0) / 100,
    lineTotal: (line.lineTotal ?? 0) / 100,
  }));
  return state;
};

/** The sale in hand as the customer may see it: no customer details, no cost. */
export function describeCart(
  cart: CartItem[],
  figures: Omit<CustomerDisplayState, 'lines' | 'phase'> & { phase?: CustomerDisplayPhase },
): CustomerDisplayState {
  return {
    phase: figures.phase ?? (cart.length ? 'SALE' : 'IDLE'),
    ...figures,
    lines: cart.map((item) => ({
      name: item.product.name,
      quantity: item.quantity,
      unit: item.selectedUnit,
      unitPrice: item.unitPrice,
      lineTotal: item.lineTotal,
    })),
  };
}

export const customerDisplayApi = {
  /**
   * Marked as background: the screen following the till must not count as
   * somebody at the till, or a sale left on screen would stop the idle lock.
   */
  show: (state: CustomerDisplayState) =>
    request<void>('/api/customer-display', {
      ...BACKGROUND,
      method: 'PUT',
      body: JSON.stringify(toWire(state)),
    }),

  /**
   * Without the session cookie, on purpose. In the kiosk window there is none;
   * opened beside the till in the same browser for a test, sending it would
   * make every poll look like the cashier touching the till.
   */
  read: async (after: number): Promise<{ version: number; state: CustomerDisplayState | null } | null> => {
    const response = await fetch(`/api/customer-display?after=${after}`, { credentials: 'omit', cache: 'no-store' });
    if (response.status === 204) return null;
    if (!response.ok) throw new Error(`Customer display unavailable (${response.status})`);
    const body = await response.json();
    return { version: body.version, state: body.state ? fromWire(body.state) : null };
  },
};
