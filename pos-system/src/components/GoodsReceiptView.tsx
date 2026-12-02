import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Check, ClipboardCheck, Package, Plus, ScanLine, Search, Trash2, Undo2 } from 'lucide-react';
import { Outlet, Product, Supplier } from '../types';
import { formatMoney, formatQuantity, roundMoney, roundQuantity, sumMoney } from '../money';
import { findByBarcodeOrSku, matchesSearch } from '../catalogue';
import { costPerBaseUnit, weightedAverageCost } from '../stockCosting';
import { InfoHint } from './InfoHint';
import type { PurchaseOrder } from '../purchaseOrdersApi';
import { carriedAt } from '../productStores';

/**
 * E-04 / E-05 — Receive stock.
 *
 * A goods receipt is a document with lines (FR-SUP-03), not one product at a time.
 * The catalogue sits beside the lines: click a product (or scan it) and it joins
 * the delivery with its last cost filled in, so a delivery of thirty items is
 * thirty clicks and the figures, not thirty searches. Confirming writes a stock
 * movement per line and recalculates the weighted average cost per outlet (BR-4,
 * FR-SUP-04), after a check that shows the resulting stock and costs (FR-SUP-05).
 */

interface ReceiptLine {
  id: string;
  productId: string;
  /** The unit goods arrive in; converted to base units on receipt (FR-UOM-05). */
  unitName: string;
  conversionFactor: number;
  quantity: number;
  unitCost: number;
}

export interface ReceiptCommitLine {
  productId: string;
  purchaseUnit: string;
  conversionFactor: number;
  quantity: number;
  unitCost: number;
}

interface GoodsReceiptViewProps {
  products: Product[];
  suppliers: Supplier[];
  currentOutlet: Outlet;
  cashierName: string;
  /**
   * FR-SUP-02/03: posts the delivery. The supplier is optional — null for stock
   * bought from nobody on file. Resolves once the server has recorded it; the
   * screen only says "posted" after that.
   */
  onCommitReceipt: (
    lines: ReceiptCommitLine[],
    reference: string,
    supplierId: string | null,
    purchaseOrderId?: string | null,
  ) => Promise<void>;

  /**
   * An order this delivery is against — FR-SUP-08.
   *
   * <p>When set, the lines start as what is still outstanding on that order, in
   * the units it was written in. They remain editable, because the point of the
   * screen is to record what actually turned up: the order is the expectation,
   * not the evidence.
   */
  againstOrder?: PurchaseOrder | null;
  onClearOrder?: () => void;

  /** A product to start the delivery with, from a "Receive" button elsewhere. */
  startWith?: string | null;
  onStarted?: () => void;
}

/** Rendering every row of a large catalogue makes typing lag; a search narrows it. */
const LIST_LIMIT = 150;

const lineId = () => `line-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;

export const GoodsReceiptView: React.FC<GoodsReceiptViewProps> = ({
  products,
  suppliers,
  currentOutlet,
  onCommitReceipt,
  againstOrder,
  onClearOrder,
  startWith,
  onStarted,
}) => {
  const [supplierId, setSupplierId] = useState('');
  const [reference, setReference] = useState('');
  const [receivedAt, setReceivedAt] = useState(() => new Date().toISOString().slice(0, 10));
  const [lines, setLines] = useState<ReceiptLine[]>([]);
  const [search, setSearch] = useState('');
  const [lowOnly, setLowOnly] = useState(false);
  const [confirming, setConfirming] = useState(false);
  const [posting, setPosting] = useState(false);
  const [postError, setPostError] = useState<string | null>(null);
  const [posted, setPosted] = useState<string | null>(null);
  const [scanNote, setScanNote] = useState<string | null>(null);

  const quantityInputs = useRef(new Map<string, HTMLInputElement>());
  const [focusLine, setFocusLine] = useState<string | null>(null);

  const outletKey = currentOutlet.id;
  const productById = useMemo(() => new Map(products.map((p) => [p.id, p])), [products]);

  const stockedProducts = useMemo(
    () => products
      .filter((p) => p.active && carriedAt(p, outletKey))
      .sort((a, b) => a.name.localeCompare(b.name)),
    [products, outletKey],
  );

  const storeSuppliers = useMemo(
    () => suppliers.filter((s) => s.active !== false
      && (!s.outletId || s.outletId === 'all-outlets' || s.outletId === outletKey)),
    [suppliers, outletKey],
  );

  const isLow = (product: Product) =>
    (product.stock[outletKey] || 0) <= (product.minStockAlert?.[outletKey] ?? 0);

  const filtered = useMemo(() => {
    const query = search.trim();
    return stockedProducts.filter((product) =>
      (!query || matchesSearch(product, query)) && (!lowOnly || isLow(product)));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [stockedProducts, search, lowOnly, outletKey]);

  const quantityOnLines = useMemo(() => {
    const totals = new Map<string, number>();
    lines.forEach((line) => totals.set(line.productId, (totals.get(line.productId) || 0) + line.quantity));
    return totals;
  }, [lines]);

  /** The purchase unit a product usually arrives in: its biggest pack, else the base unit. */
  const defaultUnit = (product: Product) => {
    const packs = (product.sellingUnits || []).filter((unit) => unit.conversionFactor > 1);
    const unit = packs.sort((a, b) => b.conversionFactor - a.conversionFactor)[0];
    return unit
      ? { name: unit.name, conversionFactor: unit.conversionFactor }
      : { name: product.baseUnit, conversionFactor: 1 };
  };

  /** Adds the product, or jumps to its line when it is already on the delivery. */
  const addProduct = (product: Product, unit = defaultUnit(product)) => {
    const existing = lines.find((line) => line.productId === product.id && line.unitName === unit.name);
    if (existing) {
      setFocusLine(existing.id);
      return;
    }
    const id = lineId();
    setLines((prev) => [...prev, {
      id,
      productId: product.id,
      unitName: unit.name,
      conversionFactor: unit.conversionFactor,
      quantity: 0,
      // The last average cost, per purchase unit, as a starting point to correct.
      unitCost: roundMoney((product.costPrice[outletKey] || 0) * unit.conversionFactor),
    }]);
    setFocusLine(id);
  };

  // Put the cursor in the quantity of the line just added or picked again.
  useEffect(() => {
    if (!focusLine) return;
    const input = quantityInputs.current.get(focusLine);
    if (input) {
      input.focus();
      input.select();
      input.scrollIntoView({ block: 'nearest' });
    }
    setFocusLine(null);
  }, [focusLine, lines]);

  // From a "Receive" button on a product row: start with that product.
  useEffect(() => {
    if (!startWith) return;
    const product = productById.get(startWith);
    if (product) addProduct(product);
    onStarted?.();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [startWith]);

  // Arriving from a purchase order: start with what is still outstanding, in the
  // units the order was written in, and pin the supplier to the one it was raised
  // with. The figures stay editable — the screen records what turned up, and what
  // turned up is not always what was promised.
  useEffect(() => {
    if (!againstOrder) return;

    setSupplierId(againstOrder.supplierId);

    const outstanding = againstOrder.lines.filter((line) => line.outstandingQuantity > 0);
    const source = outstanding.length > 0 ? outstanding : againstOrder.lines;

    setLines(
      source.map((line, index) => ({
        id: `po-${againstOrder.id}-${index}`,
        productId: line.productId,
        unitName: line.purchaseUnit,
        conversionFactor: line.conversionFactor,
        quantity: line.outstandingQuantity > 0 ? line.outstandingQuantity : 0,
        unitCost: line.unitCost,
      })),
    );
  }, [againstOrder]);

  const updateLine = (id: string, changes: Partial<ReceiptLine>) =>
    setLines((prev) => prev.map((line) => (line.id === id ? { ...line, ...changes } : line)));
  const removeLine = (id: string) => setLines((prev) => prev.filter((line) => line.id !== id));

  const completeLines = lines.filter((line) => line.productId && line.quantity > 0);
  const waitingForQuantity = lines.length - completeLines.length;
  const withoutCost = completeLines.filter((line) => line.unitCost <= 0).length;
  const runningTotal = sumMoney(completeLines.map((line) => roundMoney(line.quantity * line.unitCost)));

  /** BR-4: new_avg = ((on_hand × current_avg) + (received × unit_cost)) ÷ (on_hand + received) */
  const preview = completeLines.map((line) => {
    const product = productById.get(line.productId)!;
    const quantityBase = roundQuantity(line.quantity * line.conversionFactor);
    const onHand = product.stock[outletKey] || 0;
    const currentAvg = product.costPrice[outletKey] || 0;
    // The cost is per purchase unit, so convert it to a per-base-unit cost first.
    const costPerBase = costPerBaseUnit(line.unitCost, line.conversionFactor);
    const newAvg = weightedAverageCost(onHand, currentAvg, quantityBase, costPerBase);
    return { line, product, quantityBase, onHand, currentAvg, newAvg, resultingStock: roundQuantity(onHand + quantityBase) };
  });

  /** Scanner or Enter: an exact barcode or SKU adds at once; otherwise the only match does. */
  const handleSearchEnter = () => {
    const query = search.trim();
    if (!query) return;
    const exact = findByBarcodeOrSku(stockedProducts, query);
    if (exact) {
      // The scanned code names a unit — a box's barcode receives boxes.
      const unit = exact.sellingUnit
        ? { name: exact.sellingUnit.name, conversionFactor: exact.sellingUnit.conversionFactor }
        : exact.unitName === exact.product.baseUnit
          ? { name: exact.product.baseUnit, conversionFactor: 1 }
          : undefined;
      addProduct(exact.product, unit);
      setSearch('');
      setScanNote(null);
      return;
    }
    if (filtered.length === 1) {
      addProduct(filtered[0]);
      setSearch('');
      setScanNote(null);
      return;
    }
    setScanNote(filtered.length === 0
      ? `Nothing in ${currentOutlet.name}'s catalogue matches "${query}".`
      : `${filtered.length} products match — click the one you mean.`);
  };

  const commit = async () => {
    const ref = reference.trim() || `GRN-${Date.now().toString().slice(-6)}`;
    setPosting(true);
    setPostError(null);
    try {
      await onCommitReceipt(
        preview.map((row) => ({
          productId: row.product.id,
          purchaseUnit: row.line.unitName || row.product.baseUnit,
          conversionFactor: row.line.conversionFactor,
          quantity: row.line.quantity,
          unitCost: row.line.unitCost,
        })),
        ref,
        supplierId || null,
        againstOrder?.id ?? null,
      );
      setPosted(ref);
      setConfirming(false);
    } catch (failure) {
      setPostError(failure instanceof Error ? failure.message : 'The receipt could not be posted. Nothing was changed.');
    } finally {
      setPosting(false);
    }
  };

  const reset = () => {
    setLines([]);
    setReference('');
    setPosted(null);
    setPostError(null);
  };

  // E-06: done.
  if (posted) {
    return (
      <div className="mx-auto max-w-2xl p-6">
        <div className="rounded-xl border border-emerald-200 bg-emerald-50 p-8 text-center">
          <ClipboardCheck className="mx-auto h-10 w-10 text-emerald-600" />
          <h1 className="mt-4 text-xl font-black text-emerald-900">Goods receipt posted</h1>
          <p className="mt-2 text-sm text-emerald-800">
            Reference <span className="font-mono font-bold">{posted}</span> — stock and weighted average cost
            updated at {currentOutlet.name}.
          </p>
          <p className="mt-1 text-xs text-emerald-700">
            A confirmed receipt cannot be edited; it is reversed by a correcting document (FR-SUP-06).
          </p>
          <button
            onClick={reset}
            className="mt-6 inline-flex items-center gap-2 rounded-lg bg-emerald-700 px-4 py-2.5 text-xs font-bold text-white cursor-pointer"
          >
            <Plus className="h-4 w-4" /> Receive more stock
          </button>
        </div>
      </div>
    );
  }

  return (
    <div className="mx-auto max-w-[1400px] space-y-5 p-4 md:p-6 animate-fade-in">
      <header className="flex flex-col gap-3 border-b border-slate-200 pb-5 lg:flex-row lg:items-end lg:justify-between">
        <div>
          <p className="text-micro-caps text-accent-700">Inventory</p>
          <div className="mt-1 flex items-center gap-2">
            <h1 className="text-2xl font-black text-slate-900">Receive stock</h1>
            <InfoHint text="Click products in the catalogue (or scan them) to add them, then enter quantity and cost. Confirming writes a movement per line and recalculates weighted average cost." />
          </div>
          <p className="mt-1 text-xs text-slate-500">Receiving into {currentOutlet.name}</p>
        </div>
        <div className="text-right">
          <p className="text-[10px] font-black uppercase tracking-wider text-slate-400">Running total</p>
          <p className="text-2xl font-black text-slate-900">{formatMoney(runningTotal)}</p>
        </div>
      </header>

      {againstOrder && (
        <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-accent-200 bg-accent-50/60 p-4">
          <div className="text-xs text-slate-700">
            <p className="font-black text-slate-900">
              Delivering against {againstOrder.number}
            </p>
            <p className="mt-0.5">
              {againstOrder.supplierName ?? 'the supplier'} ·{' '}
              {againstOrder.lines.filter((line) => line.outstandingQuantity > 0).length} line(s)
              still outstanding. Change any quantity that did not arrive in full.
            </p>
          </div>
          {onClearOrder && (
            <button
              onClick={onClearOrder}
              className="rounded-lg border border-slate-300 bg-white px-3 py-2 text-xs font-bold text-slate-700 hover:bg-slate-50 cursor-pointer"
            >
              Receive without an order
            </button>
          )}
        </div>
      )}

      <section className="grid grid-cols-1 gap-4 rounded-xl border border-slate-200 bg-white p-5 md:grid-cols-3">
        <label className="text-xs font-bold text-slate-700">
          Supplier <span className="font-normal text-slate-400">(optional)</span>
          <select
            value={supplierId}
            disabled={Boolean(againstOrder)}
            onChange={(event) => setSupplierId(event.target.value)}
            className="mt-1 w-full rounded-lg border border-slate-300 bg-white px-3 py-2.5 text-sm font-bold text-slate-900 disabled:bg-slate-100"
          >
            <option value="">No supplier</option>
            {storeSuppliers.map((supplier) => (
              <option key={supplier.id} value={supplier.id}>
                {supplier.name}
              </option>
            ))}
          </select>
        </label>
        <label className="text-xs font-bold text-slate-700">
          Supplier reference <span className="font-normal text-slate-400">(optional)</span>
          <input
            value={reference}
            onChange={(event) => setReference(event.target.value)}
            placeholder="Invoice or waybill number"
            className="mt-1 w-full rounded-lg border border-slate-300 px-3 py-2.5 text-sm"
          />
        </label>
        <label className="text-xs font-bold text-slate-700">
          Received on
          <input
            type="date"
            value={receivedAt}
            onChange={(event) => setReceivedAt(event.target.value)}
            className="mt-1 w-full rounded-lg border border-slate-300 px-3 py-2.5 text-sm"
          />
        </label>
      </section>

      <div className="grid grid-cols-1 gap-5 lg:grid-cols-12 lg:items-start">
        {/* Catalogue: click or scan to add */}
        <section className="flex flex-col rounded-xl border border-slate-200 bg-white lg:col-span-5 lg:sticky lg:top-4 lg:max-h-[calc(100dvh-8rem)]">
          <div className="space-y-2 border-b border-slate-100 p-4 shrink-0">
            <div className="flex items-center justify-between gap-2">
              <h2 className="text-sm font-black text-slate-900">Catalogue</h2>
              <label className="flex items-center gap-1.5 text-[11px] font-bold text-slate-600 cursor-pointer">
                <input type="checkbox" checked={lowOnly} onChange={(event) => setLowOnly(event.target.checked)} />
                Low stock only
              </label>
            </div>
            <div className="relative">
              <Search className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-slate-400" />
              <input
                autoFocus
                value={search}
                onChange={(event) => { setSearch(event.target.value); setScanNote(null); }}
                onKeyDown={(event) => {
                  if (event.key === 'Enter') {
                    event.preventDefault();
                    handleSearchEnter();
                  }
                }}
                placeholder="Search or scan name, SKU, barcode"
                className="w-full rounded-lg border border-slate-300 py-2.5 pl-9 pr-9 text-sm"
              />
              <ScanLine className="pointer-events-none absolute right-3 top-1/2 h-4 w-4 -translate-y-1/2 text-slate-400" />
            </div>
            {scanNote && <p className="text-[11px] font-semibold text-amber-700">{scanNote}</p>}
            <p className="text-[11px] text-slate-500">
              {filtered.length.toLocaleString()} product{filtered.length === 1 ? '' : 's'}
              {filtered.length > LIST_LIMIT ? ` · showing the first ${LIST_LIMIT}, search to narrow` : ''}
            </p>
          </div>

          <ul className="min-h-0 flex-1 divide-y divide-slate-100 overflow-y-auto max-h-[50vh] lg:max-h-none">
            {filtered.slice(0, LIST_LIMIT).map((product) => {
              const onLines = quantityOnLines.get(product.id);
              const added = onLines !== undefined;
              return (
                <li key={product.id}>
                  <button
                    type="button"
                    onClick={() => addProduct(product)}
                    className={`flex w-full items-center gap-3 px-4 py-2.5 text-left transition-colors cursor-pointer ${
                      added ? 'bg-emerald-50/60 hover:bg-emerald-50' : 'hover:bg-slate-50'
                    }`}
                  >
                    <div className="min-w-0 flex-1">
                      <p className="truncate text-sm font-bold text-slate-900">{product.name}</p>
                      <p className="truncate font-mono text-[10px] text-slate-500">
                        {product.sku} · on hand {formatQuantity(product.stock[outletKey] || 0)} {product.baseUnit}
                        {(product.costPrice[outletKey] || 0) > 0 && ` · last cost ${formatMoney(product.costPrice[outletKey] || 0)}`}
                      </p>
                    </div>
                    {added ? (
                      <span className="inline-flex shrink-0 items-center gap-1 rounded-md bg-emerald-100 px-2 py-1 text-[11px] font-bold text-emerald-800">
                        <Check className="h-3.5 w-3.5" /> {onLines ? formatQuantity(onLines) : 'Added'}
                      </span>
                    ) : (
                      <span className="inline-flex shrink-0 items-center gap-1 rounded-md border border-slate-300 px-2 py-1 text-[11px] font-bold text-slate-700">
                        <Plus className="h-3.5 w-3.5" /> Add
                      </span>
                    )}
                  </button>
                </li>
              );
            })}
            {filtered.length === 0 && (
              <li className="p-6 text-center text-xs text-slate-500">
                {stockedProducts.length === 0
                  ? `No active products are sold at ${currentOutlet.name} yet.`
                  : 'No products match.'}
              </li>
            )}
          </ul>
        </section>

        {/* The delivery */}
        <section className="flex flex-col rounded-xl border border-slate-200 bg-white lg:col-span-7">
          <div className="flex items-center justify-between border-b border-slate-100 p-4">
            <h2 className="text-sm font-black text-slate-900">
              Items received{lines.length > 0 ? ` (${lines.length})` : ''}
            </h2>
            {lines.length > 0 && (
              <button
                type="button"
                onClick={() => setLines([])}
                className="text-xs font-bold text-slate-500 hover:text-rose-700 cursor-pointer"
              >
                Clear all
              </button>
            )}
          </div>

          {lines.length === 0 ? (
            <div className="p-10 text-center">
              <Package className="mx-auto h-8 w-8 text-slate-300" />
              <p className="mt-3 text-sm font-bold text-slate-700">No items yet</p>
              <p className="mt-1 text-xs text-slate-500">
                Click products in the catalogue, or scan them, to add them here.
              </p>
            </div>
          ) : (
            <div className="divide-y divide-slate-100">
              {lines.map((line) => {
                const product = productById.get(line.productId);
                if (!product) return null;
                const units = [
                  { name: product.baseUnit, conversionFactor: 1 },
                  ...(product.sellingUnits || [])
                    .filter((unit) => unit.name !== product.baseUnit)
                    .map((unit) => ({ name: unit.name, conversionFactor: unit.conversionFactor })),
                ];
                if (!units.some((unit) => unit.name === line.unitName)) {
                  units.push({ name: line.unitName, conversionFactor: line.conversionFactor });
                }
                const missingQuantity = line.quantity <= 0;
                const missingCost = line.unitCost <= 0;
                return (
                  <div key={line.id} data-line className="grid grid-cols-12 items-end gap-2 p-3 sm:gap-3 sm:p-4">
                    <div className="col-span-12 min-w-0 sm:col-span-3 sm:self-center">
                      <p className="truncate text-sm font-bold text-slate-900">{product.name}</p>
                      <p className="truncate font-mono text-[10px] text-slate-500">
                        {product.sku} · on hand {formatQuantity(product.stock[outletKey] || 0)} {product.baseUnit}
                      </p>
                      {line.quantity > 0 && line.conversionFactor !== 1 && (
                        <p className="text-[10px] text-slate-500">
                          = {formatQuantity(line.quantity * line.conversionFactor)} {product.baseUnit} into stock
                        </p>
                      )}
                    </div>

                    <label className="col-span-4 text-[10px] font-bold uppercase tracking-wide text-slate-500 sm:col-span-2">
                      Unit
                      <select
                        value={line.unitName}
                        onChange={(event) => {
                          const unit = units.find((item) => item.name === event.target.value);
                          updateLine(line.id, {
                            unitName: event.target.value,
                            conversionFactor: unit?.conversionFactor || 1,
                            unitCost: roundMoney((product.costPrice[outletKey] || 0) * (unit?.conversionFactor || 1)),
                          });
                        }}
                        className="mt-1 w-full rounded-lg border border-slate-300 bg-white px-2 py-2 text-xs font-bold normal-case tracking-normal text-slate-900"
                      >
                        {units.map((unit) => (
                          <option key={unit.name} value={unit.name}>
                            {unit.name}{unit.conversionFactor !== 1 ? ` (×${unit.conversionFactor})` : ''}
                          </option>
                        ))}
                      </select>
                    </label>

                    <label className="col-span-3 text-[10px] font-bold uppercase tracking-wide text-slate-500 sm:col-span-2">
                      Qty
                      <input
                        ref={(element) => {
                          if (element) quantityInputs.current.set(line.id, element);
                          else quantityInputs.current.delete(line.id);
                        }}
                        type="number"
                        min="0"
                        step="any"
                        inputMode="decimal"
                        value={line.quantity || ''}
                        onChange={(event) =>
                          updateLine(line.id, { quantity: roundQuantity(parseFloat(event.target.value) || 0) })
                        }
                        onKeyDown={(event) => {
                          // Enter moves on to the cost, the next thing to type.
                          if (event.key === 'Enter') {
                            event.preventDefault();
                            (event.currentTarget.closest('[data-line]')?.querySelector('input[data-cost]') as HTMLInputElement | null)?.focus();
                          }
                        }}
                        className={`mt-1 w-full rounded-lg border px-2 py-2 text-right text-sm font-bold text-slate-900 ${
                          missingQuantity ? 'border-amber-400 bg-amber-50' : 'border-slate-300'
                        }`}
                      />
                    </label>

                    <label className="col-span-3 text-[10px] font-bold uppercase tracking-wide text-slate-500 sm:col-span-2">
                      Unit cost
                      <input
                        data-cost
                        type="number"
                        min="0"
                        step="any"
                        inputMode="decimal"
                        value={line.unitCost || ''}
                        onChange={(event) =>
                          updateLine(line.id, { unitCost: roundMoney(parseFloat(event.target.value) || 0) })
                        }
                        className={`mt-1 w-full rounded-lg border px-2 py-2 text-right text-sm font-bold text-slate-900 ${
                          missingCost && !missingQuantity ? 'border-amber-400 bg-amber-50' : 'border-slate-300'
                        }`}
                      />
                    </label>

                    <div className="col-span-2 flex items-center justify-end gap-1 sm:col-span-3">
                      <span className="hidden whitespace-nowrap text-right text-xs font-black text-slate-900 sm:block">
                        {formatMoney(roundMoney(line.quantity * line.unitCost))}
                      </span>
                      <button
                        type="button"
                        onClick={() => removeLine(line.id)}
                        aria-label={`Remove ${product.name}`}
                        title="Remove"
                        className="rounded-lg p-2 text-slate-400 hover:bg-rose-50 hover:text-rose-600 cursor-pointer"
                      >
                        <Trash2 className="h-4 w-4" />
                      </button>
                    </div>
                  </div>
                );
              })}
            </div>
          )}

          <div className="sticky bottom-0 flex flex-col gap-3 rounded-b-xl border-t border-slate-200 bg-slate-50 p-4 sm:flex-row sm:items-center sm:justify-between">
            <div className="text-xs text-slate-600">
              <p>
                <span className="font-bold text-slate-900">{completeLines.length}</span> line{completeLines.length === 1 ? '' : 's'} ready ·
                total <span className="font-bold text-slate-900">{formatMoney(runningTotal)}</span>
              </p>
              {waitingForQuantity > 0 && (
                <p className="text-amber-700">{waitingForQuantity} still need a quantity and won't be posted.</p>
              )}
              {withoutCost > 0 && (
                <p className="text-amber-700">{withoutCost} ha{withoutCost === 1 ? 's' : 've'} no cost — the average cost will drop.</p>
              )}
            </div>
            <button
              type="button"
              disabled={completeLines.length === 0}
              onClick={() => { setPostError(null); setConfirming(true); }}
              className="rounded-lg bg-accent-600 px-4 py-2.5 text-xs font-bold text-white disabled:cursor-not-allowed disabled:bg-slate-300 cursor-pointer"
            >
              Review &amp; confirm receipt
            </button>
          </div>
        </section>
      </div>

      {/* E-05: check before commit — resulting stock and the new average cost */}
      {confirming && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-950/50 p-4">
          <div className="flex max-h-[90vh] w-full max-w-3xl flex-col overflow-hidden rounded-xl border border-slate-300 bg-white shadow-2xl">
            <div className="flex shrink-0 items-center justify-between bg-slate-900 px-5 py-4 text-white">
              <div>
                <p className="text-[10px] font-bold uppercase tracking-wider text-accent-300">Confirm receipt</p>
                <h2 className="mt-1 text-sm font-black">
                  {completeLines.length} line{completeLines.length === 1 ? '' : 's'} from{' '}
                  {storeSuppliers.find((s) => s.id === supplierId)?.name
                    ?? suppliers.find((s) => s.id === supplierId)?.name
                    ?? 'no supplier'}
                </h2>
              </div>
              <button onClick={() => setConfirming(false)} className="text-xs font-bold text-slate-300 cursor-pointer">
                Back
              </button>
            </div>

            <div className="min-h-0 flex-1 overflow-y-auto p-5">
              <p className="mb-4 text-xs text-slate-500">
                Confirming writes a stock movement per line and recalculates the weighted average cost per outlet
                (BR-4). It cannot be edited afterwards.
              </p>
              <div className="overflow-x-auto rounded-lg border border-slate-200">
                <table className="w-full text-left text-xs">
                  <thead className="bg-slate-50 text-[10px] uppercase tracking-wider text-slate-500">
                    <tr>
                      <th className="px-4 py-3">Product</th>
                      <th className="px-4 py-3 text-right">In base units</th>
                      <th className="px-4 py-3 text-right">Stock after</th>
                      <th className="px-4 py-3 text-right">Old avg cost</th>
                      <th className="px-4 py-3 text-right">New avg cost</th>
                    </tr>
                  </thead>
                  <tbody>
                    {preview.map((row) => (
                      <tr key={row.line.id} className="border-t border-slate-100">
                        <td className="px-4 py-3">
                          <div className="font-bold text-slate-800">{row.product.name}</div>
                          <div className="font-mono text-[10px] text-slate-400">
                            {row.line.quantity} × {row.line.unitName} @ {formatMoney(row.line.unitCost)}
                          </div>
                        </td>
                        <td className="px-4 py-3 text-right font-semibold">
                          {formatQuantity(row.quantityBase)} {row.product.baseUnit}
                        </td>
                        <td className="px-4 py-3 text-right font-bold text-slate-900">
                          {formatQuantity(row.resultingStock)}
                        </td>
                        <td className="px-4 py-3 text-right text-slate-500">{formatMoney(row.currentAvg)}</td>
                        <td
                          className={`px-4 py-3 text-right font-black ${
                            row.newAvg > row.currentAvg ? 'text-amber-700' : 'text-emerald-700'
                          }`}
                        >
                          {formatMoney(row.newAvg)}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              {postError && (
                <div role="alert" className="mt-4 rounded-lg border border-rose-200 bg-rose-50 px-4 py-3 text-xs font-semibold text-rose-800">
                  Nothing was posted: {postError}
                </div>
              )}
            </div>

            <div className="flex shrink-0 flex-col gap-3 border-t border-slate-200 p-5 sm:flex-row sm:items-center sm:justify-between">
              <div className="text-sm">
                <span className="text-slate-500">Total cost </span>
                <span className="font-black text-slate-900">{formatMoney(runningTotal)}</span>
              </div>
              <div className="flex gap-2">
                <button
                  onClick={() => setConfirming(false)}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-slate-300 px-4 py-2.5 text-xs font-bold text-slate-700 cursor-pointer"
                >
                  <Undo2 className="h-3.5 w-3.5" /> Back to lines
                </button>
                <button
                  onClick={() => void commit()}
                  disabled={posting}
                  className="inline-flex items-center gap-1.5 rounded-lg bg-emerald-700 px-4 py-2.5 text-xs font-bold text-white disabled:opacity-60 cursor-pointer"
                >
                  <Package className="h-3.5 w-3.5" /> {posting ? 'Posting…' : 'Confirm and post'}
                </button>
              </div>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
