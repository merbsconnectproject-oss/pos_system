package gh.giftedlabs.pos.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import gh.giftedlabs.pos.config.PosProperties;
import gh.giftedlabs.pos.dto.OutletConfig;
import gh.giftedlabs.pos.dto.SettingsView;
import gh.giftedlabs.pos.dto.OutletEnrollment;
import gh.giftedlabs.pos.dto.SyncView;
import gh.giftedlabs.pos.entity.*;
import gh.giftedlabs.pos.exception.OutletNotFoundException;
import gh.giftedlabs.pos.repository.*;
import gh.giftedlabs.pos.rules.Permission;
import gh.giftedlabs.pos.rules.Role;
import gh.giftedlabs.pos.security.PosPrincipal;
import gh.giftedlabs.pos.service.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Channel 1 — configuration, owner → shop.
 *
 * <p>The owner is the authority and a shop never writes any of this back. That is
 * the whole design: with one writer there is no conflict to resolve, and setting
 * a second shop up is a button rather than an afternoon of retyping.
 *
 * <p>A pull is re-runnable. Once-only would leave the owner editing the tax rate
 * in three places and the copies drifting apart in silence.
 */
@Component
public class ConfigurationChannel {

    private static final Logger log = LoggerFactory.getLogger(ConfigurationChannel.class);

    private final OffsiteStore store;
    private final PosProperties properties;
    private final ObjectMapper json;
    private final NamedParameterJdbcTemplate jdbc;
    private final OutletRepository outlets;
    private final UserRepository users;
    private final ProductRepository products;
    private final ProductOutletRepository assignments;
    private final ProductOutletPriceRepository outletPrices;
    private final BusinessSettingsRepository settings;
    private final AuditService audit;
    private final Clock clock;

    private volatile Instant lastPulledAt;

    private final gh.giftedlabs.pos.service.RolePermissionService roleGrants;

    private final gh.giftedlabs.pos.repository.OutletSettingsRepository outletSettings;

    public ConfigurationChannel(OffsiteStore store, PosProperties properties, ObjectMapper json,
                                NamedParameterJdbcTemplate jdbc, OutletRepository outlets,
                                UserRepository users, ProductRepository products,
                                ProductOutletRepository assignments,
                                ProductOutletPriceRepository outletPrices,
                                BusinessSettingsRepository settings, AuditService audit, Clock clock,
                                gh.giftedlabs.pos.service.RolePermissionService roleGrants,
                                gh.giftedlabs.pos.repository.OutletSettingsRepository outletSettings) {
        this.outletSettings = outletSettings;
        this.store = store;
        this.properties = properties;
        this.json = json;
        this.jdbc = jdbc;
        this.outlets = outlets;
        this.users = users;
        this.products = products;
        this.assignments = assignments;
        this.outletPrices = outletPrices;
        this.settings = settings;
        this.audit = audit;
        this.clock = clock;
        this.roleGrants = roleGrants;
    }

    Instant lastPulledAt() {
        return lastPulledAt;
    }

    // --- publish ------------------------------------------------------------

    @Transactional(readOnly = true)
    public SyncView.Configuration publish(UUID outletId, PosPrincipal actor, String clientIp) {
        PosProperties.Offsite offsite = properties.backup().offsite();
        requireBucket(offsite);

        Outlet outlet = outlets.findById(outletId)
                .orElseThrow(() -> new OutletNotFoundException(outletId));
        OutletConfig config = build(outlet);
        return upload(outlet, config, fingerprint(config), actor, clientIp, offsite);
    }

    /**
     * Head office, on the timer: republish every branch whose configuration has
     * changed since it was last published.
     *
     * <p>Only branches published before — publishing a store for the first time
     * is a decision, and stays a button. After that the owner should not have to
     * remember to press it after every price change, and a branch should not
     * trade on yesterday's prices because nobody did.
     *
     * <p>"Changed" is the payload's fingerprint, not a timestamp, so nothing has
     * to remember to mark itself dirty: a price, a staff PIN, a reorder level,
     * a tax rate — anything that would reach the branch is caught.
     */
    @Transactional(readOnly = true)
    public List<SyncView.Configuration> publishChanged(PosPrincipal actor) {
        PosProperties.Offsite offsite = properties.backup().offsite();
        if (!offsite.isConfigured() || properties.deployment().isConsolidator() || !publishesHere()) {
            return List.of();
        }
        List<UUID> published = jdbc.getJdbcTemplate().queryForList("""
                select distinct a.entity_id from audit_log a join outlet o on o.id = a.entity_id
                where a.action = 'CONFIG_PUBLISHED' and o.is_active
                """, UUID.class);

        List<SyncView.Configuration> sent = new ArrayList<>();
        for (UUID outletId : published) {
            Outlet outlet = outlets.findById(outletId).orElse(null);
            if (outlet == null) continue;
            OutletConfig config = build(outlet);
            String fingerprint = fingerprint(config);
            if (fingerprint.equals(lastFingerprint(outletId))) continue;
            // One branch's failure must not keep the others on old prices.
            try {
                sent.add(upload(outlet, config, fingerprint, actor, null, offsite));
            } catch (RuntimeException failed) {
                log.warn("Cloud Sync: could not republish {} — {}", outlet.getCode(), failed.getMessage());
            }
        }
        return sent;
    }

    /**
     * Everything is put in a fixed order — staff and products by id, roles and
     * barcodes alphabetically — so the same configuration always serialises to
     * the same bytes, and the fingerprint changes only when the content does.
     */
    private OutletConfig build(Outlet outlet) {
        UUID outletId = outlet.getId();
        BusinessSettings profile = settings.findById(BusinessSettings.SINGLETON_ID).orElse(null);
        // The sections head office set apart for this outlet, laid over the
        // default. Another outlet's change leaves this fingerprint alone, so
        // only the outlet that changed is published again.
        gh.giftedlabs.pos.entity.OutletSettings own = outletSettings.findById(outletId).orElse(null);

        List<OutletConfig.Staff> staff = users.findAll().stream()
                .filter(user -> user.getOutletIds().contains(outletId))
                .sorted(Comparator.comparing(User::getId))
                .map(this::toStaff)
                .toList();

        Map<UUID, ProductOutletPrice> overrides = outletPrices.findByOutletId(outletId).stream()
                .collect(Collectors.toMap(ProductOutletPrice::getProductId, price -> price));

        Map<UUID, OutletConfig.CatalogueItem.Stock> stock = stockAt(outlet);

        List<UUID> carried = assignments.productIdsAt(outletId);
        List<OutletConfig.CatalogueItem> catalogue = products.findAllById(carried).stream()
                .sorted(Comparator.comparing(Product::getId))
                .map(product -> toItem(product, overrides.get(product.getId()), stock.get(product.getId())))
                .toList();

        return new OutletConfig(
                OutletConfig.VERSION, clock.instant().toString(),
                toOutlet(outlet), toBusiness(profile, own), toThresholds(profile, own),
                staff, catalogue, rolePermissions(), toReceipts(profile, own));
    }

    /**
     * Role to codes, both sorted, so an unchanged matrix fingerprints the same.
     * Every role is named, even one with nothing granted: a role left out would
     * mean "keep your own" at the branch, and a revoke would never arrive.
     */
    private Map<String, List<String>> rolePermissions() {
        Map<String, List<String>> matrix = new TreeMap<>();
        for (gh.giftedlabs.pos.rules.Role role : gh.giftedlabs.pos.rules.Role.values()) {
            matrix.put(role.key(), new ArrayList<>());
        }
        jdbc.getJdbcTemplate().query(
                "select role_key, permission_code from role_permission order by role_key, permission_code",
                (java.sql.ResultSet row) -> {
                    matrix.computeIfAbsent(row.getString(1), role -> new ArrayList<>()).add(row.getString(2));
                });
        return matrix;
    }

    private SyncView.Configuration upload(Outlet outlet, OutletConfig config, String fingerprint,
                                          PosPrincipal actor, String clientIp,
                                          PosProperties.Offsite offsite) {
        String key = "config/%s.json".formatted(outlet.getCode());
        store.putBytes(write(config), key, "application/json", offsite);
        // A few bytes a branch can afford to read every minute, where the
        // configuration itself can run to megabytes. Written after it, so a
        // branch that sees a new stamp always finds the configuration it names.
        try {
            store.putBytes(config.publishedAt().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    stampKey(outlet.getCode()), "text/plain", offsite);
        } catch (RuntimeException failed) {
            // The branch still takes it on its next full Cloud Sync.
            log.warn("Cloud Sync: published {} but not its stamp — {}", outlet.getCode(), failed.getMessage());
        }

        int staff = config.users().size();
        int catalogue = config.products().size();
        audit.record(actor.userId(), "CONFIG_PUBLISHED", "outlet", outlet.getId(), null,
                Map.of("key", key, "users", staff, "products", catalogue, "fingerprint", fingerprint,
                        "publishedAt", config.publishedAt()),
                outlet.getId(), null, clientIp);

        return new SyncView.Configuration(outlet.getCode(), Instant.parse(config.publishedAt()),
                staff, catalogue,
                "Published %d staff and %d products for %s."
                        .formatted(staff, catalogue, outlet.getName()));
    }

    /** SHA-256 of the payload without its publication time, which differs on every build. */
    private String fingerprint(OutletConfig config) {
        OutletConfig timeless = new OutletConfig(config.version(), "", config.outlet(), config.business(),
                config.thresholds(), config.users(), config.products(), config.rolePermissions(),
                config.receipts());
        try {
            byte[] canonical = json.copy()
                    .enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsBytes(timeless);
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (Exception failed) {
            throw new IllegalStateException("Could not fingerprint the configuration", failed);
        }
    }

    private String lastFingerprint(UUID outletId) {
        List<String> last = jdbc.getJdbcTemplate().queryForList("""
                select after_json ->> 'fingerprint' from audit_log
                where action = 'CONFIG_PUBLISHED' and entity_id = ?
                order by created_at desc limit 1
                """, String.class, outletId);
        return last.isEmpty() ? null : last.getFirst();
    }

    // --- enrollment ---------------------------------------------------------

    /**
     * Issue the file that lets one outlet computer join this business.
     *
     * <p>Publishes the outlet first when it never has been. Without that the
     * operator carries a file to the counter, installs, and discovers at the far
     * end that {@code config/ACC.json} does not exist — a failure with no fix
     * available in the room they are standing in.
     */
    @Transactional(readOnly = true)
    public OutletEnrollment enroll(UUID outletId, PosPrincipal actor, String clientIp) {
        PosProperties.Offsite offsite = properties.backup().offsite();
        requireBucket(offsite);

        Outlet outlet = outlets.findById(outletId)
                .orElseThrow(() -> new OutletNotFoundException(outletId));

        String syncKey = store.syncEncryptionKey();
        if (syncKey.isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This computer has no Cloud Sync encryption key, so there is nothing to "
                            + "enroll another computer into. Set POS_SYNC_ENCRYPTION_KEY first.");
        }

        // The counter's first act is to pull this, so it has to exist before the
        // file leaves the room. Published here rather than refused: "publish
        // first" was a step the owner had to know about, and nothing else.
        String key = "config/%s.json".formatted(outlet.getCode());
        if (store.get(key, offsite).isEmpty()) {
            OutletConfig config = build(outlet);
            upload(outlet, config, fingerprint(config), actor, clientIp, offsite);
        }

        BusinessSettings profile = settings.findById(BusinessSettings.SINGLETON_ID).orElse(null);
        String business = profile == null || profile.getCompanyName() == null
                || profile.getCompanyName().isBlank()
                ? "Radiance POS"
                : profile.getCompanyName();

        // Never the secrets themselves, and never at any level that reaches a
        // log file somebody later pastes into a support thread.
        audit.record(actor.userId(), "ENROLLMENT_ISSUED", "outlet", outletId, null,
                Map.of("outlet", outlet.getCode(), "bucket", offsite.bucket()),
                outletId, null, clientIp);
        log.info("Issued an enrollment file for outlet {}", outlet.getCode());

        return new OutletEnrollment(
                OutletEnrollment.VERSION,
                clock.instant().toString(),
                new OutletEnrollment.Business(business, workspace(offsite)),
                new OutletEnrollment.Outlet(outlet.getId(), outlet.getCode(), outlet.getName()),
                new OutletEnrollment.CloudSync(
                        offsite.endpoint(), offsite.bucket(), offsite.region(), offsite.prefix(),
                        offsite.accessKeyId(), offsite.secretAccessKey(), syncKey),
                OutletConfig.VERSION);
    }

    /** What every computer in this business shares, and nothing else does. */
    private static String workspace(PosProperties.Offsite offsite) {
        return offsite.prefix().isBlank() ? offsite.bucket() : offsite.prefix();
    }

    // --- pull ---------------------------------------------------------------

    @Transactional
    public SyncView.Configuration pull(PosPrincipal actor, String clientIp) {
        PosProperties.Offsite offsite = properties.backup().offsite();
        requireBucket(offsite);

        if (publishesHere()) {
            // Its last publication is older than what it holds now. Applying it
            // would quietly undo every edit made here since.
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This computer publishes the configuration, so it already has it. Getting it "
                            + "back would undo any change made here since the last publish.");
        }

        String code = outletCode(actor);
        String key = "config/%s.json".formatted(code);

        byte[] body = store.get(key, offsite).orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "No configuration has been published for %s yet.".formatted(code)));

        return apply(read(body), code, key, actor, clientIp);
    }

    /**
     * The timer's pull: the same apply, only when there is something new.
     *
     * <p>Never on the instance that publishes. The owner's computer would
     * otherwise read back its last publication over edits it has not yet
     * published, and undo them every interval.
     */
    @Transactional
    public Optional<SyncView.Configuration> pullIfChanged(PosPrincipal actor) {
        PosProperties.Offsite offsite = properties.backup().offsite();
        if (!offsite.isConfigured() || properties.deployment().isConsolidator() || publishesHere()) {
            return Optional.empty();
        }

        String code = outletCode(actor);
        String key = "config/%s.json".formatted(code);
        Optional<byte[]> body = store.get(key, offsite);
        if (body.isEmpty()) return Optional.empty();

        OutletConfig config = read(body.get());
        if (Objects.equals(config.publishedAt(), lastAppliedPublication(code))) return Optional.empty();
        return Optional.of(apply(config, code, key, actor, null));
    }

    /**
     * Branch: has head office published something this computer has not taken?
     *
     * <p>Reads the stamp, not the configuration, so it can be asked every
     * minute. False when head office has written no stamp yet (an older
     * version) — the regular Cloud Sync still brings the change.
     */
    public boolean newPublicationWaiting(PosPrincipal actor) {
        PosProperties.Offsite offsite = properties.backup().offsite();
        if (!offsite.isConfigured() || properties.deployment().isConsolidator() || publishesHere()) {
            return false;
        }
        String code = outletCode(actor);
        return store.get(stampKey(code), offsite)
                .map(stamp -> new String(stamp, java.nio.charset.StandardCharsets.UTF_8).trim())
                .filter(stamp -> !stamp.isEmpty() && !stamp.equals(lastAppliedPublication(code)))
                .isPresent();
    }

    private static String stampKey(String code) {
        return "config/%s.stamp".formatted(code);
    }

    /** The head office computer is the one that has published; branches never do. */
    boolean publishesHere() {
        Long published = jdbc.getJdbcTemplate().queryForObject(
                "select count(*) from audit_log where action = 'CONFIG_PUBLISHED'", Long.class);
        return published != null && published > 0;
    }

    /** From the audit trail, so a restart does not re-apply what is already here. */
    private String lastAppliedPublication(String code) {
        List<String> applied = jdbc.getJdbcTemplate().queryForList("""
                select after_json ->> 'publishedAt' from audit_log
                where action = 'CONFIG_PULLED' and after_json ->> 'key' = ?
                order by created_at desc limit 1
                """, String.class, "config/%s.json".formatted(code));
        return applied.isEmpty() ? null : applied.getFirst();
    }

    private SyncView.Configuration apply(OutletConfig config, String code, String key,
                                         PosPrincipal actor, String clientIp) {
        // Read by V42's credentials trigger, for this transaction only: hashes
        // written here are head office's, not a change made at this branch.
        jdbc.getJdbcTemplate().execute("set local pos.pulling = 'on'");
        Outlet outlet = applyOutlet(config.outlet());
        applyBusiness(config.business(), config.thresholds(), config.receipts());
        int staff = applyStaff(config.users(), outlet.getId());
        int catalogue = applyCatalogue(config.products(), outlet.getId());
        boolean rolesChanged = config.rolePermissions() != null && roleGrants.adopt(config.rolePermissions());

        lastPulledAt = clock.instant();
        // In this transaction, not its own. The pull rewrites every user at the
        // shop — including whoever is performing it — so an entry naming that
        // actor cannot be written from a separate connection: the foreign key
        // check blocks on the uncommitted row, waiting for a transaction that is
        // waiting for it, and nothing times out. The first "Get configuration"
        // at every new shop hung until somebody restarted the server.
        audit.recordInCallerTransaction(actor.userId(), "CONFIG_PULLED", "outlet", outlet.getId(),
                null,
                Map.of("key", key, "publishedAt", String.valueOf(config.publishedAt()),
                        "users", staff, "products", catalogue, "rolePermissionsChanged", rolesChanged),
                outlet.getId(), null, clientIp);

        return new SyncView.Configuration(code, Instant.parse(config.publishedAt()), staff, catalogue,
                "Applied %d staff and %d products published %s."
                        .formatted(staff, catalogue, config.publishedAt()));
    }

    // --- applying -----------------------------------------------------------

    /**
     * The outlet record itself.
     *
     * <p>Written through SQL rather than the entity, like the catalogue below.
     * These rows belong to the owner, and giving {@code Outlet} and {@code User}
     * setters for the benefit of one caller would make them look editable
     * everywhere else — which is the opposite of what the read-only rule says.
     */
    private Outlet applyOutlet(OutletConfig.Outlet wire) {
        adoptHeadOfficeId(wire);

        jdbc.getJdbcTemplate().update("""
                insert into outlet (id, code, name, trading_name, address, town, phone,
                                    receipt_footer, logo_url, is_active)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, true)
                on conflict (id) do update set
                    code = excluded.code, name = excluded.name,
                    trading_name = excluded.trading_name, address = excluded.address,
                    town = excluded.town, phone = excluded.phone,
                    receipt_footer = excluded.receipt_footer, logo_url = excluded.logo_url
                """, wire.id(), wire.code(), wire.name(), wire.tradingName(), wire.address(),
                wire.town(), wire.phone(), wire.receiptFooter(), wire.logoUrl());

        // FR-OUT-02: the outlet's logo is head office's to set, so the branch
        // takes whatever came — including none.
        jdbc.getJdbcTemplate().update(
                "update outlet set logo_bytes = ?, logo_content_type = ? where id = ?",
                wire.logoBase64() == null ? null : java.util.Base64.getDecoder().decode(wire.logoBase64()),
                wire.logoBase64() == null ? null : wire.logoContentType(), wire.id());

        return outlets.findById(wire.id()).orElseThrow(
                () -> new IllegalStateException("outlet vanished immediately after being written"));
    }

    /**
     * Takes on Cloud Sync's id for this outlet, when a first run invented one.
     *
     * <p>A fresh counter bootstraps itself an outlet so somebody can sign in at
     * all — and gives it a random id, because it has never received cloud configuration.
     * The owner's copy of the same shop has a different id and the same code, and
     * {@code outlet.code} is unique: inserting Cloud Sync's row violates the
     * <em>code</em> index, which an {@code on conflict (id)} clause does not
     * catch. Every first "Get configuration" failed with a 500.
     *
     * <p>Both ids have to agree, and Cloud Sync's must win. It is the id every
     * product, price and pushed sale is keyed to; if a shop kept its own, its
     * trading would arrive at the owner's view attached to an outlet that exists
     * nowhere else, and the combined reports would quietly sum to nothing.
     *
     * <p>Only ever done while the shop has no trading of its own. Swapping the id
     * under a shop that has been selling would orphan its sales, so that is
     * refused rather than attempted.
     */
    private void adoptHeadOfficeId(OutletConfig.Outlet wire) {
        List<UUID> sameCode = jdbc.getJdbcTemplate().queryForList(
                "select id from outlet where upper(code) = upper(?) and id <> ?",
                UUID.class, wire.code(), wire.id());
        if (sameCode.isEmpty()) return;

        for (UUID local : sameCode) {
            long trading = countTrading(local);
            if (trading > 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, ("""
                        This counter already has %d recorded transaction(s) against outlet %s,                         under a different id from Cloud Sync. Applying the configuration would                         detach them. Sync this shop's trading first, or set it up on a clean                         database.""").formatted(trading, wire.code()));
            }

            // Nothing has traded yet, so the only things pointing at the invented
            // outlet are what the first run created: a till and the bootstrap
            // account's assignment. Move them over, then let it go.
            //
            // The code has to be freed before Cloud Sync's row can take it —
            // it is unique. Parked on a temporary one that still satisfies BR-6's
            // receipt-safe shape (2-6 upper alphanumerics), because the check
            // constraint is not suspended for housekeeping.
            String parked = "Z" + wire.id().toString().replaceAll("[^0-9a-f]", "")
                    .substring(0, 5).toUpperCase(Locale.ROOT);
            jdbc.getJdbcTemplate().update("update outlet set code = ? where id = ?", parked, local);

            jdbc.getJdbcTemplate().update(
                    "insert into outlet (id, code, name, is_active) values (?, ?, ?, true) "
                            + "on conflict (id) do nothing",
                    wire.id(), wire.code(), wire.name());

            jdbc.getJdbcTemplate().update("update terminal set outlet_id = ? where outlet_id = ?",
                    wire.id(), local);
            jdbc.getJdbcTemplate().update(
                    "update user_outlet set outlet_id = ? where outlet_id = ? "
                            + "and not exists (select 1 from user_outlet u2 "
                            + "where u2.user_id = user_outlet.user_id and u2.outlet_id = ?)",
                    wire.id(), local, wire.id());
            jdbc.getJdbcTemplate().update("delete from user_outlet where outlet_id = ?", local);

            // The bootstrap account's sign-in has already been audited against
            // the invented outlet, and audit_log refuses every UPDATE (BR-15), so
            // those entries cannot follow the move. Deleting the row they point
            // at fails the foreign key and took every first pull down with a 500.
            // Kept, parked and inactive instead: the entries stay true about which
            // identity the counter had when they were written.
            Long audited = jdbc.getJdbcTemplate().queryForObject(
                    "select count(*) from audit_log where outlet_id = ?", Long.class, local);
            if (audited != null && audited > 0) {
                jdbc.getJdbcTemplate().update(
                        "update outlet set is_active = false, name = ? where id = ?",
                        "Setup placeholder for " + wire.code(), local);
            } else {
                jdbc.getJdbcTemplate().update("delete from outlet where id = ?", local);
            }

            log.info("Adopted Cloud Sync id for outlet {} (was {})", wire.code(), local);
        }
    }

    /** Has this outlet traded? Anything here makes its id load-bearing. */
    private long countTrading(UUID outletId) {
        Long count = jdbc.getJdbcTemplate().queryForObject("""
                select (select count(*) from sale where outlet_id = ?)
                     + (select count(*) from inventory_movement where outlet_id = ?)
                     + (select count(*) from shift where outlet_id = ?)
                """, Long.class, outletId, outletId, outletId);
        return count == null ? 0 : count;
    }

    private void applyBusiness(OutletConfig.Business wire, OutletConfig.Thresholds thresholds,
                               OutletConfig.Receipts receipts) {
        // V11 seeds the singleton row, so its absence is a broken install
        // rather than a first run — and silently creating a second one would
        // defeat the CHECK that makes "one business, one row" true.
        BusinessSettings row = settings.findById(BusinessSettings.SINGLETON_ID)
                .orElseThrow(() -> new IllegalStateException(
                        "business_settings is missing its singleton row"));
        row.setCompanyName(wire.companyName());
        row.setTaxRegistrationNumber(wire.taxRegistrationNumber());
        row.setTaxEnabled(wire.taxEnabled());
        row.setTaxRatePercent(wire.taxRatePercent());
        row.setCurrencyCode(wire.currencyCode());
        row.setCurrencySymbol(wire.currencySymbol());
        // Published from the start and never applied, so a branch rounded cash
        // differently from head office and its drawer counted to other totals.
        if (wire.cashRounding() != null) {
            row.setCashRounding(BusinessSettings.CashRounding.valueOf(wire.cashRounding()));
        }
        if (receipts == null) {
            // An owner one release behind: only its messages are its to set.
            row.setReceiptHeaderMessage(wire.receiptHeaderMessage());
            row.setReceiptFooterPolicy(wire.receiptFooterPolicy());
        } else {
            // Kept whether or not they are applied, so a shop that stops
            // overriding goes back to these without waiting for a publication.
            try {
                row.setPublishedReceipts(json.writeValueAsString(receipts));
            } catch (com.fasterxml.jackson.core.JsonProcessingException unwritable) {
                throw new IllegalStateException("Could not keep head office's receipt settings", unwritable);
            }
            if (!row.isReceiptsLocalOverride()) SettingsServiceImpl.applyReceipts(row, receipts);
        }
        row.setAccentColor(wire.accentColor());
        row.setCloudSyncIntervalMinutes(wire.cloudSyncIntervalMinutes() >= 15
                ? wire.cloudSyncIntervalMinutes() : 15);
        row.setIdleLockMinutes(thresholds.idleLockMinutes());
        row.setAdjustmentApprovalPesewas(thresholds.adjustmentApprovalPesewas());
        row.setCashVariancePesewas(thresholds.cashVariancePesewas());
        row.setEnforceFloorPriceApproval(thresholds.enforceFloorPriceApproval());
        row.setEnforceVoidApproval(thresholds.enforceVoidApproval());
        row.setEnforceBlindShiftCount(thresholds.enforceBlindShiftCount());
        settings.save(row);

        thresholds.discountCeilingByRole().forEach((role, percent) ->
                jdbc.getJdbcTemplate().update("""
                        insert into role_discount_ceiling (role, max_percent) values (?, ?)
                        on conflict (role) do update set max_percent = excluded.max_percent
                        """, role, percent));
    }

    /**
     * Staff, hashes and all.
     *
     * <p>The hashes travel because a shop has to authenticate its own people
     * while the line is down — there is little point in a till that trades
     * offline if nobody can sign in to it. Nothing is reversible from them, but
     * the bucket does hold credential material, which is why it must stay
     * private and its token scoped to one prefix.
     *
     * <p>Roles and overrides are <em>replaced</em>, not merged. A right the owner
     * has taken away has to disappear here, and merging would leave it in place
     * for ever.
     */
    private int applyStaff(List<OutletConfig.Staff> staff, UUID outletId) {
        for (OutletConfig.Staff wire : staff) {
            jdbc.getJdbcTemplate().update("""
                    insert into app_user (id, username, email, password_hash, pin_hash,
                                          full_name, phone, is_active, must_change_password)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    on conflict (id) do update set
                        username = excluded.username, email = excluded.email,
                        full_name = excluded.full_name, phone = excluded.phone,
                        is_active = excluded.is_active
                    """, wire.id(), wire.username(), wire.email(), wire.passwordHash(),
                    wire.pinHash(), wire.fullName(), wire.phone(), wire.active(),
                    wire.mustChangePassword());

            // Credentials apart: head office's replace this branch's only when
            // head office changed them later. Otherwise a cashier who chose a
            // password here at first sign-in had it reverted by the next pull.
            jdbc.getJdbcTemplate().update("""
                    update app_user set password_hash = ?, pin_hash = ?, must_change_password = ?
                    where id = ?
                      and (local_credentials_at is null
                           or local_credentials_at < cast(? as timestamptz))
                    """, wire.passwordHash(), wire.pinHash(), wire.mustChangePassword(), wire.id(),
                    wire.credentialsChangedAt());

            // A role has two spellings and they are not interchangeable. The wire
            // carries key() — "owner", lowercase, the form the frontend and the
            // contract vectors use. The column holds name() — "OWNER" — because
            // JPA maps the field with @Enumerated(STRING). Writing the wire form
            // straight in makes every later read throw "No enum constant".
            jdbc.getJdbcTemplate().update("delete from user_role where user_id = ?", wire.id());
            for (String role : wire.roles()) {
                Role resolved = Role.ofKey(role).orElse(null);
                if (resolved == null) {
                    log.warn("Configuration names a role this build does not have: {}", role);
                    continue;
                }
                jdbc.getJdbcTemplate().update(
                        "insert into user_role (user_id, role_key) values (?, ?) on conflict do nothing",
                        wire.id(), resolved.name());
            }

            jdbc.getJdbcTemplate().update("delete from user_permission where user_id = ?", wire.id());
            wire.permissionOverrides().forEach((code, granted) ->
                    jdbc.getJdbcTemplate().update("""
                            insert into user_permission (user_id, permission_code, granted)
                            values (?, ?, ?) on conflict do nothing
                            """, wire.id(), code, granted));

            jdbc.getJdbcTemplate().update("""
                    insert into user_outlet (user_id, outlet_id) values (?, ?)
                    on conflict do nothing
                    """, wire.id(), outletId);
        }
        return staff.size();
    }

    /**
     * The catalogue this shop carries.
     *
     * <p>Marked {@code CENTRAL} on the way in, which is what makes it read-only
     * at the till: a manager may add a line of their own and no pull will ever
     * touch it, but they cannot edit the owner's and have the next pull silently
     * undo the change.
     */
    private int applyCatalogue(List<OutletConfig.CatalogueItem> items, UUID outletId) {
        Instant now = clock.instant();
        for (OutletConfig.CatalogueItem wire : items) {
            if (editedHereSince(wire)) {
                // Somebody permitted to edit products changed this one here, and
                // head office has not seen it yet. It goes up with the next push
                // and comes back in a later publication; overwriting it now would
                // undo their work until then. Stock and branch price still apply.
                applyOutletPrice(wire, outletId);
                applyStock(wire, outletId, now);
                continue;
            }

            // Marked sent, and dated as head office dated it: this is head
            // office's copy, not an edit to send back up (V43).
            jdbc.getJdbcTemplate().update("""
                    insert into product (id, sku, name, description, base_unit,
                                         retail_price, trade_price, floor_price, is_active, origin,
                                         updated_at, synced_at)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, 'CENTRAL',
                            coalesce(cast(? as timestamptz), now()), now())
                    on conflict (id) do update set
                        sku = excluded.sku, name = excluded.name,
                        description = excluded.description, base_unit = excluded.base_unit,
                        retail_price = excluded.retail_price, trade_price = excluded.trade_price,
                        floor_price = excluded.floor_price, is_active = excluded.is_active,
                        origin = 'CENTRAL', updated_at = excluded.updated_at, synced_at = excluded.synced_at
                    """, wire.id(), wire.sku(), wire.name(), wire.description(), wire.baseUnit(),
                    wire.retailPrice(), wire.tradePrice(), wire.floorPrice(), wire.active(), wire.updatedAt());

            if (!assignments.existsByProductIdAndOutletId(wire.id(), outletId)) {
                assignments.save(new ProductOutlet(wire.id(), outletId, now));
            }

            // Everything below arrived in the payload and used to be dropped
            // here: the till got names and prices, and no barcode to scan, no
            // cost to take a margin from, and no stock to sell.
            applyDescriptors(wire);
            applySellingUnits(wire);
            applyBarcodes(wire);
            applyOutletPrice(wire, outletId);
            applyStock(wire, outletId, now);
        }
        return items.size();
    }

    /**
     * Whether this branch holds an edit to the product that head office has not
     * yet received and that is newer than head office's copy. An older head
     * office (no {@code updatedAt}) is treated as older than any unsent edit.
     */
    private boolean editedHereSince(OutletConfig.CatalogueItem wire) {
        return Boolean.TRUE.equals(jdbc.getJdbcTemplate().queryForObject("""
                select exists (select 1 from product
                               where id = ? and synced_at is null
                                 and (cast(? as timestamptz) is null or updated_at > cast(? as timestamptz)))
                """, Boolean.class, wire.id(), wire.updatedAt(), wire.updatedAt()));
    }

    /** Brand, category and picture. Brands and categories are matched by name, which is unique. */
    private void applyDescriptors(OutletConfig.CatalogueItem wire) {
        jdbc.getJdbcTemplate().update(
                "update product set brand_id = ?, category_id = ?, image_url = ? where id = ?",
                namedRow("brand", wire.brand()), namedRow("category", wire.category()),
                wire.imageUrl(), wire.id());
    }

    private UUID namedRow(String table, String name) {
        if (name == null || name.isBlank()) return null;
        // `do update` rather than `do nothing`, so the existing row's id comes back.
        return jdbc.getJdbcTemplate().queryForObject(
                "insert into %s (name) values (?) on conflict (name) do update set name = excluded.name returning id"
                        .formatted(table),
                UUID.class, name.trim());
    }

    /** FR-UOM-02 · FR-UOM-04: the cartons, drums and cut lengths, replaced as the owner has them. */
    private void applySellingUnits(OutletConfig.CatalogueItem wire) {
        List<OutletConfig.CatalogueItem.UnitOption> units = wire.units() == null ? List.of() : wire.units();
        jdbc.getJdbcTemplate().update(
                "delete from product_selling_unit where product_id = ? and not (name = any (?))",
                wire.id(), units.stream().map(OutletConfig.CatalogueItem.UnitOption::name).toArray(String[]::new));
        for (OutletConfig.CatalogueItem.UnitOption unit : units) {
            // An owner one release behind sends no unit price. A multiple of the
            // base price is what the till would have charged without one.
            BigDecimal price = unit.price() != null ? unit.price()
                    : wire.retailPrice().multiply(unit.conversionFactor());
            jdbc.getJdbcTemplate().update("""
                    insert into product_selling_unit (product_id, name, conversion_factor, price,
                                                      trade_price, sort_order)
                    values (?, ?, ?, ?, ?, ?)
                    on conflict (product_id, name) do update set
                        conversion_factor = excluded.conversion_factor, price = excluded.price,
                        trade_price = excluded.trade_price, sort_order = excluded.sort_order
                    """, wire.id(), unit.name(), unit.conversionFactor(), price,
                    unit.tradePrice(), unit.sortOrder());
        }
    }

    /** FR-PROD-03 · FR-PROD-04: the codes, each still saying which unit it scans as. */
    private void applyBarcodes(OutletConfig.CatalogueItem wire) {
        List<String> codes = wire.barcodes() == null ? List.of() : wire.barcodes();
        Map<String, String> units = wire.barcodeUnits() == null ? Map.of() : wire.barcodeUnits();
        jdbc.getJdbcTemplate().update(
                "delete from product_barcode where product_id = ? and not (code = any (?))",
                wire.id(), codes.toArray(String[]::new));
        for (String code : codes) {
            // A code is unique system-wide. If the owner moved it to another
            // product, it moves here too rather than failing the whole pull.
            jdbc.getJdbcTemplate().update("""
                    insert into product_barcode (product_id, code, unit_name) values (?, ?, ?)
                    on conflict (code) do update set
                        product_id = excluded.product_id, unit_name = excluded.unit_name
                    """, wire.id(), code, units.getOrDefault(code, wire.baseUnit()));
        }
    }

    /**
     * The owner's price for this branch.
     *
     * <p>Only over a price the owner set. A row a manager at the branch changed
     * carries their id in {@code updated_by}; a pulled row carries none, so the
     * next pull may replace it without undoing the manager's decision. Marked
     * sent on arrival: it is head office's own figure, and pushing it back up
     * would only echo it.
     */
    private void applyOutletPrice(OutletConfig.CatalogueItem wire, UUID outletId) {
        boolean ownerSetOne = wire.outletPrice() != null || wire.outletTradePrice() != null
                || wire.outletFloorPrice() != null;
        if (!ownerSetOne) {
            jdbc.getJdbcTemplate().update(
                    "delete from product_outlet_price where product_id = ? and outlet_id = ? and updated_by is null",
                    wire.id(), outletId);
            return;
        }
        jdbc.getJdbcTemplate().update("""
                insert into product_outlet_price (product_id, outlet_id, retail_price, trade_price,
                                                  floor_price, updated_at, updated_by, synced_at)
                values (?, ?, ?, ?, ?, now(), null, now())
                on conflict (product_id, outlet_id) do update set
                    retail_price = excluded.retail_price, trade_price = excluded.trade_price,
                    floor_price = excluded.floor_price, updated_at = excluded.updated_at,
                    synced_at = excluded.synced_at
                where product_outlet_price.updated_by is null
                """, wire.id(), outletId, wire.outletPrice(), wire.outletTradePrice(), wire.outletFloorPrice());
    }

    /**
     * FR-INV-02: opening stock, cost and reorder level.
     *
     * <p>Head office's ledger is taken only by a product with no ledger here.
     * Once the till has moved a unit of it, the till's count is the truth and
     * only the reorder level — a planning figure, the owner's — still follows.
     * The movements keep head office's ids, so the next push sends them back as
     * rows head office already has rather than as a second opening count.
     */
    private void applyStock(OutletConfig.CatalogueItem wire, UUID outletId, Instant now) {
        OutletConfig.CatalogueItem.Stock stock = wire.stock();
        if (stock == null) return;

        Long local = jdbc.getJdbcTemplate().queryForObject(
                "select count(*) from inventory_movement where product_id = ? and outlet_id = ?",
                Long.class, wire.id(), outletId);
        boolean untouched = local == null || local == 0;

        if (untouched) {
            List<OutletConfig.CatalogueItem.Movement> movements =
                    stock.movements() == null ? List.of() : stock.movements();
            for (OutletConfig.CatalogueItem.Movement movement : movements) {
                // The actor may be somebody who never works here and so was not
                // sent; the movement still happened, so it lands unattributed.
                jdbc.getJdbcTemplate().update("""
                        insert into inventory_movement (id, product_id, outlet_id, type, quantity_delta,
                                                        unit_cost, reason, note, source_type, source_id,
                                                        is_exception, actor_id, created_at)
                        values (?, ?, ?, cast(? as movement_type), ?, ?, ?, ?, ?, ?, false,
                                (select id from app_user where id = ?), cast(? as timestamptz))
                        on conflict (id) do nothing
                        """, movement.id(), wire.id(), outletId, movement.type(), movement.quantityDelta(),
                        movement.unitCost(), movement.reason(), movement.note(), movement.sourceType(),
                        movement.sourceId(), movement.actorId(), movement.createdAt());
            }
            // BR-2: the level is the sum of the movements, not a number copied
            // alongside them.
            jdbc.getJdbcTemplate().update("""
                    insert into stock_level (product_id, outlet_id, quantity, average_cost, reorder_level, updated_at)
                    values (?, ?, (select coalesce(sum(quantity_delta), 0) from inventory_movement
                                   where product_id = ? and outlet_id = ?), ?, ?, ?)
                    on conflict (product_id, outlet_id) do update set
                        quantity = excluded.quantity, average_cost = excluded.average_cost,
                        reorder_level = excluded.reorder_level, updated_at = excluded.updated_at,
                        synced_at = null
                    """, wire.id(), outletId, wire.id(), outletId,
                    nonNull(stock.averageCost()), nonNull(stock.reorderLevel()), java.sql.Timestamp.from(now));
        } else if (stock.reorderLevel() != null) {
            jdbc.getJdbcTemplate().update("""
                    update stock_level set reorder_level = ?, updated_at = ?, synced_at = null
                    where product_id = ? and outlet_id = ? and reorder_level <> ?
                    """, stock.reorderLevel(), java.sql.Timestamp.from(now), wire.id(), outletId,
                    stock.reorderLevel());
        }
    }

    private static BigDecimal nonNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    // --- building -----------------------------------------------------------

    private OutletConfig.Outlet toOutlet(Outlet outlet) {
        return new OutletConfig.Outlet(outlet.getId(), outlet.getCode(), outlet.getName(),
                outlet.getTradingName(), outlet.getAddress(), outlet.getTown(), outlet.getPhone(),
                outlet.getReceiptFooter(), outlet.getLogoUrl(),
                outlet.getLogoBytes() == null ? null : java.util.Base64.getEncoder().encodeToString(outlet.getLogoBytes()),
                outlet.getLogoContentType());
    }

    private OutletConfig.Business toBusiness(BusinessSettings row,
                                             gh.giftedlabs.pos.entity.OutletSettings own) {
        if (row == null) {
            return new OutletConfig.Business("", "", false, BigDecimal.ZERO, "GHS", "GH₵",
                    "EXACT", null, null, "#C55200", 15);
        }
        SettingsView effective = SettingsView.of(row, Map.of(), own);
        return new OutletConfig.Business(row.getCompanyName(), row.getTaxRegistrationNumber(),
                effective.taxEnabled(), effective.taxRatePercent(), row.getCurrencyCode(),
                row.getCurrencySymbol(), row.getCashRounding().name(),
                effective.receiptHeaderMessage(), effective.receiptFooterPolicy(), row.getAccentColor(),
                effective.cloudSyncIntervalMinutes());
    }

    private OutletConfig.Receipts toReceipts(BusinessSettings row,
                                             gh.giftedlabs.pos.entity.OutletSettings own) {
        if (row == null) return null;
        SettingsView effective = SettingsView.of(row, Map.of(), own);
        return new OutletConfig.Receipts(effective.receiptPrinterWidth(), effective.autoPrintReceipt(),
                effective.receiptPrintMinimumPesewas(), effective.showCashierOnReceipt(),
                effective.receiptHeaderMessage(), effective.receiptFooterPolicy());
    }

    private OutletConfig.Thresholds toThresholds(BusinessSettings row,
                                                 gh.giftedlabs.pos.entity.OutletSettings own) {
        Map<String, BigDecimal> ceilings = new LinkedHashMap<>();
        jdbc.getJdbcTemplate().query("select role, max_percent from role_discount_ceiling",
                rows -> { ceilings.put(rows.getString("role"), rows.getBigDecimal("max_percent")); });

        if (row == null) {
            return new OutletConfig.Thresholds(10, 50000, 5000, ceilings, false, false, false);
        }
        SettingsView effective = SettingsView.of(row, Map.of(), own);
        return new OutletConfig.Thresholds(effective.thresholds().idleLockMinutes(),
                effective.thresholds().adjustmentApprovalPesewas(),
                effective.thresholds().cashVariancePesewas(), ceilings,
                effective.enforceFloorPriceApproval(), effective.enforceVoidApproval(),
                effective.enforceBlindShiftCount());
    }

    private OutletConfig.Staff toStaff(User user) {
        return new OutletConfig.Staff(user.getId(), user.getUsername(), user.getFullName(),
                user.getEmail(), user.getPhone(), user.getPasswordHash(), user.getPinHash(),
                user.isActive(), user.mustChangePassword(),
                user.getRoles().stream().map(Role::key).sorted().toList(),
                user.getPermissionOverrides().entrySet().stream()
                        .collect(Collectors.toMap(entry -> entry.getKey().code(), Map.Entry::getValue)),
                user.getCredentialsChangedAt() == null ? null : user.getCredentialsChangedAt().toString());
    }

    private OutletConfig.CatalogueItem toItem(Product product, ProductOutletPrice override,
                                              OutletConfig.CatalogueItem.Stock stock) {
        Map<String, String> barcodeUnits = new TreeMap<>();
        product.getBarcodes().forEach(code -> barcodeUnits.put(code.getCode(), code.getUnitName()));
        return new OutletConfig.CatalogueItem(
                product.getId(), product.getSku(), product.getName(), product.getDescription(),
                product.getBrand() == null ? null : product.getBrand().getName(),
                product.getCategory() == null ? null : product.getCategory().getName(),
                product.getBaseUnit(), product.getRetailPrice(), product.getTradePrice(),
                product.getFloorPrice(),
                override == null ? null : override.getRetailPrice(),
                List.copyOf(barcodeUnits.keySet()),
                product.getSellingUnits().stream()
                        .sorted(Comparator.comparingInt(ProductSellingUnit::getSortOrder)
                                .thenComparing(ProductSellingUnit::getName))
                        .map(unit -> new OutletConfig.CatalogueItem.UnitOption(
                                unit.getName(), unit.getConversionFactor(), unit.getPrice(),
                                unit.getTradePrice(), unit.getSortOrder()))
                        .toList(),
                product.isActive(),
                product.getImageUrl(),
                override == null ? null : override.getTradePrice(),
                override == null ? null : override.getFloorPrice(),
                barcodeUnits,
                stock,
                product.getUpdatedAt() == null ? null : product.getUpdatedAt().toString());
    }

    /**
     * What head office's books say this branch holds, product by product.
     *
     * <p>The ledger goes only to a branch head office has never received a batch
     * from — see {@link OutletConfig.CatalogueItem.Stock} for why.
     */
    private Map<UUID, OutletConfig.CatalogueItem.Stock> stockAt(Outlet outlet) {
        Long ingested = jdbc.getJdbcTemplate().queryForObject(
                "select count(*) from sync_batch where upper(outlet_code) = upper(?) and direction = 'INGESTED'",
                Long.class, outlet.getCode());
        boolean branchHasItsOwnLedger = ingested != null && ingested > 0;

        Map<UUID, List<OutletConfig.CatalogueItem.Movement>> ledger = new HashMap<>();
        if (!branchHasItsOwnLedger) {
            jdbc.getJdbcTemplate().query("""
                    select id, product_id, type::text as type, quantity_delta, unit_cost, reason, note,
                           source_type, source_id, actor_id, created_at
                    from inventory_movement where outlet_id = ? order by created_at, id
                    """, rows -> {
                ledger.computeIfAbsent(rows.getObject("product_id", UUID.class), ignored -> new ArrayList<>())
                        .add(new OutletConfig.CatalogueItem.Movement(
                                rows.getObject("id", UUID.class), rows.getString("type"),
                                rows.getBigDecimal("quantity_delta"), rows.getBigDecimal("unit_cost"),
                                rows.getString("reason"), rows.getString("note"),
                                rows.getString("source_type"), rows.getObject("source_id", UUID.class),
                                rows.getObject("actor_id", UUID.class),
                                rows.getTimestamp("created_at").toInstant().toString()));
            }, outlet.getId());
        }

        Map<UUID, OutletConfig.CatalogueItem.Stock> stock = new HashMap<>();
        jdbc.getJdbcTemplate().query(
                "select product_id, average_cost, reorder_level from stock_level where outlet_id = ?",
                rows -> {
                    UUID productId = rows.getObject("product_id", UUID.class);
                    stock.put(productId, new OutletConfig.CatalogueItem.Stock(
                            rows.getBigDecimal("average_cost"), rows.getBigDecimal("reorder_level"),
                            ledger.getOrDefault(productId, List.of())));
                }, outlet.getId());
        return stock;
    }

    // --- plumbing -----------------------------------------------------------

    private void requireBucket(PosProperties.Offsite offsite) {
        if (!offsite.isConfigured()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "No bucket is configured. Set the off-site keys before syncing.");
        }
    }

    /**
     * Which shop this pull is for.
     *
     * <p>The configured code wins, because a counter knows which shop it is. With
     * one outlet in the database — the ordinary state at a shop — it is inferred.
     *
     * <p>Otherwise the signed-in person's outlet, which is the honest answer to an
     * ambiguous question: somebody standing at a branch pressing "Get
     * configuration" means that branch. Refusing outright would make the button
     * unusable on the owner's instance, where every outlet exists.
     */
    private String outletCode(PosPrincipal actor) {
        String configured = properties.deployment().outletCode();
        if (configured != null && !configured.isBlank()) return configured.toUpperCase(Locale.ROOT);

        List<String> codes = outlets.findAll().stream().map(Outlet::getCode).sorted().toList();
        if (codes.size() == 1) return codes.getFirst();

        if (actor != null && actor.outletId() != null) {
            Optional<Outlet> theirs = outlets.findById(actor.outletId());
            if (theirs.isPresent()) return theirs.get().getCode();
        }

        throw new ResponseStatusException(HttpStatus.CONFLICT,
                "This instance holds more than one outlet and you are not placed at one. "
                        + "Set pos.deployment.outlet-code to say which to pull.");
    }

    private byte[] write(OutletConfig config) {
        try {
            return json.writeValueAsBytes(config);
        } catch (Exception failed) {
            log.error("Configuration could not be serialised", failed);
            throw new IllegalStateException("Could not serialise the configuration: "
                    + failed.getMessage(), failed);
        }
    }

    private OutletConfig read(byte[] body) {
        try {
            return json.readValue(new String(body, StandardCharsets.UTF_8), OutletConfig.class);
        } catch (Exception failed) {
            log.error("Configuration payload could not be read", failed);
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "The published configuration could not be read. Publish it again.");
        }
    }
}
