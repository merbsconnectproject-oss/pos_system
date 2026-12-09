package gh.giftedlabs.pos.service;

import gh.giftedlabs.pos.dto.SettingsRequest;
import gh.giftedlabs.pos.dto.SettingsView;
import gh.giftedlabs.pos.dto.AppearanceSettingsRequest;
import gh.giftedlabs.pos.rules.Role;
import gh.giftedlabs.pos.security.PosPrincipal;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Set;

/**
 * Business settings — FR-SET.
 *
 * <p>The read side is split in two on purpose. {@link #current()} is the whole
 * record for the settings screen; the named accessors below are what the rules
 * call, and they exist so a caller enforcing FR-CASH-06 asks for one number
 * rather than fetching a form and picking a field out of it.
 */
public interface SettingsService {

    SettingsView current();

    /**
     * What one outlet runs on: the default with that outlet's custom sections
     * laid over it. Null, or an outlet with nothing custom, is the default.
     */
    SettingsView current(java.util.UUID outletId);

    /** Head office: one outlet's settings, for editing. */
    gh.giftedlabs.pos.dto.OutletSettingsView outletSettings(java.util.UUID outletId);

    /** Head office: set which sections an outlet keeps for itself, and their values. */
    gh.giftedlabs.pos.dto.OutletSettingsView updateOutletSettings(java.util.UUID outletId,
            gh.giftedlabs.pos.dto.OutletSettingsRequest request, PosPrincipal actor, String clientIp);

    SettingsView update(SettingsRequest request, PosPrincipal actor, String clientIp);

    SettingsView updateAppearance(AppearanceSettingsRequest request, PosPrincipal actor, String clientIp);

    /**
     * FR-SET-01: store the business logo.
     *
     * <p>The bytes, not a link to them. Passing null clears it.
     *
     * @param contentType checked against an allowlist of raster and SVG image
     *                    types; anything else is refused rather than stored and
     *                    served back to a browser later
     */
    SettingsView storeLogo(byte[] bytes, String contentType, PosPrincipal actor, String clientIp);

    /** FR-SET-01: the stored logo, or empty when none has been uploaded. */
    java.util.Optional<StoredLogo> logo();

    /** FR-OUT-02: one outlet's own logo; null bytes put it back on the business's. */
    void storeOutletLogo(java.util.UUID outletId, byte[] bytes, String contentType,
                         PosPrincipal actor, String clientIp);

    java.util.Optional<StoredLogo> outletLogo(java.util.UUID outletId);

    /** The logo as stored, for serving. */
    record StoredLogo(byte[] bytes, String contentType, java.time.Instant updatedAt) { }

    /** FR-SET-01: the tax rate charged on sales, or zero while tax is switched off. */
    BigDecimal salesTaxRate();

    /** The same, at one outlet — which may charge its own. */
    BigDecimal salesTaxRate(java.util.UUID outletId);

    /** FR-CASH-06: variance past this needs a written explanation. */
    long cashVarianceThreshold();

    /** The same, at one outlet. */
    long cashVarianceThreshold(java.util.UUID outletId);

    /** FR-INV-06: an adjustment worth more than this needs an approver. */
    long adjustmentApprovalThreshold();

    /** The same, at one outlet. */
    long adjustmentApprovalThreshold(java.util.UUID outletId);

    /** FR-RCPT: the return policy printed at the foot of this outlet's receipts. */
    String receiptFooterPolicy(java.util.UUID outletId);

    /** FR-AUTH-05: how long a session may sit idle before it locks. */
    Duration idleTimeout();

    /** The same, at one outlet. */
    Duration idleTimeout(java.util.UUID outletId);

    /** How long automatic trading uploads wait between cloud requests. */
    Duration cloudSyncInterval();

    /**
     * FR-POS-10: the largest discount these roles may apply unapproved.
     *
     * <p>The most generous of the roles held wins. Someone who is both manager
     * and cashier has been trusted with the manager's ceiling, and taking the
     * lower of the two would make a promotion feel like a demotion.
     */
    BigDecimal discountCeiling(Set<Role> roles);
}
