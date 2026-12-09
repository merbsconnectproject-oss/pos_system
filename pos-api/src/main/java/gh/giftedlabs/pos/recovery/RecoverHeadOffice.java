package gh.giftedlabs.pos.recovery;

import gh.giftedlabs.pos.config.PosProperties;
import gh.giftedlabs.pos.service.impl.OffsiteStore;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The recovery tool the installers call on a new computer — no database, no
 * application running, no Spring. Run from the installed jar:
 *
 * <pre>
 * java -cp radiance-pos.jar -Dloader.main=gh.giftedlabs.pos.recovery.RecoverHeadOffice \
 *      org.springframework.boot.loader.launch.PropertiesLauncher open  KIT OUT.values
 * java ... fetch KIT OUT.dump
 * </pre>
 *
 * <p>The passphrase comes from {@code RADIANCE_KIT_PASSPHRASE}, never the
 * command line, where every other user of the computer could read it.
 *
 * <p>{@code open} writes the kit as {@code NAME=value} lines for the installer
 * to put in its own configuration. {@code fetch} downloads and decrypts head
 * office's newest off-site backup.
 *
 * <p>Exit codes: 0 done, 2 usage, 3 passphrase wrong or kit damaged, 4 no
 * backup head office's key can open, 1 anything else (the cloud unreachable).
 */
public final class RecoverHeadOffice {

    static final int USAGE = 2;
    static final int REFUSED = 3;
    static final int NO_BACKUP = 4;

    /** Every computer in the business backs up to the same place; look this far back for ours. */
    private static final int MOST_TRIED = 60;

    private RecoverHeadOffice() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv("RADIANCE_KIT_PASSPHRASE"), new OffsiteStore()));
    }

    static int run(String[] args, String passphrase, OffsiteStore store) {
        if (args.length != 3 || !List.of("open", "fetch").contains(args[0])) {
            System.err.println("usage: open|fetch KIT OUTPUT   (passphrase in RADIANCE_KIT_PASSPHRASE)");
            return USAGE;
        }
        if (passphrase == null || passphrase.isEmpty()) {
            System.err.println("Set RADIANCE_KIT_PASSPHRASE to the kit's passphrase.");
            return USAGE;
        }
        try {
            RecoveryKit.Contents kit = RecoveryKit.open(Files.readAllBytes(Path.of(args[1])), passphrase.toCharArray());
            Path output = Path.of(args[2]);
            if ("open".equals(args[0])) {
                writePrivately(output, values(kit).getBytes(StandardCharsets.UTF_8));
                System.out.println("Opened the recovery kit for " + kit.business().name() + ".");
            } else {
                String restored = fetchLatest(kit, store, output, store::download);
                if (restored == null) {
                    System.err.println("No backup in the cloud could be opened with this head office's key.");
                    return NO_BACKUP;
                }
                System.out.println(restored);
            }
            return 0;
        } catch (RecoveryKit.Refused refused) {
            System.err.println(refused.getMessage());
            return REFUSED;
        } catch (Exception failed) {
            System.err.println("Recovery failed: " + failed.getMessage());
            return 1;
        }
    }

    /** One line per value; the installers split on the first '='. */
    static String values(RecoveryKit.Contents kit) {
        Map<String, String> lines = new LinkedHashMap<>();
        lines.put("BUSINESS_NAME", kit.business().name());
        lines.put("OUTLET_ID", String.valueOf(kit.outlet().id()));
        lines.put("OUTLET_CODE", kit.outlet().code());
        lines.put("OUTLET_NAME", kit.outlet().name());
        lines.put("TERMINAL_CODE", kit.terminalCode());
        lines.put("OFFSITE_ENDPOINT", kit.cloud().endpoint());
        lines.put("OFFSITE_BUCKET", kit.cloud().bucket());
        lines.put("OFFSITE_REGION", kit.cloud().region());
        lines.put("OFFSITE_PREFIX", kit.cloud().prefix());
        lines.put("OFFSITE_ACCESS_KEY_ID", kit.cloud().accessKeyId());
        lines.put("OFFSITE_SECRET_ACCESS_KEY", kit.cloud().secretAccessKey());
        lines.put("SYNC_ENCRYPTION_KEY", kit.syncEncryptionKey());
        lines.put("BACKUP_ENCRYPTION_KEY", kit.backupEncryptionKey());

        StringBuilder out = new StringBuilder();
        lines.forEach((name, value) -> {
            String text = value == null ? "" : value;
            // A line break inside a value would forge the next line.
            if (text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
                throw new RecoveryKit.Refused("This recovery kit is damaged.");
            }
            out.append(name).append('=').append(text).append('\n');
        });
        return out.toString();
    }

    /**
     * The newest backup this head office's key opens, decrypted to {@code output}.
     *
     * <p>Not simply the newest backup. Every computer in the business backs up
     * to the same bucket under the same naming, each with its own key, so the
     * newest file is as likely to be a branch's. One that will not decrypt is
     * someone else's and is passed over.
     *
     * @return the backup's name, or null when none could be opened
     */
    static String fetchLatest(RecoveryKit.Contents kit, OffsiteStore store, Path output,
                              Downloader download) throws IOException {
        PosProperties.Offsite cloud = new PosProperties.Offsite(
                blank(kit.cloud().endpoint()), blank(kit.cloud().bucket()), blank(kit.cloud().accessKeyId()),
                blank(kit.cloud().secretAccessKey()),
                kit.cloud().region() == null || kit.cloud().region().isBlank() ? "auto" : kit.cloud().region(),
                blank(kit.cloud().prefix()));
        byte[] key = backupKey(kit.backupEncryptionKey());

        List<String> candidates = new ArrayList<>(store.list("pos-", cloud).stream()
                .filter(name -> name.matches("pos-\\d{8}-\\d{6}\\.dump\\.enc")).toList());
        candidates.sort(java.util.Comparator.reverseOrder());

        Path scratch = Files.createTempFile(output.toAbsolutePath().getParent(), "recovery-", ".enc");
        try {
            for (String name : candidates.subList(0, Math.min(MOST_TRIED, candidates.size()))) {
                // The S3 client writes a new file and refuses one that exists.
                Files.deleteIfExists(scratch);
                download.accept(name, scratch, cloud);
                byte[] clear = decrypt(Files.readAllBytes(scratch), key);
                if (clear == null) continue;
                writePrivately(output, clear);
                return name;
            }
            return null;
        } finally {
            Files.deleteIfExists(scratch);
        }
    }

    @FunctionalInterface
    interface Downloader {
        void accept(String name, Path target, PosProperties.Offsite cloud) throws IOException;
    }

    /** The {@code POSENC1} format {@code BackupServiceImpl} writes; null when this key did not write it. */
    static byte[] decrypt(byte[] payload, byte[] key) {
        byte[] magic = "POSENC1".getBytes(StandardCharsets.US_ASCII);
        if (payload.length < magic.length + 12 + 16 || !Arrays.equals(magic, Arrays.copyOf(payload, magic.length))) {
            return null;
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(128, Arrays.copyOfRange(payload, magic.length, magic.length + 12)));
            return cipher.doFinal(payload, magic.length + 12, payload.length - magic.length - 12);
        } catch (AEADBadTagException notOurs) {
            return null;
        } catch (Exception failed) {
            throw new IllegalStateException("A backup could not be decrypted", failed);
        }
    }

    static byte[] backupKey(String encoded) {
        String text = encoded == null ? "" : encoded.trim();
        byte[] key = text.matches("[0-9a-fA-F]{64}") ? HexFormat.of().parseHex(text) : Base64.getDecoder().decode(text);
        if (key.length != 32) throw new RecoveryKit.Refused("This recovery kit is damaged.");
        return key;
    }

    private static String blank(String value) {
        return value == null ? "" : value;
    }

    /** Readable by whoever ran the tool and nobody else, where the file system can say so. */
    private static void writePrivately(Path target, byte[] body) throws IOException {
        Files.deleteIfExists(target);
        try {
            Files.createFile(target, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException windows) {
            Files.createFile(target); // ProgramData's own ACLs protect it there
        }
        Files.write(target, body);
    }
}
