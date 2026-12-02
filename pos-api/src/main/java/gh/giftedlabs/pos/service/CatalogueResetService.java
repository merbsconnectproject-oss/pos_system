package gh.giftedlabs.pos.service;

import gh.giftedlabs.pos.dto.CatalogueResetView;
import gh.giftedlabs.pos.security.PosPrincipal;

/**
 * Starting a shop afresh before it trades for real: every product and every
 * record that refers to one — sales, returns, receipts, orders, instalments,
 * shifts, stock history.
 *
 * <p>Kept: users, roles, stores, terminals, suppliers, customers, categories,
 * brands, units, settings and the audit log.
 *
 * <p>Off for good once the shop is marked live, or once
 * {@link #AUTO_LOCK_AFTER_SALES} sales have been rung up since the last reset —
 * whichever comes first, so a shop that forgets the switch is covered anyway.
 */
public interface CatalogueResetService {

    int AUTO_LOCK_AFTER_SALES = 20;

    /** What a reset would remove right now, and whether it is still allowed. */
    CatalogueResetView preview();

    /**
     * Backs up, then removes everything in one transaction.
     *
     * <p>Refuses while locked, unless {@code secret} is the actor's PIN or
     * password, unless {@code confirmation} is the phrase, and if the backup
     * fails — a reset with no way back is not one to run.
     */
    CatalogueResetView reset(String confirmation, String secret, PosPrincipal actor, String clientIp);

    /** Marks the shop live, switching the reset off permanently. */
    CatalogueResetView goLive(String secret, PosPrincipal actor, String clientIp);
}
