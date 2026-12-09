package gh.giftedlabs.pos.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Everything one shop needs to be set up — channel 1, owner → shop.
 *
 * <p>Published to {@code config/{OUTLET}.json} and pulled on **Get
 * configuration**. One-way: a shop never writes any of this back, which is what
 * keeps the channel free of conflict resolution.
 *
 * <p>Ids travel with every record. That is the point of the channel rather than
 * a side effect — a product assigned to both shops keeps <em>one</em> id on both
 * sides, so the owner can ask what the business sold rather than what each shop
 * sold under its own name for the same thing.
 *
 * <p>Unknown fields are ignored on the way in. Fields are added here without a
 * version bump, and the mapper that reads this is a plain {@code ObjectMapper}
 * that otherwise refuses them — so a counter one release behind the owner could
 * not read the owner's configuration at all.
 *
 * @param publishedAt when the owner produced it, so a shop can say how old its
 *                    configuration is without guessing from a file timestamp
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OutletConfig(
        int version,
        /**
         * ISO-8601, as a string.
         *
         * <p>Deliberately not an {@code Instant}. This payload is a file that
         * outlives the process that wrote it and is read by another instance,
         * possibly on a different version — so its format is pinned here rather
         * than inherited from whatever the HTTP mapper happens to be configured
         * with. A timestamp that silently became an epoch number would be read
         * back as a date in 1970.
         */
        String publishedAt,
        Outlet outlet,
        Business business,
        Thresholds thresholds,
        List<Staff> users,
        List<CatalogueItem> products,
        /**
         * What each role may do, role key to permission codes. Head office sets
         * it; every branch runs on it, so a grant made there — "cashiers may add
         * products" — applies at the shops without anybody visiting them. Null
         * from an owner one release behind, when the branch keeps its own.
         */
        Map<String, List<String>> rolePermissions,
        /**
         * This outlet's receipt and printer settings. Head office sets them per
         * outlet; a branch applies them unless it has chosen to keep its own.
         * Null from an owner one release behind, when the branch keeps its own.
         */
        Receipts receipts) {

    /** The current shape. Bumped when a field changes meaning, not when one is added. */
    public static final int VERSION = 1;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Outlet(
            UUID id,
            String code,
            String name,
            String tradingName,
            String address,
            String town,
            String phone,
            String receiptFooter,
            String logoUrl,
            /** FR-OUT-02: the outlet's own logo, base64. Null: none, or an owner one release behind. */
            String logoBase64,
            String logoContentType) {
    }

    /** Shared across both shops — one business, two trading names. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Business(
            String companyName,
            String taxRegistrationNumber,
            boolean taxEnabled,
            BigDecimal taxRatePercent,
            String currencyCode,
            String currencySymbol,
            String cashRounding,
            String receiptHeaderMessage,
            String receiptFooterPolicy,
            String accentColor,
            int cloudSyncIntervalMinutes) {
    }

    /** FR-SET-06: the numbers the rules are enforced against. */
    /** Also what a branch keeps of head office's, to restore when it stops overriding. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Receipts(
            String receiptPrinterWidth,
            boolean autoPrintReceipt,
            long receiptPrintMinimumPesewas,
            boolean showCashierOnReceipt,
            String receiptHeaderMessage,
            String receiptFooterPolicy) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Thresholds(
            int idleLockMinutes,
            long adjustmentApprovalPesewas,
            long cashVariancePesewas,
            Map<String, BigDecimal> discountCeilingByRole,
            boolean enforceFloorPriceApproval,
            boolean enforceVoidApproval,
            boolean enforceBlindShiftCount) {
    }

    /**
     * One member of this shop's staff.
     *
     * <p>The hashes travel, not the passwords — there is nothing to reverse and
     * nothing the owner's instance knows that a shop does not need in order to
     * let that person sign in while the line is down.
     *
     * @param permissionOverrides FR-USER-03, by wire code
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Staff(
            UUID id,
            String username,
            String fullName,
            String email,
            String phone,
            String passwordHash,
            String pinHash,
            boolean active,
            boolean mustChangePassword,
            List<String> roles,
            Map<String, Boolean> permissionOverrides,
            /**
             * When head office last changed this person's password, ISO-8601.
             * A branch keeps credentials it set more recently than this. Null
             * from an owner who predates it, and then the branch's own win.
             */
            String credentialsChangedAt) {
    }

    /**
     * A product this outlet carries.
     *
     * @param outletPrice      the branch's own retail override, or null to use the
     *                         base price. Pulled down as the owner set it; a manager
     *                         with {@code price.edit} may then change their own
     *                         branch's without touching anybody else's
     * @param outletTradePrice the branch's trade override, likewise
     * @param outletFloorPrice the branch's floor override, likewise
     * @param barcodeUnits     which unit each of {@code barcodes} identifies, so the
     *                         carton code still adds a carton at the branch
     *                         (FR-PROD-04). Absent from older payloads, where every
     *                         code is taken to mean one base unit
     * @param stock            this branch's stock as head office holds it, or null
     *                         from an owner who predates it
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CatalogueItem(
            UUID id,
            String sku,
            String name,
            String description,
            String brand,
            String category,
            String baseUnit,
            BigDecimal retailPrice,
            BigDecimal tradePrice,
            BigDecimal floorPrice,
            BigDecimal outletPrice,
            List<String> barcodes,
            List<UnitOption> units,
            boolean active,
            String imageUrl,
            BigDecimal outletTradePrice,
            BigDecimal outletFloorPrice,
            Map<String, String> barcodeUnits,
            Stock stock,
            /**
             * When the product was last changed, ISO-8601. A branch keeps its own
             * edit when it is newer and not yet sent; the newer edit wins.
             */
            String updatedAt) {

        /**
         * @param price     what one of this unit sells for (FR-UOM-04); null from an
         *                  older owner, when it is the base price times the factor
         * @param tradePrice the unit's own trade price, if it has one
         */
        @JsonIgnoreProperties(ignoreUnknown = true)
        public record UnitOption(String name, BigDecimal conversionFactor, BigDecimal price,
                                 BigDecimal tradePrice, int sortOrder) {
        }

        /**
         * The branch's stock, from head office's books.
         *
         * <p>The cost and reorder level always travel: without a cost the till
         * cannot show a margin (FR-PRICE-08), and the reorder level is a planning
         * figure the owner sets. The movements travel only while head office has
         * never heard from the branch. Until then head office's ledger for the
         * branch — its opening count, anything received on its behalf — is the
         * only one there is. After the first batch arrives the branch's own
         * ledger is the truth, and sending head office's copy back down would
         * count the same goods twice.
         *
         * @param movements head office's ledger for this product at the branch,
         *                  oldest first, carrying their ids so that pushing them
         *                  back up is a no-op rather than a duplicate
         */
        @JsonIgnoreProperties(ignoreUnknown = true)
        public record Stock(BigDecimal averageCost, BigDecimal reorderLevel, List<Movement> movements) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        public record Movement(UUID id, String type, BigDecimal quantityDelta, BigDecimal unitCost,
                               String reason, String note, String sourceType, UUID sourceId,
                               UUID actorId, String createdAt) {
        }
    }
}
