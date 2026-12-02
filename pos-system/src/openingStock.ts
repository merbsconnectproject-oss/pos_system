/**
 * Opening stock for a catalogue that is already loaded.
 *
 * Download a sheet of a store's products that have no stock there yet, fill in
 * quantity, cost and reorder level, upload it, and commit every line at once —
 * instead of one goods receipt per product.
 */
import type { Product } from './types';
import type { ParsedFile } from './productImport';

export const OPENING_HEADERS = ['SKU', 'Name', 'Opening quantity', 'Unit cost', 'Reorder level'] as const;

const csvCell = (value: string | number) => {
  const text = String(value);
  return /[",\n]/.test(text) ? `"${text.replace(/"/g, '""')}"` : text;
};

/** The products a store can still take an opening count for, with blank figures to fill in. */
export function buildOpeningSheet(products: Product[], stocked: Set<string>): string {
  const rows = products
    .filter((product) => product.active && !stocked.has(product.id))
    .sort((a, b) => a.name.localeCompare(b.name))
    .map((product) => [product.sku, product.name, '', '', ''].map(csvCell).join(','));
  return [OPENING_HEADERS.join(','), ...rows].join('\n') + '\n';
}

export interface OpeningLine {
  productId: string;
  quantity?: number;
  unitCost?: number;
  reorderLevel?: number;
}

export interface OpeningRow {
  rowNumber: number;
  sku: string;
  name: string;
  errors: string[];
  line?: OpeningLine;
}

export interface OpeningResult {
  valid: OpeningRow[];
  invalid: OpeningRow[];
  /** Rows left blank: nothing to load, and not a mistake. */
  blank: number;
}

const normalise = (value: string) => value.toLowerCase().replace(/[^a-z]/g, '');

const columnFor = (headers: string[], ...names: string[]) => {
  const wanted = names.map(normalise);
  return headers.findIndex((header) => wanted.includes(normalise(header)));
};

/**
 * Validate an uploaded sheet against the catalogue.
 *
 * `stocked` holds the products this store has already moved; an opening for
 * them would add stock on top of real stock, so they are refused here, and the
 * server refuses them again.
 */
export function validateOpeningSheet(parsed: ParsedFile, products: Product[], stocked: Set<string>): OpeningResult {
  const columns = {
    sku: columnFor(parsed.headers, 'sku', 'code', 'itemcode', 'productcode'),
    quantity: columnFor(parsed.headers, 'openingquantity', 'quantity', 'qty', 'openingstock', 'stock'),
    cost: columnFor(parsed.headers, 'unitcost', 'cost', 'costprice', 'buyingprice'),
    reorder: columnFor(parsed.headers, 'reorderlevel', 'reorder', 'minstock'),
  };
  const bySku = new Map(products.map((product) => [product.sku.toLowerCase(), product]));
  const seen = new Set<string>();
  const valid: OpeningRow[] = [];
  const invalid: OpeningRow[] = [];
  let blank = 0;

  parsed.rows.forEach((cells, index) => {
    const cell = (column: number) => (column < 0 ? '' : (cells[column] ?? '').trim());
    const sku = cell(columns.sku);
    const raw = { quantity: cell(columns.quantity), cost: cell(columns.cost), reorder: cell(columns.reorder) };
    if (!raw.quantity && !raw.cost && !raw.reorder) {
      blank += 1;
      return;
    }

    const errors: string[] = [];
    const product = bySku.get(sku.toLowerCase());
    if (columns.sku < 0) errors.push('The sheet has no SKU column');
    else if (!sku) errors.push('SKU is required');
    else if (!product) errors.push('No product has this SKU');
    if (sku && seen.has(sku.toLowerCase())) errors.push('This SKU appears more than once');
    if (sku) seen.add(sku.toLowerCase());

    const number = (value: string, label: string) => {
      if (!value) return undefined;
      const parsedNumber = Number(value);
      if (!Number.isFinite(parsedNumber) || parsedNumber < 0) {
        errors.push(`${label} must be a number of zero or more`);
        return undefined;
      }
      return parsedNumber;
    };
    const quantity = number(raw.quantity, 'Opening quantity');
    const unitCost = number(raw.cost, 'Unit cost');
    const reorderLevel = number(raw.reorder, 'Reorder level');
    if ((quantity ?? 0) > 0 && unitCost === undefined && !errors.some((e) => e.startsWith('Unit cost'))) {
      errors.push('Unit cost is required with an opening quantity');
    }
    if ((unitCost ?? 0) > 0 && !((quantity ?? 0) > 0)) errors.push('Enter the opening quantity this unit cost is for');
    if (product && (quantity ?? 0) > 0 && stocked.has(product.id)) {
      errors.push('Already has stock in this store; add more through Goods Receipt');
    }

    const row: OpeningRow = {
      rowNumber: index + 2,
      sku,
      name: product?.name || cell(columnFor(parsed.headers, 'name')),
      errors,
      line: product && errors.length === 0 ? { productId: product.id, quantity, unitCost, reorderLevel } : undefined,
    };
    (errors.length === 0 ? valid : invalid).push(row);
  });

  return { valid, invalid, blank };
}
