package gh.giftedlabs.pos.service.impl;

import gh.giftedlabs.pos.dto.BackupView;
import gh.giftedlabs.pos.dto.CatalogueResetRequest;
import gh.giftedlabs.pos.dto.CatalogueResetView;
import gh.giftedlabs.pos.entity.BackupRun;
import gh.giftedlabs.pos.exception.IncorrectPinException;
import gh.giftedlabs.pos.security.PosPrincipal;
import gh.giftedlabs.pos.service.AuditService;
import gh.giftedlabs.pos.service.AuthenticationService;
import gh.giftedlabs.pos.service.BackupService;
import gh.giftedlabs.pos.service.CatalogueResetService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class CatalogueResetServiceImpl implements CatalogueResetService {

    /**
     * What goes, children before parents so no foreign key is left pointing at
     * a deleted row. A label of null means the table is cleared but not shown
     * on its own line — payments are part of their sale, schedule lines part
     * of their plan.
     */
    private record Step(String table, String label) { }

    private static final List<Step> STEPS = List.of(
            new Step("sale_return_item", null),
            new Step("sale_return", "Returns"),
            new Step("installment_payment", null),
            new Step("installment_schedule_item", null),
            new Step("installment_plan_item", null),
            new Step("installment_plan", "Instalment plans"),
            new Step("payment", null),
            new Step("sale_item", null),
            new Step("sale", "Sales"),
            new Step("held_sale", "Held sales"),
            new Step("cash_movement", null),
            new Step("expense", "Expenses"),
            new Step("shift", "Shifts"),
            new Step("goods_receipt_line", null),
            new Step("goods_receipt", "Goods receipts"),
            new Step("supplier_payment", "Supplier payments"),
            new Step("purchase_order_line", null),
            new Step("purchase_order", "Purchase orders"),
            new Step("inventory_movement", "Stock movements"),
            new Step("stock_level", null),
            new Step("product_outlet_price", null),
            new Step("product_outlet", null),
            new Step("product_barcode", null),
            new Step("product_selling_unit", null),
            new Step("product_price_history", null),
            new Step("product", "Products"));

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final BackupService backups;
    private final AuditService audit;
    private final AuthenticationService authentication;
    private final Clock clock;

    public CatalogueResetServiceImpl(JdbcTemplate jdbc, TransactionTemplate transaction,
                                     BackupService backups, AuditService audit,
                                     AuthenticationService authentication, Clock clock) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.backups = backups;
        this.audit = audit;
        this.authentication = authentication;
        this.clock = clock;
    }

    @Override
    public CatalogueResetView preview() {
        return view(counts(), null);
    }

    @Override
    public CatalogueResetView reset(String confirmation, String secret, PosPrincipal actor, String clientIp) {
        refuseIfLocked();
        proveIdentity(secret, actor, "CATALOGUE_RESET_REFUSED", clientIp);
        if (!CatalogueResetRequest.PHRASE.equals(confirmation == null ? null : confirmation.trim())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Type " + CatalogueResetRequest.PHRASE + " to confirm the reset.");
        }

        // Outside the delete's transaction, and first: if this fails there is
        // nothing to go back to, so nothing is removed.
        BackupView backup = backups.run(BackupRun.Kind.MANUAL, actor.userId());
        if (!"SUCCEEDED".equals(backup.outcome())) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Nothing was removed: the backup taken before the reset failed"
                            + (backup.error() == null ? "." : " (" + backup.error() + ")."));
        }

        Map<String, Long> removed = transaction.execute(status -> {
            // Again inside the transaction: the shop may have gone live, or
            // sold, while the backup ran.
            refuseIfLocked();
            Map<String, Long> before = counts();
            // Transaction-local: the guards in V36 let deletes through only
            // while this is on, and it switches off at commit or rollback.
            jdbc.queryForObject("SELECT set_config('pos.trading_reset', 'on', true)", String.class);
            for (Step step : STEPS) {
                jdbc.update("DELETE FROM " + step.table());
            }
            return before;
        });

        audit.record(actor.userId(), "CATALOGUE_RESET", "catalogue", null,
                Map.<String, Object>of("removed", removed, "backup", backup.fileName()), null,
                actor.outletId(), null, clientIp);

        return view(removed, backup.fileName());
    }

    @Override
    public CatalogueResetView goLive(String secret, PosPrincipal actor, String clientIp) {
        proveIdentity(secret, actor, "SHOP_GO_LIVE_REFUSED", clientIp);
        Instant now = clock.instant();
        int inserted = jdbc.update(
                "INSERT INTO shop_go_live (live_at, live_by) VALUES (?, ?) ON CONFLICT (id) DO NOTHING",
                Timestamp.from(now), actor.userId());
        if (inserted > 0) {
            audit.record(actor.userId(), "SHOP_GONE_LIVE", "catalogue", null, null,
                    Map.of("liveAt", now.toString()), actor.outletId(), null, clientIp);
        }
        return preview();
    }

    // --- internals ---------------------------------------------------------

    private void proveIdentity(String secret, PosPrincipal actor, String refusal, String clientIp) {
        if (!authentication.verifyOwnSecret(actor.userId(), secret)) {
            audit.record(actor.userId(), refusal, "catalogue", null, null,
                    Map.of("reason", "wrong PIN or password"), actor.outletId(), null, clientIp);
            throw new IncorrectPinException("Your PIN or password is incorrect.");
        }
    }

    private void refuseIfLocked() {
        String reason = lockedReason(liveSince(), salesSinceReset());
        if (reason != null) throw new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private CatalogueResetView view(Map<String, Long> counts, String backupFile) {
        Instant liveSince = liveSince();
        long sales = salesSinceReset();
        return new CatalogueResetView(counts, backupFile, liveSince, sales, AUTO_LOCK_AFTER_SALES,
                lockedReason(liveSince, sales));
    }

    private static String lockedReason(Instant liveSince, long salesSinceReset) {
        if (liveSince != null) {
            return "The shop was marked live on " + liveSince.toString().substring(0, 10)
                    + ", so the catalogue can no longer be reset.";
        }
        if (salesSinceReset >= AUTO_LOCK_AFTER_SALES) {
            return salesSinceReset + " sales have been made since the last reset, so the shop is treated "
                    + "as trading and the catalogue can no longer be reset.";
        }
        return null;
    }

    private Instant liveSince() {
        List<Timestamp> rows = jdbc.queryForList("SELECT live_at FROM shop_go_live", Timestamp.class);
        return rows.isEmpty() ? null : rows.getFirst().toInstant();
    }

    /** Sales since the most recent reset; before any reset, every sale. */
    private long salesSinceReset() {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM sale
                 WHERE created_at > coalesce(
                       (SELECT max(created_at) FROM audit_log WHERE action = 'CATALOGUE_RESET'),
                       '-infinity'::timestamptz)
                """, Long.class);
        return count == null ? 0 : count;
    }

    private Map<String, Long> counts() {
        Map<String, Long> counts = new LinkedHashMap<>();
        // Products first: it is the line the screen leads with.
        counts.put("Products", count("product"));
        for (Step step : STEPS) {
            if (step.label() != null && !"product".equals(step.table())) {
                counts.put(step.label(), count(step.table()));
            }
        }
        return counts;
    }

    private long count(String table) {
        Long value = jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
        return value == null ? 0 : value;
    }
}
