/*******************************************************************************
 * This file is part of OpenNMS(R).
 *
 * Copyright (C) 2026 The OpenNMS Group, Inc.
 * OpenNMS(R) is Copyright (C) 1999-2026 The OpenNMS Group, Inc.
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

package org.opennms.alec.engine.llm;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.equalTo;
import static org.junit.Assert.assertThat;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.opennms.alec.datasource.api.Alarm;
import org.opennms.alec.engine.cluster.AlarmInSpaceTime;
import org.opennms.alec.engine.cluster.CEVertex;
import org.opennms.alec.engine.llm.LlmClusterStatus.Outcome;

import com.codahale.metrics.MetricRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

/**
 * Drives the clustering request against a local HTTP server to cover how each
 * way a request can end is recorded.
 */
public class LlmClusterEngineHttpTest {

    private static final String GROUPED = "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":"
            + "{\"tool_calls\":[{\"function\":{\"name\":\"group_alarms\",\"arguments\":"
            + "\"{\\\"groups\\\":[{\\\"alarm_ids\\\":[\\\"a1\\\",\\\"a2\\\"]}]}\"}}]}}]}";
    private static final String NUMBERED = "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":"
            + "{\"tool_calls\":[{\"function\":{\"name\":\"group_alarms\",\"arguments\":"
            + "\"{\\\"groups\\\":[{\\\"alarm_numbers\\\":[1,2,7]}]}\"}}]}}]}";
    private static final String CUT_OFF = "{\"choices\":[{\"finish_reason\":\"length\",\"message\":"
            + "{\"tool_calls\":[{\"function\":{\"name\":\"group_alarms\",\"arguments\":"
            + "\"{\\\"groups\\\":[{\\\"alarm_ids\\\":[\\\"a1\"}}]}}]}";

    private final ObjectMapper om = new ObjectMapper();
    private final AtomicInteger requests = new AtomicInteger();
    private final CountDownLatch release = new CountDownLatch(1);
    private HttpServer server;
    private LlmClusterEngine engine;
    private volatile int status = 200;
    private volatile String answer = GROUPED;
    private volatile boolean hold = false;
    private volatile String lastRequestBody = "";

    @Before
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            lastRequestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (hold) {
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            try {
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            } catch (IOException e) {
                // the client gave up
            }
            exchange.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
        engine = new LlmClusterEngine(new MetricRegistry(), new InMemoryKVStore(), om, null);
    }

    @After
    public void tearDown() {
        release.countDown();
        engine.onDestroy();
        server.stop(0);
    }

    @Test
    public void successfulAnswerReplacesTheGrouping() throws Exception {
        send();
        awaitOutcome(Outcome.SUCCESS);
        assertThat(engine.getLatestGroups(), equalTo(List.of(Arrays.asList("a1", "a2"))));
        assertThat(engine.getStatus().getConsecutiveFailures(), equalTo(0));
        assertThat(engine.getStatus().isRequestInFlight(), equalTo(false));
    }

    @Test
    public void answerOfAlarmNumbersIsMappedBackToAlarmIds() throws Exception {
        answer = NUMBERED;
        send();
        awaitOutcome(Outcome.SUCCESS);
        // 7 is not an alarm of the two-alarm request and is ignored.
        assertThat(engine.getLatestGroups().size(), equalTo(1));
        assertThat(new java.util.HashSet<>(engine.getLatestGroups().get(0)),
                equalTo(new java.util.HashSet<>(Arrays.asList("a1", "a2"))));
    }

    @Test
    public void alarmNumbersFollowTheOrderTheRequestListsTheAlarmsIn() throws Exception {
        answer = NUMBERED.replace("[1,2,7]", "[4,2]");
        engine.maybeStartClusteringRequest(System.currentTimeMillis() + TimeUnit.HOURS.toMillis(2),
                alarms("key:c", "key:a", "key:d", "key:b", "key:e"), null, config());
        awaitOutcome(Outcome.SUCCESS);

        String userContent = om.readTree(lastRequestBody).path("messages").get(1).path("content").asText();
        Map<Integer, String> idByNumber = new java.util.HashMap<>();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("- \\[#(\\d+)\\] \\[id: ([^\\]]+)\\]").matcher(userContent);
        while (m.find()) {
            idByNumber.put(Integer.valueOf(m.group(1)), m.group(2));
        }
        assertThat(idByNumber.size(), equalTo(5));
        assertThat(engine.getLatestGroups(),
                equalTo(List.of(Arrays.asList(idByNumber.get(4), idByNumber.get(2)))));
    }

    @Test
    public void answerThatCountsFromZeroKeepsTheCurrentGrouping() throws Exception {
        send();
        awaitOutcome(Outcome.SUCCESS);
        answer = NUMBERED.replace("[1,2,7]", "[0,1]");
        send();
        awaitOutcome(Outcome.ERROR);
        assertThat(engine.getLatestGroups(), equalTo(List.of(Arrays.asList("a1", "a2"))));
        assertThat(engine.getStatus().getWarnings().get(0), containsString("alarm numbers start at 1"));
    }

    @Test
    public void cutOffAnswerIsDiscardedAndKeepsTheCurrentGrouping() throws Exception {
        send();
        awaitOutcome(Outcome.SUCCESS);
        answer = CUT_OFF;
        send();
        awaitOutcome(Outcome.TRUNCATED);
        assertThat(engine.getLatestGroups(), equalTo(List.of(Arrays.asList("a1", "a2"))));
        assertThat(engine.getStatus().getConsecutiveFailures(), equalTo(1));
    }

    @Test
    public void httpErrorIsRecordedWithItsStatus() throws Exception {
        status = 429;
        answer = "{\"error\":{\"message\":\"rate limited\"}}";
        send();
        awaitOutcome(Outcome.HTTP_ERROR);
        assertThat(engine.getStatus().getLastError(), equalTo("HTTP 429"));
    }

    @Test
    public void answerThatIsNotAToolCallIsAnError() throws Exception {
        answer = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"hello\"}}]}";
        send();
        awaitOutcome(Outcome.ERROR);
        assertThat(engine.getStatus().getLastError(), containsString("tool_calls"));
        assertThat(engine.getLatestGroups().isEmpty(), equalTo(true));
    }

    @Test
    public void unreachableEndpointIsAnErrorNotATimeout() throws Exception {
        int port = server.getAddress().getPort();
        server.stop(0);
        engine.maybeStartClusteringRequest(System.currentTimeMillis(), alarms(), null,
                new LlmClusterEngine.LlmConfig("key", "http://127.0.0.1:" + port, "model", 0, 0));
        awaitOutcome(Outcome.ERROR);
    }

    @Test
    public void wholeRequestDeadlineEndsASlowAnswerAsATimeout() throws Exception {
        hold = true;
        engine.setRequestDeadlineMs(300);
        send();
        awaitOutcome(Outcome.TIMEOUT);
        assertThat(engine.getStatus().isRequestInFlight(), equalTo(false));
        assertThat(engine.getStatus().getWarnings().get(0), containsString("timed out"));
    }

    @Test
    public void failedRequestIsNotRepeatedUntilTheBackoffHasPassed() throws Exception {
        status = 429;
        engine.setClusterRequestIntervalMs(1_000);
        long t0 = System.currentTimeMillis();
        engine.maybeStartClusteringRequest(t0, alarms(), null, config());
        awaitOutcome(Outcome.HTTP_ERROR);
        assertThat(requests.get(), equalTo(1));

        // Due by the re-cluster interval, but still inside the one minute wait.
        engine.maybeStartClusteringRequest(t0 + 30_000, alarms(), null, config());
        assertThat(engine.getStatus().isRequestInFlight(), equalTo(false));
        assertThat(requests.get(), equalTo(1));

        status = 200;
        engine.maybeStartClusteringRequest(t0 + 70_000, alarms(), null, config());
        awaitOutcome(Outcome.SUCCESS);
        assertThat(requests.get(), equalTo(2));

        // A success clears the wait.
        engine.maybeStartClusteringRequest(t0 + 72_000, alarms(), null, config());
        awaitRequests(3);
    }

    @Test
    public void backoffDoublesUpToFifteenMinutes() {
        assertThat(LlmClusterEngine.failureBackoffMs(1), equalTo(60_000L));
        assertThat(LlmClusterEngine.failureBackoffMs(2), equalTo(120_000L));
        assertThat(LlmClusterEngine.failureBackoffMs(5), equalTo(900_000L));
        assertThat(LlmClusterEngine.failureBackoffMs(500), equalTo(900_000L));
    }

    @Test
    public void onlyOneRequestRunsAtATime() throws Exception {
        hold = true;
        send();
        awaitRequests(1);
        // A second dispatch while the first is on the wire is a no-op.
        engine.maybeStartClusteringRequest(System.currentTimeMillis() + TimeUnit.HOURS.toMillis(2),
                alarms(), null, config());
        assertThat(engine.getStatus().isRequestInFlight(), equalTo(true));
        release.countDown();
        awaitOutcome(Outcome.SUCCESS);
        assertThat(requests.get(), equalTo(1));
    }

    @Test
    public void stoppingTheEngineAbandonsTheRequestWithoutRecordingAFailure() throws Exception {
        hold = true;
        send();
        awaitRequests(1);
        engine.onDestroy();
        long giveUpAt = System.currentTimeMillis() + 5_000;
        while (engine.getStatus().isRequestInFlight()) {
            if (System.currentTimeMillis() > giveUpAt) {
                fail("the in-flight request was not cancelled when the engine stopped");
            }
            Thread.sleep(20);
        }
        assertThat(engine.getStatus().getLastOutcome(), equalTo(Outcome.NONE));
        // A tick that was already running must not dispatch on the stopped engine.
        engine.maybeStartClusteringRequest(System.currentTimeMillis() + TimeUnit.HOURS.toMillis(2),
                alarms(), null, config());
        assertThat(engine.getStatus().isRequestInFlight(), equalTo(false));
    }

    private void send() {
        // Each call is far enough after the last one to be due.
        engine.maybeStartClusteringRequest(
                System.currentTimeMillis() + TimeUnit.HOURS.toMillis(2L * (requests.get() + 1)),
                alarms(), null, config());
    }

    private LlmClusterEngine.LlmConfig config() {
        return new LlmClusterEngine.LlmConfig("key", "http://127.0.0.1:" + server.getAddress().getPort(),
                "model", 0, 0);
    }

    private void awaitOutcome(Outcome expected) throws InterruptedException {
        long giveUpAt = System.currentTimeMillis() + 10_000;
        while (true) {
            LlmClusterStatus s = engine.getStatus();
            if (!s.isRequestInFlight() && s.getLastOutcome() == expected) {
                return;
            }
            if (System.currentTimeMillis() > giveUpAt) {
                fail("expected " + expected + " but was " + s.getLastOutcome()
                        + " (in flight: " + s.isRequestInFlight() + ", error: " + s.getLastError() + ")");
            }
            Thread.sleep(20);
        }
    }

    private void awaitRequests(int count) throws InterruptedException {
        long giveUpAt = System.currentTimeMillis() + 10_000;
        while (requests.get() < count) {
            if (System.currentTimeMillis() > giveUpAt) {
                fail("the request never reached the server");
            }
            Thread.sleep(20);
        }
    }

    private static Map<String, AlarmInSpaceTime> alarms() {
        return alarms("a1", "a2");
    }

    private static Map<String, AlarmInSpaceTime> alarms(String... ids) {
        Map<String, AlarmInSpaceTime> alarms = new LinkedHashMap<>();
        for (String id : ids) {
            CEVertex v = mock(CEVertex.class);
            when(v.getNumericId()).thenReturn(1L);
            when(v.getId()).thenReturn("node-1");
            Alarm a = mock(Alarm.class);
            when(a.getId()).thenReturn(id);
            when(a.getTime()).thenReturn(1_000L);
            when(a.getFirstTime()).thenReturn(1_000L);
            alarms.put(id, new AlarmInSpaceTime(v, a));
        }
        return alarms;
    }
}
