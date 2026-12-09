package gh.giftedlabs.pos.recovery;

import gh.giftedlabs.pos.config.PosProperties;
import gh.giftedlabs.pos.service.impl.OffsiteStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Head office recovery kit")
class RecoveryKitTest {

    static final String HEAD_OFFICE_KEY = Base64.getEncoder().encodeToString(bytes(32, 1));
    static final String BRANCH_KEY = Base64.getEncoder().encodeToString(bytes(32, 2));
    static final char[] PASSPHRASE = "correct horse battery".toCharArray();

    static RecoveryKit.Contents contents() {
        return new RecoveryKit.Contents(1, "2026-12-03T10:00:00Z",
                new RecoveryKit.Business("Radiance Enterprise", "radiance-live"),
                new RecoveryKit.Outlet(UUID.fromString("21cdee78-c9d4-4c7a-9195-d55626263c86"), "HQ", "Head Office"),
                "01",
                new RecoveryKit.Cloud("https://r2.example", "bucket", "auto", "radiance-live", "AKIA", "secret"),
                "sync-key", HEAD_OFFICE_KEY);
    }

    @Nested
    @DisplayName("the file")
    class File {

        @Test
        @DisplayName("opens with its passphrase to exactly what was sealed")
        void roundTrips() {
            byte[] kit = RecoveryKit.seal(contents(), PASSPHRASE);
            assertEquals(contents(), RecoveryKit.open(kit, PASSPHRASE));
        }

        @Test
        @DisplayName("carries no secret in the clear")
        void secretsAreSealed() {
            String kit = new String(RecoveryKit.seal(contents(), PASSPHRASE), StandardCharsets.UTF_8);
            for (String secret : List.of("secret", "AKIA", HEAD_OFFICE_KEY, "sync-key", "bucket")) {
                assertFalse(kit.contains("\"" + secret + "\""), secret + " is readable in the file");
            }
            assertTrue(kit.contains("radiance-recovery-kit"), "the file still says what it is");
        }

        @Test
        @DisplayName("refuses a wrong passphrase without saying anything else")
        void refusesWrongPassphrase() {
            byte[] kit = RecoveryKit.seal(contents(), PASSPHRASE);
            RecoveryKit.Refused refused = assertThrows(RecoveryKit.Refused.class,
                    () -> RecoveryKit.open(kit, "correct horse battery!".toCharArray()));
            assertTrue(refused.getMessage().contains("passphrase is wrong"));
        }

        @Test
        @DisplayName("refuses a file edited by hand")
        void refusesTampering() {
            String kit = new String(RecoveryKit.seal(contents(), PASSPHRASE), StandardCharsets.UTF_8);
            String edited = kit.replace("\"iterations\" : 600000", "\"iterations\" : 600001");
            assertNotEquals(kit, edited);
            assertThrows(RecoveryKit.Refused.class,
                    () -> RecoveryKit.open(edited.getBytes(StandardCharsets.UTF_8), PASSPHRASE));
            assertThrows(RecoveryKit.Refused.class,
                    () -> RecoveryKit.open("{\"format\":\"something-else\"}".getBytes(StandardCharsets.UTF_8), PASSPHRASE));
        }

        @Test
        @DisplayName("will not be sealed with a short passphrase")
        void refusesShortPassphrase() {
            assertThrows(IllegalArgumentException.class, () -> RecoveryKit.seal(contents(), "short".toCharArray()));
        }
    }

    @Nested
    @DisplayName("the recovery tool")
    class Tool {

        @Test
        @DisplayName("writes the kit as one NAME=value line each, for the installers")
        void writesValues(@TempDir Path dir) throws Exception {
            Path kit = dir.resolve("kit");
            Files.write(kit, RecoveryKit.seal(contents(), PASSPHRASE));
            Path out = dir.resolve("values");

            assertEquals(0, RecoverHeadOffice.run(new String[] {"open", kit.toString(), out.toString()},
                    new String(PASSPHRASE), new MapStore(Map.of())));
            String values = Files.readString(out);
            assertTrue(values.contains("OUTLET_ID=21cdee78-c9d4-4c7a-9195-d55626263c86\n"));
            assertTrue(values.contains("BACKUP_ENCRYPTION_KEY=" + HEAD_OFFICE_KEY + "\n"));
            assertTrue(values.contains("OFFSITE_PREFIX=radiance-live\n"));
        }

        @Test
        @DisplayName("says the passphrase is wrong with its own exit code")
        void wrongPassphraseExitCode(@TempDir Path dir) throws Exception {
            Path kit = dir.resolve("kit");
            Files.write(kit, RecoveryKit.seal(contents(), PASSPHRASE));
            assertEquals(RecoverHeadOffice.REFUSED, RecoverHeadOffice.run(
                    new String[] {"open", kit.toString(), dir.resolve("v").toString()}, "not it at all", new MapStore(Map.of())));
            assertFalse(Files.exists(dir.resolve("v")));
        }

        /**
         * Every computer in the business backs up to one bucket under one naming
         * scheme. The newest file was a branch's, which head office's key cannot
         * open; restoring "the latest backup" naively would fail, or worse.
         */
        @Test
        @DisplayName("restores head office's newest backup, passing over a newer one from a branch")
        void fetchesNewestOwnBackup(@TempDir Path dir) throws Exception {
            Map<String, byte[]> bucket = new HashMap<>();
            bucket.put("pos-20261201-100000.dump.enc", encrypt("older head office".getBytes(), HEAD_OFFICE_KEY));
            bucket.put("pos-20261202-100000.dump.enc", encrypt("newest head office".getBytes(), HEAD_OFFICE_KEY));
            bucket.put("pos-20261203-100000.dump.enc", encrypt("a branch's".getBytes(), BRANCH_KEY));
            bucket.put("pos-20261204-100000.dump", "unencrypted local copy".getBytes());
            Path kit = dir.resolve("kit");
            Files.write(kit, RecoveryKit.seal(contents(), PASSPHRASE));
            Path dump = dir.resolve("restore.dump");

            assertEquals(0, RecoverHeadOffice.run(new String[] {"fetch", kit.toString(), dump.toString()},
                    new String(PASSPHRASE), new MapStore(bucket)));
            assertEquals("newest head office", Files.readString(dump));
            try (var left = Files.list(dir)) {
                assertEquals(List.of("kit", "restore.dump"), left.map(path -> path.getFileName().toString()).sorted().toList(),
                        "no encrypted scratch copy is left behind");
            }
        }

        @Test
        @DisplayName("says so when no backup is head office's")
        void noOwnBackup(@TempDir Path dir) throws Exception {
            Path kit = dir.resolve("kit");
            Files.write(kit, RecoveryKit.seal(contents(), PASSPHRASE));
            Map<String, byte[]> bucket = Map.of("pos-20261203-100000.dump.enc", encrypt("x".getBytes(), BRANCH_KEY));
            assertEquals(RecoverHeadOffice.NO_BACKUP, RecoverHeadOffice.run(
                    new String[] {"fetch", kit.toString(), dir.resolve("d").toString()},
                    new String(PASSPHRASE), new MapStore(bucket)));
        }
    }

    /** The bucket as a map. */
    static class MapStore extends OffsiteStore {
        private final Map<String, byte[]> objects;

        MapStore(Map<String, byte[]> objects) {
            this.objects = objects;
        }

        @Override
        public List<String> list(String prefix, PosProperties.Offsite config) {
            return objects.keySet().stream().filter(key -> key.startsWith(prefix)).sorted().toList();
        }

        @Override
        public void download(String name, Path target, PosProperties.Offsite config) {
            try {
                // As the S3 client does: a new file, never over an existing one.
                Files.write(target, objects.get(name), java.nio.file.StandardOpenOption.CREATE_NEW);
            } catch (java.io.IOException failed) {
                throw new IllegalStateException(failed);
            }
        }
    }

    /** As {@code BackupServiceImpl} writes it: POSENC1, nonce, AES-GCM. */
    static byte[] encrypt(byte[] clear, String key) throws Exception {
        byte[] nonce = bytes(12, 9);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(Base64.getDecoder().decode(key), "AES"),
                new GCMParameterSpec(128, nonce));
        byte[] sealed = cipher.doFinal(clear);
        byte[] out = new byte[7 + 12 + sealed.length];
        System.arraycopy("POSENC1".getBytes(StandardCharsets.US_ASCII), 0, out, 0, 7);
        System.arraycopy(nonce, 0, out, 7, 12);
        System.arraycopy(sealed, 0, out, 19, sealed.length);
        return out;
    }

    static byte[] bytes(int length, int seed) {
        byte[] out = new byte[length];
        new SecureRandom(new byte[] {(byte) seed}).nextBytes(out);
        for (int i = 0; i < length; i++) out[i] ^= (byte) seed;
        return out;
    }
}
