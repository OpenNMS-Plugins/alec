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

package org.opennms.alec.llm;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.equalTo;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.opennms.alec.datasource.api.Alarm;
import org.opennms.alec.datasource.api.Severity;
import org.opennms.alec.datasource.api.Situation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

/**
 * Drives a root cause analysis request against a local HTTP server to cover
 * the request limits: the output token limit and the whole-request timeout.
 */
public class LlmSuggestionServiceHttpTest {

    private static final String ANSWER = "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":"
            + "{\"tool_calls\":[{\"function\":{\"name\":\"report_suggestions\",\"arguments\":"
            + "\"{\\\"rootCauses\\\":[\\\"link down\\\"],\\\"resolutions\\\":[\\\"replace optic\\\"]}\"}}]}}]}";
    private static final String CUT_OFF = "{\"choices\":[{\"finish_reason\":\"length\",\"message\":"
            + "{\"content\":\"thinking\"}}]}";

    private final ObjectMapper om = new ObjectMapper();
    private final CountDownLatch release = new CountDownLatch(1);
    private HttpServer server;
    private LlmSuggestionServiceImpl service;
    private volatile String answer = ANSWER;
    private volatile boolean hold = false;
    private volatile String lastRequestBody;

    @Before
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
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
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (IOException e) {
                // the client gave up
            }
            exchange.close();
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        service = new LlmSuggestionServiceImpl();
    }

    @After
    public void tearDown() {
        release.countDown();
        service.shutdown();
        server.stop(0);
    }

    @Test
    public void noOutputTokenLimitIsSentByDefault() throws Exception {
        Suggestions suggestions = request(120, 0);
        assertThat(suggestions.getRootCauses(), equalTo(Collections.singletonList("link down")));
        assertThat(om.readTree(lastRequestBody).has("max_tokens"), equalTo(false));
    }

    @Test
    public void configuredOutputTokenLimitIsSent() throws Exception {
        request(120, 8192);
        JsonNode body = om.readTree(lastRequestBody);
        assertThat(body.get("max_tokens").asInt(), equalTo(8192));
    }

    @Test
    public void answerCutOffAtTheTokenLimitNamesTheSetting() throws Exception {
        answer = CUT_OFF;
        assertThat(failure(120, 4096), containsString("cut off at the maximum output tokens (4096)"));
        assertThat(failure(120, 0), containsString("model's own output limit"));
    }

    @Test
    public void cutOffAnswerCarriesTheTokensItWasBilled() throws Exception {
        answer = CUT_OFF.replace("}]}", "}],\"usage\":{\"prompt_tokens\":1200,\"completion_tokens\":4096}}");
        try {
            request(120, 4096);
            fail("expected a failure");
        } catch (ExecutionException e) {
            Suggestions.TokenUsage usage = ((LlmApiException) e.getCause()).getUsage();
            assertThat(usage.getInputTokens(), equalTo(1200L));
            assertThat(usage.getOutputTokens(), equalTo(4096L));
        }
    }

    @Test
    public void slowAnswerFailsAtTheRequestTimeoutAndNamesTheSetting() throws Exception {
        hold = true;
        service.requestDeadlineOverrideMs = 300;
        String reason = failure(120, 0);
        assertThat(reason, containsString("did not answer within 120 seconds"));
        assertThat(reason, containsString("LLM Root Cause Analysis"));
    }

    @Test
    public void unreachableEndpointIsANetworkErrorNotATimeout() throws Exception {
        int port = server.getAddress().getPort();
        server.stop(0);
        try {
            service.requestSuggestions(situation(), "key", "http://127.0.0.1:" + port, "model", null, 120, 0)
                    .get(10, TimeUnit.SECONDS);
            fail("expected a failure");
        } catch (ExecutionException e) {
            assertThat(e.getCause().getMessage(), equalTo("Network error calling LLM"));
        }
    }

    @Test
    public void completeToolCallAtTheTokenLimitIsStillUsed() throws Exception {
        answer = ANSWER.replace("\"finish_reason\":\"tool_calls\"", "\"finish_reason\":\"length\"");
        assertThat(request(120, 4096).getRootCauses(), equalTo(java.util.List.of("link down")));
    }

    @Test
    public void nonJsonAnswerIsNotReportedAsANetworkError() throws Exception {
        answer = "<html>502 Bad Gateway</html>";
        assertThat(failure(120, 0), equalTo("The LLM's answer was not valid JSON"));
    }

    @Test
    public void validationSucceedsAgainstAToolCallingModel() {
        ValidationResult result = service.validate("key", url(), "model", 30);
        assertThat(result.getMessage(), result.isOk(), equalTo(true));
    }

    @Test
    public void slowValidationFailsAtItsTimeoutAndNamesTheSetting() {
        hold = true;
        service.requestDeadlineOverrideMs = 300;
        ValidationResult result = service.validate("key", url(), "model", 45);
        assertThat(result.isOk(), equalTo(false));
        assertThat(result.getMessage(), containsString("did not answer within 45 seconds"));
        assertThat(result.getMessage(), containsString("LLM Setup"));
    }

    @Test
    public void validationOfAnUnreachableEndpointIsNotATimeout() {
        int port = server.getAddress().getPort();
        server.stop(0);
        ValidationResult result = service.validate("key", "http://127.0.0.1:" + port, "model", 30);
        assertThat(result.isOk(), equalTo(false));
        assertThat(result.getMessage(), containsString("Could not reach"));
    }

    private Suggestions request(int timeoutSeconds, int maxOutputTokens) throws Exception {
        return service.requestSuggestions(situation(), "key", url(), "model", null,
                timeoutSeconds, maxOutputTokens).get(10, TimeUnit.SECONDS);
    }

    private String failure(int timeoutSeconds, int maxOutputTokens) throws Exception {
        try {
            request(timeoutSeconds, maxOutputTokens);
            fail("expected a failure");
            return null;
        } catch (ExecutionException e) {
            return e.getCause().getMessage();
        }
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static Situation situation() {
        Alarm a = mock(Alarm.class);
        when(a.getId()).thenReturn("alarm-1");
        when(a.getTime()).thenReturn(1716000000000L);
        when(a.getSeverity()).thenReturn(Severity.MAJOR);
        when(a.getInventoryObjectType()).thenReturn("SnmpInterface");
        when(a.getInventoryObjectId()).thenReturn("Gi1/0/24");
        when(a.getSummary()).thenReturn("link down");
        Situation s = mock(Situation.class);
        when(s.getId()).thenReturn("situation-1");
        when(s.getSeverity()).thenReturn(Severity.MAJOR);
        when(s.getAlarms()).thenReturn(new java.util.HashSet<>(Arrays.asList(a)));
        return s;
    }
}
