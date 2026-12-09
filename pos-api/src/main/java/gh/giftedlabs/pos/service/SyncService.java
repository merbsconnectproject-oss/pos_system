package gh.giftedlabs.pos.service;

import gh.giftedlabs.pos.dto.OutletEnrollment;
import gh.giftedlabs.pos.dto.SyncView;
import gh.giftedlabs.pos.security.PosPrincipal;

import java.util.UUID;

/**
 * The two one-way channels — see {@code docs/ARCHITECTURE-topology-and-sync.md}.
 *
 * <p>Configuration flows down from the owner; transactions flow up from each
 * shop. Nothing is ever written from both ends, which is why nothing here
 * resolves a conflict.
 *
 * <p><strong>Nothing here is on the selling path.</strong> Every method is
 * invoked by somebody pressing a button, never by a sale. If the bucket is
 * unreachable the till does not notice.
 */
public interface SyncService {

    /** Owner: write this outlet's configuration to the bucket. */
    SyncView.Configuration publishConfiguration(UUID outletId, PosPrincipal actor, String clientIp);

    /**
     * Shop: fetch and apply the configuration published for this outlet.
     *
     * <p>Re-runnable. A once-only pull would leave the owner editing the tax
     * rate in three places and the copies drifting apart in silence.
     */
    SyncView.Configuration pullConfiguration(PosPrincipal actor, String clientIp);

    /**
     * Shop, on the timer: take the published configuration if the owner has
     * published since it was last applied here.
     *
     * <p>Without this a published change reached a branch only when somebody
     * there signed in and pressed Get configuration.
     *
     * @return what was applied, or empty when there was nothing new, or this
     *         instance is the one that publishes
     */
    java.util.Optional<SyncView.Configuration> pullConfigurationIfChanged(PosPrincipal actor);

    /** Branch: head office has published something not yet taken. Cheap enough to ask every minute. */
    boolean configurationWaiting(PosPrincipal actor);

    /**
     * Owner, on the timer: bring in what the branches have sent.
     *
     * <p>Only on the computer that publishes, or the cloud console. Without
     * it the owner's reports were as current as the last time somebody pressed
     * Update from the shops.
     */
    SyncView.Transfer ingestIfHeadOffice(PosPrincipal actor);

    /** Head office, on the timer: republish each branch whose configuration changed. */
    java.util.List<SyncView.Configuration> publishChanged(PosPrincipal actor);

    /** Head office: each branch, and how current it is in each direction. */
    java.util.List<SyncView.Branch> branches();

    /**
     * Owner: issue the file that lets one outlet computer join this business.
     *
     * <p>The counterpart to {@link #publishConfiguration}: publishing puts the
     * configuration where a counter can reach it, and this says which counter,
     * and how to reach it, without anybody retyping a bucket name.
     */
    OutletEnrollment issueEnrollment(UUID outletId, PosPrincipal actor, String clientIp);

    /** Shop: send everything written here since the last push. */
    SyncView.Transfer push(PosPrincipal actor, String clientIp);

    /** Owner: take in every batch not yet applied, in the order they were written. */
    SyncView.Transfer ingest(PosPrincipal actor, String clientIp);

    /** What this instance has and has not sent. */
    SyncView.Status status();
}
