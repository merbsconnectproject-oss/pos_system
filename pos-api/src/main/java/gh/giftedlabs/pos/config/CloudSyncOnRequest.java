package gh.giftedlabs.pos.config;

import gh.giftedlabs.pos.service.CloudSyncRequested;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runs Cloud Sync when {@link CloudSyncRequested} is raised.
 *
 * <p>After commit, so a close that rolls back sends nothing. On its own single
 * thread, so the cashier's close returns at once and two requests in a row
 * queue rather than race; {@link ScheduledJobs#syncNow} is synchronised with
 * the timer as well.
 */
@Component
public class CloudSyncOnRequest {

    private final ScheduledJobs jobs;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "cloud-sync-on-request");
        thread.setDaemon(true);
        return thread;
    });

    public CloudSyncOnRequest(ScheduledJobs jobs) {
        this.jobs = jobs;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(CloudSyncRequested request) {
        worker.execute(() -> jobs.syncNow(request.reason()));
    }

    @PreDestroy
    void stop() {
        worker.shutdown();
    }
}
