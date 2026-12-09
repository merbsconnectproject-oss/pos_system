package gh.giftedlabs.pos.controller;

import gh.giftedlabs.pos.dto.CustomerDisplayState;
import gh.giftedlabs.pos.rules.Permission;
import gh.giftedlabs.pos.security.PosPrincipal;
import gh.giftedlabs.pos.service.SettingsService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The customer screen: the second monitor on a counter PC, facing the customer.
 *
 * <p>The till describes the sale in hand on every change and the screen polls
 * for it. The screen runs in its own kiosk window that never signs in, so the
 * reads are open — but only to this computer. Every counter runs its own
 * server, so the screen is always on loopback; anything else asking is not the
 * screen beside this till.
 *
 * <p>Held in memory: a restart forgets it, which is right, since the till then
 * starts with an empty cart too.
 */
@RestController
@RequestMapping("/api/customer-display")
public class CustomerDisplayController {

    private final SettingsService settings;

    private final Object lock = new Object();
    private long version;
    private CustomerDisplayState state;
    private UUID outletId;

    public CustomerDisplayController(SettingsService settings) {
        this.settings = settings;
    }

    @PutMapping
    @PreAuthorize("hasAuthority('" + Permission.Codes.POS_SELL + "')")
    public ResponseEntity<Void> show(@Valid @RequestBody CustomerDisplayState next,
                                     @AuthenticationPrincipal PosPrincipal actor) {
        synchronized (lock) {
            state = next;
            outletId = actor.outletId();
            version++;
        }
        return ResponseEntity.noContent().build();
    }

    /** 204 while nothing has changed since {@code after}, so polling costs nothing. */
    @GetMapping
    public ResponseEntity<Map<String, Object>> current(@RequestParam(defaultValue = "-1") long after,
                                                       HttpServletRequest request) {
        requireThisComputer(request);
        synchronized (lock) {
            if (version == after) return ResponseEntity.noContent().build();
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body(state == null
                            ? Map.of("version", version)
                            : Map.of("version", version, "state", state));
        }
    }

    /** The selling outlet's own logo, else the business's. */
    @GetMapping("/logo")
    public ResponseEntity<byte[]> logo(HttpServletRequest request) {
        requireThisComputer(request);
        UUID outlet;
        synchronized (lock) { outlet = outletId; }
        Optional<SettingsService.StoredLogo> logo = Optional.ofNullable(outlet)
                .flatMap(settings::outletLogo)
                .or(settings::logo);
        return logo
                .map(stored -> ResponseEntity.ok()
                        .header(HttpHeaders.CONTENT_TYPE, stored.contentType())
                        .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                        .header("X-Content-Type-Options", "nosniff")
                        .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                        .body(stored.bytes()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    private static void requireThisComputer(HttpServletRequest request) {
        try {
            if (InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress()) return;
        } catch (UnknownHostException ignored) {
            // Not an address at all: refused below like any other stranger.
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
