package gh.giftedlabs.pos.service;

/**
 * Something just happened that the owner should see tonight rather than at the
 * next interval — a shift closed, say. Acted on after the transaction commits,
 * on another thread, so nothing that raises it ever waits on the network.
 *
 * @param reason what happened, for the log
 */
public record CloudSyncRequested(String reason) {
}
