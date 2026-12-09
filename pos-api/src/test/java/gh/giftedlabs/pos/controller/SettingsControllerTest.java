package gh.giftedlabs.pos.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import gh.giftedlabs.pos.TestcontainersConfiguration;
import gh.giftedlabs.pos.entity.Outlet;
import gh.giftedlabs.pos.entity.User;
import gh.giftedlabs.pos.entity.Terminal;
import gh.giftedlabs.pos.repository.OutletRepository;
import gh.giftedlabs.pos.repository.TerminalRepository;
import gh.giftedlabs.pos.repository.UserRepository;
import gh.giftedlabs.pos.rules.Role;
import gh.giftedlabs.pos.service.LoginAttemptService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;

/**
 * Settings over HTTP — FR-SET.
 *
 * <p>What is worth proving is not that a form round-trips. It is that the
 * numbers on it are the ones the rules actually read: a threshold that saves
 * and displays but changes nothing is worse than no setting at all, because it
 * tells the shop a rule is in force that is not.
 *
 * <p>Every test here restores the defaults afterwards. There is one settings
 * row for the whole database and the other test classes share it.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("Settings HTTP contract")
class SettingsControllerTest {

    private static final String PASSWORD = "Counter-Pass-123";
    /** Every approver here has this PIN; an id is honoured only alongside it (F-002). */
    private static final String PIN = "4827";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired OutletRepository outlets;
    @Autowired TerminalRepository terminals;
    @Autowired LoginAttemptService loginAttempts;
    @Autowired @Qualifier("passwordEncoder") PasswordEncoder passwords;
    @Autowired @Qualifier("pinEncoder") PasswordEncoder pins;

    private String run;
    private UUID outletId;
    private String ownerName;
    private String cashierName;
    private String keeperName;
    private String managerName;
    private UUID managerId;
    private UUID terminalId;

    @BeforeEach
    void seed() {
        run = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        outletId = outlets.save(new Outlet("P" + run.substring(0, 5), "Settings Branch " + run)).getId();
        terminalId = terminals.save(new Terminal(outletId, "01", "Counter 1", 1L, 1000L)).getId();

        ownerName = person("owner", Role.OWNER);
        cashierName = person("cashier", Role.CASHIER);
        keeperName = person("keeper", Role.STOREKEEPER);
        managerName = person("manager", Role.MANAGER);
        managerId = users.findByUsernameOrEmail(managerName).orElseThrow().getId();
    }

    @AfterEach
    void restoreDefaults() throws Exception {
        mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(defaults())))
                .andExpect(status().isOk());
    }

    @Nested
    @DisplayName("who may read and who may write")
    class Access {

        @Test
        @DisplayName("any signed-in user may read them — a POS with no currency symbol is unusable")
        void anyoneMayRead() throws Exception {
            mvc.perform(signIn(cashierName).authorise(get("/api/settings")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.accentColor").isNotEmpty())
                    .andExpect(jsonPath("$.currencySymbol").isNotEmpty())
                    .andExpect(jsonPath("$.thresholds.idleLockMinutes").isNumber());
        }

        @Test
        @DisplayName("a cashier cannot change them — FR-SET, L-09")
        void cashierCannotWrite() throws Exception {
            mvc.perform(signIn(cashierName).authorise(put("/api/settings"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(defaults())))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        }

        @Test
        @DisplayName("FR-SET-03 · a manager may change appearance without general settings access")
        void managerMayChangeAppearanceOnly() throws Exception {
            mvc.perform(signIn(managerName).authorise(put("/api/settings/appearance"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of(
                                    "accentColor", "#0F766E",
                                    "fontFamily", "SYSTEM",
                                    "fontScalePercent", 120))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.accentColor").value("#0F766E"))
                    .andExpect(jsonPath("$.fontFamily").value("SYSTEM"))
                    .andExpect(jsonPath("$.fontScalePercent").value(120));
        }

        @Test
        @DisplayName("nothing on the record is a credential — FR-USER-01")
        void noSharedPinOnTheWire() throws Exception {
            MvcResult result = mvc.perform(signIn(ownerName).authorise(get("/api/settings")))
                    .andExpect(status().isOk()).andReturn();

            String body = result.getResponse().getContentAsString();
            Assertions.assertFalse(body.toLowerCase().contains("pin"),
                    "A shared manager PIN would make every approval anonymous: " + body);
        }
    }

    @Nested
    @DisplayName("what a settings row will accept")
    class Validation {

        @Test
        @DisplayName("an owner saves the profile, the accent and the thresholds — FR-SET-01, 03, 06")
        void ownerSaves() throws Exception {
            Map<String, Object> body = defaults();
            body.put("companyName", "Radiance Lighting " + run);
            body.put("accentColor", "#0F766E");
            body.put("fontFamily", "VERDANA");
            body.put("fontScalePercent", 115);
            body.put("cloudSyncIntervalMinutes", 120);
            body.put("thresholds", thresholds(25, 9_900L, 3_300L));

            mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.companyName").value("Radiance Lighting " + run))
                    .andExpect(jsonPath("$.accentColor").value("#0F766E"))
                    .andExpect(jsonPath("$.fontFamily").value("VERDANA"))
                    .andExpect(jsonPath("$.fontScalePercent").value(115))
                    .andExpect(jsonPath("$.cloudSyncIntervalMinutes").value(120))
                    .andExpect(jsonPath("$.thresholds.cashVariancePesewas").value(3300));

            mvc.perform(signIn(cashierName).authorise(get("/api/settings")))
                    .andExpect(jsonPath("$.thresholds.idleLockMinutes").value(25));
        }

        @Test
        @DisplayName("a colour that is not a colour is refused — FR-SET-03")
        void accentMustBeHex() throws Exception {
            Map<String, Object> body = defaults();
            body.put("accentColor", "burnt orange");

            mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isBadRequest());
        }

        @Test
        @DisplayName("the receipt print minimum is kept, and a negative one refused")
        void receiptPrintMinimum() throws Exception {
            Map<String, Object> body = defaults();
            body.put("receiptPrintMinimumPesewas", 5_000L);

            mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.receiptPrintMinimumPesewas").value(5000));

            body.put("receiptPrintMinimumPesewas", -1L);
            mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isBadRequest());

            // Left out, as an older till sends it: print every sale.
            mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(defaults())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.receiptPrintMinimumPesewas").value(0));
        }

        @Test
        @DisplayName("FR-SET-03 · typography only accepts the safe font allowlist")
        void fontMustBeSafe() throws Exception {
            Map<String, Object> body = defaults();
            body.put("fontFamily", "url(https://example.invalid/font.woff2)");

            mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isBadRequest());
        }

        @Test
        @DisplayName("FR-SET-03 · typography scale stays within an accessible layout-safe range")
        void fontScaleIsBounded() throws Exception {
            Map<String, Object> body = defaults();
            body.put("fontScalePercent", 131);

            mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isBadRequest());
        }

        @Test
        @DisplayName("a tax rate over 100% is refused")
        void taxRateIsAPercentage() throws Exception {
            Map<String, Object> body = defaults();
            body.put("taxRatePercent", "101");

            mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isBadRequest());
        }

        @Test
        @DisplayName("an idle lock of zero minutes is refused — it would lock mid-keystroke")
        void idleLockHasAFloor() throws Exception {
            Map<String, Object> body = defaults();
            body.put("thresholds", thresholds(0, 50_000L, 2_000L));

            mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isBadRequest());
        }

        @Test
        @DisplayName("a ceiling for a role that does not exist is refused — FR-POS-10")
        void unknownRoleIsRefused() throws Exception {
            Map<String, Object> limits = new LinkedHashMap<>(Map.of("owner", 100, "supervisor", 40));
            Map<String, Object> body = defaults();
            Map<String, Object> thresholds = thresholds(10, 50_000L, 2_000L);
            thresholds.put("discountCeilingByRole", limits);
            body.put("thresholds", thresholds);

            mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isBadRequest());
        }
    }

    @Nested
    @DisplayName("the thresholds are the ones the rules read")
    class Wired {

        @Test
        @DisplayName("lowering the cash variance threshold makes a small shortfall need a note — FR-CASH-06")
        void varianceThresholdIsTheSettingOne() throws Exception {
            Session owner = signIn(ownerName);

            // GH₵ 1.00 short. At the default GH₵ 20.00 that closes silently.
            saveThresholds(owner, thresholds(10, 50_000L, 10_000L));
            String forgiving = open(owner, terminalId, 5_000L);
            closeWithoutNote(owner, forgiving, 4_900L).andExpect(status().isOk());

            saveThresholds(owner, thresholds(10, 50_000L, 0L));
            String strict = open(owner, terminalId, 5_000L);
            closeWithoutNote(owner, strict, 4_900L)
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("VARIANCE_NEEDS_NOTE"));
        }

        @Test
        @DisplayName("an adjustment past the threshold needs an approver who may give one — FR-INV-06")
        void adjustmentApprovalIsTheSettingOne() throws Exception {
            Session owner = signIn(ownerName);
            String productId = createProduct(owner, "Breaker " + run);
            receive(owner, productId, "100", "10.00");

            // 10 units at GH₵ 10.00 cost is GH₵ 100.00 written off.
            saveThresholds(owner, thresholds(10, 5_000L, 2_000L));

            Session keeper = signIn(keeperName);
            mvc.perform(keeper.authorise(post("/api/stock/movements"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(
                                    movement(productId, "DAMAGE", "10", "Water damage", null))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("APPROVAL_REQUIRED"));

            // F-002: naming the manager is not their consent. Without the PIN
            // it is a claim anyone who has seen the id could make.
            mvc.perform(keeper.authorise(post("/api/stock/movements"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(
                                    movement(productId, "DAMAGE", "10", "Water damage", managerId))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("APPROVAL_REQUIRED"));

            // The same write-off, approved by a manager with their PIN, goes through.
            Map<String, Object> approved = movement(productId, "DAMAGE", "10", "Water damage", managerId);
            approved.put("approvalPin", PIN);
            mvc.perform(keeper.authorise(post("/api/stock/movements"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(approved)))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("a named approver who holds nothing approves nothing — FR-INV-06")
        void approverIsVerified() throws Exception {
            Session owner = signIn(ownerName);
            String productId = createProduct(owner, "Conduit " + run);
            receive(owner, productId, "100", "10.00");
            saveThresholds(owner, thresholds(10, 5_000L, 2_000L));

            UUID cashierId = users.findByUsernameOrEmail(cashierName).orElseThrow().getId();

            mvc.perform(signIn(keeperName).authorise(post("/api/stock/movements"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(
                                    movement(productId, "DAMAGE", "10", "Water damage", cashierId))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("APPROVAL_REQUIRED"));
        }

        @Test
        @DisplayName("a small adjustment still needs nobody — the threshold is not a ban")
        void smallAdjustmentsPassFreely() throws Exception {
            Session owner = signIn(ownerName);
            String productId = createProduct(owner, "Socket " + run);
            receive(owner, productId, "100", "10.00");
            saveThresholds(owner, thresholds(10, 50_000L, 2_000L));

            mvc.perform(signIn(keeperName).authorise(post("/api/stock/movements"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(
                                    movement(productId, "DAMAGE", "2", "Dropped", null))))
                    .andExpect(status().isCreated());
        }
    }

    // --- helpers -----------------------------------------------------------

    private String person(String prefix, Role role) {
        String username = prefix + "-" + run.toLowerCase();
        User user = new User(username, "Test " + prefix, passwords.encode(PASSWORD));
        user.assignRole(role);
        user.assignOutlet(outletId);
        user.setPinHash(pins.encode(PIN));
        users.save(user);
        loginAttempts.recordSuccess(username);
        return username;
    }

    private Map<String, Object> defaults() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("companyName", "Settings Test Co");
        body.put("taxEnabled", false);
        body.put("taxRatePercent", "0");
        body.put("currencyCode", "GHS");
        body.put("currencySymbol", "GH₵");
        body.put("cashRounding", "EXACT");
        body.put("receiptPrinterWidth", "80mm");
        body.put("autoPrintReceipt", true);
        body.put("showCashierOnReceipt", true);
        body.put("accentColor", "#F97316");
        body.put("fontFamily", "JAKARTA");
        body.put("fontScalePercent", 100);
        body.put("cloudSyncIntervalMinutes", 15);
        body.put("thresholds", thresholds(10, 50_000L, 2_000L));
        body.put("enforceFloorPriceApproval", true);
        body.put("enforceVoidApproval", true);
        body.put("enforceBlindShiftCount", true);
        return body;
    }

    private Map<String, Object> thresholds(int idleMinutes, long adjustment, long variance) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("idleLockMinutes", idleMinutes);
        values.put("adjustmentApprovalPesewas", adjustment);
        values.put("cashVariancePesewas", variance);
        values.put("discountCeilingByRole",
                Map.of("owner", 100, "manager", 25, "cashier", 10, "storekeeper", 0));
        return values;
    }

    private void saveThresholds(Session session, Map<String, Object> thresholds) throws Exception {
        Map<String, Object> body = defaults();
        body.put("thresholds", thresholds);
        mvc.perform(session.authorise(put("/api/settings"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(body)))
                .andExpect(status().isOk());
    }

    private Map<String, Object> movement(String productId, String type, String quantity,
                                         String reason, UUID approvedBy) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("productId", productId);
        body.put("outletId", outletId.toString());
        body.put("type", type);
        body.put("quantity", quantity);
        body.put("reason", reason);
        if (approvedBy != null) body.put("approvedBy", approvedBy.toString());
        return body;
    }

    private String createProduct(Session session, String name) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("category", "Hardware & Tools");
        body.put("brand", "Generic");
        body.put("baseUnit", "pc");
        body.put("retailPrice", "20.00");
        body.put("tradePrice", "18.00");
        body.put("floorPrice", "15.00");

        MvcResult result = mvc.perform(session.authorise(post("/api/products"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(body)))
                .andExpect(status().isCreated()).andReturn();
        return json.readTree(result.getResponse().getContentAsString()).get("id").asText();
    }

    private void receive(Session session, String productId, String quantity, String unitCost) throws Exception {
        Map<String, Object> body = movement(productId, "RECEIPT", quantity, null, null);
        body.put("unitCost", unitCost);
        mvc.perform(session.authorise(post("/api/stock/movements"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(body)))
                .andExpect(status().isCreated());
    }

    private String open(Session session, UUID terminalId, long floatPesewas) throws Exception {
        MvcResult result = mvc.perform(session.authorise(post("/api/shifts"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "terminalId", terminalId.toString(), "openingFloat", floatPesewas))))
                .andExpect(status().isCreated()).andReturn();
        return json.readTree(result.getResponse().getContentAsString()).get("id").asText();
    }

    private org.springframework.test.web.servlet.ResultActions closeWithoutNote(
            Session session, String shiftId, long counted) throws Exception {
        return mvc.perform(session.authorise(post("/api/shifts/" + shiftId + "/close"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("countedCash", counted))));
    }

    @Nested
    @DisplayName("the business logo — FR-SET-01")
    class Logo {

        /** A one-pixel PNG. Real bytes, so the content type is not the only check. */
        private static final byte[] PNG = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8AAAwAB/AF+AaMAAAAASUVORK5CYII=");

        @Test
        @DisplayName("an owner uploads one and it is served back")
        void uploadAndServe() throws Exception {
            Session session = signIn(ownerName);

            mvc.perform(multipart("/api/settings/logo")
                            .file(new MockMultipartFile("file", "logo.png", "image/png", PNG))
                            .session(session.http())
                            .header("X-XSRF-TOKEN", session.csrfToken())
                            .cookie(new Cookie("XSRF-TOKEN", session.csrfToken())))
                    .andExpect(status().isOk())
                    // The URL points at this application, so every reader keeps
                    // using the one field it already reads.
                    .andExpect(jsonPath("$.logoUrl").value("/api/settings/logo"));

            mvc.perform(session.authorise(get("/api/settings/logo")))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Content-Type", "image/png"))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"));
        }

        @Test
        @DisplayName("an empty multipart request is reported as a bad request")
        void missingFileIsBadRequest() throws Exception {
            Session session = signIn(ownerName);

            mvc.perform(multipart("/api/settings/logo")
                            .session(session.http())
                            .header("X-XSRF-TOKEN", session.csrfToken())
                            .cookie(new Cookie("XSRF-TOKEN", session.csrfToken())))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("MISSING_FILE"))
                    .andExpect(jsonPath("$.details.part").value("file"));
        }

        @Test
        @DisplayName("a file that is not an image is refused rather than stored and served back")
        void refusesNonImages() throws Exception {
            Session session = signIn(ownerName);

            // These bytes are served back with the type they arrived with. A file
            // claiming to be HTML and served as such is stored XSS on the shop's
            // own origin.
            mvc.perform(multipart("/api/settings/logo")
                            .file(new MockMultipartFile("file", "x.html", "text/html",
                                    "<script>alert(1)</script>".getBytes()))
                            .session(session.http())
                            .header("X-XSRF-TOKEN", session.csrfToken())
                            .cookie(new Cookie("XSRF-TOKEN", session.csrfToken())))
                    .andExpect(status().isUnsupportedMediaType());
        }

        @Test
        @DisplayName("a cashier cannot change the shop's logo")
        void cashierIsRefused() throws Exception {
            Session session = signIn(cashierName);

            mvc.perform(multipart("/api/settings/logo")
                            .file(new MockMultipartFile("file", "logo.png", "image/png", PNG))
                            .session(session.http())
                            .header("X-XSRF-TOKEN", session.csrfToken())
                            .cookie(new Cookie("XSRF-TOKEN", session.csrfToken())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("removing it leaves no logo rather than a broken link")
        void removeClearsTheUrlToo() throws Exception {
            Session session = signIn(ownerName);

            mvc.perform(multipart("/api/settings/logo")
                            .file(new MockMultipartFile("file", "logo.png", "image/png", PNG))
                            .session(session.http())
                            .header("X-XSRF-TOKEN", session.csrfToken())
                            .cookie(new Cookie("XSRF-TOKEN", session.csrfToken())))
                    .andExpect(status().isOk());

            mvc.perform(session.authorise(delete("/api/settings/logo")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.logoUrl").doesNotExist());

            mvc.perform(session.authorise(get("/api/settings/logo")))
                    .andExpect(status().isNotFound());
        }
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

    /**
     * Head office sets an outlet apart a section at a time. What is worth
     * proving is that the rules read the outlet's value, not that it saves.
     */
    @Nested
    @DisplayName("an outlet's own settings")
    class PerOutlet {

        @Autowired gh.giftedlabs.pos.service.SettingsService settingsService;

        private Map<String, Object> ownTax(String rate) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("receipts", null);
            body.put("approvals", Map.of("idleLockMinutes", 5, "adjustmentApprovalPesewas", 1_000L,
                    "cashVariancePesewas", 700L, "enforceFloorPriceApproval", true,
                    "enforceVoidApproval", true, "enforceBlindShiftCount", false));
            body.put("tax", Map.of("taxEnabled", true, "taxRatePercent", rate));
            body.put("sync", null);
            return body;
        }

        @Test
        @DisplayName("a section set for one outlet is what that outlet runs on, and only that outlet")
        void outletRunsOnItsOwn() throws Exception {
            UUID other = outlets.save(new Outlet("Q" + run.substring(0, 5), "Other Branch " + run)).getId();

            mvc.perform(signIn(ownerName).authorise(put("/api/settings/outlets/" + outletId))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(ownTax("12.5"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.taxCustom").value(true))
                    .andExpect(jsonPath("$.approvalsCustom").value(true))
                    .andExpect(jsonPath("$.receiptsCustom").value(false))
                    .andExpect(jsonPath("$.effective.taxRatePercent").value(12.5));

            mvc.perform(signIn(cashierName).authorise(get("/api/settings").param("outletId", outletId.toString())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.taxEnabled").value(true))
                    .andExpect(jsonPath("$.taxRatePercent").value(12.5))
                    .andExpect(jsonPath("$.thresholds.cashVariancePesewas").value(700));
            mvc.perform(signIn(cashierName).authorise(get("/api/settings").param("outletId", other.toString())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.taxEnabled").value(false));

            // The rules, not just the screen.
            Assertions.assertEquals(0, new java.math.BigDecimal("12.5").compareTo(settingsService.salesTaxRate(outletId)));
            Assertions.assertEquals(0, java.math.BigDecimal.ZERO.compareTo(settingsService.salesTaxRate(other)));
            Assertions.assertEquals(700L, settingsService.cashVarianceThreshold(outletId));
            Assertions.assertEquals(1_000L, settingsService.adjustmentApprovalThreshold(outletId));
            // The server's idle lock follows the outlet too, not only the till's.
            Assertions.assertEquals(java.time.Duration.ofMinutes(5), settingsService.idleTimeout(outletId));
            Assertions.assertEquals(settingsService.idleTimeout(), settingsService.idleTimeout(other));
        }

        @Test
        @DisplayName("a section sent back as null returns the outlet to the default")
        void backToDefault() throws Exception {
            mvc.perform(signIn(ownerName).authorise(put("/api/settings/outlets/" + outletId))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(ownTax("12.5"))))
                    .andExpect(status().isOk());

            Map<String, Object> none = new LinkedHashMap<>();
            none.put("receipts", null);
            none.put("approvals", null);
            none.put("tax", null);
            none.put("sync", null);
            mvc.perform(signIn(ownerName).authorise(put("/api/settings/outlets/" + outletId))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(none)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.taxCustom").value(false))
                    .andExpect(jsonPath("$.effective.taxEnabled").value(false));
            Assertions.assertEquals(0, java.math.BigDecimal.ZERO.compareTo(settingsService.salesTaxRate(outletId)));
        }

        @Test
        @DisplayName("an outlet's receipt settings carry its own paper width and print minimum")
        void ownReceipts() throws Exception {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("receipts", Map.of("receiptPrinterWidth", "58mm", "autoPrintReceipt", true,
                    "receiptPrintMinimumPesewas", 2_000L, "showCashierOnReceipt", false,
                    "receiptHeaderMessage", "Branch promo", "receiptFooterPolicy", "No returns after 7 days"));
            body.put("approvals", null);
            body.put("tax", null);
            body.put("sync", null);
            mvc.perform(signIn(ownerName).authorise(put("/api/settings/outlets/" + outletId))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.effective.receiptPrinterWidth").value("58mm"))
                    .andExpect(jsonPath("$.effective.receiptPrintMinimumPesewas").value(2000));
            Assertions.assertEquals("No returns after 7 days", settingsService.receiptFooterPolicy(outletId));
        }

        @Test
        @DisplayName("half a section is refused rather than read from nowhere")
        void incompleteSectionRefused() throws Exception {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("tax", Map.of("taxEnabled", true));
            mvc.perform(signIn(ownerName).authorise(put("/api/settings/outlets/" + outletId))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isBadRequest());
        }

        @Test
        @DisplayName("a cashier cannot set an outlet's settings")
        void cashierCannot() throws Exception {
            mvc.perform(signIn(cashierName).authorise(put("/api/settings/outlets/" + outletId))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(ownTax("5"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("an outlet's own logo is stored, served, and can be taken off again — FR-OUT-02")
        void outletLogo() throws Exception {
            byte[] png = java.util.Base64.getDecoder().decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8AAAwAB/AF+AaMAAAAASUVORK5CYII=");
            Session session = signIn(ownerName);
            String path = "/api/settings/outlets/" + outletId + "/logo";
            try {
                mvc.perform(multipart(path)
                                .file(new MockMultipartFile("file", "logo.png", "image/png", png))
                                .session(session.http())
                                .header("X-XSRF-TOKEN", session.csrfToken())
                                .cookie(new Cookie("XSRF-TOKEN", session.csrfToken())))
                        .andExpect(status().isNoContent());

                mvc.perform(session.authorise(get(path)))
                        .andExpect(status().isOk())
                        .andExpect(header().string("Content-Type", "image/png"));
                Assertions.assertTrue(settingsService.outletLogo(outletId).isPresent());

                // Not an image: refused, whatever it calls itself.
                mvc.perform(multipart(path)
                                .file(new MockMultipartFile("file", "x.html", "text/html", "<b>".getBytes()))
                                .session(session.http())
                                .header("X-XSRF-TOKEN", session.csrfToken())
                                .cookie(new Cookie("XSRF-TOKEN", session.csrfToken())))
                        .andExpect(status().isUnsupportedMediaType());
            } finally {
                mvc.perform(session.authorise(delete(path))).andExpect(status().isNoContent());
            }
            mvc.perform(session.authorise(get(path))).andExpect(status().isNotFound());
        }
    }

    /**
     * A branch receives the business settings, products and staff from head
     * office, so a change to them there would be undone by the next pull. The
     * till's own settings stay its own.
     */
    @Nested
    @DisplayName("on a branch computer")
    class OnABranch {

        @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

        @BeforeEach
        void becomeBranch() {
            jdbc.execute("alter table audit_log disable trigger audit_log_no_update");
            try {
                jdbc.update("delete from audit_log where action = 'CONFIG_PUBLISHED'");
            } finally {
                jdbc.execute("alter table audit_log enable trigger audit_log_no_update");
            }
            jdbc.update("insert into audit_log (action, entity_type) values ('CONFIG_PULLED', 'outlet')");
        }

        /** Before the outer restore, which saves as head office would. */
        @AfterEach
        void backToHeadOffice() {
            jdbc.update("insert into audit_log (action, entity_type) values ('CONFIG_PUBLISHED', 'outlet')");
        }

        @Test
        @DisplayName("FR-SET-01 · the tax rate is head office's, and a branch is told so")
        void refusesHeadOfficeSettings() throws Exception {
            Map<String, Object> body = defaults();
            body.put("taxEnabled", true);
            body.put("taxRatePercent", "15");
            mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("tax")));
        }

        @Test
        @DisplayName("the till's own receipt paper still saves on a branch")
        void keepsTillSettings() throws Exception {
            Map<String, Object> body = defaults();
            body.put("receiptPrinterWidth", "58mm");
            mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.receiptPrinterWidth").value("58mm"));
        }

        @Test
        @DisplayName("once head office sends receipt settings, a shop keeps its own only by overriding")
        void receiptOverride() throws Exception {
            jdbc.update("update business_settings set published_receipts = cast(? as jsonb)", """
                    {"receiptPrinterWidth":"80mm","autoPrintReceipt":true,"receiptPrintMinimumPesewas":1500,
                     "showCashierOnReceipt":true,"receiptHeaderMessage":"From head office",
                     "receiptFooterPolicy":"Head office policy"}""");
            try {
                Map<String, Object> body = defaults();
                body.put("receiptPrinterWidth", "58mm");
                mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(body)))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.message").value(
                                org.hamcrest.Matchers.containsString("Override on this shop")));

                body.put("receiptsLocalOverride", true);
                mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(body)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.receiptsLocalOverride").value(true))
                        .andExpect(jsonPath("$.receiptsFromHeadOffice").value(true))
                        .andExpect(jsonPath("$.receiptPrinterWidth").value("58mm"));

                // Off again: head office's, whatever the form still holds.
                body.put("receiptsLocalOverride", false);
                mvc.perform(signIn(ownerName).authorise(put("/api/settings"))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(body)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.receiptsLocalOverride").value(false))
                        .andExpect(jsonPath("$.receiptPrinterWidth").value("80mm"))
                        .andExpect(jsonPath("$.receiptPrintMinimumPesewas").value(1500))
                        .andExpect(jsonPath("$.receiptHeaderMessage").value("From head office"));
            } finally {
                jdbc.update("update business_settings set published_receipts = null, receipts_local_override = false");
            }
        }

        @Test
        @DisplayName("FR-USER-02 · what a role may do is set at head office, and a branch is told so")
        void refusesRoleChanges() throws Exception {
            mvc.perform(signIn(ownerName).authorise(put("/api/roles/cashier/permissions"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"permissions\": []}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString("done at head office")));
        }

        @Test
        @DisplayName("the computer says it is a branch, to anybody signed in")
        void saysItIsABranch() throws Exception {
            mvc.perform(signIn(cashierName).authorise(get("/api/sync/role")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.role").value("BRANCH"));
        }
    }

}
