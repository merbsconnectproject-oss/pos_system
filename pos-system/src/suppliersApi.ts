import { request } from './apiClient';
import { fromPesewas, toPesewas } from './money';
import type { Supplier } from './types';

/**
 * Suppliers and deliveries — FR-SUP.
 *
 * The goods receipt is the only path that moves weighted average cost, so the
 * figures it returns are the server's and replace whatever the modal estimated.
 */
export interface SupplierWire {
  id: string;
  name: string;
  contactPerson?: string | null;
  phone?: string | null;
  email?: string | null;
  address?: string | null;
  paymentTerms?: string | null;
  notes?: string | null;
  categorySupplied?: string | null;
  outletId?: string | null;
  active: boolean;
  totalSupplied: number;
  totalPaid?: number;
  balance?: number;
  createdAt: string;
}

export type SupplierPaymentMethod = 'CASH' | 'MOBILE_MONEY' | 'BANK_TRANSFER' | 'CHEQUE';

/** Money paid to a supplier. Amounts here are in cedis; the wire carries pesewas. */
export interface SupplierPayment {
  id: string;
  supplierId: string;
  outletId?: string | null;
  paidOn: string;
  amount: number;
  method: SupplierPaymentMethod;
  reference?: string | null;
  note?: string | null;
  recordedBy: string;
  createdAt: string;
  voided: boolean;
  voidedBy?: string | null;
  voidedAt?: string | null;
  voidReason?: string | null;
}

type SupplierPaymentWire = Omit<SupplierPayment, 'amount'> & { amount: number };

const toPayment = (wire: SupplierPaymentWire): SupplierPayment => ({ ...wire, amount: fromPesewas(wire.amount) });

export interface SupplierPaymentDraft {
  amount: number;
  paidOn: string;
  method: SupplierPaymentMethod;
  reference?: string;
  note?: string;
  outletId?: string | null;
}

export const toSupplier = (wire: SupplierWire): Supplier => ({
  id: wire.id,
  name: wire.name,
  contactPerson: wire.contactPerson || '',
  phone: wire.phone || '',
  email: wire.email || undefined,
  // The server keeps terms as free text so a shop can agree its own; the app's
  // union is the four the form offers, and anything else shows as entered.
  paymentTerms: (wire.paymentTerms || 'Cash on Delivery') as Supplier['paymentTerms'],
  address: wire.address || '',
  totalSupplied: wire.totalSupplied,
  totalPaid: wire.totalPaid ?? 0,
  balance: wire.balance ?? wire.totalSupplied,
  outletId: wire.outletId || 'all-outlets',
  categorySupplied: wire.categorySupplied || undefined,
  active: wire.active,
});

const fromSupplier = (supplier: Partial<Supplier>) => ({
  name: supplier.name || '',
  contactPerson: supplier.contactPerson,
  phone: supplier.phone,
  email: supplier.email,
  address: supplier.address,
  paymentTerms: supplier.paymentTerms,
  categorySupplied: supplier.categorySupplied,
  // 'all-outlets' is the app's word for "every branch"; the server says null.
  outletId: supplier.outletId && supplier.outletId !== 'all-outlets' ? supplier.outletId : null,
});

export interface ReceiptLineDraft {
  productId: string;
  purchaseUnit: string;
  conversionFactor: number;
  quantity: number;
  unitCost: number;
}

export interface ReceiptResultLine {
  productId: string;
  productName: string;
  purchaseUnit: string;
  conversionFactor: number;
  quantity: number;
  quantityInBaseUnits: number;
  unitCost: number;
  lineTotal: number;
  resultingQuantity: number;
  resultingAverageCost: number;
}

export interface ReceiptResult {
  id: string;
  outletId?: string;
  supplierId?: string;
  supplierName: string;
  reference?: string | null;
  note?: string | null;
  confirmedAt?: string;
  total: number;
  reversesId?: string | null;
  reversed: boolean;
  lines: ReceiptResultLine[];
}

export const suppliersApi = {
  list: (includeInactive = false) =>
    request<SupplierWire[]>(`/api/suppliers?includeInactive=${includeInactive}`)
      .then((rows) => rows.map(toSupplier)),

  create: (supplier: Partial<Supplier>) =>
    request<SupplierWire>('/api/suppliers', { method: 'POST', body: JSON.stringify(fromSupplier(supplier)) })
      .then(toSupplier),

  update: (id: string, supplier: Partial<Supplier>) =>
    request<SupplierWire>(`/api/suppliers/${encodeURIComponent(id)}`, {
      method: 'PUT', body: JSON.stringify(fromSupplier(supplier)),
    }).then(toSupplier),

  /** BR-17: retired, not deleted — receipts reference the row. */
  setActive: (id: string, active: boolean) =>
    request<SupplierWire>(`/api/suppliers/${encodeURIComponent(id)}/active?value=${active}`, { method: 'POST' })
      .then(toSupplier),

  history: (id: string) => request<ReceiptResult[]>(`/api/suppliers/${encodeURIComponent(id)}/receipts`),

  get: (id: string) => request<SupplierWire>(`/api/suppliers/${encodeURIComponent(id)}`).then(toSupplier),

  payments: (id: string) =>
    request<SupplierPaymentWire[]>(`/api/suppliers/${encodeURIComponent(id)}/payments`)
      .then((rows) => rows.map(toPayment)),

  recordPayment: (id: string, draft: SupplierPaymentDraft) =>
    request<SupplierPaymentWire>(`/api/suppliers/${encodeURIComponent(id)}/payments`, {
      method: 'POST',
      body: JSON.stringify({
        amount: toPesewas(draft.amount),
        paidOn: draft.paidOn,
        method: draft.method,
        reference: draft.reference?.trim() || null,
        note: draft.note?.trim() || null,
        outletId: draft.outletId && draft.outletId !== 'all-outlets' ? draft.outletId : null,
      }),
    }).then(toPayment),

  voidPayment: (id: string, paymentId: string, reason: string) =>
    request<SupplierPaymentWire>(
      `/api/suppliers/${encodeURIComponent(id)}/payments/${encodeURIComponent(paymentId)}/void`,
      { method: 'POST', body: JSON.stringify({ reason }) },
    ).then(toPayment),
  productHistory: (productId: string) => request<ReceiptResult[]>(`/api/products/${encodeURIComponent(productId)}/purchase-history`),
};

export const goodsReceiptApi = {
  /** FR-SUP-04: writes the movements and recalculates weighted average cost. */
  /**
   * @param purchaseOrderId the order being delivered against, when there is one
   *   (FR-SUP-08). Omitted for the van that simply turns up, which is most of them.
   */
  receive: (
    outletId: string,
    /** Optional: null for stock bought from nobody on file. */
    supplierId: string | null,
    reference: string,
    lines: ReceiptLineDraft[],
    purchaseOrderId?: string | null,
  ) =>
    request<ReceiptResult>('/api/goods-receipts', {
      method: 'POST',
      body: JSON.stringify({
        outletId,
        supplierId,
        reference,
        lines,
        purchaseOrderId: purchaseOrderId ?? null,
      }),
    }),

  /** FR-SUP-06. */
  reverse: (id: string) =>
    request<ReceiptResult>(`/api/goods-receipts/${encodeURIComponent(id)}/reverse`, { method: 'POST' }),

  atOutlet: (outletId: string) =>
    request<ReceiptResult[]>(`/api/goods-receipts?outletId=${encodeURIComponent(outletId)}`),
};
