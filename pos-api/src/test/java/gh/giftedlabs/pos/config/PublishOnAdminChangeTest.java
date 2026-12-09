package gh.giftedlabs.pos.config;

import gh.giftedlabs.pos.service.DeploymentRoleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("Head office publishes to the branches once the owner changes what they receive")
class PublishOnAdminChangeTest {

    private DeploymentRoleService roles;
    private final AtomicInteger published = new AtomicInteger();
    private PublishOnAdminChange trigger;

    @BeforeEach
    void setUp() {
        roles = mock(DeploymentRoleService.class);
        trigger = new PublishOnAdminChange(roles, reason -> published.incrementAndGet(), 50);
    }

    private void settle() throws InterruptedException {
        Thread.sleep(400);
    }

    private void finish(String method, String path, int status) {
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(status);
        trigger.afterCompletion(new MockHttpServletRequest(method, path), response, null, null);
    }

    @Test
    @DisplayName("a role change is published, and a burst of changes is published once")
    void publishesOnceForABurst() throws InterruptedException {
        finish("PUT", "/api/roles/cashier/permissions", 200);
        finish("PUT", "/api/users/42/permissions/product.create", 200);
        finish("POST", "/api/products", 201);
        settle();
        assertEquals(1, published.get());

        finish("PUT", "/api/settings/general", 200);
        settle();
        assertEquals(2, published.get(), "a change after the first publication is published too");
    }

    @Test
    @DisplayName("reading, failing, selling, or being a branch publishes nothing")
    void ignoresWhatIsNotAChange() throws InterruptedException {
        finish("GET", "/api/users", 200);
        finish("PUT", "/api/roles/cashier/permissions", 409);
        finish("POST", "/api/sales", 201);
        when(roles.isBranch()).thenReturn(true);
        finish("POST", "/api/products", 201);
        settle();
        assertEquals(0, published.get());
    }
}
