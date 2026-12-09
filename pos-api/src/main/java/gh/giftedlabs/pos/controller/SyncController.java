package gh.giftedlabs.pos.controller;

import gh.giftedlabs.pos.config.HeadOfficeOnly;
import gh.giftedlabs.pos.dto.OutletEnrollment;
import gh.giftedlabs.pos.dto.SyncView;
import gh.giftedlabs.pos.rules.Permission;
import gh.giftedlabs.pos.security.PosPrincipal;
import gh.giftedlabs.pos.service.SyncService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * The two channels — configuration down, transactions up.
 *
 * <p>All behind {@code settings.general}. Publishing decides what a whole shop
 * sees, pulling replaces its catalogue and its staff, and ingesting writes
 * another shop's trading into this database — none of which is a counter action.
 *
 * <p>Every route here is something a person presses. Nothing on the selling path
 * touches the network, which is the property the whole topology was chosen for.
 */
@RestController
@RequestMapping("/api/sync")
public class SyncController {

    private final SyncService sync;
    private final gh.giftedlabs.pos.service.DeploymentRoleService roles;

    public SyncController(SyncService sync, gh.giftedlabs.pos.service.DeploymentRoleService roles) {
        this.sync = sync;
        this.roles = roles;
    }

    /**
     * What this instance has and has not sent.
     *
     * <p>Read-only, and readable by anyone who may push: somebody about to send
     * the day needs to see whether it is already gone.
     */
    @GetMapping("/status")
    @PreAuthorize("hasAuthority('" + Permission.Codes.SYNC_PUSH + "')")
    public SyncView.Status status() {
        return sync.status();
    }

    /**
     * Whether this computer is head office or a branch.
     *
     * <p>Open to anybody signed in: the product and staff screens need it to
     * hide what a branch cannot change, and those are seen by people who may
     * not push.
     */
    @GetMapping("/role")
    @PreAuthorize("isAuthenticated()")
    public java.util.Map<String, String> role() {
        return java.util.Map.of("role", roles.role().name());
    }

    /** Head office: each branch, and how current it is in each direction. */
    @GetMapping("/branches")
    @HeadOfficeOnly("Viewing branch sync status")
    @PreAuthorize("hasAuthority('" + Permission.Codes.SETTINGS_GENERAL + "')")
    public java.util.List<SyncView.Branch> branches() {
        return sync.branches();
    }

    /** Owner: publish one outlet's configuration. */
    @PostMapping("/config/{outletId}")
    @HeadOfficeOnly("Publishing configuration")
    @PreAuthorize("hasAuthority('" + Permission.Codes.SETTINGS_GENERAL + "')")
    public SyncView.Configuration publish(@PathVariable UUID outletId,
                                          @AuthenticationPrincipal PosPrincipal actor,
                                          HttpServletRequest request) {
        return sync.publishConfiguration(outletId, actor, clientIp(request));
    }

    /**
     * Shop: fetch and apply the configuration published for this outlet.
     *
     * <p>Re-runnable by design — this is the "Get configuration" a shop presses
     * at setup and again whenever the owner changes something.
     */
    @PostMapping("/config")
    @PreAuthorize("hasAuthority('" + Permission.Codes.SETTINGS_GENERAL + "')")
    public SyncView.Configuration pull(@AuthenticationPrincipal PosPrincipal actor,
                                       HttpServletRequest request) {
        return sync.pullConfiguration(actor, clientIp(request));
    }

    /**
     * Owner: download the enrollment file for one outlet's computer.
     *
     * <p>Returned as a download rather than JSON on the page because it is a
     * credential the operator carries to another machine on a USB stick, and
     * because the installer at the far end reads a file. {@code no-store} so a
     * proxy or the browser's history cannot keep a copy of the bucket's keys.
     *
     * <p>{@code settings.general}, like publishing: whoever may decide what a
     * whole shop sees may also authorise a computer to receive it.
     */
    @PostMapping("/enrollment/{outletId}")
    @HeadOfficeOnly("Producing a setup file")
    @PreAuthorize("hasAuthority('" + Permission.Codes.SETTINGS_GENERAL + "')")
    public ResponseEntity<OutletEnrollment> enrollment(@PathVariable UUID outletId,
                                                       @AuthenticationPrincipal PosPrincipal actor,
                                                       HttpServletRequest request) {
        OutletEnrollment enrollment = sync.issueEnrollment(outletId, actor, clientIp(request));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(filenameFor(enrollment)).build().toString())
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(enrollment);
    }

    /**
     * {@code Accra-Main-Store-ACC.radiance-setup}.
     *
     * <p>Named for the shop rather than the date because the operator picks it
     * off a USB stick holding one file per outlet, and "which of these is
     * Accra" is the only question they will be asking.
     */
    private static String filenameFor(OutletEnrollment enrollment) {
        String name = enrollment.outlet().name().replaceAll("[^A-Za-z0-9]+", "-")
                .replaceAll("(^-|-$)", "");
        String stem = name.isBlank() ? enrollment.outlet().code()
                : name + "-" + enrollment.outlet().code();
        return stem + ".radiance-setup";
    }

    /**
     * Shop: send everything written here since the last push.
     *
     * <p>{@code sync.push} rather than {@code settings.general}, so closing up
     * does not require the rights to rename the business. The operation is
     * one-way, additive and audited — sending twice is a no-op at the far end —
     * which is what makes it safe to leave with the counter.
     */
    @PostMapping("/push")
    @PreAuthorize("hasAuthority('" + Permission.Codes.SYNC_PUSH + "')")
    public SyncView.Transfer push(@AuthenticationPrincipal PosPrincipal actor,
                                  HttpServletRequest request) {
        return sync.push(actor, clientIp(request));
    }

    /** Owner: bring in every batch not yet applied, oldest first. */
    @PostMapping("/ingest")
    @PreAuthorize("hasAuthority('" + Permission.Codes.SETTINGS_GENERAL + "')")
    public SyncView.Transfer ingest(@AuthenticationPrincipal PosPrincipal actor,
                                    HttpServletRequest request) {
        return sync.ingest(actor, clientIp(request));
    }

    private String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        return forwarded == null || forwarded.isBlank() ? request.getRemoteAddr() : forwarded.split(",")[0].trim();
    }
}
