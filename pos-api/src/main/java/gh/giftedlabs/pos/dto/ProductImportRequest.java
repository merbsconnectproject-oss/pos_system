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
 * Mapped, previewed catalogue rows ready for the authoritative commit — FR-PROD-10.
 *
 * <p>{@code stock} is optional: the opening count and cost for rows whose file
 * carried them, so a catalogue and its shelf can be loaded in one commit instead
 * of one goods receipt per product.
 */
public record ProductImportRequest(
        @NotEmpty(message = "Choose at least one valid row")
        @Size(max = 5000, message = "Import at most 5,000 products at once")
        List<@Valid ProductRequest> products,

        @Size(max = 5000) List<@Valid @NotNull Stock> stock) {

    /** The opening stock for {@code products[row]} at one store. */
    public record Stock(
            @PositiveOrZero int row,
            @NotNull UUID outletId,
            @PositiveOrZero BigDecimal quantity,
            @PositiveOrZero BigDecimal unitCost,
            @PositiveOrZero BigDecimal reorderLevel) {
    }

    public List<Stock> stockOrEmpty() {
        return stock == null ? List.of() : stock;
    }
}
