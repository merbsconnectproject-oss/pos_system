package gh.giftedlabs.pos.controller;

import gh.giftedlabs.pos.dto.CatalogueResetRequest;
import gh.giftedlabs.pos.dto.CatalogueResetView;
import gh.giftedlabs.pos.dto.GoLiveRequest;
import gh.giftedlabs.pos.rules.Permission;
import gh.giftedlabs.pos.security.PosPrincipal;
import gh.giftedlabs.pos.service.CatalogueResetService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Start afresh: products and trial trading removed in one go.
 *
 * <p>Behind {@code settings.general}, which only the owner holds by default —
 * the same gate as taking a backup, and the reset takes one.
 */
@RestController
@RequestMapping("/api/catalogue-reset")
public class CatalogueResetController {

    private final CatalogueResetService reset;

    public CatalogueResetController(CatalogueResetService reset) {
        this.reset = reset;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('" + Permission.Codes.SETTINGS_GENERAL + "')")
    public CatalogueResetView preview() {
        return reset.preview();
    }

    @PostMapping
    @PreAuthorize("hasAuthority('" + Permission.Codes.SETTINGS_GENERAL + "')")
    public CatalogueResetView reset(@RequestBody CatalogueResetRequest body,
                                    @AuthenticationPrincipal PosPrincipal actor,
                                    HttpServletRequest request) {
        return reset.reset(body.confirmation(), body.secret(), actor, clientIp(request));
    }

    /** One way: after this the reset is refused for good. */
    @PostMapping("/go-live")
    @PreAuthorize("hasAuthority('" + Permission.Codes.SETTINGS_GENERAL + "')")
    public CatalogueResetView goLive(@RequestBody GoLiveRequest body,
                                     @AuthenticationPrincipal PosPrincipal actor,
                                     HttpServletRequest request) {
        return reset.goLive(body.secret(), actor, clientIp(request));
    }

    private String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        return forwarded == null || forwarded.isBlank() ? request.getRemoteAddr() : forwarded.split(",")[0].trim();
    }
}
