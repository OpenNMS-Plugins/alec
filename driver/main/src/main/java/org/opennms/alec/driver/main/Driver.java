/*******************************************************************************
 * This file is part of OpenNMS(R).
 *
 * Copyright (C) 2018 The OpenNMS Group, Inc.
 * OpenNMS(R) is Copyright (C) 1999-2018 The OpenNMS Group, Inc.
 *
 * OpenNMS(R) is a registered trademark of The OpenNMS Group, Inc.
 *
 * OpenNMS(R) is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License,
 * or (at your option) any later version.
 *
 * OpenNMS(R) is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with OpenNMS(R).  If not, see:
 *      http://www.gnu.org/licenses/
 *
 * For more information contact:
 *     OpenNMS(R) Licensing <license@opennms.org>
 *     http://www.opennms.org/
 *     http://www.opennms.com/
 *******************************************************************************/

package org.opennms.alec.driver.main;

import static com.codahale.metrics.MetricRegistry.name;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Hashtable;
import java.util.List;
import java.util.Objects;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import org.opennms.alec.datasource.api.Alarm;
import org.opennms.alec.datasource.api.AlarmDatasource;
import org.opennms.alec.datasource.api.AlarmFeedback;
import org.opennms.alec.datasource.api.AlarmFeedbackDatasource;
import org.opennms.alec.datasource.api.InventoryDatasource;
import org.opennms.alec.datasource.api.InventoryObject;
import org.opennms.alec.datasource.api.Situation;
import org.opennms.alec.datasource.api.SituationDatasource;
import org.opennms.alec.datasource.api.SituationHandler;
import org.opennms.alec.datasource.common.CompositeSituationHandler;
import org.opennms.alec.engine.api.Engine;
import org.opennms.alec.engine.api.EngineFactory;
import org.opennms.alec.engine.api.EngineRegistry;
import org.opennms.alec.features.graph.api.GraphProvider;
import org.opennms.alec.processor.api.SituationConfirmer;
import org.opennms.alec.processor.api.SituationProcessor;
import org.opennms.alec.processor.api.SituationProcessorFactory;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.codahale.metrics.MetricRegistry;
import com.codahale.metrics.jmx.JmxReporter;

public class Driver implements EngineRegistry {
    private static final Logger LOG = LoggerFactory.getLogger(Driver.class);

    private final AlarmDatasource alarmDatasource;
    private final AlarmFeedbackDatasource alarmFeedbackDatasource;
    private final InventoryDatasource inventoryDatasource;
    private final SituationDatasource situationDatasource;
    private final BundleContext bundleContext;
    private final AtomicReference<ServiceRegistration<?>> graphProviderServiceRegistrationRef = new AtomicReference<>();
    private final SituationProcessor situationProcessor;
    // Each initAsync() creates a new instance. Thus a late registration can be removed without an effect on
    // the handler of a newer lifecycle. Protected by lifecycleLock.
    private SituationHandler confirmingSituationHandler;
    private SituationHandler deletingSituationHandler;
    /**
     * External SituationHandlers contributed by other bundles via an OSGi
     * reference-list (see driver/main blueprint). Fanned out alongside the
     * inline situationProcessor forwarder by {@link CompositeSituationHandler}
     * in {@link #initAsync()}.
     */
    private final List<SituationHandler> externalSituationHandlers;

    // initAsync() and destroy() are synchronized on this object, so one caller at a time changes the lifecycle.
    // The initialization thread does not use that monitor, because destroy() holds it while it waits for the thread.
    // lifecycleLock protects the fields that the initialization thread shares with initAsync() and destroy().
    private final Object lifecycleLock = new Object();
    // Each initAsync() and destroy() increments this value. An initialization thread with an old value must stop.
    private long generation = 0;
    private Thread initThread;
    private volatile Engine engine;
    private Timer timer;
    private volatile EngineFactory engineFactory;

    // Health
    private final MetricRegistry metrics;
    private final JmxReporter jmxReporter;
    private final com.codahale.metrics.Timer ticks;
    private volatile long tickResolutionMs = 0;
    private volatile DriverState state = DriverState.CREATED;

    public Driver(BundleContext bundleContext, AlarmDatasource alarmDatasource,
                  AlarmFeedbackDatasource alarmFeedbackDatasource, InventoryDatasource inventoryDatasource,
                  SituationDatasource situationDatasource, EngineFactory engineFactory,
                  SituationProcessorFactory situationProcessorFactory) {
        this(bundleContext, alarmDatasource, alarmFeedbackDatasource, inventoryDatasource,
                situationDatasource, engineFactory, situationProcessorFactory, Collections.emptyList());
    }

    public Driver(BundleContext bundleContext, AlarmDatasource alarmDatasource,
                  AlarmFeedbackDatasource alarmFeedbackDatasource, InventoryDatasource inventoryDatasource,
                  SituationDatasource situationDatasource, EngineFactory engineFactory,
                  SituationProcessorFactory situationProcessorFactory,
                  List<SituationHandler> externalSituationHandlers) {
        this.bundleContext = Objects.requireNonNull(bundleContext);
        this.alarmDatasource = Objects.requireNonNull(alarmDatasource);
        this.alarmFeedbackDatasource = Objects.requireNonNull(alarmFeedbackDatasource);
        this.inventoryDatasource = Objects.requireNonNull(inventoryDatasource);
        this.situationDatasource = Objects.requireNonNull(situationDatasource);
        this.engineFactory = Objects.requireNonNull(engineFactory);
        this.situationProcessor =
                Objects.requireNonNull(situationProcessorFactory).getInstance();
        // Held by reference (not copied) so an OSGi reference-list keeps growing/shrinking
        // as services come and go; CompositeSituationHandler snapshots per callback.
        this.externalSituationHandlers = externalSituationHandlers == null
                ? Collections.emptyList()
                : externalSituationHandlers;

        metrics = new MetricRegistry();
        jmxReporter = JmxReporter.forRegistry(metrics)
                .inDomain(name(Driver.class, engineFactory.getName()))
                .build();
        ticks = metrics.timer(name("ticks"));
    }

    public void init() {
        // The Blueprint requires the init method to return 'void', so we can't make it call initAsync directly
        initAsync();
    }

    @SuppressWarnings({"java:S2142", "java:S1149"})
    public synchronized CompletableFuture<Void> initAsync() {
        final CompletableFuture<Void> future = new CompletableFuture<>();
        if (engine != null) {
            // A caller started a new initialization without a destroy. Stop the current instance first.
            destroy();
        }
        // The initialization thread uses these local references only. A later destroy() or initAsync()
        // replaces the fields, and must not change what this thread works on.
        final EngineFactory factory = engineFactory;
        LOG.info("Creating engine: {}", factory.getNameConf());
        final Engine newEngine;
        try {
            newEngine = factory.createEngine(metrics);
        } catch (IllegalArgumentException e) {
            // The blueprint init method discards the future. Record the failure here.
            LOG.error("Could not create the engine.", e);
            future.completeExceptionally(e);
            return future;
        }
        // Register the handler that confirms situations that have come round trip back to this driver
        try {
            registerConfirmingHandler(SituationConfirmer.newInstance(situationProcessor));
        } catch (IllegalStateException e) {
            LOG.error("Initialization failed. Could not register the confirming handler.", e);
            newEngine.destroy();
            future.completeExceptionally(e);
            return future;
        }
        // Register the situation processor responsible for accepting and processing all situations generated via the
        // engine. Wrap the core processor + any external listeners in a composite so multiple bundles can subscribe
        // (the engine itself holds only a single-slot handler reference).
        //
        // We pass externalSituationHandlers DIRECTLY to the composite (not a snapshot) so external bundles whose
        // SituationHandler services register after Driver init still get picked up — the OSGi reference-list is
        // live, and the composite iterates it (with a per-callback defensive copy) at each callback.
        SituationHandler coreProcessorForwarder = new SituationHandler() {
            @Override
            public void onSituation(Situation situation) {
                situationProcessor.accept(situation);
            }
        };
        // Hold the OSGi reference-list live (not snapshotted) so external bundles whose
        // SituationHandler services register after Driver init still get picked up — see
        // CompositeSituationHandler for the per-callback snapshot semantics.
        LOG.debug("Driver.initAsync: wiring CompositeSituationHandler with externalSituationHandlers.size={}",
                externalSituationHandlers.size());
        newEngine.registerSituationHandler(
                new CompositeSituationHandler(coreProcessorForwarder, externalSituationHandlers));

        final Timer newTimer = new Timer();
        final long myGeneration;
        synchronized (lifecycleLock) {
            myGeneration = ++generation;
            engine = newEngine;
            timer = newTimer;
            state = DriverState.WAITING_FOR_DATASOURCES;
        }
        // The get methods on the datasources may block, so we do this on a separate thread
        initThread = new Thread(() -> {
            boolean engineRegistered = false;
            boolean engineInitCalled = false;
            try {
                // Wait for all the data sources to be ready to minimize the time between when we register handlers and
                // the engine inits
                LOG.info("Waiting for inventory datasource...");
                inventoryDatasource.waitUntilReady();
                LOG.info("Waiting for alarm datasource...");
                alarmDatasource.waitUntilReady();
                LOG.info("Waiting for alarm feedback datasource...");
                alarmFeedbackDatasource.waitUntilReady();
                LOG.info("Waiting for situation datasource...");
                situationDatasource.waitUntilReady();
                LOG.info("All datasources are now available");

                // Register the handler that deletes situations from the engine when we see they have been deleted
                // Only register this after the situationDatasource is ready, since we may block the callbacks
                // while waiting for initialization otherwise
                final SituationHandler newDeletingHandler = DeletingSituationHandler.newInstance(newEngine);
                situationDatasource.registerHandler(newDeletingHandler);
                final boolean handlerAccepted;
                synchronized (lifecycleLock) {
                    handlerAccepted = generation == myGeneration;
                    if (handlerAccepted) {
                        deletingSituationHandler = newDeletingHandler;
                        state = DriverState.INITIALIZING_ENGINE;
                    }
                }
                if (!handlerAccepted) {
                    // destroy() did not see this handler. Remove it here. A deletion callback can already
                    // wait for the engine initialization, so release the callbacks first.
                    cleanUpWithoutInterrupt(() -> {
                        releaseEngineCallbacks(newEngine);
                        bestEffortServiceCall("unregister-deleting-handler",
                                () -> situationDatasource.unregisterHandler(newDeletingHandler));
                    });
                    abandonInit(future);
                    return;
                }

                LOG.info("Retrieving inventory...");
                engineRegistered = true;
                final List<InventoryObject> inventory = inventoryDatasource.getInventoryAndRegisterHandler(newEngine);
                LOG.info("Retrieving alarms...");
                final List<Alarm> alarms = alarmDatasource.getAlarmsAndRegisterHandler(newEngine);
                LOG.info("Retrieving alarm feedback...");
                final List<AlarmFeedback> alarmFeedback =
                        alarmFeedbackDatasource.getAlarmFeedbackAndRegisterHandler(newEngine);
                LOG.info("Retrieving situations...");
                final List<Situation> situations = situationDatasource.getSituations();
                // Always initialize the engine after the handlers are registered. The engine blocks its
                // callbacks until initialization is complete, and a blocked callback stops the datasource.
                LOG.info("Initializing engine...");
                engineInitCalled = true;
                newEngine.init(alarms, alarmFeedback, situations, inventory);

                // Do not register the graph provider of a replaced engine. The check below removes the engine.
                ServiceRegistration<?> graphProviderRegistration = null;
                if (newEngine instanceof GraphProvider && isCurrent(myGeneration)) {
                    LOG.info("Registering graph provider...");
                    final Hashtable<String,Object> props = new Hashtable<>();
                    props.put("name", factory.getName());
                    graphProviderRegistration = bundleContext.registerService(
                            GraphProvider.class.getCanonicalName(), newEngine, props);
                }

                // Engine initialization can ignore the interrupt from destroy(). Start the ticks only if this
                // thread still belongs to the current lifecycle. The lock makes the check and the start atomic.
                final boolean started;
                synchronized (lifecycleLock) {
                    started = generation == myGeneration;
                    if (started) {
                        graphProviderServiceRegistrationRef.set(graphProviderRegistration);
                        // Expose the metrics for this engine via JMX
                        jmxReporter.start();
                        tickResolutionMs = newEngine.getTickResolutionMs();
                        newTimer.scheduleAtFixedRate(new TimerTask() {
                            @Override
                            public void run() {
                                Thread.currentThread().setName("ALEC Driver Tick -- " + factory.getParameters());
                                try (com.codahale.metrics.Timer.Context context = ticks.time()) {
                                    newEngine.tick(System.currentTimeMillis());
                                } catch (Exception e) {
                                    LOG.error("Tick failed with exception.", e);
                                }
                            }
                        }, 0, tickResolutionMs);
                        state = DriverState.RUNNING;
                    }
                }
                if (!started) {
                    if (graphProviderRegistration != null) {
                        graphProviderRegistration.unregister();
                    }
                    // destroy() can complete before this thread registers the engine. Remove the engine here.
                    cleanUpWithoutInterrupt(() -> unregisterEngineFromDatasources(newEngine));
                    abandonInit(future);
                    return;
                }
            } catch (Exception e) {
                if (e instanceof InterruptedException || e.getCause() instanceof InterruptedException) {
                    LOG.warn("Initialization was interrupted.");
                    Thread.currentThread().interrupt();
                } else {
                    LOG.error("Initialization failed with exception.", e);
                }
                if (engineRegistered) {
                    final boolean initCalled = engineInitCalled;
                    cleanUpWithoutInterrupt(() -> removeFailedEngine(newEngine, initCalled));
                }
                future.completeExceptionally(e);
                return;
            }
            LOG.info("Initialization successful. Scheduled ticks every {}ms", newEngine.getTickResolutionMs());
            future.complete(null);
        });
        initThread.setName(String.format("ALEC Driver Startup [%s]", factory.getNameConf()));
        initThread.setUncaughtExceptionHandler((th,ex) -> {
            LOG.error("Initialization failed with uncaught exception.", ex);
            future.completeExceptionally(ex);
        });
        initThread.start();
        return future;
    }

    private boolean isCurrent(long initGeneration) {
        synchronized (lifecycleLock) {
            return generation == initGeneration;
        }
    }

    /**
     * Run a cleanup on the initialization thread with the interrupt flag clear.
     * <p>
     * destroy() interrupts the initialization thread. If the flag stays set, the cleanup does not wait for
     * its service calls. The flag is set again after the cleanup.
     */
    private static void cleanUpWithoutInterrupt(Runnable cleanup) {
        final boolean interrupted = Thread.interrupted();
        try {
            cleanup.run();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void abandonInit(CompletableFuture<Void> future) {
        LOG.info("A later destroy or initialization replaced this initialization. Stopping it.");
        future.cancel(false);
    }

    public synchronized void destroy() {
        final SituationHandler deletingHandler;
        final SituationHandler confirmingHandler;
        synchronized (lifecycleLock) {
            // An initialization thread that is still in progress must not start ticks after this point.
            generation++;
            state = DriverState.DESTROYING;
            // Stop the (non-daemon) tick timer FIRST so no new engine work starts
            // while we tear down, and so it can never outlive a slow destroy.
            if (timer != null) {
                timer.cancel();
                timer = null;
            }
            deletingHandler = deletingSituationHandler;
            deletingSituationHandler = null;
            confirmingHandler = confirmingSituationHandler;
            confirmingSituationHandler = null;
        }
        // situationDatasource is a blueprint reference proxy: when the
        // datasource bundle has already stopped (bundle stop order during a
        // framework shutdown), a direct call blocks for Aries' full 5-minute
        // service-damping timeout PER CALL and stalls the entire bundle-stop
        // cascade — the sentinel/OpenNMS JVM appears hung on shutdown. Make
        // the unregistrations best-effort and bounded: instant when the
        // service is up, abandoned after 5s when it is gone (the datasource is
        // being torn down with its handler list anyway).
        if (deletingHandler != null) {
            bestEffortServiceCall("unregister-deleting-handler",
                    () -> situationDatasource.unregisterHandler(deletingHandler));
        }
        if (confirmingHandler != null) {
            bestEffortServiceCall("unregister-confirming-handler",
                    () -> situationDatasource.unregisterHandler(confirmingHandler));
        }

        if (initThread != null && initThread.isAlive()) {
            initThread.interrupt();
            try {
                initThread.join(TimeUnit.MINUTES.toMillis(1));
                if (initThread.isAlive()) {
                    LOG.warn("Initializing thread is still running.");
                }
            } catch (InterruptedException e) {
                LOG.error("Interrupted while waiting for initialization thread to stop.");
                Thread.currentThread().interrupt();
            }
        }

        final ServiceRegistration<?> serviceRegistration = graphProviderServiceRegistrationRef.getAndSet(null);
        if (serviceRegistration != null) {
            serviceRegistration.unregister();
        }
        if (engine != null) {
            // The datasources hold a reference to the engine and send it all events until it is unregistered.
            unregisterEngineFromDatasources(engine);
            engine.destroy();
            engine = null;
        }

        jmxReporter.stop();

        state = DriverState.DESTROYED;
    }

    /**
     * Register the confirming handler with a 5-second limit.
     * <p>
     * situationDatasource is a blueprint reference proxy. If its service is gone, a direct call blocks for
     * minutes while initAsync() holds the monitor that destroy() needs.
     *
     * @throws IllegalStateException if the registration failed or did not complete in the limit
     */
    private void registerConfirmingHandler(SituationHandler handler) {
        final CompletableFuture<Void> registration = new CompletableFuture<>();
        synchronized (lifecycleLock) {
            confirmingSituationHandler = handler;
        }
        final Thread t = new Thread(() -> {
            try {
                situationDatasource.registerHandler(handler);
            } catch (Exception e) {
                registration.completeExceptionally(e);
                return;
            }
            final boolean accepted;
            synchronized (lifecycleLock) {
                accepted = confirmingSituationHandler == handler;
                if (accepted) {
                    registration.complete(null);
                }
            }
            if (!accepted) {
                // The registration completed after the limit or after destroy(). Remove the handler.
                try {
                    situationDatasource.unregisterHandler(handler);
                } catch (Exception e) {
                    LOG.debug("Could not remove the late confirming handler: {}", e.getMessage());
                }
            }
        }, "alec-register-confirming-handler");
        t.setDaemon(true);
        t.start();

        Throwable cause;
        try {
            registration.get(5, TimeUnit.SECONDS);
            return;
        } catch (ExecutionException e) {
            cause = e.getCause();
        } catch (TimeoutException e) {
            cause = e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cause = e;
        }
        synchronized (lifecycleLock) {
            if (registration.isDone() && !registration.isCompletedExceptionally()) {
                // The registration completed at the limit
                return;
            }
            // The registration thread removes the handler if the registration completes later
            confirmingSituationHandler = null;
        }
        throw new IllegalStateException("Could not register the confirming handler with the situation datasource.",
                cause);
    }

    /**
     * Remove an engine from the datasources after its initialization failed.
     */
    private void removeFailedEngine(Engine failedEngine, boolean engineInitCalled) {
        if (!engineInitCalled) {
            releaseEngineCallbacks(failedEngine);
        }
        unregisterEngineFromDatasources(failedEngine);
    }

    /**
     * Release the callbacks of an engine that will not be initialized.
     * <p>
     * An engine can block its callbacks until init() is complete. A blocked callback stops the datasource
     * and prevents the unregistration. init() with no data releases the callbacks.
     */
    private static void releaseEngineCallbacks(Engine unusedEngine) {
        try {
            unusedEngine.init(Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyList());
        } catch (Exception e) {
            LOG.warn("Could not release the callbacks of the unused engine: {}", e.getMessage());
        }
    }

    private void unregisterEngineFromDatasources(Engine engineToRemove) {
        bestEffortServiceCall("unregister-engine-handlers",
                () -> inventoryDatasource.unregisterHandler(engineToRemove),
                () -> alarmDatasource.unregisterHandler(engineToRemove),
                () -> alarmFeedbackDatasource.unregisterHandler(engineToRemove));
    }

    /**
     * Run best-effort cleanup calls against blueprint service-reference
     * proxies on bounded daemon threads. If the backing service is gone the
     * proxy would otherwise block for Aries' 5-minute damping timeout and
     * stall the framework's bundle-stop cascade; the daemon threads cannot keep
     * the JVM alive, so shutdown proceeds after the bound. The calls run in
     * parallel and share one 5-second bound.
     */
    private static void bestEffortServiceCall(String description, Runnable... serviceCalls) {
        final List<Thread> threads = new ArrayList<>();
        for (Runnable serviceCall : serviceCalls) {
            Thread t = new Thread(() -> {
                try {
                    serviceCall.run();
                } catch (Exception e) {
                    LOG.debug("Best-effort service call '{}' failed: {}", description, e.getMessage());
                }
            }, "alec-destroy-" + description);
            t.setDaemon(true);
            t.start();
            threads.add(t);
        }
        final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean completed = true;
        for (Thread t : threads) {
            final long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            try {
                if (remainingMs > 0) {
                    t.join(remainingMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            completed &= !t.isAlive();
        }
        if (!completed) {
            LOG.warn("Best-effort service call '{}' did not complete within 5 seconds "
                    + "(backing service likely already unregistered); abandoning it", description);
        }
    }

    DriverState getState() {
        return state;
    }

    long getTickResolutionMs() {
        return tickResolutionMs;
    }

    com.codahale.metrics.Timer getTickTimer() {
        return ticks;
    }

    @Override
    public Collection<Engine> getEngines() {
        if (DriverState.RUNNING.equals(state)) {
            return Collections.singleton(engine);
        } else {
            return Collections.emptyList();
        }
    }

    @Override
    public EngineRegistry getEngineRegistry() {
        return this;
    }

    public EngineFactory getEngineFactory() {
        return engineFactory;
    }

    public void setEngineFactory(EngineFactory engineFactory) {
        this.engineFactory = engineFactory;
    }

    public MetricRegistry getMetrics() {
        return metrics;
    }
}
