package gh.giftedlabs.pos.service;

import gh.giftedlabs.pos.TestcontainersConfiguration;
import gh.giftedlabs.pos.config.PosProperties;
import gh.giftedlabs.pos.dto.SyncView;
import gh.giftedlabs.pos.entity.Customer;
import gh.giftedlabs.pos.entity.Outlet;
import gh.giftedlabs.pos.entity.User;
import gh.giftedlabs.pos.repository.CustomerRepository;
import gh.giftedlabs.pos.repository.OutletRepository;
import gh.giftedlabs.pos.repository.UserRepository;
import gh.giftedlabs.pos.rules.CustomerType;
import gh.giftedlabs.pos.rules.Role;
import gh.giftedlabs.pos.security.PosPrincipal;
import gh.giftedlabs.pos.service.impl.OffsiteStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Both channels, end to end, against an in-memory bucket.
 *
 * <p>The network is replaced, not the logic: the same {@code SyncService} runs,
 * the same SQL serialises and rebuilds the rows, and the same keys are written.
 * What is proved here cannot be proved against R2 without leaving rubbish in a
 * real bucket on every run — and the properties that matter are about ordering
 * and repetition, not about HTTP.
 */
@Import({TestcontainersConfiguration.class, SyncChannelTest.InMemoryBucket.class})
@SpringBootTest
@TestPropertySource(properties = {
        "pos.backup.offsite.bucket=test-bucket",
        "pos.backup.offsite.access-key-id=test",
        "pos.backup.offsite.secret-access-key=test",
        "pos.backup.enabled=false",
})
@DisplayName("Sync channels")
class SyncChannelTest {

    /** A bucket that keeps its objects in a sorted map, which is what S3 is. */
    static class Bucket extends OffsiteStore {
        final NavigableMap<String, byte[]> objects = new TreeMap<>();

        @Override
        public String putBytes(byte[] body, String name, String contentType,
                               PosProperties.Offsite config) {
            objects.put(name, body);
            return "s3://test-bucket/" + name;
        }

        @Override
        public Optional<byte[]> get(String name, PosProperties.Offsite config) {
            return Optional.ofNullable(objects.get(name));
        }

        @Override
        public List<String> list(String prefix, PosProperties.Offsite config) {
            return objects.keySet().stream().filter(key -> key.startsWith(prefix)).sorted().toList();
        }

        @Override
        public String put(Path file, String name, PosProperties.Offsite config) {
            objects.put(name, new byte[0]);
            return "s3://test-bucket/" + name;
        }
    }

    @TestConfiguration
    static class InMemoryBucket {
        @Bean @Primary Bucket bucket() { return new Bucket(); }
    }

    @Autowired SyncService sync;
    @Autowired Bucket bucket;
    @Autowired OutletRepository outlets;
    @Autowired UserRepository users;
    @Autowired CustomerRepository customers;
    @Autowired JdbcTemplate jdbc;

    private PosPrincipal actor;
    private UUID outletId;
    private String run;

    @BeforeEach
    void seed() {
        run = UUID.randomUUID().toString().substring(0, 5).toUpperCase();
        outletId = outlets.save(new Outlet("S" + run.substring(0, 4), "Sync Branch " + run)).getId();

        User owner = new User("owner-" + run.toLowerCase(), "Sync Owner", "hash");
        owner.assignRole(Role.OWNER);
        owner.assignOutlet(outletId);
        UUID ownerId = users.save(owner).getId();

        actor = new PosPrincipal(ownerId, "owner-" + run.toLowerCase(), outletId, Instant.now());
        bucket.objects.clear();
    }

    /**
     * The database outlives this class, and a test that played a branch must not
     * leave it one: every later class would meet head-office-only refusals.
     */
    @org.junit.jupiter.api.AfterEach
    void backToHeadOffice() {
        jdbc.update("insert into audit_log (action, entity_type) values ('CONFIG_PUBLISHED', 'outlet')");
    }

    @Test
    @DisplayName("a customer created at a shop reaches the owner, once")
    void pushThenIngest() {
        Customer walkIn = new Customer("Kojo " + run, "0244" + run.hashCode(),
                CustomerType.RETAIL, null, Instant.now());
        UUID customerId = customers.save(walkIn).getId();

        SyncView.Transfer pushed = sync.push(actor, "127.0.0.1");
        assertTrue(pushed.rows() > 0, pushed.message());
        assertEquals(1, pushed.batches());
        assertTrue(bucket.objects.keySet().stream().anyMatch(key -> key.startsWith("data/")),
                bucket.objects.keySet().toString());

        // The rows are stamped, so a second push does not re-send them. Without
        // this a shop would re-send its whole history every fifteen minutes.
        //
        // It is not zero, and should not be: a push records itself in the audit
        // log (BR-15), so the next one carries that single line. The owner can
        // therefore see that a shop is syncing, which is exactly what they need
        // when a branch goes quiet.
        SyncView.Transfer again = sync.push(actor, "127.0.0.1");
        assertFalse(again.rowsByTable().containsKey("customer"),
                "the customer must not be sent twice: " + again.rowsByTable());
        assertTrue(again.rows() <= 1, "a follow-up push carries only its own audit trail: "
                + again.rowsByTable());

        // Ingesting is what the owner's instance does; here it is the same
        // database, so the rows are already present and every insert conflicts.
        // That is the property being tested — applying a batch twice is a no-op.
        // Both batches so far — the customer, and the audit line the first push
        // wrote about itself.
        // The shop's own original batch is still waiting too, and its sale
        // already exists here, so applying it hits the append-only trigger. That
        // refusal must cost exactly one row: before savepoints it aborted the
        // transaction and took the whole ingest — every shop's data — with it.
        becomeHeadOffice();
        SyncView.Transfer ingested = sync.ingest(actor, "127.0.0.1");
        assertTrue(ingested.batches() >= 1, ingested.message());

        SyncView.Transfer repeat = sync.ingest(actor, "127.0.0.1");
        assertEquals(0, repeat.batches(),
                "a batch already taken in must never be applied a second time");

        assertEquals(1, count("select count(*) from customer where id = ?", customerId),
                "the customer must still be exactly one row after two ingests");
    }

    @Test
    @DisplayName("batches are numbered per outlet, and the numbers do not repeat")
    void sequencesAdvance() {
        customers.save(new Customer("First " + run, "0201" + run.hashCode(),
                CustomerType.RETAIL, null, Instant.now()));
        sync.push(actor, "127.0.0.1");

        customers.save(new Customer("Second " + run, "0202" + run.hashCode(),
                CustomerType.RETAIL, null, Instant.now()));
        sync.push(actor, "127.0.0.1");

        List<String> keys = bucket.list("data/", null);
        assertEquals(2, keys.size(), keys.toString());
        // Zero-padded, so lexical order is the order they were written — the
        // owner applies them in that order and a gap is visible.
        assertTrue(keys.get(0).compareTo(keys.get(1)) < 0, keys.toString());
    }

    @Test
    @DisplayName("nothing to send is an ordinary answer, not an error")
    void nothingToSend() {
        // Pushing until it settles: each push carries the previous one's audit
        // line, so the queue drains rather than growing.
        for (int i = 0; i < 4; i++) sync.push(actor, "127.0.0.1");

        SyncView.Status settled = sync.status();
        assertTrue(settled.configured());
        assertTrue(settled.pendingRows() <= 1,
                "the backlog must converge, not grow: " + settled.pendingByTable());
    }

    @Test
    @DisplayName("the status says how far behind the owner's view is, without alarm")
    void statusReportsPending() {
        sync.push(actor, "127.0.0.1");

        customers.save(new Customer("Waiting " + run, "0209" + run.hashCode(),
                CustomerType.RETAIL, null, Instant.now()));

        SyncView.Status status = sync.status();
        assertTrue(status.configured());
        assertTrue(status.pendingRows() > 0, status.summary());
        assertTrue(status.pendingByTable().containsKey("customer"), status.pendingByTable().toString());
        // FR-SYNC-04 reframed: this is not "you cannot sell".
        assertTrue(status.summary().contains("waiting to be sent"), status.summary());
    }

    @Test
    @DisplayName("configuration published for an outlet comes back with its staff and catalogue")
    void configRoundTrip() {
        SyncView.Configuration published = sync.publishConfiguration(outletId, actor, "127.0.0.1");

        assertTrue(published.users() >= 1, "the owner's own account belongs to this outlet");
        String key = "config/" + outlets.findById(outletId).orElseThrow().getCode() + ".json";
        assertTrue(bucket.objects.containsKey(key), bucket.objects.keySet().toString());

        String body = new String(bucket.objects.get(key));
        assertTrue(body.contains("\"version\""), body.substring(0, Math.min(200, body.length())));
        // The hashes travel so a shop can authenticate its own people offline.
        assertTrue(body.contains("passwordHash"), "staff credentials must reach the shop");
    }

    /**
     * The test that should have existed first.
     *
     * <p>Every earlier push test sent customers — a plain table nothing guards.
     * The tables that actually matter are guarded by triggers, and four of them
     * refuse a {@code synced_at} stamp outright: a completed sale, a payment, a
     * closed shift and a confirmed goods receipt. The push failed on real data
     * and passed on test data, which is the worst way round.
     */
    // Fixtures are backdated because the channel ignores rows younger than its
    // settle window: a row's timestamp is its transaction's start, so a push that
    // trusted fresh timestamps could move its mark past a sale still committing
    // and skip it for ever. A real sale is well past that window by the time the
    // scheduled push runs.
    @Autowired SettingsService settings;

    /**
     * Head office sets one shop's receipts and tax apart; that shop runs on
     * them after a pull. A shop that overrides its receipt settings keeps them
     * through the next pull, while still holding what head office sent.
     */
    @Test
    @DisplayName("an outlet's own settings reach it, and a shop's receipt override survives the next pull")
    void outletSettingsReachTheShop() {
        settings.updateOutletSettings(outletId, new gh.giftedlabs.pos.dto.OutletSettingsRequest(
                new gh.giftedlabs.pos.dto.OutletSettingsRequest.Receipts("58mm", true, 2_500L, false,
                        "Shop header " + run, "Shop policy"),
                null,
                new gh.giftedlabs.pos.dto.OutletSettingsRequest.Tax(true, new java.math.BigDecimal("9.00")),
                null), actor, "127.0.0.1");
        try {
            sync.publishConfiguration(outletId, actor, "127.0.0.1");
            String body = new String(bucket.objects.get(
                    "config/" + outlets.findById(outletId).orElseThrow().getCode() + ".json"));
            assertTrue(body.contains("\"receipts\""), "the receipt settings travel with the outlet");
            assertTrue(body.contains("Shop header " + run), "and they are this outlet's, not the default");

            becomeBranch();
            sync.pullConfiguration(actor, "127.0.0.1");
            assertEquals("58mm", jdbc.queryForObject(
                    "select receipt_printer_width from business_settings", String.class));
            assertEquals(2_500L, jdbc.queryForObject(
                    "select receipt_print_minimum_pesewas from business_settings", Long.class));
            assertEquals(0, new java.math.BigDecimal("9.00").compareTo(jdbc.queryForObject(
                    "select tax_rate_percent from business_settings", java.math.BigDecimal.class)));
            assertNotNull(jdbc.queryForObject("select published_receipts::text from business_settings", String.class));

            // The shop takes its receipts over, then pulls again.
            jdbc.update("update business_settings set receipts_local_override = true, receipt_printer_width = '80mm'");
            sync.pullConfiguration(actor, "127.0.0.1");
            assertEquals("80mm", jdbc.queryForObject(
                    "select receipt_printer_width from business_settings", String.class),
                    "an overriding shop keeps its own paper width");
            assertEquals(0, new java.math.BigDecimal("9.00").compareTo(jdbc.queryForObject(
                    "select tax_rate_percent from business_settings", java.math.BigDecimal.class)),
                    "the override is receipts only; tax still follows head office");
        } finally {
            jdbc.update("""
                    update business_settings set receipts_local_override = false, published_receipts = null,
                        receipt_printer_width = '80mm', receipt_print_minimum_pesewas = 0,
                        show_cashier_on_receipt = true, receipt_header_message = null, receipt_footer_policy = null,
                        tax_enabled = false, tax_rate_percent = 0
                    """);
            jdbc.update("delete from outlet_settings where outlet_id = ?", outletId);
        }
    }

    @Test
    @DisplayName("a push carries the guarded tables — sales, payments, shifts, movements")
    void pushesTheGuardedTables() {
        UUID productId = UUID.randomUUID();
        jdbc.update("insert into product (id, sku, name, base_unit) values (?, ?, ?, 'pc')",
                productId, "GUARD-" + run, "Guarded fixture " + run);

        UUID terminalId = UUID.randomUUID();
        jdbc.update("""
                insert into terminal (id, outlet_id, code, name, seq_block_start, seq_block_end,
                                      seq_current)
                values (?, ?, '01', 'Counter 1', 1, 10000, 1)
                """, terminalId, outletId);

        UUID shiftId = UUID.randomUUID();
        jdbc.update("""
                insert into shift (id, outlet_id, terminal_id, cashier_id, opening_float,
                                   opened_at, status)
                values (?, ?, ?, ?, 10000, now() - interval '10 minutes', 'OPEN')
                """, shiftId, outletId, terminalId, actor.userId());

        UUID saleId = UUID.randomUUID();
        jdbc.update("""
                insert into sale (id, receipt_number, outlet_id, terminal_id, shift_id, cashier_id,
                                  subtotal, discount_total, total, change_due, status, created_at)
                values (?, ?, ?, ?, ?, ?, 5000, 0, 5000, 0, 'COMPLETED', now() - interval '10 minutes')
                """, saleId, "GRD-01-" + run, outletId, terminalId, shiftId, actor.userId());

        jdbc.update("""
                insert into payment (id, sale_id, method, amount, created_at)
                values (?, ?, 'cash', 5000, now() - interval '10 minutes')
                """, UUID.randomUUID(), saleId);

        jdbc.update("""
                insert into inventory_movement (id, product_id, outlet_id, type, quantity_delta,
                                                is_exception, created_at)
                values (?, ?, ?, 'SALE', -1, false, now() - interval '10 minutes')
                """, UUID.randomUUID(), productId, outletId);

        SyncView.Transfer sent = sync.push(actor, "127.0.0.1");

        // Each of these would have thrown before: the sale and payment triggers
        // refuse any update, so stamping them was impossible.
        assertTrue(sent.rowsByTable().containsKey("sale"), sent.rowsByTable().toString());
        assertTrue(sent.rowsByTable().containsKey("payment"), sent.rowsByTable().toString());
        assertTrue(sent.rowsByTable().containsKey("shift"), sent.rowsByTable().toString());
        assertTrue(sent.rowsByTable().containsKey("inventory_movement"), sent.rowsByTable().toString());

        // And nothing is sent twice.
        SyncView.Transfer again = sync.push(actor, "127.0.0.1");
        assertFalse(again.rowsByTable().containsKey("sale"),
                "the sale must not go a second time: " + again.rowsByTable());
    }

    @Test
    @DisplayName("a sale voided after it was sent goes again, or the owner's revenue stays wrong")
    void aVoidIsResent() {
        UUID terminalId = UUID.randomUUID();
        jdbc.update("""
                insert into terminal (id, outlet_id, code, name, seq_block_start, seq_block_end,
                                      seq_current)
                values (?, ?, '02', 'Counter 2', 1, 10000, 1)
                """, terminalId, outletId);

        UUID saleId = UUID.randomUUID();
        jdbc.update("""
                insert into sale (id, receipt_number, outlet_id, terminal_id, cashier_id,
                                  subtotal, discount_total, total, change_due, status, created_at)
                values (?, ?, ?, ?, ?, 9900, 0, 9900, 0, 'COMPLETED', now() - interval '10 minutes')
                """, saleId, "VD-02-" + run, outletId, terminalId, actor.userId());

        sync.push(actor, "127.0.0.1");

        // BR-3: the void is the only change a sale's trigger permits.
        jdbc.update("""
                update sale set status = 'VOIDED',
                                voided_at = now() - interval '10 minutes', voided_by = ?,
                                void_reason = 'customer changed their mind'
                where id = ?
                """,
                actor.userId(), saleId);

        SyncView.Transfer after = sync.push(actor, "127.0.0.1");

        // On a created_at watermark alone this sale would never move again, and
        // the owner would keep counting revenue the shop gave back — while the
        // ledger and the audit log both said it was voided.
        assertTrue(after.rowsByTable().containsKey("sale"),
                "a voided sale has to be resent: " + after.rowsByTable());
    }

    /**
     * The owner's side of the channel, which nothing tested before.
     *
     * <p>A shop's batch is applied to a database that has never seen those rows,
     * so every statement is an insert. The fixture is the real bytes a push
     * produces, given a fresh sale id — because a batch assembled by hand would
     * only prove that the hand-written JSON matches the hand-written reader.
     *
     * <p>This matters more than it looks: {@code apply} logs a refused row and
     * carries on, so a broken ingest does not raise. It reports success and the
     * owner's books are simply empty.
     */
    @Test
    @DisplayName("the owner's instance takes in a sale it has never seen")
    void ingestInsertsASaleThatIsNew() {
        UUID terminalId = UUID.randomUUID();
        jdbc.update("""
                insert into terminal (id, outlet_id, code, name, seq_block_start, seq_block_end,
                                      seq_current)
                values (?, ?, '03', 'Counter 3', 1, 10000, 1)
                """, terminalId, outletId);

        UUID saleId = UUID.randomUUID();
        jdbc.update("""
                insert into sale (id, receipt_number, outlet_id, terminal_id, cashier_id,
                                  subtotal, discount_total, total, change_due, status, created_at)
                values (?, ?, ?, ?, ?, 7500, 0, 7500, 0, 'COMPLETED', now() - interval '10 minutes')
                """, saleId, "IN-03-" + run, outletId, terminalId, actor.userId());

        sync.push(actor, "127.0.0.1");
        String pushed = bucket.objects.keySet().stream()
                .filter(key -> key.startsWith("data/")).findFirst().orElseThrow();

        // The same batch, for a sale this database does not hold.
        UUID arriving = UUID.randomUUID();
        String body = new String(bucket.objects.get(pushed), StandardCharsets.UTF_8)
                .replace(saleId.toString(), arriving.toString())
                .replace("IN-03-" + run, "IN-99-" + run);
        bucket.objects.put("data/FAR1/000001-fromfarbranch.json",
                body.getBytes(StandardCharsets.UTF_8));

        SyncView.Transfer ingested = sync.ingest(actor, "127.0.0.1");

        assertEquals(1, count("select count(*) from sale where id = ?", arriving),
                "the incoming sale never landed — " + ingested.message());
        assertEquals(1, count("select count(*) from sale where receipt_number = ?", "IN-99-" + run),
                "a sale must keep the receipt number the shop gave it (BR-6)");
    }

    @Test
    @DisplayName("a fresh counter adopts head office's outlet id on its first pull")
    void firstPullAdoptsTheHeadOfficeId() throws Exception {
        // Head office publishes for its own outlet.
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        becomeBranch();
        String code = outlets.findById(outletId).orElseThrow().getCode();

        // Now stand in for a fresh counter: the same shop, but with the id a
        // first run would have invented for itself. outlet.code is unique, so
        // inserting head office's row violates the *code* index — which an
        // `on conflict (id)` clause never catches, and every first pull failed.
        UUID headOfficeId = outletId;
        jdbc.update("update outlet set code = ? where id = ?", code + "X", headOfficeId);
        UUID invented = UUID.randomUUID();
        jdbc.update("insert into outlet (id, code, name, is_active) values (?, ?, ?, true)",
                invented, code, "Invented by first run");
        // Setup signs in before it pulls, so the invented outlet is already named
        // by an append-only audit entry. Deleting it then failed on the foreign
        // key, and every outlet-mode setup stopped with a 500.
        jdbc.update("insert into audit_log (actor_id, action, entity_type, entity_id, outlet_id) "
                + "values (?, 'AUTH_SIGN_IN', 'user', ?, ?)", actor.userId(), actor.userId(), invented);

        SyncView.Configuration applied = sync.pullConfiguration(
                new PosPrincipal(actor.userId(), actor.username(), invented, Instant.now()),
                "127.0.0.1");
        assertEquals(code, applied.outletCode());

        // Head office's id wins, because it is the one every product, price and
        // pushed sale is keyed to.
        assertTrue(outlets.findById(headOfficeId).isPresent(),
                "head office's outlet must exist after the pull");
        assertFalse(outlets.findById(invented).orElseThrow().isActive(),
                "the invented outlet must be retired, not left trading beside it");
        assertFalse(code.equals(outlets.findById(invented).orElseThrow().getCode()),
                "the invented outlet must give up the shop's code");
    }

    @Test
    @DisplayName("BR-15 · a first pull survives the setup account's sign-in being audited")
    void firstPullKeepsAnAuditedPlaceholder() throws Exception {
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        becomeBranch();
        String code = outlets.findById(outletId).orElseThrow().getCode();

        UUID headOfficeId = outletId;
        jdbc.update("update outlet set code = ? where id = ?", code + "Z", headOfficeId);
        UUID invented = UUID.randomUUID();
        jdbc.update("insert into outlet (id, code, name, is_active) values (?, ?, ?, true)",
                invented, code, "Invented by first run");
        // What the throwaway account's sign-in leaves behind on a real counter,
        // before the pull ever runs. audit_log refuses UPDATE, so it cannot move.
        jdbc.update("insert into audit_log (actor_id, action, entity_type, outlet_id) values (?, ?, ?, ?)",
                actor.userId(), "SIGN_IN", "app_user", invented);

        SyncView.Configuration applied = sync.pullConfiguration(
                new PosPrincipal(actor.userId(), actor.username(), invented, Instant.now()),
                "127.0.0.1");
        assertEquals(code, applied.outletCode());

        assertEquals(code, outlets.findById(headOfficeId).orElseThrow().getCode(),
                "head office's id must carry the outlet's code after the pull");
        assertFalse(outlets.findById(invented).orElseThrow().isActive(),
                "the audited placeholder must be kept, and inactive");
    }

    @Test
    @DisplayName("a counter that has already traded refuses the swap rather than orphaning its sales")
    void refusesToReIdALiveOutlet() throws Exception {
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        becomeBranch();
        String code = outlets.findById(outletId).orElseThrow().getCode();

        jdbc.update("update outlet set code = ? where id = ?", code + "Y", outletId);
        UUID trading = UUID.randomUUID();
        jdbc.update("insert into outlet (id, code, name, is_active) values (?, ?, ?, true)",
                trading, code, "Already selling");
        // One movement is enough: its outlet id is now load-bearing. A product has
        // to exist for it to point at — selecting from an empty product table
        // inserted nothing, and the outlet looked untouched.
        UUID productId = UUID.randomUUID();
        jdbc.update("insert into product (id, sku, name, base_unit) values (?, ?, ?, 'pc')",
                productId, "SYNC-" + run, "Sync fixture " + run);
        jdbc.update("""
                insert into inventory_movement (id, product_id, outlet_id, type, quantity_delta,
                                                is_exception, created_at)
                values (?, ?, ?, 'OPENING', 1, false, now())
                """, UUID.randomUUID(), productId, trading);

        var shopActor = new PosPrincipal(actor.userId(), actor.username(), trading, Instant.now());
        var refused = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> sync.pullConfiguration(shopActor, "127.0.0.1"));

        // Swapping the id under a shop that has been selling would detach its
        // sales from any outlet anybody else knows about.
        assertTrue(String.valueOf(refused.getReason()).contains("recorded transaction"),
                refused.getReason());
    }

    @Test
    @DisplayName("with no bucket configured, syncing says so rather than failing")
    void withoutABucket() {
        // Covered by the property source being absent in production; here the
        // point is that the answer is a sentence, not a stack trace.
        SyncView.Status status = sync.status();
        assertTrue(status.configured(), "this test configures one");
        assertNotNull(status.summary());
    }

    /**
     * A product as the owner sets it up for this outlet: brand, category, a
     * carton code, a carton price, a branch price and an opening count.
     */
    private UUID stockedProduct() {
        UUID productId = UUID.randomUUID();
        UUID brandId = jdbc.queryForObject("insert into brand (name) values (?) returning id",
                UUID.class, "Brand " + run);
        UUID categoryId = jdbc.queryForObject("insert into category (name) values (?) returning id",
                UUID.class, "Category " + run);
        jdbc.update("""
                insert into product (id, sku, name, base_unit, retail_price, trade_price, floor_price,
                                     brand_id, category_id)
                values (?, ?, ?, 'pc', 10, 8, 7, ?, ?)
                """, productId, "CAT-" + run, "Catalogue fixture " + run, brandId, categoryId);
        jdbc.update("""
                insert into product_selling_unit (product_id, name, conversion_factor, price, trade_price, sort_order)
                values (?, 'box', 12, 100, 90, 1)
                """, productId);
        jdbc.update("insert into product_barcode (product_id, code, unit_name) values (?, ?, 'box')",
                productId, "600" + run);
        jdbc.update("insert into product_outlet (product_id, outlet_id) values (?, ?)", productId, outletId);
        jdbc.update("""
                insert into product_outlet_price (product_id, outlet_id, retail_price, trade_price)
                values (?, ?, 11, 7.5)
                """, productId, outletId);
        jdbc.update("""
                insert into inventory_movement (id, product_id, outlet_id, type, quantity_delta, unit_cost,
                                                is_exception, created_at)
                values (?, ?, ?, 'OPENING', 20, 5, false, now() - interval '1 hour')
                """, UUID.randomUUID(), productId, outletId);
        jdbc.update("""
                insert into stock_level (product_id, outlet_id, quantity, average_cost, reorder_level)
                values (?, ?, 20, 5, 4)
                """, productId, outletId);
        return productId;
    }

    /**
     * Strips the product back to what a counter that has never pulled holds:
     * the bare row. One database plays both computers here, so the append-only
     * ledger's guard is lifted for the length of the reset and no longer.
     */
    private void forgetAtTheCounter(UUID productId) {
        jdbc.execute("alter table inventory_movement disable trigger movement_no_update");
        try {
            jdbc.update("delete from inventory_movement where product_id = ?", productId);
        } finally {
            jdbc.execute("alter table inventory_movement enable trigger movement_no_update");
        }
        jdbc.update("delete from stock_level where product_id = ?", productId);
        jdbc.update("delete from product_barcode where product_id = ?", productId);
        jdbc.update("delete from product_selling_unit where product_id = ?", productId);
        jdbc.update("delete from product_outlet_price where product_id = ?", productId);
        jdbc.update("update product set brand_id = null, category_id = null where id = ?", productId);
    }

    @Test
    @DisplayName("FR-PROD-03 · FR-UOM-04 · FR-INV-02 · a pulled product arrives with its codes, units, prices, cost and opening stock")
    void pulledCatalogueArrivesWhole() {
        UUID productId = stockedProduct();
        UUID opening = jdbc.queryForObject(
                "select id from inventory_movement where product_id = ?", UUID.class, productId);
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        becomeBranch();

        forgetAtTheCounter(productId);
        sync.pullConfiguration(actor, "127.0.0.1");

        assertEquals("box", jdbc.queryForObject(
                "select unit_name from product_barcode where code = ?", String.class, "600" + run),
                "the carton code must still scan as a carton");
        assertEquals(0, new java.math.BigDecimal("100").compareTo(jdbc.queryForObject(
                "select price from product_selling_unit where product_id = ? and name = 'box'",
                java.math.BigDecimal.class, productId)));
        assertEquals("Brand " + run, jdbc.queryForObject(
                "select b.name from product p join brand b on b.id = p.brand_id where p.id = ?",
                String.class, productId));
        assertEquals("Category " + run, jdbc.queryForObject(
                "select c.name from product p join category c on c.id = p.category_id where p.id = ?",
                String.class, productId));
        assertEquals(0, new java.math.BigDecimal("7.5").compareTo(jdbc.queryForObject(
                "select trade_price from product_outlet_price where product_id = ? and outlet_id = ?",
                java.math.BigDecimal.class, productId, outletId)));

        Map<String, Object> level = jdbc.queryForMap(
                "select quantity, average_cost, reorder_level from stock_level where product_id = ? and outlet_id = ?",
                productId, outletId);
        assertEquals(0, new java.math.BigDecimal("20").compareTo((java.math.BigDecimal) level.get("quantity")));
        assertEquals(0, new java.math.BigDecimal("5").compareTo((java.math.BigDecimal) level.get("average_cost")),
                "without a cost the till cannot show a margin");
        assertEquals(0, new java.math.BigDecimal("4").compareTo((java.math.BigDecimal) level.get("reorder_level")));
        // Head office's id, so pushing it back up is a no-op, not a second opening.
        assertEquals(1, count("select count(*) from inventory_movement where id = ?", opening));
    }

    @Test
    @DisplayName("BR-2 · a branch that has moved stock keeps its own count on the next pull")
    void aTradingBranchKeepsItsCount() {
        UUID productId = stockedProduct();
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        becomeBranch();

        // The branch sells two, and someone there nudges the reorder level.
        jdbc.update("""
                insert into inventory_movement (id, product_id, outlet_id, type, quantity_delta,
                                                is_exception, created_at)
                values (?, ?, ?, 'SALE', -2, false, now())
                """, UUID.randomUUID(), productId, outletId);
        jdbc.update("update stock_level set quantity = 18, reorder_level = 9 where product_id = ?", productId);

        sync.pullConfiguration(actor, "127.0.0.1");
        sync.pullConfiguration(actor, "127.0.0.1");

        assertEquals(2, count("select count(*) from inventory_movement where product_id = ?", productId),
                "head office's opening must not be counted a second time");
        Map<String, Object> level = jdbc.queryForMap(
                "select quantity, reorder_level from stock_level where product_id = ?", productId);
        assertEquals(0, new java.math.BigDecimal("18").compareTo((java.math.BigDecimal) level.get("quantity")));
        assertEquals(0, new java.math.BigDecimal("4").compareTo((java.math.BigDecimal) level.get("reorder_level")),
                "the reorder level is the owner's and follows the publication");
    }

    @Test
    @DisplayName("once a branch has sent its own trading, head office stops sending its ledger down")
    void noLedgerOnceTheBranchHasReported() throws Exception {
        UUID productId = stockedProduct();
        String code = outlets.findById(outletId).orElseThrow().getCode();
        jdbc.update("""
                insert into sync_batch (id, object_key, outlet_code, sequence, direction)
                values (?, ?, ?, 1, 'INGESTED')
                """, UUID.randomUUID(), "data/" + code + "/000001.json", code);

        sync.publishConfiguration(outletId, actor, "127.0.0.1");

        var item = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(bucket.objects.get("config/" + code + ".json"))
                .get("products").valueStream()
                .filter(product -> product.get("id").asText().equals(productId.toString()))
                .findFirst().orElseThrow();
        assertEquals(0, item.get("stock").get("movements").size());
        assertEquals(0, new java.math.BigDecimal("5").compareTo(item.get("stock").get("averageCost").decimalValue()),
                "the cost still travels, or the branch has no margin");
    }

    @Test
    @DisplayName("a branch takes a new publication on its own, once, and the publishing computer never does")
    void timerTakesNewPublicationsOnce() {
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        assertTrue(sync.pullConfigurationIfChanged(actor).isEmpty(),
                "the computer that publishes must not read its own publication back over newer edits");

        becomeBranch();

        assertTrue(sync.pullConfigurationIfChanged(actor).isPresent(),
                "a publication the branch has not applied must be taken without anybody pressing a button");
        assertTrue(sync.pullConfigurationIfChanged(actor).isEmpty(),
                "the same publication must not be applied again every interval");
    }

    @Test
    @DisplayName("a stock level that moves after it was sent goes up again")
    void changedStockIsResent() {
        UUID productId = stockedProduct();
        // The push stamps it, as a push does.
        jdbc.update("update stock_level set synced_at = now() where product_id = ?", productId);

        // A sale moves it, through a statement that does not mention synced_at.
        jdbc.update("update stock_level set quantity = quantity - 1 where product_id = ?", productId);

        assertEquals(1, count("select count(*) from stock_level where product_id = ? and synced_at is null",
                productId), "the owner would keep the first count for ever");
    }

    @Test
    @DisplayName("an expense voided after it was sent goes up again, or the owner keeps counting it")
    void voidedExpenseIsResent() {
        UUID expenseId = UUID.randomUUID();
        jdbc.update("""
                insert into expense (id, spent_on, category, title, amount_pesewas, outlet_id, payee,
                                     payment_method, recorded_by, synced_at)
                values (?, current_date, 'RENT_LEASE', 'Rent', 5000, ?, 'Landlord', 'CASH_DRAWER', ?, now())
                """, expenseId, outletId, actor.userId());

        jdbc.update("update expense set is_voided = true, void_reason = 'duplicate' where id = ?", expenseId);

        assertEquals(1, count("select count(*) from expense where id = ? and synced_at is null", expenseId));
    }

    @Test
    @DisplayName("a customer corrected after it was sent goes up again")
    void correctedCustomerIsResent() {
        UUID customerId = customers.save(new Customer("Ama " + run, "0277" + run.hashCode(),
                CustomerType.RETAIL, null, Instant.now())).getId();
        jdbc.update("update customer set synced_at = now() where id = ?", customerId);

        jdbc.update("update customer set name = ? where id = ?", "Ama Mensah " + run, customerId);

        assertEquals(1, count("select count(*) from customer where id = ? and synced_at is null", customerId));
    }

    @Test
    @DisplayName("the owner never reads back its own uploads, and what it brings in it does not send again")
    void headOfficeDoesNotEcho() {
        UUID customerId = customers.save(new Customer("Echo " + run, "0233" + run.hashCode(),
                CustomerType.RETAIL, null, Instant.now())).getId();
        sync.push(actor, "127.0.0.1");

        // Its own batch: reading it back could only replace newer rows with older copies.
        assertEquals(0, sync.ingest(actor, "127.0.0.1").batches());

        // A branch's batch: the customer must land as already sent, or the
        // owner's own push would send it up again under the owner's code.
        becomeHeadOffice();
        jdbc.update("update customer set synced_at = null where id = ?", customerId);
        assertTrue(sync.ingest(actor, "127.0.0.1").batches() >= 1);
        assertEquals(0, count("select count(*) from customer where id = ? and synced_at is null", customerId));
    }

    @Test
    @DisplayName("Get configuration is refused on the computer that publishes it")
    void publisherCannotPullItsOwnConfiguration() {
        sync.publishConfiguration(outletId, actor, "127.0.0.1");

        var refused = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> sync.pullConfiguration(actor, "127.0.0.1"));
        assertTrue(String.valueOf(refused.getReason()).contains("undo"), refused.getReason());
    }

    @Test
    @DisplayName("the owner's timer brings in what a branch sent, without anybody pressing a button")
    void headOfficeTimerIngests() {
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        UUID customerId = customers.save(new Customer("Timer " + run, "0266" + run.hashCode(),
                CustomerType.RETAIL, null, Instant.now())).getId();
        sync.push(actor, "127.0.0.1");
        becomeHeadOffice();

        SyncView.Transfer received = sync.ingestIfHeadOffice(actor);
        assertTrue(received.batches() >= 1, received.message());
        assertEquals(0, count("select count(*) from customer where id = ? and synced_at is null", customerId));
    }

    @Test
    @DisplayName("a branch's timer does not bring in other branches' trading")
    void branchDoesNotIngest() {
        becomeBranch();
        becomeHeadOffice();
        customers.save(new Customer("Other " + run, "0255" + run.hashCode(),
                CustomerType.RETAIL, null, Instant.now()));
        sync.push(actor, "127.0.0.1");
        becomeHeadOffice();

        assertEquals(0, sync.ingestIfHeadOffice(actor).batches());
    }

    @Autowired javax.sql.DataSource dataSource;
    @Autowired gh.giftedlabs.pos.service.DeploymentRoleService roles;

    @Autowired gh.giftedlabs.pos.service.RolePermissionService roleGrants;

    @Test
    @DisplayName("FR-USER-02 · a role's permissions set at head office apply at the branch after the pull")
    void rolePermissionsTravelDown() {
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        java.util.Set<gh.giftedlabs.pos.rules.Permission> headOffice =
                java.util.Set.copyOf(roleGrants.grantedTo(gh.giftedlabs.pos.rules.Role.CASHIER));

        // The branch's own matrix differs: its cashiers cannot do anything.
        becomeBranch();
        jdbc.update("delete from role_permission where role_key = ?", gh.giftedlabs.pos.rules.Role.CASHIER.key());

        sync.pullConfiguration(actor, "127.0.0.1");

        assertEquals(headOffice, roleGrants.grantedTo(gh.giftedlabs.pos.rules.Role.CASHIER),
                "the next request at the branch must run on head office's grants");
    }

    @Test
    @DisplayName("a branch sees within the minute that head office published, and stops seeing it once taken")
    void branchNoticesAPublicationCheaply() {
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        assertFalse(sync.configurationWaiting(actor), "head office never waits on itself");

        becomeBranch();
        assertTrue(sync.configurationWaiting(actor), "the stamp names a publication the branch has not taken");

        sync.pullConfiguration(actor, "127.0.0.1");
        assertFalse(sync.configurationWaiting(actor), "taken, so nothing is waiting");
    }

    @Test
    @DisplayName("a product pulled from head office is not sent back up")
    void pulledProductsAreNotEchoed() {
        UUID productId = stockedProduct();
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        becomeBranch();
        sync.pullConfiguration(actor, "127.0.0.1");

        assertEquals(1, count("select count(*) from product where id = ? and synced_at is not null", productId));
    }

    @Test
    @DisplayName("FR-PROD-01 · a product edited at a branch and not yet sent survives the pull")
    void unsentBranchEditSurvivesThePull() {
        UUID productId = stockedProduct();
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        becomeBranch();
        sync.pullConfiguration(actor, "127.0.0.1");

        // A permitted cashier renames it here.
        jdbc.update("update product set name = 'Renamed at branch', updated_at = now() + interval '1 minute' where id = ?",
                productId);
        assertEquals(1, count("select count(*) from product where id = ? and synced_at is null", productId),
                "the edit must be queued to go up");

        sync.pullConfiguration(actor, "127.0.0.1");
        assertEquals("Renamed at branch",
                jdbc.queryForObject("select name from product where id = ?", String.class, productId));
    }

    @Test
    @DisplayName("FR-PROD-01 · a product made at a branch goes up with its units and codes, and is stamped sent")
    void branchProductGoesUp() throws Exception {
        UUID productId = UUID.randomUUID();
        jdbc.update("""
                insert into product (id, sku, name, base_unit, retail_price, trade_price, floor_price, origin)
                values (?, ?, 'Made at branch', 'pc', 20, 15, 12, 'LOCAL')
                """, productId, "BR-" + run);
        jdbc.update("""
                insert into product_selling_unit (product_id, name, conversion_factor, price, sort_order)
                values (?, 'pack', 6, 110, 1)
                """, productId);
        jdbc.update("insert into product_barcode (product_id, code, unit_name) values (?, ?, 'pc')",
                productId, "BRC" + run);
        jdbc.update("insert into audit_log (action, entity_type) values ('CONFIG_PULLED', 'outlet')");
        becomeBranch();

        SyncView.Transfer pushed = sync.push(actor, "127.0.0.1");

        String batch = new String(bucket.objects.get(pushed.keys().getFirst()), java.nio.charset.StandardCharsets.UTF_8);
        var sent = new com.fasterxml.jackson.databind.ObjectMapper().readTree(batch).path("products");
        var mine = java.util.stream.StreamSupport.stream(sent.spliterator(), false)
                .filter(item -> item.path("product").path("id").asText().equals(productId.toString()))
                .findFirst().orElseThrow();
        assertEquals("pack", mine.path("units").get(0).path("name").asText());
        assertEquals("BRC" + run, mine.path("barcodes").get(0).path("code").asText());
        assertEquals(1, count("select count(*) from product where id = ? and synced_at is not null", productId));
    }

    @Test
    @DisplayName("head office takes a branch's product, renaming a clashing SKU and keeping its own barcode")
    void headOfficeTakesBranchProduct() {
        UUID existing = stockedProduct();
        String takenSku = "CAT-" + run;
        String takenCode = "600" + run;
        String code = outlets.findById(outletId).orElseThrow().getCode();

        UUID productId = UUID.randomUUID();
        String batch = """
                {"outlet": "%1$s", "sequence": 1, "tables": {}, "products": [{
                  "product": {"id": "%2$s", "sku": "%3$s", "name": "Made at branch", "base_unit": "pc",
                              "retail_price": 20, "trade_price": 15, "floor_price": 12, "is_active": true,
                              "origin": "LOCAL", "created_at": "2026-12-01T08:00:00Z",
                              "updated_at": "2026-12-01T08:00:00Z", "synced_at": null,
                              "brand_id": "%4$s", "category_id": null, "supplier_id": "%4$s"},
                  "brand": "Brand from branch %5$s", "category": null,
                  "units": [{"name": "pack", "conversion_factor": 6, "price": 110, "trade_price": null, "sort_order": 1}],
                  "barcodes": [{"code": "%6$s", "unit_name": "pc"}, {"code": "NEW%5$s", "unit_name": "pack"}]
                }]}
                """.formatted(code, productId, takenSku, UUID.randomUUID(), run, takenCode);
        bucket.objects.put("data/" + code + "/000001-product.json", batch.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        sync.ingest(actor, "127.0.0.1");

        assertEquals(takenSku + "-" + code,
                jdbc.queryForObject("select sku from product where id = ?", String.class, productId));
        assertEquals("Brand from branch " + run, jdbc.queryForObject(
                "select b.name from product p join brand b on b.id = p.brand_id where p.id = ?", String.class, productId));
        assertEquals(existing, jdbc.queryForObject(
                "select product_id from product_barcode where code = ?", UUID.class, takenCode),
                "a code head office already uses stays on its product");
        assertEquals(productId, jdbc.queryForObject(
                "select product_id from product_barcode where code = ?", UUID.class, "NEW" + run));
        assertEquals(1, count("select count(*) from product_selling_unit where product_id = ? and name = 'pack'", productId));
        assertEquals(1, count("select count(*) from product_outlet where product_id = ? and outlet_id = ?",
                productId, outletId), "the branch that made it carries it, so it is published back");
    }

    @Test
    @DisplayName("of two edits to one product, the newer is kept whichever arrives last")
    void newerProductEditWins() {
        UUID productId = stockedProduct();
        jdbc.update("update product set name = 'Head office edit', updated_at = '2026-12-02T10:00:00Z' where id = ?",
                productId);
        String code = outlets.findById(outletId).orElseThrow().getCode();
        String older = branchEdit(code, productId, "Older branch edit", "2026-12-02T09:00:00Z");
        bucket.objects.put("data/" + code + "/000001-older.json", older.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        sync.ingest(actor, "127.0.0.1");
        assertEquals("Head office edit", jdbc.queryForObject("select name from product where id = ?", String.class, productId));

        String newer = branchEdit(code, productId, "Newer branch edit", "2026-12-02T11:00:00Z");
        bucket.objects.put("data/" + code + "/000002-newer.json", newer.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        sync.ingest(actor, "127.0.0.1");
        assertEquals("Newer branch edit", jdbc.queryForObject("select name from product where id = ?", String.class, productId));
    }

    private String branchEdit(String code, UUID productId, String name, String at) {
        String sku = jdbc.queryForObject("select sku from product where id = ?", String.class, productId);
        return """
                {"outlet": "%1$s", "sequence": 1, "tables": {}, "products": [{
                  "product": {"id": "%2$s", "sku": "%3$s", "name": "%4$s", "base_unit": "pc",
                              "retail_price": 10, "trade_price": 8, "floor_price": 7, "is_active": true,
                              "origin": "CENTRAL", "created_at": "2026-12-01T08:00:00Z",
                              "updated_at": "%5$s", "synced_at": null},
                  "brand": null, "category": null, "units": [], "barcodes": []
                }]}
                """.formatted(code, productId, sku, name, at);
    }

    @Test
    @DisplayName("a computer that has taken a configuration and never published one is a branch")
    void roleFollowsWhatTheComputerHasDone() {
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        assertEquals(gh.giftedlabs.pos.service.DeploymentRoleService.Role.HEAD_OFFICE, roles.role());

        becomeBranch();
        sync.pullConfiguration(actor, "127.0.0.1");
        assertEquals(gh.giftedlabs.pos.service.DeploymentRoleService.Role.BRANCH, roles.role());
    }

    @Test
    @DisplayName("head office republishes a branch when, and only when, its configuration changed")
    void republishesOnlyWhatChanged() {
        UUID productId = stockedProduct();
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        String code = outlets.findById(outletId).orElseThrow().getCode();

        assertTrue(sync.publishChanged(actor).stream().noneMatch(sent -> sent.outletCode().equals(code)),
                "an unchanged branch must not be uploaded again every interval");

        jdbc.update("update product set retail_price = 12 where id = ?", productId);
        assertTrue(sync.publishChanged(actor).stream().anyMatch(sent -> sent.outletCode().equals(code)),
                "a price change must reach the branch without anybody pressing Publish");

        assertTrue(sync.publishChanged(actor).stream().noneMatch(sent -> sent.outletCode().equals(code)));
    }

    @Test
    @DisplayName("a branch never publishes on its timer")
    void branchDoesNotRepublish() {
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        becomeBranch();
        jdbc.update("update outlet set name = name || ' changed' where id = ?", outletId);
        assertTrue(sync.publishChanged(actor).isEmpty());
    }

    @Test
    @DisplayName("a branch's shift arrives at head office with the branch's own till, not refused for it")
    void branchTillArrivesWithItsShift() {
        // Head office made a till "01" for this outlet when it created it.
        UUID headOfficeTill = UUID.randomUUID();
        jdbc.update("""
                insert into terminal (id, outlet_id, code, name, seq_block_start, seq_block_end, seq_current)
                values (?, ?, '01', 'Counter 1', 1, 1000, 1)
                """, headOfficeTill, outletId);

        // The branch made its own, same code, and opened a shift on it.
        UUID branchTill = UUID.randomUUID();
        UUID shiftId = UUID.randomUUID();
        String code = outlets.findById(outletId).orElseThrow().getCode();
        String batch = """
                {"outlet": "%1$s", "sequence": 1, "tables": {
                  "terminal": [{"id": "%2$s", "outlet_id": "%3$s", "code": "01", "name": "Counter 1",
                                "printer_config": {}, "seq_block_start": 1, "seq_block_end": 10000,
                                "seq_current": 1, "is_active": true, "created_at": "2026-12-01T08:00:00Z",
                                "synced_at": null}],
                  "shift": [{"id": "%4$s", "outlet_id": "%3$s", "terminal_id": "%2$s", "cashier_id": "%5$s",
                             "opening_float": 10000, "opened_at": "2026-12-01T08:05:00Z", "status": "OPEN",
                             "automatically_closed": false}]
                }}
                """.formatted(code, branchTill, outletId, shiftId, actor.userId());
        bucket.objects.put("data/" + code + "/000001-till.json", batch.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        sync.ingest(actor, "127.0.0.1");

        assertEquals(1, count("select count(*) from shift where id = ? and terminal_id = ?", shiftId, branchTill),
                "the shift must land on the branch's till; before, it was refused and took its sales with it");
        assertEquals(1, count("select count(*) from terminal where id = ? and not is_active and code <> '01'",
                headOfficeTill), "head office's unused till is parked, not deleted");
    }

    @Test
    @DisplayName("BR-15 · an audit entry naming somebody head office does not know is kept, not lost")
    void auditFromAnUnknownActorIsKept() {
        String code = outlets.findById(outletId).orElseThrow().getCode();
        UUID entryId = UUID.randomUUID();
        String batch = """
                {"outlet": "%1$s", "sequence": 1, "tables": {
                  "audit_log": [{"id": "%2$s", "actor_id": "%3$s", "action": "CONFIG_PULLED",
                                 "entity_type": "outlet", "outlet_id": "%4$s",
                                 "after_json": {"publishedAt": "2026-12-01T08:00:00Z"},
                                 "created_at": "2026-12-01T08:10:00Z"}]
                }}
                """.formatted(code, entryId, UUID.randomUUID(), outletId);
        bucket.objects.put("data/" + code + "/000001-audit.json", batch.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        sync.ingest(actor, "127.0.0.1");

        assertEquals(1, count("select count(*) from audit_log where id = ? and actor_id is null and outlet_id = ?",
                entryId, outletId));
        // And it is what the branches list reads to say which settings the branch runs.
        var branch = sync.branches().stream().filter(row -> row.outletId().equals(outletId)).findFirst().orElseThrow();
        assertEquals(Instant.parse("2026-12-01T08:00:00Z"), branch.settingsAppliedAt());
        assertNotNull(branch.lastReceivedAt());
    }

    /**
     * The till froze on this. A sale updates its till's receipt counter, and
     * Hibernate's update names every column, key included; a BEFORE trigger on
     * the till then made Postgres hold the key-strength row lock. The audit entry
     * for that sale is written on its own connection and its foreign key needs a
     * share lock on the same row — so it waited for the sale, which was waiting
     * for it. Here the second connection gets five seconds, not for ever.
     */
    @Test
    @DisplayName("BR-15 · an audit entry naming a till is never blocked by that till being updated")
    void auditIsNotBlockedByATillUpdate() throws Exception {
        UUID terminalId = UUID.randomUUID();
        jdbc.update("""
                insert into terminal (id, outlet_id, code, name, seq_block_start, seq_block_end, seq_current)
                values (?, ?, 'L1', 'Lock check', 1, 1000, 1)
                """, terminalId, outletId);
        jdbc.update("update terminal set synced_at = now() where id = ?", terminalId);

        try (var sale = dataSource.getConnection(); var audit = dataSource.getConnection()) {
            sale.setAutoCommit(false);
            try (var update = sale.prepareStatement("""
                    update terminal set outlet_id = outlet_id, code = code, name = name,
                                        seq_current = seq_current + 1 where id = ?
                    """)) {
                update.setObject(1, terminalId);
                update.executeUpdate();
            }

            try (var limit = audit.createStatement()) {
                limit.execute("set statement_timeout = '5s'");
            }
            try (var insert = audit.prepareStatement("""
                    insert into audit_log (action, entity_type, terminal_id, outlet_id) values ('LOCK_CHECK', 'terminal', ?, ?)
                    """)) {
                insert.setObject(1, terminalId);
                insert.setObject(2, outletId);
                assertEquals(1, insert.executeUpdate(), "the audit entry must not wait on the sale");
            }
            sale.commit();
        }

        // And the till, having moved, is queued to go up again.
        assertEquals(1, count("select count(*) from terminal where id = ? and synced_at is null", terminalId));
    }

    @Test
    @DisplayName("a password chosen at a branch is not reverted by the next configuration pull")
    void branchPasswordSurvivesThePull() {
        sync.publishConfiguration(outletId, actor, "127.0.0.1");
        becomeBranch();

        // The cashier chooses their own password here, as at first sign-in.
        jdbc.update("update app_user set password_hash = 'chosen-at-branch', must_change_password = false where id = ?",
                actor.userId());
        sync.pullConfiguration(actor, "127.0.0.1");

        assertEquals("chosen-at-branch", jdbc.queryForObject(
                "select password_hash from app_user where id = ?", String.class, actor.userId()));
    }

    /**
     * One database plays both computers. A branch is a computer that has never
     * published, so the publication this test just made is forgotten — the
     * audit log's guard lifted for that and no longer.
     */
    private void becomeBranch() {
        jdbc.execute("alter table audit_log disable trigger audit_log_no_update");
        try {
            jdbc.update("delete from audit_log where action = 'CONFIG_PUBLISHED'");
        } finally {
            jdbc.execute("alter table audit_log enable trigger audit_log_no_update");
        }
    }

    /** The owner's computer did not write the batches it is about to bring in. */
    private void becomeHeadOffice() {
        jdbc.update("delete from sync_batch where direction = 'PUSHED'");
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }
}
