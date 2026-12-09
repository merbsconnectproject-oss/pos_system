package gh.giftedlabs.pos.service.impl;

import gh.giftedlabs.pos.config.PosProperties;
import gh.giftedlabs.pos.entity.BusinessSettings;
import gh.giftedlabs.pos.entity.Outlet;
import gh.giftedlabs.pos.recovery.RecoveryKit;
import gh.giftedlabs.pos.repository.BusinessSettingsRepository;
import gh.giftedlabs.pos.repository.OutletRepository;
import gh.giftedlabs.pos.repository.UserRepository;
import gh.giftedlabs.pos.security.PosPrincipal;
import gh.giftedlabs.pos.service.AuditService;
import gh.giftedlabs.pos.service.DeploymentRoleService;
import gh.giftedlabs.pos.service.RecoveryKitService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.util.Map;

@Service
public class RecoveryKitServiceImpl implements RecoveryKitService {

    private final PosProperties properties;
    private final OffsiteStore store;
    private final Environment environment;
    private final OutletRepository outlets;
    private final BusinessSettingsRepository settings;
    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final DeploymentRoleService roles;
    private final AuditService audit;
    private final Clock clock;

    public RecoveryKitServiceImpl(PosProperties properties, OffsiteStore store, Environment environment,
                                  OutletRepository outlets, BusinessSettingsRepository settings,
                                  UserRepository users,
                                  @Qualifier("passwordEncoder") PasswordEncoder passwords,
                                  DeploymentRoleService roles, AuditService audit, Clock clock) {
        this.properties = properties;
        this.store = store;
        this.environment = environment;
        this.outlets = outlets;
        this.settings = settings;
        this.users = users;
        this.passwords = passwords;
        this.roles = roles;
        this.audit = audit;
        this.clock = clock;
    }

    @Override
    public Issued issue(String passphrase, String currentPassword, PosPrincipal actor, String clientIp) {
        roles.requireHeadOffice("Making a recovery kit");

        var user = actor == null || actor.userId() == null ? null : users.findById(actor.userId()).orElse(null);
        if (user == null || currentPassword == null || !passwords.matches(currentPassword, user.getPasswordHash())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Your password is not correct.");
        }
        if (passphrase == null || passphrase.length() < RecoveryKit.MINIMUM_PASSPHRASE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Choose a passphrase of at least %d characters.".formatted(RecoveryKit.MINIMUM_PASSPHRASE));
        }

        // A kit without these restores nothing, and would be found out only on
        // the day it is needed.
        PosProperties.Offsite offsite = properties.backup().offsite();
        String backupKey = environment.getProperty("POS_BACKUP_ENCRYPTION_KEY", "").trim();
        if (!offsite.isConfigured() || backupKey.isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Cloud backups are not set up on this computer, so there is nothing a recovery kit could "
                            + "restore. Set up cloud storage first.");
        }
        String code = properties.deployment().outletCode();
        Outlet outlet = code == null || code.isBlank() ? null : outlets.findByCodeIgnoreCase(code).orElse(null);
        if (outlet == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This computer's store (outlet code \"%s\") was not found.".formatted(code));
        }
        String business = settings.findById(BusinessSettings.SINGLETON_ID)
                .map(BusinessSettings::getCompanyName).filter(name -> !name.isBlank()).orElse(outlet.getName());

        RecoveryKit.Contents contents = new RecoveryKit.Contents(
                RecoveryKit.VERSION, clock.instant().toString(),
                new RecoveryKit.Business(business, offsite.prefix().isBlank() ? offsite.bucket() : offsite.prefix()),
                new RecoveryKit.Outlet(outlet.getId(), outlet.getCode(), outlet.getName()),
                properties.deployment().terminalCode(),
                new RecoveryKit.Cloud(offsite.endpoint(), offsite.bucket(), offsite.region(), offsite.prefix(),
                        offsite.accessKeyId(), offsite.secretAccessKey()),
                store.syncEncryptionKey(), backupKey);
        byte[] body = RecoveryKit.seal(contents, passphrase.toCharArray());

        // BR-15: who took the keys away, and when — never the keys.
        audit.record(actor.userId(), "RECOVERY_KIT_ISSUED", "outlet", outlet.getId(), null,
                Map.of("outletCode", outlet.getCode(), "bucket", offsite.bucket()),
                outlet.getId(), null, clientIp);

        String safe = business.replaceAll("[^A-Za-z0-9._-]+", "-").replaceAll("^-+|-+$", "");
        return new Issued((safe.isBlank() ? "Radiance" : safe) + "-head-office" + RecoveryKit.EXTENSION, body);
    }
}
