import { describe, expect, it } from 'vitest';
import {
  afterCustomerRate,
  cartDiscountAmount,
  customerRateSaving,
  clampLineDiscount,
  effectiveUnitPrice,
  needsApproval,
  priceLevelFor,
  unitPriceFor,
  floorFor,
} from '../discounts';
import type { Customer } from '../types';

const customer = (over: Partial<Customer>): Customer => ({
  id: 'c1',
  name: 'Test',
  phone: '0244000000',
  customerType: 'retail',
  totalPurchased: 0,
  salesCount: 0,
  ...over,
});

describe('price level — FR-PRICE-04', () => {
  it('walks in at retail', () => {
    expect(priceLevelFor(null)).toBe('RETAIL');
    expect(priceLevelFor(customer({ customerType: 'retail' }))).toBe('RETAIL');
  });

  it('trusts the level the server decided', () => {
    expect(priceLevelFor(customer({ customerType: 'retail', priceLevel: 'TRADE' }))).toBe('TRADE');
  });

  it('puts a company on trade, which the old list of types missed', () => {
    // The screen used to test `type === 'electrician' || 'contractor'` in three
    // places, so a company — which is a trade customer — was charged retail.
    expect(priceLevelFor(customer({ customerType: 'company' }))).toBe('TRADE');
    expect(priceLevelFor(customer({ customerType: 'electrician' }))).toBe('TRADE');
    expect(priceLevelFor(customer({ customerType: 'contractor' }))).toBe('TRADE');
  });
});

describe("the customer's agreed rate — FR-PRICE-05", () => {
  it('takes the rate off the price', () => {
    expect(afterCustomerRate(50, 8)).toBe(46);
  });

  it('leaves a price alone when there is no rate', () => {
    expect(afterCustomerRate(50)).toBe(50);
    expect(afterCustomerRate(50, 0)).toBe(50);
  });

  it('rounds half up, as the server does', () => {
    // 13.33 less 7.5% is 12.32525 — 12.33, not 12.32.
    expect(afterCustomerRate(13.33, 7.5)).toBe(12.33);
  });

  it('stacks the level and the rate, which is the design', () => {
    const contractor = customer({ customerType: 'contractor', discountRate: 10 });
    const product = { retailPrice: 100, tradePrice: 90 };

    // Trade level first (90), then the agreed 10% (81). The two are different
    // promises: one is what contractors pay, one is the deal with this firm.
    expect(unitPriceFor(product, { conversionFactor: 1 }, contractor)).toBe(81);
    expect(unitPriceFor(product, { conversionFactor: 1 }, null)).toBe(100);
  });

  it('prices a multi-unit pack from the conversion factor', () => {
    const product = { retailPrice: 10, tradePrice: 9 };
    expect(unitPriceFor(product, { conversionFactor: 12 }, null)).toBe(120);
  });

  it('prefers a price set on the unit itself', () => {
    const product = { retailPrice: 10, tradePrice: 9 };
    expect(unitPriceFor(product, { conversionFactor: 12, price: 110 }, null)).toBe(110);
  });
});

describe('line discounts — FR-POS-10', () => {
  it('allows anything within the ceiling', () => {
    expect(clampLineDiscount(100, 5, 10)).toBe(5);
  });

  it('holds a larger ask to the ceiling', () => {
    expect(clampLineDiscount(100, 50, 10)).toBe(10);
  });

  it('never exceeds the line, whatever the ceiling says', () => {
    expect(clampLineDiscount(100, 500, 200)).toBe(100);
  });

  it('refuses to turn a negative ask into money back', () => {
    expect(clampLineDiscount(100, -20, 10)).toBe(0);
  });
});

describe('cart discounts — FR-POS-10', () => {
  it('takes the percentage off the subtotal', () => {
    expect(cartDiscountAmount(200, 10)).toBe(20);
  });

  it('is taken after line discounts, as the till quotes it', () => {
    // GH₵100 with GH₵20 already off a line is GH₵80 on the screen; 10% off
    // what the customer is looking at is GH₵8, not GH₵10.
    expect(cartDiscountAmount(80, 10)).toBe(8);
  });

  it('is nothing when no discount was given', () => {
    expect(cartDiscountAmount(200, 0)).toBe(0);
  });

  it('asks for approval only past the ceiling', () => {
    expect(needsApproval(10, 10)).toBe(false);
    expect(needsApproval(10.5, 10)).toBe(true);
    expect(needsApproval(0, 0)).toBe(false);
  });
});

describe('the floor is measured after the discount — BR-10', () => {
  it('reports what the customer actually pays per unit', () => {
    // Two at GH₵60 is GH₵120; GH₵40 off settles at GH₵40 each — under a GH₵50
    // floor, though the line was rung at GH₵60 and passed every check made
    // against the price as entered.
    expect(effectiveUnitPrice(2, 60, 4000 / 100)).toBe(40);
  });

  it('is the unit price when nothing was taken off', () => {
    expect(effectiveUnitPrice(3, 12.5, 0)).toBe(12.5);
  });

  it('never goes below zero', () => {
    expect(effectiveUnitPrice(1, 10, 5000)).toBe(0);
  });
});

/**
 * The same cases as `PricingTest.Entitled` on the server. The server records
 * anything charged below this as a discount, so the two must agree to the
 * pesewa or a sale the till quotes is refused.
 */
describe('what a customer is entitled to pay — FR-PRICE-03/04/05, BR-10', () => {
  const shop = { retailPrice: 60, tradePrice: 58, floorPrice: 50 };
  const walkIn = (rate: number) => customer({ customerType: 'retail', discountRate: rate });
  const contractor = (rate: number) => customer({ customerType: 'contractor', discountRate: rate });

  it('takes the agreed rate off the level price', () => {
    expect(unitPriceFor(shop, { conversionFactor: 1 }, walkIn(10))).toBe(54);
    expect(unitPriceFor(shop, { conversionFactor: 1 }, contractor(10))).toBe(52.2);
  });

  it('stops at the floor instead of going under it', () => {
    expect(unitPriceFor(shop, { conversionFactor: 1 }, walkIn(20))).toBe(50);
  });

  it('leaves a price that is already under the floor alone', () => {
    const cheap = { retailPrice: 45, tradePrice: 45, floorPrice: 50 };
    expect(unitPriceFor(cheap, { conversionFactor: 1 }, walkIn(10))).toBe(40.5);
  });

  it("prices a pack from its own price, with the pack's floor", () => {
    expect(unitPriceFor(shop, { conversionFactor: 10, price: 550, tradePrice: 550 }, null)).toBe(550);
    expect(unitPriceFor(shop, { conversionFactor: 10, price: 550, tradePrice: 550 }, walkIn(20))).toBe(500);
  });

  it("follows the branch's price for a single unit, not for a priced pack", () => {
    const branch = { retailPrice: 70, tradePrice: null, floorPrice: null };
    expect(unitPriceFor(shop, { conversionFactor: 1, price: 60 }, null, branch)).toBe(70);
    expect(unitPriceFor(shop, { conversionFactor: 1 }, contractor(0), branch)).toBe(58);
    expect(unitPriceFor(shop, { conversionFactor: 10, price: 550 }, null, branch)).toBe(550);
  });

  it("measures the floor per unit, at the branch's floor where it has one", () => {
    expect(floorFor(shop, 10)).toBe(500);
    expect(floorFor(shop, 1, { floorPrice: 45 })).toBe(45);
  });
});

describe('customer rate saving — FR-PRICE-05', () => {
  const product = { retailPrice: 100, tradePrice: 80, floorPrice: 50 };
  const single = { conversionFactor: 1 };

  it('is what the rate took off, times the quantity', () => {
    const rated = customer({ discountRate: 10 });
    expect(customerRateSaving(product, single, rated, 3, 90)).toBe(30);
  });

  it('measures from the trade price for a trade customer, not from retail', () => {
    // Trade pricing is a level, not a discount; only the rate counts here.
    const trade = customer({ customerType: 'electrician', discountRate: 10 });
    expect(customerRateSaving(product, single, trade, 1, 72)).toBe(8);
  });

  it('stops at the floor, as the price does', () => {
    const deep = customer({ discountRate: 60 });
    expect(customerRateSaving(product, single, deep, 1, 50)).toBe(50);
  });

  it('is nothing without a customer or a rate', () => {
    expect(customerRateSaving(product, single, null, 1, 100)).toBe(0);
    expect(customerRateSaving(product, single, customer({ discountRate: 0 }), 1, 100)).toBe(0);
  });

  it('is nothing on a line charged at some other price', () => {
    expect(customerRateSaving(product, single, customer({ discountRate: 10 }), 1, 85)).toBe(0);
  });
});
