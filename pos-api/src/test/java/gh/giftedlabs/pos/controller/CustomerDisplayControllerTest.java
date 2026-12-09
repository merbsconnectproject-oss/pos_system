package gh.giftedlabs.pos.controller;

import com.fasterxml.jackson.databind.JsonNode;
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
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The customer screen: the till describes the sale, the kiosk window on the
 * second monitor reads it without signing in, and nothing off this computer can.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("Customer display HTTP contract")
class CustomerDisplayControllerTest {

    private static final String PASSWORD = "Counter-Pass-123";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired OutletRepository outlets;
    @Autowired LoginAttemptService loginAttempts;
    @Autowired @Qualifier("passwordEncoder") PasswordEncoder passwords;

    private String cashierName;
    private String run;

    @BeforeEach
    void seed() {
        run = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        UUID outletId = outlets.save(new Outlet("D" + run.substring(0, 5), "Display Branch " + run)).getId();
        cashierName = "cashier-" + run.toLowerCase();
        User cashier = new User(cashierName, "Test Cashier", passwords.encode(PASSWORD));
        cashier.assignRole(Role.CASHIER);
        cashier.assignOutlet(outletId);
        users.save(cashier);
        loginAttempts.recordSuccess(cashierName);
    }

    private Map<String, Object> sale(String phase) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("name", "Socket Outlet " + run);
        line.put("quantity", 2);
        line.put("unit", "pc");
        line.put("unitPrice", 2500);
        line.put("lineTotal", 5000);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("phase", phase);
        body.put("shopName", "Display Branch " + run);
        body.put("currencySymbol", "GH₵");
        body.put("lines", List.of(line));
        body.put("subtotal", 5000);
        body.put("total", 5000);
        body.put("saving", 250);
        return body;
    }

    @Test
    @DisplayName("the till's sale reaches the unsigned-in screen, and an unchanged poll costs nothing")
    void tillToScreen() throws Exception {
        Session cashier = signIn(cashierName);
        mvc.perform(cashier.authorise(put("/api/customer-display"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(sale("SALE"))))
                .andExpect(status().isNoContent());

        MvcResult read = mvc.perform(get("/api/customer-display"))
                .andExpect(status().isOk()).andReturn();
        JsonNode body = json.readTree(read.getResponse().getContentAsString());
        assertEquals("SALE", body.at("/state/phase").asText());
        assertEquals("Socket Outlet " + run, body.at("/state/lines/0/name").asText());
        assertEquals(5000, body.at("/state/total").asLong());
        assertEquals(250, body.at("/state/saving").asLong());

        mvc.perform(get("/api/customer-display").param("after", body.get("version").asText()))
                .andExpect(status().isNoContent());
    }

    @Test
    @DisplayName("only this computer may read it")
    void onlyThisComputer() throws Exception {
        mvc.perform(get("/api/customer-display").with(request -> {
                    request.setRemoteAddr("192.168.1.40");
                    return request;
                }))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/customer-display/logo").with(request -> {
                    request.setRemoteAddr("192.168.1.40");
                    return request;
                }))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("only a signed-in seller may write it, and only a known phase")
    void onlyASellerWrites() throws Exception {
        mvc.perform(put("/api/customer-display")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(sale("SALE"))))
                .andExpect(status().is4xxClientError());

        Session cashier = signIn(cashierName);
        mvc.perform(cashier.authorise(put("/api/customer-display"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(sale("REFUND"))))
                .andExpect(status().isBadRequest());
    }

    private record Session(MockHttpSession http, String csrfToken) {
        MockHttpServletRequestBuilder authorise(MockHttpServletRequestBuilder builder) {
            return builder.session(http).header("X-XSRF-TOKEN", csrfToken)
                    .cookie(new Cookie("XSRF-TOKEN", csrfToken));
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
}
