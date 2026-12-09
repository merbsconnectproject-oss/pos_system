package gh.giftedlabs.pos.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;

/**
 * What the customer screen shows, as the till last described it.
 *
 * <p>Only what a customer standing at the counter may see: the lines, the
 * figures and the shop's name. No customer name or phone, no cost, no cashier
 * PIN pad, because the screen is read without signing in.
 *
 * <p>Money in pesewas, like the rest of the API. Optional figures are boxed so
 * an older till that leaves one out is still accepted.
 */
public record CustomerDisplayState(
        @NotBlank @Pattern(regexp = "IDLE|SALE|PAYMENT|DONE") String phase,
        @Size(max = 120) String shopName,
        @Size(max = 8) String currencySymbol,
        @NotNull @Size(max = 300) List<@Valid Line> lines,
        @PositiveOrZero Long subtotal,
        @PositiveOrZero Long discount,
        @PositiveOrZero Long tax,
        @PositiveOrZero Long total,
        @PositiveOrZero Long saving,
        @PositiveOrZero Long paid,
        @PositiveOrZero Long change) {

    public record Line(
            @NotBlank @Size(max = 200) String name,
            @NotNull @PositiveOrZero BigDecimal quantity,
            @Size(max = 40) String unit,
            @PositiveOrZero Long unitPrice,
            @PositiveOrZero Long lineTotal) { }
}
