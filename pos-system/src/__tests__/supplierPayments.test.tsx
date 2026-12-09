// @vitest-environment jsdom
/** Recording what was paid to a supplier, from the drawer the owner uses. */
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';

vi.mock('../suppliersApi', () => ({
  suppliersApi: {
    payments: vi.fn(async () => []),
    recordPayment: vi.fn(async () => ({})),
    voidPayment: vi.fn(async () => ({})),
    get: vi.fn(async () => ({
      id: 'sup-1', name: 'Focus Group', contactPerson: '', phone: '', address: '',
      paymentTerms: 'Net 30', totalSupplied: 1350, totalPaid: 500, balance: 850,
    })),
  },
}));

import { SupplierPaymentsPanel } from '../components/SupplierPaymentsPanel';
import { suppliersApi } from '../suppliersApi';
import type { Supplier } from '../types';

const supplier = {
  id: 'sup-1', name: 'Focus Group', contactPerson: '', phone: '', address: '',
  paymentTerms: 'Net 30', totalSupplied: 1350, totalPaid: 0, balance: 1350,
} as Supplier;

const money = (amount: number) => `GH₵ ${amount.toFixed(2)}`;

afterEach(cleanup);

describe('supplier payments', () => {
  it('shows what is owed, and a cashier gets no button to change it', async () => {
    render(<SupplierPaymentsPanel supplier={supplier} outlets={[]} defaultOutletId="" canManage={false}
      formatMoney={money} onChanged={vi.fn()} />);
    expect(screen.getByText('Owed')).toBeTruthy();
    expect(screen.getAllByText('GH₵ 1350.00').length).toBe(2);
    expect(await screen.findByText('No payments recorded to this supplier.')).toBeTruthy();
    expect(screen.queryByText('Record payment')).toBeNull();
  });

  it('records a payment in cedis and hands back the new balance', async () => {
    const onChanged = vi.fn();
    render(<SupplierPaymentsPanel supplier={supplier} outlets={[]} defaultOutletId="" canManage
      formatMoney={money} onChanged={onChanged} />);

    fireEvent.click(screen.getByText('Record payment'));
    fireEvent.change(document.querySelector('input[type="number"]')!, { target: { value: '500' } });
    fireEvent.click(screen.getByText('Save payment'));

    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(expect.objectContaining({ balance: 850 })));
    expect(suppliersApi.recordPayment).toHaveBeenCalledWith('sup-1',
      expect.objectContaining({ amount: 500, method: 'MOBILE_MONEY' }));
  });
});
