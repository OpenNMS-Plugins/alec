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

import org.opennms.alec.engine.api.EngineFactory;
import org.opennms.integration.api.v1.distributed.KeyValueStore;

import com.codahale.metrics.MetricRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;

public class LlmEngineFactory implements EngineFactory {

    // 1-hour default; overridden by EngineRestImpl when user saves config.
    public static final long DEFAULT_CLUSTER_FREQUENCY_MS = 3_600_000L;
    /** 30 seconds to one day. */
    public static final long MIN_CLUSTER_FREQUENCY_MS = 30_000L;
    public static final long MAX_CLUSTER_FREQUENCY_MS = 86_400_000L;

    public static boolean isValidClusterFrequencyMs(long ms) {
        return ms >= MIN_CLUSTER_FREQUENCY_MS && ms <= MAX_CLUSTER_FREQUENCY_MS;
    }

    private final KeyValueStore<String> kvStore;
    private final ObjectMapper objectMapper;

    // The clustering response is not streamed, so this bounds the whole request:
    // prompt processing plus generation. Self-hosted models routinely need more
    // than the 30 seconds this used to be fixed at.
    public static final int DEFAULT_REQUEST_TIMEOUT_SECONDS = 120;
    public static final int MIN_REQUEST_TIMEOUT_SECONDS = 10;
    public static final int MAX_REQUEST_TIMEOUT_SECONDS = 900;
    public static final int DEFAULT_MAX_ALARMS_PER_REQUEST = 200;
    public static final int MIN_MAX_ALARMS_PER_REQUEST = 10;
    public static final int MAX_MAX_ALARMS_PER_REQUEST = 1000;
    /** No {@code max_tokens} is sent: the model's own output limit applies. */
    public static final int NO_MAX_OUTPUT_TOKENS = 0;
    public static final int DEFAULT_MAX_OUTPUT_TOKENS = NO_MAX_OUTPUT_TOKENS;
    public static final int MIN_MAX_OUTPUT_TOKENS = 256;
    public static final int MAX_MAX_OUTPUT_TOKENS = 200_000;

    private long clusterFrequencyMs = DEFAULT_CLUSTER_FREQUENCY_MS;
    private String clusterPrompt = "";
    private int requestTimeoutSeconds = DEFAULT_REQUEST_TIMEOUT_SECONDS;
    private int maxAlarmsPerRequest = DEFAULT_MAX_ALARMS_PER_REQUEST;
    private int maxOutputTokens = DEFAULT_MAX_OUTPUT_TOKENS;
    // The engine most recently handed to the driver, kept so its request status
    // can be reported.
    private volatile LlmClusterEngine lastEngine;

    public LlmEngineFactory(KeyValueStore<String> kvStore, ObjectMapper objectMapper) {
        this.kvStore = kvStore;
        this.objectMapper = objectMapper;
    }

    @Override
    public String getName() {
        return "llm";
    }

    @Override
    public String getNameConf() {
        return "llm[freq=" + clusterFrequencyMs + "ms, timeout=" + requestTimeoutSeconds
                + "s, maxAlarms=" + maxAlarmsPerRequest + ", maxOutputTokens="
                + (maxOutputTokens == NO_MAX_OUTPUT_TOKENS ? "none" : String.valueOf(maxOutputTokens)) + "]";
    }

    @Override
    public LlmClusterEngine createEngine(MetricRegistry metrics) {
        LlmClusterEngine engine = new LlmClusterEngine(metrics, kvStore, objectMapper, clusterPrompt,
                requestTimeoutSeconds, maxAlarmsPerRequest, maxOutputTokens);
        // Decouple the (possibly hour-long) LLM query cadence from the reconcile
        // cadence. The configured frequency throttles how often a NEW grouping is
        // requested; the engine still ticks at the faster reconcile interval so a
        // returned grouping is applied to situations — and GC/feedback processed —
        // promptly instead of lagging a full query period.
        engine.setClusterRequestIntervalMs(clusterFrequencyMs);
        engine.setTickResolutionMs(Math.min(clusterFrequencyMs, LlmClusterEngine.RECONCILE_INTERVAL_MS));
        lastEngine = engine;
        // Do not keep a stopped engine (and its alarm graph) reachable.
        engine.setOnDestroyed(() -> {
            if (lastEngine == engine) {
                lastEngine = null;
            }
        });
        return engine;
    }

    @Override
    public EngineFactory getEngineFactory() {
        return this;
    }

    @Override
    public String getParameters() {
        return String.format("engine: %s, clusterFrequencyMs: %d, requestTimeoutSeconds: %d, "
                + "maxAlarmsPerRequest: %d, maxOutputTokens: %d", getName(), clusterFrequencyMs,
                requestTimeoutSeconds, maxAlarmsPerRequest, maxOutputTokens);
    }

    public long getClusterFrequencyMs() {
        return clusterFrequencyMs;
    }

    public void setClusterFrequencyMs(long clusterFrequencyMs) {
        this.clusterFrequencyMs = clusterFrequencyMs;
    }

    public String getClusterPrompt() {
        return clusterPrompt;
    }

    public void setClusterPrompt(String clusterPrompt) {
        this.clusterPrompt = clusterPrompt == null ? "" : clusterPrompt;
    }

    public int getRequestTimeoutSeconds() {
        return requestTimeoutSeconds;
    }

    public void setRequestTimeoutSeconds(int requestTimeoutSeconds) {
        this.requestTimeoutSeconds = clampRequestTimeoutSeconds(requestTimeoutSeconds);
    }

    public int getMaxAlarmsPerRequest() {
        return maxAlarmsPerRequest;
    }

    public void setMaxAlarmsPerRequest(int maxAlarmsPerRequest) {
        this.maxAlarmsPerRequest = clampMaxAlarmsPerRequest(maxAlarmsPerRequest);
    }

    /** @return the output token limit sent as {@code max_tokens}, 0 when none is sent */
    public int getMaxOutputTokens() {
        return maxOutputTokens;
    }

    public void setMaxOutputTokens(int maxOutputTokens) {
        this.maxOutputTokens = clampMaxOutputTokens(maxOutputTokens);
    }

    /**
     * @return the request status of the most recently created engine, or null
     *         when none has been created
     */
    // Visible for testing.
    LlmClusterEngine lastEngine() {
        return lastEngine;
    }

    public LlmClusterStatus getStatus() {
        LlmClusterEngine engine = lastEngine;
        if (engine != null && engine.isDestroyed()) {
            // The destroy callback releases the reference; writing it here
            // could drop an engine created since the read above.
            return null;
        }
        return engine == null ? null : engine.getStatus();
    }

    public static boolean isValidRequestTimeoutSeconds(int seconds) {
        return seconds >= MIN_REQUEST_TIMEOUT_SECONDS && seconds <= MAX_REQUEST_TIMEOUT_SECONDS;
    }

    public static boolean isValidMaxAlarmsPerRequest(int alarms) {
        return alarms >= MIN_MAX_ALARMS_PER_REQUEST && alarms <= MAX_MAX_ALARMS_PER_REQUEST;
    }

    /** Valid values are 0 (no limit) or a limit within the supported range. */
    public static boolean isValidMaxOutputTokens(int tokens) {
        return tokens == NO_MAX_OUTPUT_TOKENS
                || (tokens >= MIN_MAX_OUTPUT_TOKENS && tokens <= MAX_MAX_OUTPUT_TOKENS);
    }

    static int clampMaxOutputTokens(int tokens) {
        if (tokens <= NO_MAX_OUTPUT_TOKENS) {
            return NO_MAX_OUTPUT_TOKENS;
        }
        return Math.max(MIN_MAX_OUTPUT_TOKENS, Math.min(MAX_MAX_OUTPUT_TOKENS, tokens));
    }

    static int clampRequestTimeoutSeconds(int seconds) {
        return Math.max(MIN_REQUEST_TIMEOUT_SECONDS, Math.min(MAX_REQUEST_TIMEOUT_SECONDS, seconds));
    }

    static int clampMaxAlarmsPerRequest(int alarms) {
        return Math.max(MIN_MAX_ALARMS_PER_REQUEST, Math.min(MAX_MAX_ALARMS_PER_REQUEST, alarms));
    }
}
