package gh.giftedlabs.pos.dto;

import jakarta.validation.constraints.*;

import java.time.LocalDate;
import java.util.UUID;

/**
 * A payment made to a supplier.
 *
 * @param amount  pesewas
 * @param outletId the shop that paid; null for head office
 */
public record SupplierPaymentRequest(
        @NotNull(message = "Enter the amount paid")
        @Positive(message = "The amount paid must be more than zero")
        Long amount,
        @NotNull(message = "Enter the date it was paid")
        @PastOrPresent(message = "A payment cannot be dated in the future")
        LocalDate paidOn,
        @NotNull(message = "Choose how it was paid")
        @Pattern(regexp = "CASH|MOBILE_MONEY|BANK_TRANSFER|CHEQUE", message = "Choose how it was paid")
        String method,
        @Size(max = 80) String reference,
        @Size(max = 500) String note,
        UUID outletId) {
}
