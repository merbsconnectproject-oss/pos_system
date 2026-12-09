package gh.giftedlabs.pos.recovery;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

/**
 * The head office recovery kit: everything a new computer needs to become this
 * head office again, locked with a passphrase the owner chooses.
 *
 * <p>Off-site backups are encrypted with a key that exists only on the owner's
 * computer. If that computer is lost, so is the only way to read them — the
 * backups are there and nobody can open them. The kit is that key, the cloud
 * keys that reach the backups, and which outlet this computer was, so a new
 * one can restore the latest backup instead of starting again.
 *
 * <p>The file is JSON so that it says what it is when opened, but everything
 * secret is inside the ciphertext: PBKDF2-HMAC-SHA256 stretches the passphrase
 * into an AES-256-GCM key, and the header is authenticated with it, so a file
 * edited by hand is refused rather than misread.
 *
 * <p>Plain Java and Jackson only: the recovery tool runs on a computer with no
 * database and no application started, from the same jar.
 */
public final class RecoveryKit {

    public static final String FORMAT = "radiance-recovery-kit";
    public static final int VERSION = 1;
    public static final String EXTENSION = ".radiance-recovery";

    /** Long enough that a stolen file cannot simply be guessed open. */
    public static final int MINIMUM_PASSPHRASE = 12;

    // OWASP's 2023 figure for PBKDF2-HMAC-SHA256. About a second on a till,
    // once, when the kit is made and when it is opened.
    private static final int ITERATIONS = 600_000;
    private static final String KDF = "PBKDF2WithHmacSHA256";
    private static final byte[] HEADER = (FORMAT + ":" + VERSION).getBytes(StandardCharsets.US_ASCII);

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    private RecoveryKit() {
    }

    /** What the kit holds. Every field is needed to restore; none is optional. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Contents(
            int version,
            String issuedAt,
            Business business,
            Outlet outlet,
            String terminalCode,
            Cloud cloud,
            String syncEncryptionKey,
            String backupEncryptionKey) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Business(String name, String workspace) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Outlet(UUID id, String code, String name) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Cloud(String endpoint, String bucket, String region, String prefix,
                        String accessKeyId, String secretAccessKey) {
    }

    /** The passphrase was wrong, or the file is damaged — the two cannot be told apart, by design. */
    public static final class Refused extends RuntimeException {
        public Refused(String message) {
            super(message);
        }
    }

    public static byte[] seal(Contents contents, char[] passphrase) {
        if (passphrase == null || passphrase.length < MINIMUM_PASSPHRASE) {
            throw new IllegalArgumentException(
                    "Choose a passphrase of at least %d characters".formatted(MINIMUM_PASSPHRASE));
        }
        try {
            byte[] salt = random(16);
            byte[] nonce = random(12);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key(passphrase, salt, ITERATIONS), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(HEADER);
            byte[] sealed = cipher.doFinal(JSON.writeValueAsBytes(contents));

            ObjectNode file = JSON.createObjectNode();
            file.put("format", FORMAT);
            file.put("version", VERSION);
            file.put("note", "Head office recovery kit. Locked with the owner's passphrase. "
                    + "Keep it offline; whoever opens it can read every backup.");
            file.put("kdf", KDF);
            file.put("iterations", ITERATIONS);
            file.put("salt", Base64.getEncoder().encodeToString(salt));
            file.put("nonce", Base64.getEncoder().encodeToString(nonce));
            file.put("ciphertext", Base64.getEncoder().encodeToString(sealed));
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(file);
        } catch (Exception failed) {
            throw new IllegalStateException("The recovery kit could not be sealed", failed);
        }
    }

    public static Contents open(byte[] file, char[] passphrase) {
        JsonNode envelope;
        try {
            envelope = JSON.readTree(file);
        } catch (Exception unreadable) {
            throw new Refused("This is not a Radiance recovery kit.");
        }
        if (envelope == null || !FORMAT.equals(envelope.path("format").asText())) {
            throw new Refused("This is not a Radiance recovery kit.");
        }
        if (envelope.path("version").asInt() != VERSION || !KDF.equals(envelope.path("kdf").asText())) {
            throw new Refused("This recovery kit was made by a newer Radiance POS. Install the latest version first.");
        }
        int iterations = envelope.path("iterations").asInt();
        if (iterations < 100_000 || iterations > 10_000_000) {
            throw new Refused("This recovery kit is damaged.");
        }
        try {
            byte[] salt = Base64.getDecoder().decode(envelope.path("salt").asText());
            byte[] nonce = Base64.getDecoder().decode(envelope.path("nonce").asText());
            byte[] sealed = Base64.getDecoder().decode(envelope.path("ciphertext").asText());
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(passphrase, salt, iterations), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(HEADER);
            Contents contents = JSON.readValue(cipher.doFinal(sealed), Contents.class);
            if (contents.cloud() == null || contents.backupEncryptionKey() == null || contents.outlet() == null) {
                throw new Refused("This recovery kit is incomplete.");
            }
            return contents;
        } catch (AEADBadTagException wrong) {
            throw new Refused("The passphrase is wrong, or the recovery kit is damaged.");
        } catch (Refused refused) {
            throw refused;
        } catch (IllegalArgumentException | GeneralSecurityException | java.io.IOException damaged) {
            throw new Refused("This recovery kit is damaged.");
        }
    }

    private static SecretKeySpec key(char[] passphrase, byte[] salt, int iterations) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(passphrase, salt, iterations, 256);
        try {
            byte[] key = SecretKeyFactory.getInstance(KDF).generateSecret(spec).getEncoded();
            try {
                return new SecretKeySpec(key, "AES");
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        } finally {
            spec.clearPassword();
        }
    }

    private static byte[] random(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }
}
