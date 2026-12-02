package org.opennms.alec.engine.dbscan;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.Test;

import com.codahale.metrics.MetricRegistry;

public class DBScanEngineLifecycleTest {

    /**
     * A situation deletion that arrives before init() must not prevent init().
     */
    @Test(timeout = 30000)
    public void canInitWhileSituationDeletionWaits() throws InterruptedException, ExecutionException, TimeoutException {
        final DBScanEngine engine = new DBScanEngine(new MetricRegistry(), HellingerDistanceMeasure.DEFAULT_EPSILON,
                DBScanEngine.DEFAULT_ALPHA, DBScanEngine.DEFAULT_BETA, new HellingerDistanceMeasureFactory());

        // The deletion waits for the engine initialization
        final Thread deletion = new Thread(() -> {
            try {
                engine.deleteSituation("unknown-situation");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        deletion.setDaemon(true);
        deletion.start();
        while (deletion.getState() != Thread.State.WAITING) {
            Thread.sleep(20);
        }

        // init() runs on a daemon thread, so a deadlock fails the test and does not stop the JVM exit
        final CompletableFuture<Void> init = new CompletableFuture<>();
        final Thread initThread = new Thread(() -> {
            engine.init(Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyList());
            init.complete(null);
        });
        initThread.setDaemon(true);
        initThread.start();

        init.get(10, TimeUnit.SECONDS);
        deletion.join(TimeUnit.SECONDS.toMillis(10));
        assertThat(deletion.isAlive(), is(false));
        engine.destroy();
    }
}
