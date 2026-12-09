package gh.giftedlabs.pos.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;

/**
 * One outlet's own settings, as head office sets them.
 *
 * <p>A section sent is that section made custom for this outlet; a section
 * left null puts the outlet back on the business default for it. Every
 * section is sent every time, for the reason {@link SettingsRequest} gives.
 */
public record OutletSettingsRequest(
        @Valid Receipts receipts,
        @Valid Approvals approvals,
        @Valid Tax tax,
        @Valid Sync sync) {

    public record Receipts(
            @NotNull @Pattern(regexp = "80mm|58mm", message = "Choose a paper width")
            String receiptPrinterWidth,
            boolean autoPrintReceipt,
            @PositiveOrZero(message = "The print minimum cannot be negative")
            long receiptPrintMinimumPesewas,
            boolean showCashierOnReceipt,
            @Size(max = 400) String receiptHeaderMessage,
            @Size(max = 400) String receiptFooterPolicy) {
    }

    public record Approvals(
            @Min(value = 1, message = "The idle lock must be at least a minute")
            @Max(value = 480, message = "An idle lock beyond eight hours is no lock at all")
            int idleLockMinutes,
            @PositiveOrZero(message = "A threshold cannot be negative")
            long adjustmentApprovalPesewas,
            @PositiveOrZero(message = "A threshold cannot be negative")
            long cashVariancePesewas,
            boolean enforceFloorPriceApproval,
            boolean enforceVoidApproval,
            boolean enforceBlindShiftCount) {
    }

    public record Tax(
            boolean taxEnabled,
            @NotNull @DecimalMin(value = "0", message = "A tax rate cannot be negative")
            @DecimalMax(value = "100", message = "A tax rate cannot exceed 100%")
            BigDecimal taxRatePercent) {
    }

    public record Sync(
            @Min(value = 15, message = "Cloud sync cannot run more often than every 15 minutes")
            @Max(value = 1440, message = "Cloud sync must run at least once every 24 hours")
            int cloudSyncIntervalMinutes) {

        @AssertTrue(message = "Cloud sync intervals must be in 15-minute steps")
        public boolean isCloudSyncIntervalStepValid() {
            return cloudSyncIntervalMinutes % 15 == 0;
        }
    }
}
