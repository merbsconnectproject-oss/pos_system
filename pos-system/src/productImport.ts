/**
 * Product import — FR-PROD-10, screens D-12 … D-16.
 *
 * Parse a delimited file, map its columns onto system fields, validate every row,
 * then preview counts before anything is written. Rows that fail validation are
 * reported with a reason and can be downloaded as an error file; the operator may
 * proceed with the valid rows only.
 */
import type { Product } from './types';
import { roundMoney } from './money';

export interface ParsedFile {
  headers: string[];
  rows: string[][];
}

/** Handles quoted fields and embedded commas/newlines. */
export function parseDelimited(text: string, delimiter = ','): ParsedFile {
  const rows: string[][] = [];
  let row: string[] = [];
  let field = '';
  let inQuotes = false;

  for (let i = 0; i < text.length; i += 1) {
    const char = text[i];
    if (inQuotes) {
      if (char === '"') {
        if (text[i + 1] === '"') {
          field += '"';
          i += 1;
        } else {
          inQuotes = false;
        }
      } else {
        field += char;
      }
      continue;
    }
    if (char === '"') {
      inQuotes = true;
    } else if (char === delimiter) {
      row.push(field.trim());
      field = '';
    } else if (char === '\n') {
      row.push(field.trim());
      if (row.some((cell) => cell !== '')) rows.push(row);
      row = [];
      field = '';
    } else if (char !== '\r') {
      field += char;
    }
  }
  row.push(field.trim());
  if (row.some((cell) => cell !== '')) rows.push(row);

  const headers = rows.shift() || [];
  return { headers, rows };
}

/** The fields an import can populate. */
export const IMPORT_FIELDS = [
  { key: 'name', label: 'Product name', required: true },
  { key: 'sku', label: 'SKU', required: false },
  { key: 'category', label: 'Category', required: false },
  { key: 'brand', label: 'Brand', required: false },
  { key: 'barcode', label: 'Barcode', required: false },
  { key: 'baseUnit', label: 'Base unit', required: false },
  { key: 'retailPrice', label: 'Retail price', required: true },
  { key: 'tradePrice', label: 'Trade price', required: false },
  { key: 'floorPrice', label: 'Floor price', required: false },
  { key: 'store', label: 'Store', required: false },
  { key: 'openingQuantity', label: 'Opening quantity', required: false },
  { key: 'unitCost', label: 'Unit cost', required: false },
  { key: 'reorderLevel', label: 'Reorder level', required: false },
] as const;

export type ImportField = (typeof IMPORT_FIELDS)[number]['key'];
export type ColumnMapping = Partial<Record<ImportField, number>>;

/** Best-effort match of source headers to system fields, for the D-13 screen. */
export function guessMapping(headers: string[]): ColumnMapping {
  const mapping: ColumnMapping = {};
  const normalise = (value: string) => value.toLowerCase().replace(/[^a-z]/g, '');
  const aliases: Record<ImportField, string[]> = {
    name: ['name', 'productname', 'description', 'item'],
    sku: ['sku', 'code', 'itemcode', 'productcode'],
    category: ['category', 'group'],
    brand: ['brand', 'make', 'manufacturer'],
    barcode: ['barcode', 'ean', 'upc'],
    baseUnit: ['baseunit', 'unit', 'uom'],
    retailPrice: ['retail', 'retailprice', 'price', 'sellingprice'],
    tradePrice: ['trade', 'tradeprice', 'wholesale'],
    floorPrice: ['floor', 'floorprice', 'minprice', 'minimumprice'],
    store: ['store', 'outlet', 'branch', 'shop', 'stores'],
    openingQuantity: ['openingquantity', 'openingstock', 'quantity', 'qty', 'stock', 'onhand', 'quantityonhand'],
    unitCost: ['unitcost', 'cost', 'costprice', 'buyingprice', 'purchaseprice'],
    reorderLevel: ['reorderlevel', 'reorder', 'minstock', 'reorderpoint', 'minimumstock'],
  };
  headers.forEach((header, index) => {
    const key = normalise(header);
    (Object.keys(aliases) as ImportField[]).forEach((field) => {
      if (mapping[field] === undefined && aliases[field].includes(key)) mapping[field] = index;
    });
  });
  return mapping;
}

export interface ValidatedRow {
  rowNumber: number;
  values: Partial<Record<ImportField, string>>;
  errors: string[];
  /** True when this SKU already exists, so the import updates rather than creates. */
  isUpdate: boolean;
  /** The stores that will carry this product. */
  stores: string[];
  /** Where the row's opening quantity, cost and reorder level go, when it has any. */
  stockStore?: string;
}

/** A store a row can name, by its name or its code. */
export interface ImportStore {
  id: string;
  name: string;
  code?: string;
}

export interface ImportScope {
  stores: ImportStore[];
  /** Carried by these stores when a row leaves its Store cell blank. */
  defaultStores: string[];
  /** Opening stock goes here when a row is carried by more than one store. */
  stockStore?: string;
}

const ALL_STORE_WORDS = new Set(['all', 'all stores', 'all outlets', 'all branches', '*']);

/** A Store cell: blank, "All", or names/codes separated by ; or |. */
function resolveStores(cell: string, scope: ImportScope): { ids: string[]; unknown: string[] } {
  const value = cell.trim();
  if (!value) return { ids: scope.defaultStores, unknown: [] };
  if (ALL_STORE_WORDS.has(value.toLowerCase())) return { ids: scope.stores.map((store) => store.id), unknown: [] };
  const ids: string[] = [];
  const unknown: string[] = [];
  value.split(/[;|]/).map((part) => part.trim()).filter(Boolean).forEach((part) => {
    const needle = part.toLowerCase();
    const store = scope.stores.find((candidate) =>
      candidate.name.toLowerCase() === needle || candidate.code?.toLowerCase() === needle);
    if (!store) unknown.push(part);
    else if (!ids.includes(store.id)) ids.push(store.id);
  });
  return { ids, unknown };
}

const hasStockFigures = (values: Partial<Record<ImportField, string>>) =>
  Boolean(values.openingQuantity || values.unitCost || values.reorderLevel);

export interface ValidationResult {
  valid: ValidatedRow[];
  invalid: ValidatedRow[];
  toCreate: number;
  toUpdate: number;
}

const isMoney = (value: string) => value !== '' && Number.isFinite(Number(value)) && Number(value) >= 0;

/** D-14: row-level errors with reasons. */
export function validateRows(
  parsed: ParsedFile,
  mapping: ColumnMapping,
  existingProducts: Product[],
  scope: ImportScope = { stores: [], defaultStores: [] },
): ValidationResult {
  const bySku = new Map(existingProducts.map((product) => [product.sku.toLowerCase(), product]));
  const existingSkus = new Set(existingProducts.map((product) => product.sku.toLowerCase()));
  const seenSkus = new Set<string>();
  const valid: ValidatedRow[] = [];
  const invalid: ValidatedRow[] = [];

  parsed.rows.forEach((cells, index) => {
    const values: Partial<Record<ImportField, string>> = {};
    (Object.keys(mapping) as ImportField[]).forEach((field) => {
      const column = mapping[field];
      if (column !== undefined) values[field] = (cells[column] ?? '').trim();
    });

    const errors: string[] = [];
    IMPORT_FIELDS.filter((field) => field.required).forEach((field) => {
      if (!values[field.key]) errors.push(`${field.label} is required`);
    });

    const sku = (values.sku || '').toLowerCase();
    if (sku && seenSkus.has(sku)) errors.push('Duplicate SKU within this file');
    if (sku) seenSkus.add(sku);

    IMPORT_FIELDS
      .filter((field) => ['retailPrice', 'tradePrice', 'floorPrice', 'openingQuantity', 'unitCost', 'reorderLevel'].includes(field.key))
      .forEach((field) => {
        const raw = values[field.key];
        if (raw && !isMoney(raw)) errors.push(`${field.label} must be a number of zero or more`);
      });

    const { ids: stores, unknown } = resolveStores(values.store || '', scope);
    unknown.forEach((name) => errors.push(`No store called "${name}"`));

    // Opening stock is counted in one store. A row carried by a single store
    // counts there; otherwise the store chosen on the import screen.
    let stockStore: string | undefined;
    if (hasStockFigures(values)) {
      stockStore = stores.length === 1 ? stores[0] : scope.stockStore;
      if (!stockStore) errors.push('Choose which store the opening stock is for');
      const quantity = Number(values.openingQuantity || 0);
      const cost = Number(values.unitCost || 0);
      if (quantity > 0 && !values.unitCost) errors.push('Unit cost is required with an opening quantity');
      if (cost > 0 && !(quantity > 0)) errors.push('Enter the opening quantity this unit cost is for');
      const current = bySku.get(sku);
      if (stockStore && quantity > 0 && current && (current.stock[stockStore] || 0) !== 0) {
        errors.push('Already has stock in this store; add more through Goods Receipt');
      }
    }

    if (values.retailPrice && values.floorPrice && isMoney(values.retailPrice) && isMoney(values.floorPrice)) {
      if (Number(values.floorPrice) > Number(values.retailPrice)) {
        errors.push('Floor price is above retail price');
      }
    }

    const row: ValidatedRow = {
      rowNumber: index + 2, // +1 for the header, +1 for 1-based numbering
      values,
      errors,
      isUpdate: existingSkus.has(sku),
      stores: stockStore && !stores.includes(stockStore) ? [...stores, stockStore] : stores,
      stockStore,
    };
    if (errors.length > 0) invalid.push(row);
    else valid.push(row);
  });

  return {
    valid,
    invalid,
    toCreate: valid.filter((row) => !row.isUpdate).length,
    toUpdate: valid.filter((row) => row.isUpdate).length,
  };
}

/** D-15/D-16: turn validated rows into products for the commit. */
export function rowsToProducts(rows: ValidatedRow[], existing: Product[]): Product[] {
  const bySku = new Map(existing.map((product) => [product.sku.toLowerCase(), product]));
  return rows.map((row) => {
    const current = bySku.get((row.values.sku || '').toLowerCase());
    const retail = roundMoney(Number(row.values.retailPrice) || 0);
    const barcode = row.values.barcode?.trim();
    const baseUnit = (row.values.baseUnit || current?.baseUnit || 'pcs') as Product['baseUnit'];
    const figures = row.stockStore;
    return {
      ...(current || {}),
      id: current?.id || `import-row-${row.rowNumber}`,
      name: row.values.name || current?.name || '',
      sku: (row.values.sku || current?.sku || '').toUpperCase(),
      // An empty list is sent as "leave the stores alone": the server adds
      // stores on import and never removes one.
      outletIds: row.stores.length > 0 ? row.stores : undefined,
      category: (row.values.category || current?.category || 'Hardware & Tools') as Product['category'],
      brand: row.values.brand || current?.brand || 'Generic',
      barcodes: barcode ? [{ code: barcode, unitName: baseUnit }] : current?.barcodes || [],
      baseUnit,
      sellingUnits: current?.sellingUnits,
      retailPrice: retail || current?.retailPrice || 0,
      tradePrice: roundMoney(Number(row.values.tradePrice) || 0) || current?.tradePrice || retail,
      floorPrice: roundMoney(Number(row.values.floorPrice) || 0) || current?.floorPrice || retail,
      costPrice: current?.costPrice || (figures ? { [figures]: 0 } : {}),
      stock: current?.stock || (figures ? { [figures]: 0 } : {}),
      minStockAlert: current?.minStockAlert || (figures ? { [figures]: 0 } : {}),
      imageUrl: current?.imageUrl || '',
      active: true,
    } as Product;
  });
}

/** The opening stock for each row that carries figures, by its position in `rows`. */
export function rowsToStock(rows: ValidatedRow[]) {
  return rows.flatMap((row, index) => {
    if (!row.stockStore || !hasStockFigures(row.values)) return [];
    const number = (value?: string) => (value ? Number(value) : undefined);
    return [{
      row: index,
      outletId: row.stockStore,
      quantity: number(row.values.openingQuantity),
      unitCost: number(row.values.unitCost),
      reorderLevel: number(row.values.reorderLevel),
    }];
  });
}

/** The template the client fills in (PRD §3.2 dependency). */
export const IMPORT_TEMPLATE_HEADERS = IMPORT_FIELDS.map((field) => field.label);

export function buildTemplateCsv(): string {
  const example = [
    'Twin & Earth Cable 2.5mm',
    'CAB-TE-025',
    'Cables & Wires',
    'Nexans',
    '6031000200001',
    'm',
    '18.50',
    '16.00',
    '15.00',
    '',
    '100',
    '12.40',
    '10',
  ];
  return `${IMPORT_TEMPLATE_HEADERS.join(',')}\n${example.join(',')}\n`;
}

/** D-14: the error file the operator downloads to fix their spreadsheet. */
export function buildErrorCsv(invalid: ValidatedRow[]): string {
  const header = 'Row,SKU,Name,Errors';
  const lines = invalid.map((row) =>
    [row.rowNumber, row.values.sku || '', row.values.name || '', `"${row.errors.join('; ')}"`].join(','),
  );
  return [header, ...lines].join('\n');
}
