package gh.giftedlabs.pos.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import gh.giftedlabs.pos.config.PosProperties;
import gh.giftedlabs.pos.dto.SyncView;
import gh.giftedlabs.pos.security.PosPrincipal;
import gh.giftedlabs.pos.service.AuditService;
import gh.giftedlabs.pos.service.SyncService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Channel 2 — transactions, shop → owner.
 *
 * <p>Rows are serialised by Postgres itself ({@code row_to_json}) and rebuilt by
 * Postgres at the far end ({@code json_populate_record}). Hand-mapping fifteen
 * tables in both directions would be thirty places for a column added later to
 * be forgotten, and the failure would be silent — a field that simply stopped
 * arriving.
 *
 * <p>Idempotent by construction. Every key is a UUID generated where the row was
 * made, so applying a batch twice inserts nothing the second time. That matters
 * because the alternative to "safe to repeat" is "must never be repeated", and
 * something will always repeat it.
 */
@Service
public class SyncServiceImpl implements SyncService {

    private static final Logger log = LoggerFactory.getLogger(SyncServiceImpl.class);

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss").withZone(java.time.ZoneOffset.UTC);

    private final NamedParameterJdbcTemplate jdbc;
    private final OffsiteStore store;
    private final PosProperties properties;
    private final ObjectMapper json;
    private final ConfigurationChannel configuration;
    private final AuditService audit;
    private final Clock clock;
    private final gh.giftedlabs.pos.service.DeploymentRoleService roles;
    private final BranchProducts branchProducts;

    public SyncServiceImpl(NamedParameterJdbcTemplate jdbc, OffsiteStore store,
                           PosProperties properties, ObjectMapper json,
                           ConfigurationChannel configuration, AuditService audit, Clock clock,
                           gh.giftedlabs.pos.service.DeploymentRoleService roles,
                           BranchProducts branchProducts) {
        this.branchProducts = branchProducts;
        this.jdbc = jdbc;
        this.store = store;
        this.properties = properties;
        this.json = json;
        this.configuration = configuration;
        this.audit = audit;
        this.clock = clock;
        this.roles = roles;
    }

    // --- channel 1, delegated ----------------------------------------------

    @Override
    public gh.giftedlabs.pos.dto.SyncView.Configuration publishConfiguration(
            UUID outletId, PosPrincipal actor, String clientIp) {
        return configuration.publish(outletId, actor, clientIp);
    }

    @Override
    public gh.giftedlabs.pos.dto.SyncView.Configuration pullConfiguration(
            PosPrincipal actor, String clientIp) {
        return configuration.pull(actor, clientIp);
    }

    @Override
    public java.util.Optional<gh.giftedlabs.pos.dto.SyncView.Configuration> pullConfigurationIfChanged(
            PosPrincipal actor) {
        return configuration.pullIfChanged(actor);
    }

    @Override
    public boolean configurationWaiting(PosPrincipal actor) {
        return configuration.newPublicationWaiting(actor);
    }

    @Override
    public gh.giftedlabs.pos.dto.OutletEnrollment issueEnrollment(
            UUID outletId, PosPrincipal actor, String clientIp) {
        return configuration.enroll(outletId, actor, clientIp);
    }

    // --- channel 2, up ------------------------------------------------------

    @Override
    @Transactional
    public SyncView.Transfer push(PosPrincipal actor, String clientIp) {
        PosProperties.Offsite offsite = properties.backup().offsite();
        if (!offsite.isConfigured()) {
            return new SyncView.Transfer(false, 0, 0, Map.of(), List.of(),
                    "No bucket is configured, so there is nowhere to send anything.");
        }

        String outletCode = outletCode();
        ObjectNode batch = json.createObjectNode();
        batch.put("outlet", outletCode);
        batch.put("generatedAt", clock.instant().toString());

        ObjectNode tables = batch.putObject("tables");
        Map<String, Integer> counts = new LinkedHashMap<>();
        int total = 0;

        // A branch's own product changes (V43). Head office's own edits are
        // already where they need to be, and go down by publishing.
        List<JsonNode> products = roles.isBranch() ? branchProducts.unsent() : List.of();
        if (!products.isEmpty()) {
            var array = batch.putArray("products");
            products.forEach(array::add);
            counts.put("product", products.size());
            total += products.size();
        }

        for (SyncTables.Spec spec : SyncTables.UP) {
            List<String> rows = jdbc.getJdbcTemplate().queryForList(
                    "select row_to_json(t)::text from %s t where %s"
                            .formatted(spec.table(), spec.selection()), String.class);
            if (rows.isEmpty()) continue;

            var array = tables.putArray(spec.table());
            for (String row : rows) array.add(readTree(row));
            counts.put(spec.table(), rows.size());
            total += rows.size();
        }

        if (total == 0) {
            return new SyncView.Transfer(true, 0, 0, Map.of(), List.of(),
                    "Everything here has already been sent.");
        }

        long sequence = nextSequence(outletCode);
        batch.put("sequence", sequence);

        // Zero-padded so that lexical order is chronological order: the owner
        // lists the bucket and applies what comes back in the order it is given.
        String key = "data/%s/%06d-%s.json".formatted(outletCode, sequence, STAMP.format(clock.instant()));
        byte[] body = batch.toString().getBytes(StandardCharsets.UTF_8);

        // Uploaded before anything is stamped. If the upload fails the rows stay
        // unsent and the next push picks them up; stamping first would lose them
        // quietly, which is the one outcome worth engineering against.
        store.putBytes(body, key, "application/json", offsite);

        Instant now = clock.instant();
        for (SyncTables.Spec spec : SyncTables.UP) {
            if (spec.stampBy() == null || !counts.containsKey(spec.table())) continue;

            if (SyncTables.WATERMARK.equals(spec.stampBy())) {
                // The table refuses updates by trigger, so the position is kept
                // beside it. Advanced to the newest row actually sent, never to
                // "now" — anything written between the select above and here has
                // not been sent, and must not be skipped.
                jdbc.getJdbcTemplate().update(
                        ("insert into sync_watermark (table_name, last_sent_at) "
                                + "select ?, max(%s) from %s t where %s "
                                + "on conflict (table_name) do update set "
                                + "last_sent_at = excluded.last_sent_at")
                                .formatted(spec.markOn(), spec.table(), spec.selection()),
                        spec.table());
                continue;
            }

            jdbc.getJdbcTemplate().update(
                    "update %s set synced_at = ? where %s".formatted(spec.table(), spec.selection()),
                    java.sql.Timestamp.from(now));
        }

        branchProducts.markSent(products);

        recordBatch(key, outletCode, sequence, "PUSHED", total, body.length);
        audit.record(actor.userId(), "SYNC_PUSHED", "sync_batch", null, null,
                Map.of("key", key, "rows", total, "sequence", sequence),
                actor.outletId(), null, clientIp);

        return new SyncView.Transfer(true, 1, total, counts, List.of(key),
                "Cloud Sync uploaded %d rows.".formatted(total));
    }

    // --- channel 2, down ----------------------------------------------------

    @Override
    @Transactional
    public SyncView.Transfer ingest(PosPrincipal actor, String clientIp) {
        PosProperties.Offsite offsite = properties.backup().offsite();
        if (!offsite.isConfigured()) {
            return new SyncView.Transfer(false, 0, 0, Map.of(), List.of(),
                    "No bucket is configured, so there is nothing to read.");
        }

        // Its own uploads too. The owner's computer is usually a till as well,
        // and reading back what it sent an interval ago could only replace a
        // stock level or a customer with an older copy of itself.
        Set<String> alreadyIn = new HashSet<>(jdbc.getJdbcTemplate().queryForList(
                "select object_key from sync_batch", String.class));

        List<String> waiting = store.list("data/", offsite).stream()
                .filter(key -> key.endsWith(".json"))
                .filter(key -> !alreadyIn.contains(key))
                .toList();

        if (waiting.isEmpty()) {
            return new SyncView.Transfer(true, 0, 0, Map.of(), List.of(),
                    "Nothing new to bring in.");
        }

        // Read by V41's plan trigger, for this transaction only: rows arriving
        // here were sent by their branch and must not be queued to send again.
        jdbc.getJdbcTemplate().execute("set local pos.ingesting = 'on'");

        Map<String, Integer> counts = new LinkedHashMap<>();
        List<String> applied = new ArrayList<>();
        int total = 0;

        for (String key : waiting) {
            Optional<byte[]> body = store.get(key, offsite);
            if (body.isEmpty()) continue;

            JsonNode batch = readTree(new String(body.get(), StandardCharsets.UTF_8));
            JsonNode tables = batch.path("tables");
            String from = batch.path("outlet").asText("");
            int rows = 0;

            // Products first: the batch's sales may be of one made at the branch.
            List<JsonNode> products = new ArrayList<>();
            batch.path("products").forEach(products::add);
            for (JsonNode product : products) rows += branchProducts.apply(product, from);

            // In declared order, which is dependency order. A batch applied any
            // other way meets a foreign key that does not exist yet.
            for (SyncTables.Spec spec : SyncTables.UP) {
                JsonNode array = tables.get(spec.table());
                if (array == null || !array.isArray()) continue;
                for (JsonNode row : array) rows += apply(spec, row);
            }
            branchProducts.linkSuppliers(products);

            recordBatch(key, batch.path("outlet").asText(""), batch.path("sequence").asLong(0),
                    "INGESTED", rows, body.get().length);
            counts.merge(batch.path("outlet").asText("?"), rows, Integer::sum);
            applied.add(key);
            total += rows;
        }

        audit.record(actor.userId(), "SYNC_INGESTED", "sync_batch", null, null,
                Map.of("batches", applied.size(), "rows", total),
                actor.outletId(), null, clientIp);

        return new SyncView.Transfer(true, applied.size(), total, counts, applied,
                "Brought in %d rows from %d batch(es).".formatted(total, applied.size()));
    }

    /**
     * One row, rebuilt by Postgres from its own JSON.
     *
     * <p>{@code on conflict do nothing} for anything append-only, so a repeated
     * batch is a no-op; a real upsert only where the shop may legitimately have
     * changed the row since — and even then the shop is the only writer, so
     * "last one wins" cannot lose somebody else's edit.
     */
    private int apply(SyncTables.Spec spec, JsonNode row) {
        // A row that arrives was sent by the branch that owns it. Unstamped, the
        // owner's own push would send every branch's rows up again under the
        // owner's code, and read them back, for ever.
        if (row instanceof com.fasterxml.jackson.databind.node.ObjectNode object && object.has("synced_at")) {
            object.put("synced_at", clock.instant().toString());
        }
        String sql = spec.upsert()
                ? """
                  insert into %1$s select (json_populate_record(null::%1$s, cast(:row as json))).*
                  on conflict (%2$s) do update set %3$s
                  """.formatted(spec.table(), spec.conflict(), updateAssignments(spec))
                : """
                  insert into %1$s select (json_populate_record(null::%1$s, cast(:row as json))).*
                  on conflict (%2$s) do nothing
                  """.formatted(spec.table(), spec.conflict());

        // A savepoint, and not merely a catch. Postgres aborts the whole
        // transaction on any error, so catching the exception and carrying on
        // only means the next statement fails with "current transaction is
        // aborted" and the entire ingest dies — one row a trigger dislikes and
        // the owner sees nothing from any shop, with a stack trace that names
        // the wrong statement. The savepoint is what makes "skip this row"
        // actually skip only that row.
        jdbc.getJdbcTemplate().execute("savepoint sync_row");
        try {
            if ("terminal".equals(spec.table())) makeRoomForBranchTill(row);
            int applied = jdbc.update(sql, new MapSqlParameterSource("row", row.toString()));
            jdbc.getJdbcTemplate().execute("release savepoint sync_row");
            return applied;
        } catch (RuntimeException refused) {
            jdbc.getJdbcTemplate().execute("rollback to savepoint sync_row");

            // An audit entry is evidence: kept, with what this computer cannot
            // name left blank, rather than lost. A branch's setup account and
            // the placeholder outlet it signed in at exist only at the branch.
            if ("audit_log".equals(spec.table()) && forgetUnknownReferences(row)) {
                return apply(spec, row);
            }

            // Logged with its table so somebody can see what did not arrive,
            // rather than the owner's view quietly being short by one sale.
            log.error("Sync: {} row rejected: {}", spec.table(), refused.getMessage());
            return 0;
        }
    }

    /** Every column but the conflict key, set from the incoming row. */
    /** @return whether anything was cleared, so a retry can change the outcome */
    private boolean forgetUnknownReferences(JsonNode row) {
        if (!(row instanceof com.fasterxml.jackson.databind.node.ObjectNode entry)) return false;
        boolean cleared = false;
        for (String[] reference : new String[][] {
                {"actor_id", "app_user"}, {"outlet_id", "outlet"}, {"terminal_id", "terminal"}}) {
            String value = entry.path(reference[0]).asText("");
            if (value.isBlank() || "null".equals(value)) continue;
            Boolean known = jdbc.getJdbcTemplate().queryForObject(
                    "select exists (select 1 from %s where id = cast(? as uuid))".formatted(reference[1]),
                    Boolean.class, value);
            if (!Boolean.TRUE.equals(known)) {
                entry.putNull(reference[0]);
                cleared = true;
            }
        }
        return cleared;
    }

    /**
     * Head office creates a till "01" with every outlet it creates; the branch
     * computer creates its own, under a different id and usually the same code.
     * The code is unique per outlet, so the branch's till could not land, and
     * every shift and sale that names it was refused after it.
     *
     * <p>The branch's till is the one that trades. Head office's is moved aside
     * to a parked code and deactivated, never deleted — but only while nothing
     * has been rung up on it. One that has traded keeps its code, and the
     * branch's till is refused and logged rather than two tills' receipts being
     * confused.
     */
    private void makeRoomForBranchTill(JsonNode row) {
        String id = row.path("id").asText("");
        String outletId = row.path("outlet_id").asText("");
        String code = row.path("code").asText("");
        if (id.isBlank() || outletId.isBlank() || code.isBlank()) return;

        String parked = "Z" + id.replace("-", "").substring(0, 5).toUpperCase(Locale.ROOT);
        int moved = jdbc.getJdbcTemplate().update("""
                update terminal set code = ?, is_active = false,
                                    name = name || ' (replaced by the branch''s own till)'
                where outlet_id = cast(? as uuid) and upper(code) = upper(?) and id <> cast(? as uuid)
                  and not exists (select 1 from shift where shift.terminal_id = terminal.id)
                  and not exists (select 1 from sale where sale.terminal_id = terminal.id)
                """, parked, outletId, code, id);
        if (moved > 0) log.info("Sync: parked head office's unused till {} at outlet {} as {}", code, outletId, parked);
    }

    private String updateAssignments(SyncTables.Spec spec) {
        Set<String> keys = Arrays.stream(spec.conflict().split(","))
                .map(String::trim).collect(java.util.stream.Collectors.toSet());

        List<String> columns = jdbc.getJdbcTemplate().queryForList(
                "select column_name from information_schema.columns "
                        + "where table_schema = current_schema() and table_name = ?",
                String.class, spec.table());

        String assignments = columns.stream()
                .filter(column -> !keys.contains(column))
                .map(column -> "%1$s = excluded.%1$s".formatted(column))
                .collect(java.util.stream.Collectors.joining(", "));

        // A table whose only columns are its key has nothing to update; setting
        // the key to itself is valid SQL and says what is meant.
        return assignments.isBlank() ? "%1$s = excluded.%1$s".formatted(keys.iterator().next())
                : assignments;
    }

    @Override
    @Transactional // ingest's own annotation is bypassed by this self-call, and it needs one
    public SyncView.Transfer ingestIfHeadOffice(PosPrincipal actor) {
        if (!properties.deployment().isConsolidator() && !configuration.publishesHere()) {
            return new SyncView.Transfer(properties.backup().offsite().isConfigured(), 0, 0, Map.of(),
                    List.of(), "This computer is a branch; it does not take in other branches' trading.");
        }
        return ingest(actor, null);
    }

    // --- status -------------------------------------------------------------

    @Override
    @Transactional(readOnly = true)
    public SyncView.Status status() {
        PosProperties.Offsite offsite = properties.backup().offsite();
        String outletCode = outletCode();

        Map<String, Long> pending = new LinkedHashMap<>();
        long total = 0;
        if (roles.isBranch()) {
            Long products = jdbc.getJdbcTemplate().queryForObject(
                    "select count(*) from product where synced_at is null", Long.class);
            if (products != null && products > 0) {
                pending.put("product", products);
                total += products;
            }
        }
        for (SyncTables.Spec spec : SyncTables.UP) {
            if (spec.stampBy() == null) continue;
            Long count = jdbc.getJdbcTemplate().queryForObject(
                    "select count(*) from %s t where %s".formatted(spec.table(), spec.selection()),
                    Long.class);
            if (count != null && count > 0) {
                pending.put(spec.table(), count);
                total += count;
            }
        }

        Map<String, Object> last = lastBatch(outletCode);
        Instant lastPushed = last.get("recorded_at") instanceof java.sql.Timestamp at
                ? at.toInstant() : null;
        long lastSequence = last.get("sequence") instanceof Number number ? number.longValue() : 0;

        String summary;
        if (!offsite.isConfigured()) {
            summary = "Cloud Sync is off: no cloud storage has been set up on this computer.";
        } else if (total == 0) {
            summary = "All sales and activity from this computer have been sent.";
        } else {
            // Deliberately not an alarm. The till does not need the network to
            // trade; this only says how far behind the owner's view is.
            summary = "%d %s waiting to be sent. %s will go at the next sync.".formatted(total,
                    total == 1 ? "change is" : "changes are", total == 1 ? "It" : "They");
        }

        Map<String, Object> pulled = lastConfigPull();
        return new SyncView.Status(offsite.isConfigured(), outletCode,
                properties.deployment().mode().name(), total, pending,
                lastPushed, lastSequence, (Instant) pulled.get("at"), summary,
                roles.role().name(), (Instant) pulled.get("publishedAt"));
    }

    /**
     * From the audit trail rather than memory, so a restart does not make a
     * branch look as if it had never received its configuration.
     */
    private Map<String, Object> lastConfigPull() {
        List<Map<String, Object>> rows = jdbc.getJdbcTemplate().queryForList("""
                select created_at, after_json ->> 'publishedAt' as published_at from audit_log
                where action = 'CONFIG_PULLED' order by created_at desc limit 1
                """);
        Map<String, Object> pulled = new HashMap<>();
        if (rows.isEmpty()) return pulled;
        if (rows.getFirst().get("created_at") instanceof java.sql.Timestamp at) pulled.put("at", at.toInstant());
        pulled.put("publishedAt", parseInstant(rows.getFirst().get("published_at")));
        return pulled;
    }

    private static Instant parseInstant(Object value) {
        if (value == null) return null;
        try {
            return Instant.parse(value.toString());
        } catch (java.time.format.DateTimeParseException unreadable) {
            return null;
        }
    }

    @Override
    @Transactional(readOnly = true)
    public List<SyncView.Branch> branches() {
        // A branch is an outlet head office has published to or heard from.
        // The owner's own outlet is neither, and stays off the list.
        return jdbc.getJdbcTemplate().query("""
                select o.id, o.code, o.name,
                       (select max(a.created_at) from audit_log a
                         where a.action = 'CONFIG_PUBLISHED' and a.entity_id = o.id) as published_at,
                       (select a.after_json ->> 'publishedAt' from audit_log a
                         where a.action = 'CONFIG_PULLED' and a.outlet_id = o.id
                         order by a.created_at desc limit 1) as applied,
                       (select max(b.recorded_at) from sync_batch b
                         where b.direction = 'INGESTED' and upper(b.outlet_code) = upper(o.code)) as received_at
                from outlet o
                where o.is_active
                  and (exists (select 1 from audit_log a where a.action = 'CONFIG_PUBLISHED' and a.entity_id = o.id)
                       or exists (select 1 from sync_batch b where b.direction = 'INGESTED'
                                  and upper(b.outlet_code) = upper(o.code)))
                order by o.name
                """, (rows, index) -> new SyncView.Branch(
                rows.getObject("id", UUID.class), rows.getString("code"), rows.getString("name"),
                instant(rows.getTimestamp("published_at")), parseInstant(rows.getString("applied")),
                instant(rows.getTimestamp("received_at"))));
    }

    private static Instant instant(java.sql.Timestamp at) {
        return at == null ? null : at.toInstant();
    }

    @Override
    public List<SyncView.Configuration> publishChanged(PosPrincipal actor) {
        return configuration.publishChanged(actor);
    }

    // --- internals ----------------------------------------------------------

    private String outletCode() {
        String configured = properties.deployment().outletCode();
        if (configured != null && !configured.isBlank()) return configured.toUpperCase(Locale.ROOT);
        // A single-outlet instance knows which shop it is without being told.
        List<String> codes = jdbc.getJdbcTemplate().queryForList(
                "select code from outlet where is_active = true order by code", String.class);
        return codes.size() == 1 ? codes.getFirst() : "ALL";
    }

    /** Per-outlet, so two shops cannot both write batch 7. */
    private long nextSequence(String outletCode) {
        Long next = jdbc.getJdbcTemplate().queryForObject("""
                insert into sync_sequence (outlet_code, next_value) values (?, 2)
                on conflict (outlet_code)
                  do update set next_value = sync_sequence.next_value + 1
                returning next_value - 1
                """, Long.class, outletCode);
        return next == null ? 1 : next;
    }

    private void recordBatch(String key, String outletCode, long sequence, String direction,
                             int rows, long bytes) {
        jdbc.getJdbcTemplate().update("""
                insert into sync_batch (id, object_key, outlet_code, sequence, direction,
                                        row_count, byte_count)
                values (?, ?, ?, ?, ?, ?, ?)
                on conflict (object_key, direction) do nothing
                """, UUID.randomUUID(), key, outletCode, sequence, direction, rows, bytes);
    }

    private Map<String, Object> lastBatch(String outletCode) {
        List<Map<String, Object>> rows = jdbc.getJdbcTemplate().queryForList("""
                select sequence, recorded_at from sync_batch
                 where direction = 'PUSHED' and outlet_code = ?
                 order by sequence desc limit 1
                """, outletCode);
        return rows.isEmpty() ? Map.of() : rows.getFirst();
    }

    private JsonNode readTree(String value) {
        try {
            return json.readTree(value);
        } catch (Exception malformed) {
            throw new IllegalStateException("Could not read a sync payload", malformed);
        }
    }
}
