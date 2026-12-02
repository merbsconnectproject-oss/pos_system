package gh.giftedlabs.pos.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Opening stock for many products at one store, in one commit — FR-INV-02.
 *
 * <p>For a catalogue that already exists but has never been counted. Goods that
 * arrive later are a receipt, not an opening, so a line is refused for a
 * product that has already had stock movements at this store.
 */
public record OpeningStockRequest(
        @NotNull UUID outletId,

        @NotEmpty(message = "Choose at least one product")
        @Size(max = 5000, message = "Enter opening stock for at most 5,000 products at once")
        List<@Valid @NotNull Line> lines) {

    public record Line(
            @NotNull UUID productId,
            @PositiveOrZero BigDecimal quantity,
            @PositiveOrZero BigDecimal unitCost,
            @PositiveOrZero BigDecimal reorderLevel) {
    }
}
