package gh.giftedlabs.pos.dto;

import java.time.Instant;
import java.util.Map;

/**
 * What a catalogue reset removes, or removed, and whether it is still allowed.
 *
 * @param counts          rows per record kind, in the order the screen lists them
 * @param backupFile      the backup taken immediately before; null on a preview
 * @param liveSince       when the shop was marked live; null until then
 * @param salesSinceReset sales rung up since the last reset (or ever, before one)
 * @param autoLockAfter   how many such sales switch the reset off by themselves
 * @param lockedReason    why the reset is off; null while it is available
 */
public record CatalogueResetView(Map<String, Long> counts, String backupFile, Instant liveSince,
                                 long salesSinceReset, int autoLockAfter, String lockedReason) {
}
