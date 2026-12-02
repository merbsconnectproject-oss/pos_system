import { describe, expect, it } from 'vitest';
import { guessMapping, parseDelimited, rowsToProducts, rowsToStock, validateRows } from '../productImport';
import { buildOpeningSheet, validateOpeningSheet } from '../openingStock';
import { carriedAt, homeStore } from '../productStores';
import type { Product } from '../types';

const product = (sku: string, overrides: Partial<Product> = {}): Product => ({
  id: `id-${sku}`,
  name: `Product ${sku}`,
  sku,
  category: 'Cables & Wires',
  brand: 'Generic',
  barcodes: [],
  baseUnit: 'pcs',
  retailPrice: 10,
  tradePrice: 9,
  floorPrice: 8,
  costPrice: {},
  stock: {},
  minStockAlert: {},
  imageUrl: '',
  active: true,
  ...overrides,
});

const stores = [
  { id: 'north', name: 'North Branch', code: 'NTH' },
  { id: 'south', name: 'South Branch', code: 'STH' },
];

const importFile = (body: string) => {
  const parsed = parseDelimited(body);
  return { parsed, mapping: guessMapping(parsed.headers) };
};

describe('which stores carry a product', () => {
  it('treats a product nobody has assigned as sold everywhere', () => {
    expect(carriedAt(product('A'), 'north')).toBe(true);
    expect(carriedAt(product('A', { outletIds: [] }), 'south')).toBe(true);
  });

  it('limits an assigned product to its stores, except in the All stores view', () => {
    const northOnly = product('A', { outletIds: ['north'] });
    expect(carriedAt(northOnly, 'north')).toBe(true);
    expect(carriedAt(northOnly, 'south')).toBe(false);
    expect(carriedAt(northOnly, 'all-outlets')).toBe(true);
  });

  it('keeps the working store for the form when the product is sold there', () => {
    expect(homeStore(product('A', { outletIds: ['north', 'south'] }), 'south')).toBe('south');
    expect(homeStore(product('A', { outletIds: ['north'] }), 'south')).toBe('north');
    expect(homeStore(product('A', { outletIds: ['north'] }), 'all-outlets')).toBe('north');
  });
});

describe('product import with stores and opening stock', () => {
  it('recognises the new columns from common spreadsheet headings', () => {
    const { mapping } = importFile('Name,Retail price,Store,Qty,Cost Price,Reorder Level\nA,1,North,2,1,0\n');
    expect(mapping).toMatchObject({ store: 2, openingQuantity: 3, unitCost: 4, reorderLevel: 5 });
  });

  it('sends each row to the store named in the file, by name or code, or to the screen default', () => {
    const { parsed, mapping } = importFile(
      'Name,Retail price,Store\nCable,10,North Branch\nTape,5,sth\nPlug,3,\nBulb,4,All\nFuse,2,Nowhere\n',
    );
    const result = validateRows(parsed, mapping, [], { stores, defaultStores: ['north'] });
    expect(result.valid.map((row) => row.stores)).toEqual([['north'], ['south'], ['north'], ['north', 'south']]);
    expect(result.invalid[0].errors).toContain('No store called "Nowhere"');
  });

  it('builds opening stock lines that point at their product by position', () => {
    const { parsed, mapping } = importFile(
      'Name,Retail price,Opening quantity,Unit cost,Reorder level\nCable,10,40,9.5,5\nTape,5,,,\n',
    );
    const result = validateRows(parsed, mapping, [], { stores, defaultStores: ['south'] });
    expect(result.invalid).toEqual([]);
    expect(rowsToStock(result.valid)).toEqual([
      { row: 0, outletId: 'south', quantity: 40, unitCost: 9.5, reorderLevel: 5 },
    ]);
    expect(rowsToProducts(result.valid, []).map((row) => row.outletIds)).toEqual([['south'], ['south']]);
  });

  it('needs a store for opening stock when a row is sold in several', () => {
    const { parsed, mapping } = importFile('Name,Retail price,Opening quantity,Unit cost\nCable,10,4,2\n');
    const all = { stores, defaultStores: ['north', 'south'] };
    expect(validateRows(parsed, mapping, [], all).invalid[0].errors)
      .toContain('Choose which store the opening stock is for');
    const chosen = validateRows(parsed, mapping, [], { ...all, stockStore: 'south' });
    expect(rowsToStock(chosen.valid)[0].outletId).toBe('south');
  });

  it('refuses a quantity without a cost, and a product that already has stock there', () => {
    const { parsed, mapping } = importFile('Name,SKU,Retail price,Opening quantity,Unit cost\nCable,C1,10,4,\nTape,T1,5,3,1\n');
    const existing = [product('T1', { stock: { north: 7 } })];
    const result = validateRows(parsed, mapping, existing, { stores, defaultStores: ['north'] });
    expect(result.invalid.map((row) => row.errors)).toEqual([
      ['Unit cost is required with an opening quantity'],
      ['Already has stock in this store; add more through Goods Receipt'],
    ]);
  });
});

describe('opening stock sheet for products already imported', () => {
  const catalogue = [product('A'), product('B'), product('C', { active: false })];

  it('lists only active products the store has not stocked yet', () => {
    const sheet = buildOpeningSheet(catalogue, new Set(['id-B']));
    expect(sheet.trim().split('\n')).toEqual([
      'SKU,Name,Opening quantity,Unit cost,Reorder level',
      'A,Product A,,,',
    ]);
  });

  it('turns filled rows into lines, skips blank ones, and explains the rest', () => {
    const parsed = parseDelimited([
      'SKU,Name,Opening quantity,Unit cost,Reorder level',
      'A,Product A,12,3.5,2',
      'B,Product B,,,',
      'Z,Nobody,1,1,',
      'B,Product B,5,,',
    ].join('\n'));
    const result = validateOpeningSheet(parsed, catalogue, new Set());
    expect(result.blank).toBe(1);
    expect(result.valid.map((row) => row.line)).toEqual([
      { productId: 'id-A', quantity: 12, unitCost: 3.5, reorderLevel: 2 },
    ]);
    expect(result.invalid.map((row) => row.errors)).toEqual([
      ['No product has this SKU'],
      ['Unit cost is required with an opening quantity'],
    ]);
  });

  it('refuses an opening for a product the store already stocks', () => {
    const parsed = parseDelimited('SKU,Opening quantity,Unit cost\nA,4,2\n');
    const result = validateOpeningSheet(parsed, catalogue, new Set(['id-A']));
    expect(result.invalid[0].errors).toEqual(['Already has stock in this store; add more through Goods Receipt']);
  });
});
