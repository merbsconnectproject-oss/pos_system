package gh.giftedlabs.pos.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** A payment to a supplier as its history shows it. Amounts in pesewas. */
public record SupplierPaymentView(
        UUID id,
        UUID supplierId,
        UUID outletId,
        LocalDate paidOn,
        long amount,
        String method,
        String reference,
        String note,
        String recordedBy,
        Instant createdAt,
        boolean voided,
        String voidedBy,
        Instant voidedAt,
        String voidReason) {
}
