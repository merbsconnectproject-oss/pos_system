package gh.giftedlabs.pos.dto;

/** Going live is permanent, so it takes the owner's PIN or password too. */
public record GoLiveRequest(String secret) {
}
