package gh.giftedlabs.pos.dto;

import gh.giftedlabs.pos.entity.BusinessSettings;
import gh.giftedlabs.pos.entity.OutletSettings;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/**
 * Settings as the frontend's {@code GeneralSettings} expects them — FR-SET.
 *
 * <p>There is no manager PIN on this record and there is not meant to be. The
 * screen used to keep one shared four-digit code, which makes every approval
 * read "approved by whoever knew the PIN" — approvals are checked against each
 * approver's own PIN by {@code POST /api/auth/approve} instead.
 */
public record SettingsView(
        String companyName,
        String tradingName,
        String taxRegistrationNumber,
        String phone,
        String email,
        String address,
        String logoUrl,

        boolean taxEnabled,
        BigDecimal taxRatePercent,
        String currencyCode,
        String currencySymbol,
        String cashRounding,

        String receiptHeaderMessage,
        String receiptFooterPolicy,
        String receiptPrinterWidth,
        boolean autoPrintReceipt,
        long receiptPrintMinimumPesewas,
        boolean showCashierOnReceipt,

        String accentColor,
        String fontFamily,
        int fontScalePercent,
        int cloudSyncIntervalMinutes,

        Thresholds thresholds,

        boolean enforceFloorPriceApproval,
        boolean enforceVoidApproval,
        boolean enforceBlindShiftCount,

        /** Branch: this shop keeps its own receipt settings over head office's. */
        boolean receiptsLocalOverride,
        /** Branch: head office has sent receipt settings, so there is something to override. */
        boolean receiptsFromHeadOffice,

        Instant updatedAt) {

    /**
     * FR-SET-06. Amounts are pesewas on the wire like everywhere else; the
     * ceilings are percentages keyed by role key.
     */
    public record Thresholds(
            int idleLockMinutes,
            long adjustmentApprovalPesewas,
            long cashVariancePesewas,
            Map<String, BigDecimal> discountCeilingByRole) {
    }

    public static SettingsView of(BusinessSettings settings, Map<String, BigDecimal> ceilings) {
        return of(settings, ceilings, null);
    }

    /**
     * The default with one outlet's custom sections laid over it — what that
     * outlet actually runs on. {@code outlet} null, or with no section custom,
     * is the default itself.
     */
    public static SettingsView of(BusinessSettings settings, Map<String, BigDecimal> ceilings,
                                  OutletSettings outlet) {
        boolean receipts = outlet != null && outlet.isReceiptsCustom();
        boolean approvals = outlet != null && outlet.isApprovalsCustom();
        boolean tax = outlet != null && outlet.isTaxCustom();
        boolean sync = outlet != null && outlet.isSyncCustom();
        return new SettingsView(
                settings.getCompanyName(),
                settings.getTradingName(),
                settings.getTaxRegistrationNumber(),
                settings.getPhone(),
                settings.getEmail(),
                settings.getAddress(),
                settings.getLogoUrl(),
                tax ? outlet.getTaxEnabled() : settings.isTaxEnabled(),
                tax ? outlet.getTaxRatePercent() : settings.getTaxRatePercent(),
                settings.getCurrencyCode(),
                settings.getCurrencySymbol(),
                settings.getCashRounding().name(),
                receipts ? outlet.getReceiptHeaderMessage() : settings.getReceiptHeaderMessage(),
                receipts ? outlet.getReceiptFooterPolicy() : settings.getReceiptFooterPolicy(),
                receipts ? outlet.getReceiptPrinterWidth() : settings.getReceiptPrinterWidth(),
                receipts ? outlet.getAutoPrintReceipt() : settings.isAutoPrintReceipt(),
                receipts ? outlet.getReceiptPrintMinimumPesewas() : settings.getReceiptPrintMinimumPesewas(),
                receipts ? outlet.getShowCashierOnReceipt() : settings.isShowCashierOnReceipt(),
                settings.getAccentColor(),
                settings.getFontFamily().name(),
                settings.getFontScalePercent(),
                sync ? outlet.getCloudSyncIntervalMinutes() : settings.getCloudSyncIntervalMinutes(),
                new Thresholds(
                        approvals ? outlet.getIdleLockMinutes() : settings.getIdleLockMinutes(),
                        approvals ? outlet.getAdjustmentApprovalPesewas() : settings.getAdjustmentApprovalPesewas(),
                        approvals ? outlet.getCashVariancePesewas() : settings.getCashVariancePesewas(),
                        ceilings),
                approvals ? outlet.getEnforceFloorPriceApproval() : settings.isEnforceFloorPriceApproval(),
                approvals ? outlet.getEnforceVoidApproval() : settings.isEnforceVoidApproval(),
                approvals ? outlet.getEnforceBlindShiftCount() : settings.isEnforceBlindShiftCount(),
                settings.isReceiptsLocalOverride(),
                settings.getPublishedReceipts() != null,
                settings.getUpdatedAt());
    }
}
