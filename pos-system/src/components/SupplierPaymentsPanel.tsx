import React, { useEffect, useState } from 'react';
import { Plus } from 'lucide-react';
import type { Outlet, Supplier } from '../types';
import { suppliersApi, type SupplierPayment, type SupplierPaymentMethod } from '../suppliersApi';

/**
 * What is owed to one supplier, what has been paid, and the means to record a
 * payment or void one entered by mistake.
 *
 * Owed is never typed in: it is the goods received less the payments here, as
 * the server sums them. A payment is voided rather than edited, so the history
 * keeps the mistake beside its correction.
 */
interface SupplierPaymentsPanelProps {
  supplier: Supplier;
  outlets: Outlet[];
  /** The outlet the payment is booked to unless changed. */
  defaultOutletId: string;
  /** Recording and voiding need supplier.manage; reading does not. */
  canManage: boolean;
  formatMoney: (amount: number) => string;
  /** The supplier as the server now has it, totals included. */
  onChanged: (supplier: Supplier) => void;
}

const METHODS: Array<[SupplierPaymentMethod, string]> = [
  ['MOBILE_MONEY', 'Mobile Money'],
  ['BANK_TRANSFER', 'Bank transfer'],
  ['CASH', 'Cash'],
  ['CHEQUE', 'Cheque'],
];

const methodLabel = (method: SupplierPaymentMethod) =>
  METHODS.find(([value]) => value === method)?.[1] ?? method;

const today = () => {
  const now = new Date();
  return `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}-${String(now.getDate()).padStart(2, '0')}`;
};

const failureText = (error: unknown, fallback: string) =>
  error instanceof Error && error.message ? error.message : fallback;

export const SupplierPaymentsPanel: React.FC<SupplierPaymentsPanelProps> = ({
  supplier,
  outlets,
  defaultOutletId,
  canManage,
  formatMoney,
  onChanged,
}) => {
  const [payments, setPayments] = useState<SupplierPayment[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [formOpen, setFormOpen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [voiding, setVoiding] = useState<string | null>(null);
  const [voidReason, setVoidReason] = useState('');
  const [form, setForm] = useState({
    amount: '',
    paidOn: today(),
    method: 'MOBILE_MONEY' as SupplierPaymentMethod,
    reference: '',
    note: '',
    outletId: defaultOutletId,
  });

  const load = () => {
    setLoading(true);
    setError(null);
    return suppliersApi.payments(supplier.id)
      .then(setPayments)
      .catch(() => setError('Could not load payments to this supplier.'))
      .finally(() => setLoading(false));
  };

  useEffect(() => {
    void load();
    setFormOpen(false);
    setVoiding(null);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [supplier.id]);

  const refresh = async () => {
    await load();
    onChanged(await suppliersApi.get(supplier.id));
  };

  const record = async (event: React.FormEvent) => {
    event.preventDefault();
    const amount = Number(form.amount);
    if (!(amount > 0)) {
      setError('Enter the amount paid.');
      return;
    }
    setSaving(true);
    setError(null);
    try {
      await suppliersApi.recordPayment(supplier.id, { ...form, amount });
      setForm((current) => ({ ...current, amount: '', reference: '', note: '' }));
      setFormOpen(false);
      await refresh();
    } catch (failure) {
      setError(failureText(failure, 'The payment was not recorded.'));
    } finally {
      setSaving(false);
    }
  };

  const confirmVoid = async (payment: SupplierPayment) => {
    if (!voidReason.trim()) {
      setError('Say why the payment is being voided.');
      return;
    }
    setSaving(true);
    setError(null);
    try {
      await suppliersApi.voidPayment(supplier.id, payment.id, voidReason.trim());
      setVoiding(null);
      setVoidReason('');
      await refresh();
    } catch (failure) {
      setError(failureText(failure, 'The payment was not voided.'));
    } finally {
      setSaving(false);
    }
  };

  const owed = supplier.balance ?? supplier.totalSupplied;
  const outletName = (id?: string | null) => outlets.find((outlet) => outlet.id === id)?.name ?? 'Head office';

  return (
    <section className="rounded-xl border border-slate-200 overflow-hidden">
      <div className="px-4 py-3 bg-slate-50 border-b border-slate-200 flex items-center justify-between gap-3">
        <h3 className="text-sm font-black text-slate-900">Balance &amp; payments</h3>
        {canManage && !formOpen && (
          <button
            type="button"
            onClick={() => { setFormOpen(true); setError(null); }}
            className="inline-flex items-center gap-1.5 rounded-lg bg-accent-600 px-3 py-1.5 text-xs font-bold text-white hover:bg-accent-700"
          >
            <Plus className="w-3.5 h-3.5" /> Record payment
          </button>
        )}
      </div>

      <div className="grid grid-cols-3 divide-x divide-slate-100 border-b border-slate-100">
        {[
          ['Purchased', supplier.totalSupplied, 'text-slate-900'],
          ['Paid', supplier.totalPaid ?? 0, 'text-emerald-700'],
          [owed < 0 ? 'Paid ahead' : 'Owed', Math.abs(owed), owed > 0 ? 'text-rose-700' : 'text-slate-900'],
        ].map(([label, value, tone]) => (
          <div key={String(label)} className="p-3">
            <div className="text-[10px] font-black uppercase text-slate-400">{label}</div>
            <div className={`mt-1 text-sm font-black tabular-nums ${tone}`}>{formatMoney(Number(value))}</div>
          </div>
        ))}
      </div>

      {error && <div role="alert" className="px-4 py-2 text-xs font-semibold text-rose-700 bg-rose-50">{error}</div>}

      {formOpen && (
        <form onSubmit={record} className="p-4 space-y-3 border-b border-slate-100 bg-white">
          <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <label className="text-xs font-bold text-slate-700">
              Amount paid
              <input
                type="number" min="0.01" step="0.01" required autoFocus
                value={form.amount}
                onChange={(event) => setForm({ ...form, amount: event.target.value })}
                className="mt-1 w-full rounded-lg border border-slate-300 px-3 py-2 text-sm"
              />
            </label>
            <label className="text-xs font-bold text-slate-700">
              Date paid
              <input
                type="date" required max={today()}
                value={form.paidOn}
                onChange={(event) => setForm({ ...form, paidOn: event.target.value })}
                className="mt-1 w-full rounded-lg border border-slate-300 px-3 py-2 text-sm"
              />
            </label>
            <label className="text-xs font-bold text-slate-700">
              How
              <select
                value={form.method}
                onChange={(event) => setForm({ ...form, method: event.target.value as SupplierPaymentMethod })}
                className="mt-1 w-full rounded-lg border border-slate-300 bg-white px-3 py-2 text-sm"
              >
                {METHODS.map(([value, label]) => <option key={value} value={value}>{label}</option>)}
              </select>
            </label>
            <label className="text-xs font-bold text-slate-700">
              Paid by
              <select
                value={form.outletId}
                onChange={(event) => setForm({ ...form, outletId: event.target.value })}
                className="mt-1 w-full rounded-lg border border-slate-300 bg-white px-3 py-2 text-sm"
              >
                <option value="">Head office</option>
                {outlets.filter((outlet) => outlet.id !== 'all-outlets').map((outlet) => (
                  <option key={outlet.id} value={outlet.id}>{outlet.name}</option>
                ))}
              </select>
            </label>
            <label className="text-xs font-bold text-slate-700">
              Reference
              <input
                maxLength={80} placeholder="MoMo ID, cheque no."
                value={form.reference}
                onChange={(event) => setForm({ ...form, reference: event.target.value })}
                className="mt-1 w-full rounded-lg border border-slate-300 px-3 py-2 text-sm"
              />
            </label>
            <label className="text-xs font-bold text-slate-700">
              Note
              <input
                maxLength={500}
                value={form.note}
                onChange={(event) => setForm({ ...form, note: event.target.value })}
                className="mt-1 w-full rounded-lg border border-slate-300 px-3 py-2 text-sm"
              />
            </label>
          </div>
          <div className="flex justify-end gap-2">
            <button type="button" onClick={() => setFormOpen(false)} className="rounded-lg border border-slate-300 px-3 py-2 text-xs font-bold text-slate-600">
              Cancel
            </button>
            <button type="submit" disabled={saving} className="rounded-lg bg-accent-600 px-3 py-2 text-xs font-bold text-white disabled:opacity-50">
              {saving ? 'Saving…' : 'Save payment'}
            </button>
          </div>
        </form>
      )}

      {loading && <div className="p-4 text-sm text-slate-500">Loading payments…</div>}
      {!loading && payments.length === 0 && (
        <div className="p-4 text-sm text-slate-500">No payments recorded to this supplier.</div>
      )}
      {!loading && payments.map((payment) => (
        <div key={payment.id} className={`px-4 py-3 border-t border-slate-100 ${payment.voided ? 'opacity-60' : ''}`}>
          <div className="flex items-center justify-between gap-3">
            <span className={`font-bold text-slate-800 ${payment.voided ? 'line-through' : ''}`}>
              {methodLabel(payment.method)}{payment.reference ? ` · ${payment.reference}` : ''}
            </span>
            <span className={`font-black tabular-nums text-slate-900 ${payment.voided ? 'line-through' : ''}`}>
              {formatMoney(payment.amount)}
            </span>
          </div>
          <div className="mt-1 text-xs text-slate-500">
            {new Date(`${payment.paidOn}T00:00:00`).toLocaleDateString()} · {outletName(payment.outletId)} · recorded by {payment.recordedBy}
            {payment.note ? ` · ${payment.note}` : ''}
          </div>
          {payment.voided && (
            <div className="mt-1 text-xs font-semibold text-rose-700">
              Voided by {payment.voidedBy}: {payment.voidReason}
            </div>
          )}
          {canManage && !payment.voided && voiding !== payment.id && (
            <button
              type="button"
              onClick={() => { setVoiding(payment.id); setVoidReason(''); setError(null); }}
              className="mt-1 text-xs font-bold text-rose-700 hover:underline"
            >
              Void
            </button>
          )}
          {voiding === payment.id && (
            <div className="mt-2 flex flex-col sm:flex-row gap-2">
              <input
                autoFocus maxLength={500} placeholder="Why is it being voided?"
                value={voidReason}
                onChange={(event) => setVoidReason(event.target.value)}
                className="flex-1 rounded-lg border border-slate-300 px-3 py-1.5 text-xs"
              />
              <button type="button" disabled={saving} onClick={() => void confirmVoid(payment)} className="rounded-lg bg-red-600 hover:bg-red-700 px-3 py-1.5 text-xs font-bold text-white disabled:opacity-50">
                Void payment
              </button>
              <button type="button" onClick={() => setVoiding(null)} className="rounded-lg border border-slate-300 px-3 py-1.5 text-xs font-bold text-slate-600">
                Keep
              </button>
            </div>
          )}
        </div>
      ))}
    </section>
  );
};
