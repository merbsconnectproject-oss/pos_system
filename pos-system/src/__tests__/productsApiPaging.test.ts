import { afterEach, describe, expect, it, vi } from 'vitest';

// The server hands out the catalogue 200 rows at a time; an import of 600+
// used to show only the first page.
const request = vi.fn();
vi.mock('../apiClient', () => ({ request: (...args: unknown[]) => request(...args) }));

const { productsApi } = await import('../productsApi');

const wire = (index: number) => ({
  id: `p-${index}`, sku: `SKU-${index}`, name: `Product ${index}`, baseUnit: 'pcs',
  retailPrice: 1, tradePrice: 1, floorPrice: 1, active: true, sellingUnits: [], barcodes: [],
  createdAt: '', updatedAt: '', outletIds: index % 2 ? ['north'] : [],
});

afterEach(() => request.mockReset());

describe('productsApi.list', () => {
  it('walks every page until the server says it is the last', async () => {
    const pages = [
      { content: Array.from({ length: 200 }, (_, i) => wire(i)), last: false },
      { content: Array.from({ length: 200 }, (_, i) => wire(200 + i)), last: false },
      { content: Array.from({ length: 213 }, (_, i) => wire(400 + i)), last: false },
      { content: [], last: true },
    ];
    request.mockImplementation((path: string) =>
      Promise.resolve(pages[Number(new URL(path, 'http://x').searchParams.get('page'))]));

    const products = await productsApi.list();

    expect(products).toHaveLength(613);
    expect(products[1].outletIds).toEqual(['north']);
    expect(products[0].outletIds).toEqual([]);
  });

  it('stops after a short page even without a last flag', async () => {
    request.mockResolvedValueOnce({ content: [wire(1), wire(2)] });
    expect(await productsApi.list()).toHaveLength(2);
    expect(request).toHaveBeenCalledTimes(1);
  });
});
