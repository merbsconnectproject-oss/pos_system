package gh.giftedlabs.pos.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Products added or edited at a branch, on their way to head office (V43).
 *
 * <p>Not one of {@link SyncTables}' generic rows, because a product cannot be
 * copied as it stands. Brand and category ids differ between computers — each
 * made its own row for the same name — so they travel by name. The SKU and each
 * barcode are unique business-wide, and two branches can each pick the same one
 * offline. And head office may have edited the product since, so the newer copy
 * has to win rather than the last to arrive.
 *
 * <p>Applied before the trading in the same batch, so a sale of a product made
 * at the branch finds it here.
 */
@Component
class BranchProducts {

    private static final Logger log = LoggerFactory.getLogger(BranchProducts.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    BranchProducts(NamedParameterJdbcTemplate jdbc, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    // --- at the branch -------------------------------------------------------

    /** Every product changed here and not yet sent, with what travels with it. */
    List<JsonNode> unsent() {
        return jdbc.getJdbcTemplate().queryForList("""
                select json_build_object(
                    'product',  row_to_json(p),
                    'brand',    b.name,
                    'category', c.name,
                    'units',    coalesce((select json_agg(json_build_object(
                                              'name', u.name, 'conversion_factor', u.conversion_factor,
                                              'price', u.price, 'trade_price', u.trade_price,
                                              'sort_order', u.sort_order) order by u.sort_order, u.name)
                                          from product_selling_unit u where u.product_id = p.id), '[]'),
                    'barcodes', coalesce((select json_agg(json_build_object(
                                              'code', pb.code, 'unit_name', pb.unit_name) order by pb.code)
                                          from product_barcode pb where pb.product_id = p.id), '[]')
                )::text
                from product p
                left join brand b on b.id = p.brand_id
                left join category c on c.id = p.category_id
                where p.synced_at is null
                order by p.created_at, p.id
                """, String.class).stream().map(this::read).toList();
    }

    /**
     * Stamps what was sent — only where the product has not changed again since
     * it was read, so an edit made during the upload goes in the next one.
     */
    void markSent(List<JsonNode> sent) {
        Timestamp now = Timestamp.from(clock.instant());
        for (JsonNode item : sent) {
            JsonNode product = item.path("product");
            jdbc.getJdbcTemplate().update("""
                    update product set synced_at = ?
                    where id = cast(? as uuid) and updated_at = cast(? as timestamptz) and synced_at is null
                    """, now, product.path("id").asText(), product.path("updated_at").asText());
        }
    }

    // --- at head office ------------------------------------------------------

    /**
     * One branch product, kept if it is newer than head office's copy.
     *
     * <p>In a savepoint, as each trading row is: one product head office cannot
     * take is logged and skipped, never the whole batch.
     *
     * @param outletCode the branch that sent it, which then carries it
     * @return 1 when head office's copy changed, else 0
     */
    int apply(JsonNode item, String outletCode) {
        if (!(item.path("product") instanceof ObjectNode product)) return 0;
        String id = product.path("id").asText("");
        if (id.isBlank()) return 0;

        jdbc.getJdbcTemplate().execute("savepoint branch_product");
        try {
            int applied = newerThanOurs(product) ? upsert(item, product, id, outletCode) : 0;
            carry(id, outletCode);
            jdbc.getJdbcTemplate().execute("release savepoint branch_product");
            return applied;
        } catch (RuntimeException refused) {
            jdbc.getJdbcTemplate().execute("rollback to savepoint branch_product");
            log.error("Sync: product {} from {} rejected: {}", product.path("sku").asText(id), outletCode,
                    refused.getMessage());
            return 0;
        }
    }

    /**
     * A supplier is created at the branch and travels later in the same batch
     * than its products, so a product naming one arrives without it. Once the
     * batch is in, the link is made where the supplier now exists.
     */
    void linkSuppliers(List<JsonNode> items) {
        for (JsonNode item : items) {
            JsonNode product = item.path("product");
            String supplier = product.path("supplier_id").asText("");
            if (supplier.isBlank() || "null".equals(supplier)) continue;
            jdbc.getJdbcTemplate().update("""
                    update product set supplier_id = cast(? as uuid)
                    where id = cast(? as uuid) and supplier_id is null
                      and updated_at = cast(? as timestamptz)
                      and exists (select 1 from supplier where id = cast(? as uuid))
                    """, supplier, product.path("id").asText(), product.path("updated_at").asText(), supplier);
        }
    }

    private boolean newerThanOurs(ObjectNode product) {
        return Boolean.TRUE.equals(jdbc.getJdbcTemplate().queryForObject("""
                select not exists (select 1 from product
                                   where id = cast(? as uuid) and updated_at >= cast(? as timestamptz))
                """, Boolean.class, product.path("id").asText(), product.path("updated_at").asText()));
    }

    private int upsert(JsonNode item, ObjectNode product, String id, String outletCode) {
        product.put("brand_id", named("brand", item.path("brand")));
        product.put("category_id", named("category", item.path("category")));
        product.put("sku", freeSku(product.path("sku").asText(), id, outletCode));
        product.put("origin", "LOCAL");
        product.put("synced_at", clock.instant().toString());
        product.remove("search_text"); // rebuilt by its trigger

        String supplier = product.path("supplier_id").asText("");
        if (!supplier.isBlank() && !"null".equals(supplier) && !exists("supplier", supplier)) {
            product.putNull("supplier_id");
        }

        List<String> columns = new ArrayList<>();
        product.fieldNames().forEachRemaining(columns::add);
        String assignments = columns.stream().filter(column -> !"id".equals(column))
                .map(column -> "%1$s = excluded.%1$s".formatted(column))
                .collect(Collectors.joining(", "));
        String names = String.join(", ", columns);
        int applied = jdbc.update("""
                insert into product (%1$s)
                select %1$s from json_populate_record(null::product, cast(:row as json))
                on conflict (id) do update set %2$s
                """.formatted(names, assignments), new MapSqlParameterSource("row", product.toString()));

        units(UUID.fromString(id), item.path("units"));
        barcodes(UUID.fromString(id), item.path("barcodes"), outletCode);
        return applied;
    }

    private void units(UUID productId, JsonNode units) {
        List<String> names = new ArrayList<>();
        units.forEach(unit -> names.add(unit.path("name").asText()));
        jdbc.getJdbcTemplate().update(
                "delete from product_selling_unit where product_id = ? and not (name = any (?))",
                productId, names.toArray(String[]::new));
        for (JsonNode unit : units) {
            jdbc.getJdbcTemplate().update("""
                    insert into product_selling_unit (product_id, name, conversion_factor, price,
                                                      trade_price, sort_order)
                    values (?, ?, ?, ?, ?, ?)
                    on conflict (product_id, name) do update set
                        conversion_factor = excluded.conversion_factor, price = excluded.price,
                        trade_price = excluded.trade_price, sort_order = excluded.sort_order
                    """, productId, unit.path("name").asText(), unit.path("conversion_factor").decimalValue(),
                    unit.path("price").decimalValue(),
                    unit.path("trade_price").isNull() ? null : unit.path("trade_price").decimalValue(),
                    unit.path("sort_order").asInt(0));
        }
    }

    /**
     * A code already on another product here stays there: the product it scans
     * to today must not change because a branch reused it offline. The branch's
     * product keeps its other codes and the clash is logged.
     */
    private void barcodes(UUID productId, JsonNode barcodes, String outletCode) {
        List<String> codes = new ArrayList<>();
        barcodes.forEach(code -> codes.add(code.path("code").asText()));
        jdbc.getJdbcTemplate().update(
                "delete from product_barcode where product_id = ? and not (code = any (?))",
                productId, codes.toArray(String[]::new));
        for (JsonNode barcode : barcodes) {
            String code = barcode.path("code").asText();
            int written = jdbc.getJdbcTemplate().update("""
                    insert into product_barcode (product_id, code, unit_name) values (?, ?, ?)
                    on conflict (code) do update set unit_name = excluded.unit_name
                    where product_barcode.product_id = excluded.product_id
                    """, productId, code, barcode.path("unit_name").asText());
            if (written == 0) {
                log.warn("Sync: barcode {} from {} is already another product's here; not moved", code, outletCode);
            }
        }
    }

    /**
     * The SKU, or the SKU with the branch's code after it when another product
     * here already has it. The branch receives the new one with its next pull.
     */
    private String freeSku(String sku, String id, String outletCode) {
        String candidate = sku;
        for (int attempt = 1; takenByAnother(candidate, id); attempt++) {
            candidate = sku + "-" + outletCode + (attempt == 1 ? "" : "-" + attempt);
        }
        if (!candidate.equals(sku)) {
            log.warn("Sync: SKU {} from {} is already another product's here; kept as {}", sku, outletCode, candidate);
        }
        return candidate;
    }

    private boolean takenByAnother(String sku, String id) {
        return Boolean.TRUE.equals(jdbc.getJdbcTemplate().queryForObject(
                "select exists (select 1 from product where upper(sku) = upper(?) and id <> cast(? as uuid))",
                Boolean.class, sku, id));
    }

    /** A brand or category by name, made here if this computer has never had it. */
    private String named(String table, JsonNode name) {
        if (name == null || name.isNull() || name.asText().isBlank()) return null;
        return jdbc.getJdbcTemplate().queryForObject(
                "insert into %s (name) values (?) on conflict (name) do update set name = excluded.name returning id"
                        .formatted(table), UUID.class, name.asText().trim()).toString();
    }

    /** The branch that sent it carries it, so head office's next publication includes it. */
    private void carry(String productId, String outletCode) {
        jdbc.getJdbcTemplate().update("""
                insert into product_outlet (product_id, outlet_id, synced_at)
                select cast(? as uuid), o.id, now() from outlet o
                where upper(o.code) = upper(?) and exists (select 1 from product where id = cast(? as uuid))
                on conflict do nothing
                """, productId, outletCode, productId);
    }

    private boolean exists(String table, String id) {
        return Boolean.TRUE.equals(jdbc.getJdbcTemplate().queryForObject(
                "select exists (select 1 from %s where id = cast(? as uuid))".formatted(table), Boolean.class, id));
    }

    private JsonNode read(String value) {
        try {
            return json.readTree(value);
        } catch (Exception unreadable) {
            throw new IllegalStateException("Could not read a product row", unreadable);
        }
    }
}
