package gh.giftedlabs.pos.dto;

/**
 * The owner types the word, so a stray click cannot wipe a catalogue, and
 * gives their PIN or password, so an unattended session cannot either.
 */
public record CatalogueResetRequest(String confirmation, String secret) {

    public static final String PHRASE = "RESET";
}
