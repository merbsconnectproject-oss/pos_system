package gh.giftedlabs.pos.service.impl;

import gh.giftedlabs.pos.TestcontainersConfiguration;
import gh.giftedlabs.pos.entity.Outlet;
import gh.giftedlabs.pos.entity.User;
import gh.giftedlabs.pos.recovery.RecoveryKit;
import gh.giftedlabs.pos.repository.OutletRepository;
import gh.giftedlabs.pos.repository.UserRepository;
import gh.giftedlabs.pos.rules.Role;
import gh.giftedlabs.pos.security.PosPrincipal;
import gh.giftedlabs.pos.service.RecoveryKitService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** In this package for the same reason as {@link OutletEnrollmentTest}: the sync key is package-private. */
@Import({TestcontainersConfiguration.class, OutletEnrollmentTest.InMemoryBucket.class})
@SpringBootTest
@TestPropertySource(properties = {
        "pos.backup.offsite.bucket=test-bucket",
        "pos.backup.offsite.access-key-id=AKIATEST",
        "pos.backup.offsite.secret-access-key=secret-shhh",
        "pos.backup.offsite.region=auto",
        "pos.backup.offsite.prefix=radiance-live",
        "pos.backup.enabled=false",
        "pos.deployment.outlet-code=RKHO",
        "POS_BACKUP_ENCRYPTION_KEY=aGVhZC1vZmZpY2UtYmFja3VwLWtleS0zMi1ieXRlcyE=",
})
@DisplayName("Head office recovery kit, issued")
class RecoveryKitServiceTest {

    @Autowired RecoveryKitService kits;
    @Autowired OutletRepository outlets;
    @Autowired UserRepository users;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("passwordEncoder") PasswordEncoder passwords;
    @Autowired JdbcTemplate jdbc;

    private PosPrincipal owner;
    private UUID outletId;

    @BeforeEach
    void seed() {
        outletId = outlets.findByCodeIgnoreCase("RKHO")
                .orElseGet(() -> outlets.save(new Outlet("RKHO", "Head Office"))).getId();
        String run = UUID.randomUUID().toString().substring(0, 6);
        User account = new User("kit-" + run, "Kit Owner", passwords.encode("owner-password"));
        account.assignRole(Role.OWNER);
        account.assignOutlet(outletId);
        owner = new PosPrincipal(users.save(account).getId(), account.getUsername(), outletId, Instant.now());
    }

    @Test
    @DisplayName("holds what a new computer needs to read this head office's backups")
    void holdsTheKeys() {
        RecoveryKitService.Issued issued = kits.issue("a long enough phrase", "owner-password", owner, "127.0.0.1");
        RecoveryKit.Contents kit = RecoveryKit.open(issued.body(), "a long enough phrase".toCharArray());

        assertEquals("aGVhZC1vZmZpY2UtYmFja3VwLWtleS0zMi1ieXRlcyE=", kit.backupEncryptionKey());
        assertEquals(OutletEnrollmentTest.SYNC_KEY, kit.syncEncryptionKey());
        assertEquals("secret-shhh", kit.cloud().secretAccessKey());
        assertEquals("radiance-live", kit.cloud().prefix());
        assertEquals(outletId, kit.outlet().id());
        assertTrue(issued.filename().endsWith("-head-office.radiance-recovery"), issued.filename());
    }

    @Test
    @DisplayName("asks for the signed-in person's password, so an unattended till is not enough")
    void needsPassword() {
        ResponseStatusException refused = assertThrows(ResponseStatusException.class,
                () -> kits.issue("a long enough phrase", "wrong", owner, "127.0.0.1"));
        assertEquals(403, refused.getStatusCode().value());
    }

    @Test
    @DisplayName("refuses a short passphrase")
    void needsLongPassphrase() {
        ResponseStatusException refused = assertThrows(ResponseStatusException.class,
                () -> kits.issue("short", "owner-password", owner, "127.0.0.1"));
        assertEquals(400, refused.getStatusCode().value());
    }

    @Test
    @DisplayName("BR-15 · is audited, without a single key in the entry")
    void auditedWithoutSecrets() {
        kits.issue("a long enough phrase", "owner-password", owner, "127.0.0.1");
        String entry = jdbc.queryForObject("""
                select after_json::text from audit_log
                where action = 'RECOVERY_KIT_ISSUED' and actor_id = ? order by created_at desc limit 1
                """, String.class, owner.userId());
        assertNotNull(entry);
        for (String secret : new String[] {"secret-shhh", "AKIATEST", OutletEnrollmentTest.SYNC_KEY,
                "aGVhZC1vZmZpY2UtYmFja3VwLWtleS0zMi1ieXRlcyE=", "a long enough phrase"}) {
            assertFalse(entry.contains(secret), entry);
        }
    }
}
