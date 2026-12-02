package gh.giftedlabs.pos.dto;

import gh.giftedlabs.pos.entity.ProductOutletPrice;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * FR-PRICE-03: one product's prices at the till's branch, where they differ.
 * Nulls mean "the shared price", so the till falls back level by level.
 */
public record BranchPriceView(UUID productId, BigDecimal retailPrice, BigDecimal tradePrice,
                              BigDecimal floorPrice) {

    public static BranchPriceView of(ProductOutletPrice price) {
        return new BranchPriceView(price.getProductId(), price.getRetailPrice(),
                price.getTradePrice(), price.getFloorPrice());
    }
}
