package gh.giftedlabs.pos.entity;

import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * One outlet's own settings, a section at a time — laid over
 * {@link BusinessSettings}, which stays the default.
 *
 * <p>Each section has a flag. While it is false the outlet runs on the
 * default for that section and the columns beside it are not read; they are
 * kept, so switching a section back to custom does not lose what was there.
 *
 * <p>Head office only. A branch receives the merged result in its published
 * configuration and stores it in its own {@code business_settings} row.
 */
@Entity
@Table(name = "outlet_settings")
public class OutletSettings {

    @Id
    @Column(name = "outlet_id", nullable = false)
    private UUID outletId;

    @Column(name = "receipts_custom", nullable = false)
    private boolean receiptsCustom;
    @Column(name = "receipt_printer_width")
    private String receiptPrinterWidth;
    @Column(name = "auto_print_receipt")
    private Boolean autoPrintReceipt;
    @Column(name = "receipt_print_minimum_pesewas")
    private Long receiptPrintMinimumPesewas;
    @Column(name = "show_cashier_on_receipt")
    private Boolean showCashierOnReceipt;
    @Column(name = "receipt_header_message")
    private String receiptHeaderMessage;
    @Column(name = "receipt_footer_policy")
    private String receiptFooterPolicy;

    @Column(name = "approvals_custom", nullable = false)
    private boolean approvalsCustom;
    @Column(name = "idle_lock_minutes")
    private Integer idleLockMinutes;
    @Column(name = "adjustment_approval_pesewas")
    private Long adjustmentApprovalPesewas;
    @Column(name = "cash_variance_pesewas")
    private Long cashVariancePesewas;
    @Column(name = "enforce_floor_price_approval")
    private Boolean enforceFloorPriceApproval;
    @Column(name = "enforce_void_approval")
    private Boolean enforceVoidApproval;
    @Column(name = "enforce_blind_shift_count")
    private Boolean enforceBlindShiftCount;

    @Column(name = "tax_custom", nullable = false)
    private boolean taxCustom;
    @Column(name = "tax_enabled")
    private Boolean taxEnabled;
    @Column(name = "tax_rate_percent", precision = 5, scale = 2)
    private BigDecimal taxRatePercent;

    @Column(name = "sync_custom", nullable = false)
    private boolean syncCustom;
    @Column(name = "cloud_sync_interval_minutes")
    private Integer cloudSyncIntervalMinutes;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    @Column(name = "updated_by")
    private UUID updatedBy;

    protected OutletSettings() { }

    public OutletSettings(UUID outletId) {
        this.outletId = outletId;
    }

    public UUID getOutletId() { return outletId; }

    public boolean isReceiptsCustom() { return receiptsCustom; }
    public String getReceiptPrinterWidth() { return receiptPrinterWidth; }
    public Boolean getAutoPrintReceipt() { return autoPrintReceipt; }
    public Long getReceiptPrintMinimumPesewas() { return receiptPrintMinimumPesewas; }
    public Boolean getShowCashierOnReceipt() { return showCashierOnReceipt; }
    public String getReceiptHeaderMessage() { return receiptHeaderMessage; }
    public String getReceiptFooterPolicy() { return receiptFooterPolicy; }

    public boolean isApprovalsCustom() { return approvalsCustom; }
    public Integer getIdleLockMinutes() { return idleLockMinutes; }
    public Long getAdjustmentApprovalPesewas() { return adjustmentApprovalPesewas; }
    public Long getCashVariancePesewas() { return cashVariancePesewas; }
    public Boolean getEnforceFloorPriceApproval() { return enforceFloorPriceApproval; }
    public Boolean getEnforceVoidApproval() { return enforceVoidApproval; }
    public Boolean getEnforceBlindShiftCount() { return enforceBlindShiftCount; }

    public boolean isTaxCustom() { return taxCustom; }
    public Boolean getTaxEnabled() { return taxEnabled; }
    public BigDecimal getTaxRatePercent() { return taxRatePercent; }

    public boolean isSyncCustom() { return syncCustom; }
    public Integer getCloudSyncIntervalMinutes() { return cloudSyncIntervalMinutes; }

    /** Null switches the section back to the default; its values are kept for next time. */
    public void setReceipts(Boolean custom, String printerWidth, Boolean autoPrint, Long minimumPesewas,
                            Boolean showCashier, String headerMessage, String footerPolicy) {
        this.receiptsCustom = Boolean.TRUE.equals(custom);
        if (!receiptsCustom) return;
        this.receiptPrinterWidth = printerWidth;
        this.autoPrintReceipt = autoPrint;
        this.receiptPrintMinimumPesewas = minimumPesewas;
        this.showCashierOnReceipt = showCashier;
        this.receiptHeaderMessage = headerMessage;
        this.receiptFooterPolicy = footerPolicy;
    }

    public void setApprovals(Boolean custom, Integer idleLock, Long adjustmentApproval, Long cashVariance,
                             Boolean floorPrice, Boolean voids, Boolean blindCount) {
        this.approvalsCustom = Boolean.TRUE.equals(custom);
        if (!approvalsCustom) return;
        this.idleLockMinutes = idleLock;
        this.adjustmentApprovalPesewas = adjustmentApproval;
        this.cashVariancePesewas = cashVariance;
        this.enforceFloorPriceApproval = floorPrice;
        this.enforceVoidApproval = voids;
        this.enforceBlindShiftCount = blindCount;
    }

    public void setTax(Boolean custom, Boolean enabled, BigDecimal ratePercent) {
        this.taxCustom = Boolean.TRUE.equals(custom);
        if (!taxCustom) return;
        this.taxEnabled = enabled;
        this.taxRatePercent = ratePercent;
    }

    public void setSync(Boolean custom, Integer intervalMinutes) {
        this.syncCustom = Boolean.TRUE.equals(custom);
        if (!syncCustom) return;
        this.cloudSyncIntervalMinutes = intervalMinutes;
    }

    public void touch(UUID by, Instant at) {
        this.updatedBy = by;
        this.updatedAt = at;
    }
}
