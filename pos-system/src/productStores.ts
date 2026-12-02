import type { Product } from './types';

/**
 * Whether a store carries a product — the server's `product_outlet` assignment.
 *
 * A product nobody has assigned yet is shared: every store may sell it. That is
 * where a catalogue imported before stores could be chosen starts, and hiding
 * it everywhere would empty the counter until someone assigned it.
 */
export const carriedAt = (product: Pick<Product, 'outletIds'>, outletId: string) =>
  outletId === 'all-outlets' || !product.outletIds?.length || product.outletIds.includes(outletId);

/** The store a single-store figure for this product belongs to. */
export const homeStore = (product: Pick<Product, 'outletIds'>, fallback: string) =>
  fallback !== 'all-outlets' && carriedAt(product, fallback) ? fallback : product.outletIds?.[0] || fallback;
