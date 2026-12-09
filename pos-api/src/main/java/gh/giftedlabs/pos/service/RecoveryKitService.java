package gh.giftedlabs.pos.service;

import gh.giftedlabs.pos.security.PosPrincipal;

/**
 * The head office recovery kit — see {@link gh.giftedlabs.pos.recovery.RecoveryKit}.
 */
public interface RecoveryKitService {

    /**
     * Seals this head office's keys into a kit the owner downloads.
     *
     * <p>Asks for the signed-in person's own password again: the kit opens every
     * backup the business has, and an unattended till that is still signed in
     * must not be enough to take one away.
     *
     * @param passphrase      what will open the kit, chosen now
     * @param currentPassword the signed-in person's password, as a second check
     */
    Issued issue(String passphrase, String currentPassword, PosPrincipal actor, String clientIp);

    record Issued(String filename, byte[] body) {
    }
}
