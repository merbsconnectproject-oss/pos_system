package gh.giftedlabs.pos.entity;

import jakarta.persistence.*;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Money paid to a supplier — the other side of a goods receipt.
 *
 * <p>Voided, never edited or deleted, so a correction leaves the mistake on
 * record beside it.
 */
@Entity
@Table(name = "supplier_payment")
public class SupplierPayment {

    public enum Method { CASH, MOBILE_MONEY, BANK_TRANSFER, CHEQUE }

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id = UUID.randomUUID();

    @Column(name = "supplier_id", nullable = false, updatable = false)
    private UUID supplierId;

    @Column(name = "outlet_id", updatable = false)
    private UUID outletId;

    @Column(name = "paid_on", nullable = false, updatable = false)
    private LocalDate paidOn;

    /** BR-11: pesewas. */
    @Column(name = "amount_pesewas", nullable = false, updatable = false)
    private long amountPesewas;

    @Enumerated(EnumType.STRING)
    @Column(name = "method", nullable = false, updatable = false)
    private Method method;

    @Column(name = "reference", updatable = false)
    private String reference;

    @Column(name = "note", updatable = false)
    private String note;

    @Column(name = "recorded_by", nullable = false, updatable = false)
    private UUID recordedBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "is_voided", nullable = false)
    private boolean voided;

    @Column(name = "voided_by")
    private UUID voidedBy;

    @Column(name = "voided_at")
    private Instant voidedAt;

    @Column(name = "void_reason")
    private String voidReason;

    protected SupplierPayment() { }

    public SupplierPayment(UUID supplierId, UUID outletId, LocalDate paidOn, long amountPesewas, Method method,
                           String reference, String note, UUID recordedBy, Instant createdAt) {
        this.supplierId = supplierId;
        this.outletId = outletId;
        this.paidOn = paidOn;
        this.amountPesewas = amountPesewas;
        this.method = method;
        this.reference = reference;
        this.note = note;
        this.recordedBy = recordedBy;
        this.createdAt = createdAt;
    }

    public void voidBy(UUID by, Instant at, String reason) {
        this.voided = true;
        this.voidedBy = by;
        this.voidedAt = at;
        this.voidReason = reason;
    }

    public UUID getId() { return id; }
    public UUID getSupplierId() { return supplierId; }
    public UUID getOutletId() { return outletId; }
    public LocalDate getPaidOn() { return paidOn; }
    public long getAmountPesewas() { return amountPesewas; }
    public Method getMethod() { return method; }
    public String getReference() { return reference; }
    public String getNote() { return note; }
    public UUID getRecordedBy() { return recordedBy; }
    public Instant getCreatedAt() { return createdAt; }
    public boolean isVoided() { return voided; }
    public UUID getVoidedBy() { return voidedBy; }
    public Instant getVoidedAt() { return voidedAt; }
    public String getVoidReason() { return voidReason; }
}
