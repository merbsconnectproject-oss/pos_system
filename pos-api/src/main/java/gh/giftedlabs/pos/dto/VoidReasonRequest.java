package gh.giftedlabs.pos.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Why a record is being voided. Required: a void nobody can account for is the thing voiding guards against. */
public record VoidReasonRequest(
        @NotBlank(message = "Say why it is being voided")
        @Size(max = 500) String reason) {
}
