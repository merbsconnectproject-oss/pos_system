package gh.giftedlabs.pos.config;

import gh.giftedlabs.pos.controller.CatalogueListController;
import gh.giftedlabs.pos.controller.OutletController;
import gh.giftedlabs.pos.controller.ProductController;
import gh.giftedlabs.pos.controller.RolePermissionController;
import gh.giftedlabs.pos.controller.SyncController;
import gh.giftedlabs.pos.controller.UserController;
import gh.giftedlabs.pos.service.DeploymentRoleService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@DisplayName("Head-office-only endpoints")
class HeadOfficeOnlyTest {

    private static boolean mutates(Method method) {
        return method.isAnnotationPresent(PostMapping.class) || method.isAnnotationPresent(PutMapping.class)
                || method.isAnnotationPresent(PatchMapping.class) || method.isAnnotationPresent(DeleteMapping.class);
    }

    @Nested
    @DisplayName("coverage")
    class Coverage {

        /**
         * Staff, stores and the role matrix are head office's: they go down and
         * never up, so a change at a branch would be undone by the next pull.
         * Added to by a new endpoint on one of these controllers, which then has
         * to choose.
         */
        @Test
        @DisplayName("every change to staff, stores and role permissions is refused on a branch")
        void staffStoresAndRolesAreMarked() {
            for (Class<?> controller : List.of(UserController.class, OutletController.class,
                    RolePermissionController.class)) {
                for (Method method : controller.getDeclaredMethods()) {
                    if (!mutates(method)) continue;
                    assertTrue(method.isAnnotationPresent(HeadOfficeOnly.class),
                            controller.getSimpleName() + "." + method.getName()
                                    + " changes what head office publishes but a branch may call it");
                }
            }
        }

        /**
         * A product change at a branch goes up to head office (V43), so whether
         * somebody there may make one is their permission's business alone.
         */
        @Test
        @DisplayName("adding, editing and pricing products follow permissions, not the computer")
        void productsAreNotMarked() {
            for (Method method : ProductController.class.getDeclaredMethods()) {
                if (mutates(method)) assertFalse(method.isAnnotationPresent(HeadOfficeOnly.class), method.getName());
            }
            Method create = Arrays.stream(CatalogueListController.class.getDeclaredMethods())
                    .filter(method -> method.getName().equals("add")).findFirst().orElseThrow();
            assertFalse(create.isAnnotationPresent(HeadOfficeOnly.class),
                    "a new brand name travels up with the product that uses it");
        }

        @Test
        @DisplayName("renaming a shared list is head office's: names are how the lists are matched")
        void listRenamesAreMarked() {
            for (Method method : CatalogueListController.class.getDeclaredMethods()) {
                if (mutates(method) && !method.getName().equals("add")) {
                    assertTrue(method.isAnnotationPresent(HeadOfficeOnly.class), method.getName());
                }
            }
        }

        @Test
        @DisplayName("publishing and setup files are head office's")
        void publishingIsMarked() {
            List<String> marked = Arrays.stream(SyncController.class.getDeclaredMethods())
                    .filter(method -> method.isAnnotationPresent(HeadOfficeOnly.class))
                    .map(Method::getName).toList();
            assertTrue(marked.containsAll(List.of("publish", "enrollment")), marked.toString());
        }
    }

    @Nested
    @DisplayName("the interceptor")
    class Interceptor {

        @Test
        @DisplayName("refuses a marked endpoint on a branch and lets everything else through")
        void refusesOnlyMarked() throws Exception {
            DeploymentRoleService roles = mock(DeploymentRoleService.class);
            doThrow(new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "branch"))
                    .when(roles).requireHeadOffice(anyString());
            HeadOfficeOnlyInterceptor interceptor = new HeadOfficeOnlyInterceptor(roles);

            Method create = Arrays.stream(UserController.class.getDeclaredMethods())
                    .filter(method -> method.getName().equals("create")).findFirst().orElseThrow();
            Method price = Arrays.stream(ProductController.class.getDeclaredMethods())
                    .filter(method -> method.getName().equals("create")).findFirst().orElseThrow();

            assertThrows(ResponseStatusException.class, () -> interceptor.preHandle(null, null,
                    new HandlerMethod(mock(UserController.class), create)));
            verify(roles).requireHeadOffice("Adding a staff account");
            assertTrue(interceptor.preHandle(null, null,
                    new HandlerMethod(mock(ProductController.class), price)));
        }
    }
}
