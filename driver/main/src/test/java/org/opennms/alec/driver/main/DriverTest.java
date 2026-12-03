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

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import org.junit.Test;
import org.mockito.InOrder;
import org.opennms.alec.datasource.api.Alarm;
import org.opennms.alec.datasource.api.AlarmDatasource;
import org.opennms.alec.datasource.api.AlarmFeedback;
import org.opennms.alec.datasource.api.AlarmFeedbackDatasource;
import org.opennms.alec.datasource.api.InventoryDatasource;
import org.opennms.alec.datasource.api.InventoryObject;
import org.opennms.alec.datasource.api.Situation;
import org.opennms.alec.datasource.api.SituationDatasource;
import org.opennms.alec.engine.api.Engine;
import org.opennms.alec.engine.api.EngineFactory;
import org.opennms.alec.processor.api.SituationProcessor;
import org.opennms.alec.processor.api.SituationProcessorFactory;
import org.osgi.framework.BundleContext;

import com.codahale.metrics.MetricRegistry;

public class DriverTest {

    @Test
    public void canGenerateTicks() throws InterruptedException, ExecutionException {
        // Mocks
        BundleContext bundleContext = mock(BundleContext.class);
        AlarmDatasource alarmDatasource = mock(AlarmDatasource.class);
        AlarmFeedbackDatasource alarmFeedbackDatasource = mock(AlarmFeedbackDatasource.class);
        InventoryDatasource inventoryDatasource = mock(InventoryDatasource.class);
        SituationDatasource situationDatasource = mock(SituationDatasource.class);
        EngineFactory engineFactory = mock(EngineFactory.class);
        SituationProcessorFactory situationProcessorFactory = mock(SituationProcessorFactory.class);
        when(situationProcessorFactory.getInstance()).thenReturn(mock(SituationProcessor.class));
        TickLoggingEngine tickLoggingEngine = new TickLoggingEngine();
        when(engineFactory.createEngine(any(MetricRegistry.class))).thenReturn(tickLoggingEngine);

        // Create and initialize the driver
        Driver driver = new Driver(bundleContext, alarmDatasource, alarmFeedbackDatasource, inventoryDatasource,
                situationDatasource, engineFactory, situationProcessorFactory);
        driver.initAsync().get();

        // Tick tock
        int numExpectedTicks = 10;
        long tickResolutionMs = tickLoggingEngine.getTickResolutionMs();
        Thread.sleep(tickResolutionMs * numExpectedTicks);
        assertThat(tickLoggingEngine.getTicks(), hasSize(greaterThanOrEqualTo(numExpectedTicks)));

        // Clean-up
        driver.destroy();

        // The destroyed engine gets no more callbacks from the datasources
        verify(alarmDatasource).unregisterHandler(tickLoggingEngine);
        verify(alarmFeedbackDatasource).unregisterHandler(tickLoggingEngine);
        verify(inventoryDatasource).unregisterHandler(tickLoggingEngine);
    }

    /**
     * A re-initialization that starts during a slow engine initialization must not break the driver.
     * The engine initialization ignores the interrupt from destroy(), as a large DBSCAN graph does.
     */
    @Test(timeout = 30000)
    public void canReinitializeWhileEngineInitIsInProgress()
            throws InterruptedException, ExecutionException, TimeoutException {
        BlockingInitEngine slowEngine = new BlockingInitEngine();
        TickLoggingEngine nextEngine = new TickLoggingEngine();
        EngineFactory engineFactory = mock(EngineFactory.class);
        when(engineFactory.createEngine(any(MetricRegistry.class))).thenReturn(slowEngine, nextEngine);
        SituationProcessorFactory situationProcessorFactory = mock(SituationProcessorFactory.class);
        when(situationProcessorFactory.getInstance()).thenReturn(mock(SituationProcessor.class));
        AlarmDatasource alarmDatasource = mock(AlarmDatasource.class);
        AlarmFeedbackDatasource alarmFeedbackDatasource = mock(AlarmFeedbackDatasource.class);
        InventoryDatasource inventoryDatasource = mock(InventoryDatasource.class);
        Driver driver = new Driver(mock(BundleContext.class), alarmDatasource, alarmFeedbackDatasource,
                inventoryDatasource, mock(SituationDatasource.class), engineFactory, situationProcessorFactory);

        try {
            // Start the first initialization and wait until the engine initialization is in progress
            CompletableFuture<Void> firstInit = driver.initAsync();
            assertThat(slowEngine.initStarted.await(10, TimeUnit.SECONDS), is(true));

            // Re-initialize the driver as the REST service does
            CompletableFuture<CompletableFuture<Void>> restart = CompletableFuture.supplyAsync(() -> {
                driver.destroy();
                return driver.initAsync();
            });
            waitUntil(() -> driver.getState() == DriverState.DESTROYING);

            // Let the first engine initialization complete while destroy() waits for it
            slowEngine.initCanComplete.countDown();
            restart.get(10, TimeUnit.SECONDS).get(10, TimeUnit.SECONDS);

            // The first initialization stopped without an error, and only the new engine gets ticks
            assertThat(firstInit.isCancelled(), is(true));
            assertThat(driver.getState(), equalTo(DriverState.RUNNING));
            waitUntil(() -> nextEngine.getTicks().size() >= 2);
            assertThat(slowEngine.getTicks(), empty());
            // The replaced engine gets no more callbacks from the datasources
            verify(alarmDatasource, atLeastOnce()).unregisterHandler(slowEngine);
            verify(alarmFeedbackDatasource, atLeastOnce()).unregisterHandler(slowEngine);
            verify(inventoryDatasource, atLeastOnce()).unregisterHandler(slowEngine);
        } finally {
            // Release the engine and stop the driver on a test failure also, so no thread stays alive
            slowEngine.initCanComplete.countDown();
            driver.destroy();
        }
    }

    /**
     * A failure after the engine registration must not leave a blocked engine in the datasources.
     */
    @Test(timeout = 30000)
    public void removesEngineWhenInitializationFailsAfterRegistration() throws InterruptedException {
        AlarmDatasource alarmDatasource = mock(AlarmDatasource.class);
        AlarmFeedbackDatasource alarmFeedbackDatasource = mock(AlarmFeedbackDatasource.class);
        InventoryDatasource inventoryDatasource = mock(InventoryDatasource.class);
        when(alarmDatasource.getAlarmsAndRegisterHandler(any())).thenThrow(new IllegalStateException("no alarms"));
        Engine engine = mock(Engine.class);
        EngineFactory engineFactory = mock(EngineFactory.class);
        when(engineFactory.createEngine(any(MetricRegistry.class))).thenReturn(engine);
        SituationProcessorFactory situationProcessorFactory = mock(SituationProcessorFactory.class);
        when(situationProcessorFactory.getInstance()).thenReturn(mock(SituationProcessor.class));
        Driver driver = new Driver(mock(BundleContext.class), alarmDatasource, alarmFeedbackDatasource,
                inventoryDatasource, mock(SituationDatasource.class), engineFactory, situationProcessorFactory);

        try {
            driver.initAsync().get(10, TimeUnit.SECONDS);
            fail("The initialization must fail.");
        } catch (ExecutionException | TimeoutException e) {
            assertThat(e.getCause(), instanceOf(IllegalStateException.class));
        }

        // The engine releases its callbacks, then the driver removes it from the datasources
        InOrder inOrder = inOrder(engine, alarmDatasource);
        inOrder.verify(engine).init(anyList(), anyList(), anyList(), anyList());
        inOrder.verify(alarmDatasource).unregisterHandler(engine);
        verify(alarmFeedbackDatasource).unregisterHandler(engine);
        verify(inventoryDatasource).unregisterHandler(engine);

        driver.destroy();
    }

    /**
     * A situation datasource that does not answer must not block initAsync() or destroy().
     */
    @Test(timeout = 30000)
    public void canDestroyWhileSituationDatasourceDoesNotAnswer() throws InterruptedException {
        CountDownLatch registrationStarted = new CountDownLatch(1);
        CountDownLatch releaseDatasource = new CountDownLatch(1);
        SituationDatasource situationDatasource = mock(SituationDatasource.class);
        doAnswer(invocation -> {
            registrationStarted.countDown();
            try {
                releaseDatasource.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return null;
        }).when(situationDatasource).registerHandler(any());
        Engine engine = mock(Engine.class);
        EngineFactory engineFactory = mock(EngineFactory.class);
        when(engineFactory.createEngine(any(MetricRegistry.class))).thenReturn(engine);
        SituationProcessorFactory situationProcessorFactory = mock(SituationProcessorFactory.class);
        when(situationProcessorFactory.getInstance()).thenReturn(mock(SituationProcessor.class));
        Driver driver = new Driver(mock(BundleContext.class), mock(AlarmDatasource.class),
                mock(AlarmFeedbackDatasource.class), mock(InventoryDatasource.class), situationDatasource,
                engineFactory, situationProcessorFactory);

        try {
            // The initialization waits for the datasource and does not fail
            CompletableFuture<Void> init = driver.initAsync();
            assertThat(registrationStarted.await(10, TimeUnit.SECONDS), is(true));
            assertThat(init.isDone(), is(false));

            // destroy() stops the initialization that waits
            driver.destroy();
            assertThat(init.isCompletedExceptionally(), is(true));
            assertThat(driver.getState(), equalTo(DriverState.DESTROYED));
            verify(engine).destroy();
            verify(engine, never()).init(anyList(), anyList(), anyList(), anyList());
        } finally {
            releaseDatasource.countDown();
        }
    }

    /**
     * A failed registration of the confirming handler must fail the initialization.
     */
    @Test(timeout = 30000)
    public void failsInitializationWhenConfirmingHandlerRegistrationFails() throws InterruptedException {
        SituationDatasource situationDatasource = mock(SituationDatasource.class);
        doThrow(new IllegalStateException("no service")).when(situationDatasource).registerHandler(any());
        Engine engine = mock(Engine.class);
        EngineFactory engineFactory = mock(EngineFactory.class);
        when(engineFactory.createEngine(any(MetricRegistry.class))).thenReturn(engine);
        SituationProcessorFactory situationProcessorFactory = mock(SituationProcessorFactory.class);
        when(situationProcessorFactory.getInstance()).thenReturn(mock(SituationProcessor.class));
        Driver driver = new Driver(mock(BundleContext.class), mock(AlarmDatasource.class),
                mock(AlarmFeedbackDatasource.class), mock(InventoryDatasource.class), situationDatasource,
                engineFactory, situationProcessorFactory);

        CompletableFuture<Void> init = driver.initAsync();

        waitUntil(init::isDone);
        assertThat(init.isCompletedExceptionally(), is(true));
        assertThat(driver.getEngines(), empty());
        verify(engine, never()).init(anyList(), anyList(), anyList(), anyList());
        driver.destroy();
        verify(engine).destroy();
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        final long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10);
        while (!condition.getAsBoolean()) {
            assertThat("Condition was not true in 10 seconds.", System.currentTimeMillis() < deadline, is(true));
            Thread.sleep(20);
        }
    }

    private static class BlockingInitEngine extends TickLoggingEngine {
        private final CountDownLatch initStarted = new CountDownLatch(1);
        private final CountDownLatch initCanComplete = new CountDownLatch(1);

        @Override
        public void init(List<Alarm> alarms, List<AlarmFeedback> alarmFeedback, List<Situation> situations,
                         List<InventoryObject> inventory) {
            initStarted.countDown();
            // Ignore interrupts until the test releases the latch
            boolean released = false;
            while (!released) {
                try {
                    released = initCanComplete.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    // continue to wait
                }
            }
        }
    }
}
