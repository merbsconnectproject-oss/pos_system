package gh.giftedlabs.pos.config;

import gh.giftedlabs.pos.service.DeploymentRoleService;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Head office: once the owner has changed something the branches receive,
 * publish it to them now rather than at the next timed Cloud Sync.
 *
 * <p>The owner gives a cashier "add products" and expects the cashier to have
 * it, not to have it in fifteen minutes. Branches look for a new publication
 * every minute ({@link ScheduledJobs#takeNewConfiguration}), so this is the
 * other half of that.
 *
 * <p>Debounced: the first change waits a few seconds and every change in that
 * window rides along, so a bulk price edit is one publication, not hundreds.
 * {@code publishChanged} compares fingerprints, so a request that changed
 * nothing a branch receives publishes nothing.
 */
@Configuration
public class PublishOnAdminChange implements HandlerInterceptor, WebMvcConfigurer {

    private static final Logger log = LoggerFactory.getLogger(PublishOnAdminChange.class);

    /** What goes down to a branch: staff, roles, stores, settings, the catalogue. */
    private static final List<String> CONFIGURATION = List.of(
            "/api/users", "/api/roles", "/api/outlets", "/api/settings", "/api/products",
            "/api/catalogue/", "/api/terminals");
    private static final Set<String> CHANGES = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final long SETTLE_MILLIS = 5_000;

    private final DeploymentRoleService roles;
    private final java.util.function.Consumer<String> publisher;
    private final long settleMillis;
    private final AtomicBoolean pending = new AtomicBoolean();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "publish-on-admin-change");
        thread.setDaemon(true);
        return thread;
    });

    @org.springframework.beans.factory.annotation.Autowired
    public PublishOnAdminChange(DeploymentRoleService roles, ObjectProvider<ScheduledJobs> jobs) {
        this(roles, reason -> jobs.getObject().publishNow(reason), SETTLE_MILLIS);
    }

    PublishOnAdminChange(DeploymentRoleService roles, java.util.function.Consumer<String> publisher,
                         long settleMillis) {
        this.roles = roles;
        this.publisher = publisher;
        this.settleMillis = settleMillis;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**");
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception failed) {
        if (failed != null || response.getStatus() >= 300 || !CHANGES.contains(request.getMethod())) return;
        String path = request.getRequestURI();
        if (CONFIGURATION.stream().noneMatch(path::startsWith)) return;
        try {
            if (roles.isBranch()) return;
        } catch (RuntimeException unknown) {
            return;
        }
        if (pending.compareAndSet(false, true)) {
            worker.schedule(this::publish, settleMillis, TimeUnit.MILLISECONDS);
        }
    }

    private void publish() {
        // Cleared first: a change made while this runs schedules the next one.
        pending.set(false);
        try {
            publisher.accept("the owner changed what branches receive");
        } catch (RuntimeException unreachable) {
            log.warn("Cloud Sync: immediate publish deferred to the timer — {}", unreachable.getMessage());
        }
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }
}
