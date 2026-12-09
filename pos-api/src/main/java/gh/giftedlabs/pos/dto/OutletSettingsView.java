package gh.giftedlabs.pos.dto;

import java.util.UUID;

/**
 * One outlet's settings as head office edits them: which sections are its
 * own, and what it runs on with those laid over the default.
 *
 * @param effective the settings this outlet runs on; a section that is not
 *                  custom shows the default's values
 */
public record OutletSettingsView(
        UUID outletId,
        boolean receiptsCustom,
        boolean approvalsCustom,
        boolean taxCustom,
        boolean syncCustom,
        SettingsView effective) {
}
