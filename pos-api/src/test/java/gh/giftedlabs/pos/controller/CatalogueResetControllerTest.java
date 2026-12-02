package gh.giftedlabs.pos.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import gh.giftedlabs.pos.TestcontainersConfiguration;
import gh.giftedlabs.pos.entity.Outlet;
import gh.giftedlabs.pos.entity.User;
import gh.giftedlabs.pos.repository.OutletRepository;
import gh.giftedlabs.pos.repository.UserRepository;
import gh.giftedlabs.pos.rules.Role;
import gh.giftedlabs.pos.service.LoginAttemptService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Catalogue reset over HTTP.
 *
 * <p>The property below is unique to this class so it gets a context — and a
 * database — of its own: a reset empties every product, and other test classes
 * sharing the container would lose theirs.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "pos.backup.enabled=false",
        "pos.backup.directory=target/test-reset-backups",
})
@DisplayName("Catalogue reset HTTP contract")
class CatalogueResetControllerTest {

    private static final String PASSWORD = "Counter-Pass-123";
    private static final String OWNER_PIN = "4821";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired OutletRepository outlets;
    @Autowired LoginAttemptService loginAttempts;
    @Autowired @Qualifier("passwordEncoder") PasswordEncoder passwords;
    @Autowired @Qualifier("pinEncoder") PasswordEncoder pins;

    private String run;
    private UUID outletId;
    private String ownerName;
    private String cashierName;

    @BeforeEach
    void seed() {
        run = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        outletId = outlets.save(new Outlet("R" + run.substring(0, 5), "Reset Branch " + run)).getId();

        ownerName = "owner-" + run.toLowerCase();
        User owner = new User(ownerName, "Test Owner", passwords.encode(PASSWORD));
        owner.assignRole(Role.OWNER);
        owner.setPinHash(pins.encode(OWNER_PIN));
        owner.assignOutlet(outletId);
        users.save(owner);

        cashierName = "cashier-" + run.toLowerCase();
        User cashier = new User(cashierName, "Test Cashier", passwords.encode(PASSWORD));
        cashier.assignRole(Role.CASHIER);
        cashier.assignOutlet(outletId);
        users.save(cashier);

        loginAttempts.recordSuccess(ownerName);
        loginAttempts.recordSuccess(cashierName);
    }

    @Test
    @DisplayName("removes products with their stock history and price history, after a backup")
    void resetsTheCatalogue() throws Exception {
        Session session = signIn(ownerName);
        String productId = stockedProduct(session);
        assertThat(rows("inventory_movement")).isPositive();
        assertThat(rows("product_price_history")).isPositive();

        mvc.perform(session.authorise(get("/api/catalogue-reset")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.Products").value(rows("product")))
                .andExpect(jsonPath("$.counts['Stock movements']").value(rows("inventory_movement")));

        mvc.perform(session.authorise(post("/api/catalogue-reset"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("RESET", OWNER_PIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.backupFile").isNotEmpty());

        for (String table : List.of("product", "inventory_movement", "stock_level", "product_barcode",
                "product_selling_unit", "product_price_history", "product_outlet")) {
            assertThat(rows(table)).as(table).isZero();
        }
        // People and places stay.
        assertThat(users.findAll()).isNotEmpty();
        assertThat(outlets.findById(outletId)).isPresent();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE action = 'CATALOGUE_RESET'", Long.class)).isPositive();
        assertThat(productId).isNotBlank();
    }

    @Test
    @DisplayName("removes nothing without the typed confirmation")
    void needsTheWord() throws Exception {
        Session session = signIn(ownerName);
        stockedProduct(session);
        long before = rows("product");

        mvc.perform(session.authorise(post("/api/catalogue-reset"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("reset please", PASSWORD)))
                .andExpect(status().isBadRequest());

        assertThat(rows("product")).isEqualTo(before);
    }

    @Test
    @DisplayName("removes nothing without the owner's PIN or password, and accepts the password")
    void needsTheOwnersSecret() throws Exception {
        Session session = signIn(ownerName);
        stockedProduct(session);
        long before = rows("product");

        mvc.perform(session.authorise(post("/api/catalogue-reset"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("RESET", "0000")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("PIN_INCORRECT"));
        assertThat(rows("product")).isEqualTo(before);

        mvc.perform(session.authorise(post("/api/catalogue-reset"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("RESET", PASSWORD)))
                .andExpect(status().isOk());
        assertThat(rows("product")).isZero();
    }

    @Test
    @DisplayName("the append-only guards still refuse a delete outside a reset")
    void guardsStillHold() throws Exception {
        stockedProduct(signIn(ownerName));

        assertThatThrownBy(() -> jdbc.update("DELETE FROM inventory_movement"))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM product_price_history"))
                .hasMessageContaining("append-only");
    }

    @Test
    @DisplayName("a cashier can neither preview nor run it")
    void needsSettingsGeneral() throws Exception {
        Session session = signIn(cashierName);

        mvc.perform(session.authorise(get("/api/catalogue-reset")))
                .andExpect(status().isForbidden());
        mvc.perform(session.authorise(post("/api/catalogue-reset"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resetBody("RESET", PASSWORD)))
                .andExpect(status().isForbidden());
    }

    /** A product with opening stock, so it has a movement and a price-history row. */
    private String stockedProduct(Session session) throws Exception {
        MvcResult created = mvc.perform(session.authorise(post("/api/products"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "name", "Reset cable " + run,
                                "category", "Cables & Wires",
                                "brand", "Nexans",
                                "baseUnit", "m",
                                "retailPrice", "14.50",
                                "tradePrice", "12.90",
                                "floorPrice", "11.00",
                                "barcodes", List.of(Map.of("code", "800" + run, "unitName", "Metre")),
                                "sellingUnits", List.of(Map.of("name", "Metre", "conversionFactor", "1",
                                        "price", "14.50", "tradePrice", "12.90"))))))
                .andExpect(status().isCreated()).andReturn();
        String productId = json.readTree(created.getResponse().getContentAsString()).get("id").asText();

        mvc.perform(session.authorise(post("/api/stock/opening"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("outletId", outletId, "lines", List.of(
                                Map.of("productId", productId, "quantity", "10", "unitCost", "9.00"))))))
                .andExpect(status().isOk());
        return productId;
    }

    private String resetBody(String confirmation, String secret) throws Exception {
        return json.writeValueAsString(Map.of("confirmation", confirmation, "secret", secret));
    }

    private long rows(String table) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
        return count == null ? 0 : count;
    }

    private Session signIn(String identifier) throws Exception {
        MockHttpSession http = new MockHttpSession();
        MvcResult csrf = mvc.perform(get("/api/auth/csrf").session(http))
                .andExpect(status().isOk()).andReturn();
        String token = json.readTree(csrf.getResponse().getContentAsString()).get("token").asText();

        MvcResult signedIn = mvc.perform(post("/api/auth/sign-in").session(http)
                        .header("X-XSRF-TOKEN", token).cookie(new Cookie("XSRF-TOKEN", token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("identifier", identifier, "password", PASSWORD))))
                .andExpect(status().isOk()).andReturn();

        return new Session((MockHttpSession) signedIn.getRequest().getSession(false), token);
    }

    private record Session(MockHttpSession http, String csrfToken) {
        MockHttpServletRequestBuilder authorise(MockHttpServletRequestBuilder builder) {
            return builder.session(http).header("X-XSRF-TOKEN", csrfToken)
                    .cookie(new Cookie("XSRF-TOKEN", csrfToken));
        }
    }
}
