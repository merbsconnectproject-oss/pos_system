package gh.giftedlabs.pos.rules;

import java.math.BigDecimal;

/**
 * What a product costs a customer here — FR-PRICE-03, FR-PRICE-04, FR-PRICE-05.
 *
 * <p>Pure arithmetic over values, like {@link Money} and {@link Costing}: no
 * entity, no repository, no Spring. Prices decide what somebody is charged, and
 * that rule should be readable and testable on its own.
 */
public final class Pricing {

    private Pricing() { }

    /**
     * The three prices in force at one branch — FR-PRICE-03.
     *
     * <p>{@code overridden} says whether this branch departs from the shared
     * price, so a screen can show that without comparing numbers and guessing.
     */
    public record Effective(BigDecimal retail, BigDecimal trade, BigDecimal floor, boolean overridden) {

        /** FR-PRICE-04: the price level this customer type buys at. */
        public BigDecimal at(CustomerType.PriceLevel level) {
            return level == CustomerType.PriceLevel.TRADE ? trade : retail;
        }
    }

    /**
     * AS-6: the branch's price where it has one, the product's otherwise.
     *
     * <p>Level by level rather than all-or-nothing. A branch that charges more
     * for cable but keeps the same floor has overridden one price, and
     * inheriting the other two is the point of a default.
     */
    public static Effective effective(BigDecimal retail, BigDecimal trade, BigDecimal floor,
                                      BigDecimal outletRetail, BigDecimal outletTrade,
                                      BigDecimal outletFloor) {
        boolean overridden = outletRetail != null || outletTrade != null || outletFloor != null;
        return new Effective(
                outletRetail == null ? retail : outletRetail,
                outletTrade == null ? trade : outletTrade,
                outletFloor == null ? floor : outletFloor,
                overridden);
    }

    /**
     * FR-PRICE-05: the price after a customer's standing discount.
     *
     * <p>Rounded half-up to the pesewa at the end, once, because the rate is a
     * percentage of a price rather than of a line: discounting each unit and
     * then multiplying compounds the rounding error by the quantity.
     */
    public static BigDecimal afterCustomerDiscount(BigDecimal price, BigDecimal discountRate) {
        if (discountRate == null || discountRate.signum() <= 0) return price;

        BigDecimal keep = BigDecimal.valueOf(100).subtract(discountRate);
        return price.multiply(keep)
                .divide(BigDecimal.valueOf(100), 4, java.math.RoundingMode.HALF_UP);
    }

    /**
     * FR-PRICE-03 · 04 · 05 · BR-10: what this customer is entitled to pay for
     * one of this unit, before any discount a cashier gives.
     *
     * <p>The level's price first — the branch's where it set one. A pack with
     * its own price keeps it; the single unit follows the branch. Then the
     * customer's agreed rate, which stops at the floor: an agreed rate is a
     * standing deal, not permission to sell under the minimum. A listed price
     * already under the floor is left alone rather than raised to it.
     *
     * <p>The till computes the same thing (`entitledUnitPrice` in
     * discounts.ts). Whatever it charges below this is a discount and is held
     * to the seller's ceiling.
     *
     * @param branch         this branch's overrides, each null where it has none
     * @param unitPrice      the selling unit's own retail price, or null
     * @param unitTradePrice the selling unit's own trade price, or null
     */
    public static BigDecimal entitledUnitPrice(Effective effective, Effective branch,
                                               CustomerType.PriceLevel level, BigDecimal factor,
                                               BigDecimal unitPrice, BigDecimal unitTradePrice,
                                               BigDecimal discountRate) {
        boolean trade = level == CustomerType.PriceLevel.TRADE;
        BigDecimal branchPrice = branch == null ? null : (trade ? branch.trade() : branch.retail());

        BigDecimal listed;
        if (factor.compareTo(BigDecimal.ONE) == 0 && branchPrice != null) {
            listed = branchPrice;
        } else if (trade) {
            listed = unitTradePrice != null ? unitTradePrice : effective.trade().multiply(factor);
        } else {
            listed = unitPrice != null ? unitPrice : effective.retail().multiply(factor);
        }
        listed = listed.setScale(2, java.math.RoundingMode.HALF_UP);

        BigDecimal rated = afterCustomerDiscount(listed, discountRate).setScale(2, java.math.RoundingMode.HALF_UP);
        BigDecimal floor = effective.floor() == null ? null
                : effective.floor().multiply(factor).setScale(2, java.math.RoundingMode.HALF_UP);
        if (floor != null && listed.compareTo(floor) >= 0 && rated.compareTo(floor) < 0) return floor;
        return rated;
    }

    /**
     * FR-PRICE-08: margin as a percentage of the selling price.
     *
     * <p>Of the price, not of the cost. A shop asks "how much of this sale is
     * mine" — mark-up on cost answers a different question and is the larger
     * number, which is exactly why the two get confused.
     *
     * @return null when there is no price to take a margin of, rather than zero
     */
    public static BigDecimal margin(BigDecimal price, BigDecimal cost) {
        if (price == null || price.signum() == 0 || cost == null) return null;
        return price.subtract(cost)
                .multiply(BigDecimal.valueOf(100))
                .divide(price, 1, java.math.RoundingMode.HALF_UP);
    }
}
