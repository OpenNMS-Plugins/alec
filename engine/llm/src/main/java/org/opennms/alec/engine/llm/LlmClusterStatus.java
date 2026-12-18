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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Point-in-time view of the LLM clustering engine's requests: whether one is
 * running, how the last one ended, and whether clustering is keeping up with
 * the active alarms. {@link #getWarnings()} turns it into operator guidance.
 */
public final class LlmClusterStatus {

    public enum Outcome { NONE, SUCCESS, TIMEOUT, TRUNCATED, HTTP_ERROR, ERROR }

    /** A request that used at least this share of the timeout is reported as close to it. */
    static final double NEAR_TIMEOUT_RATIO = 0.8;

    private final boolean requestInFlight;
    private final long lastRequestStartedAt;
    private final long lastRequestDurationMs;
    private final Outcome lastOutcome;
    private final String lastError;
    private final long lastSuccessAt;
    private final int consecutiveFailures;
    private final int activeAlarms;
    private final int alarmsInLastRequest;
    private final int alarmsOmitted;
    private final int requestTimeoutSeconds;
    private final int maxAlarmsPerRequest;
    private final int maxOutputTokens;
    private final long clusterFrequencyMs;
    private final long retryWaitMs;

    @SuppressWarnings("java:S107")
    LlmClusterStatus(boolean requestInFlight, long lastRequestStartedAt, long lastRequestDurationMs,
                     Outcome lastOutcome, String lastError, long lastSuccessAt, int consecutiveFailures,
                     int activeAlarms, int alarmsInLastRequest, int alarmsOmitted,
                     int requestTimeoutSeconds, int maxAlarmsPerRequest, int maxOutputTokens,
                     long clusterFrequencyMs, long retryWaitMs) {
        this.requestInFlight = requestInFlight;
        this.lastRequestStartedAt = lastRequestStartedAt;
        this.lastRequestDurationMs = lastRequestDurationMs;
        this.lastOutcome = lastOutcome;
        this.lastError = lastError;
        this.lastSuccessAt = lastSuccessAt;
        this.consecutiveFailures = consecutiveFailures;
        this.activeAlarms = activeAlarms;
        this.alarmsInLastRequest = alarmsInLastRequest;
        this.alarmsOmitted = alarmsOmitted;
        this.requestTimeoutSeconds = requestTimeoutSeconds;
        this.maxAlarmsPerRequest = maxAlarmsPerRequest;
        this.maxOutputTokens = maxOutputTokens;
        this.clusterFrequencyMs = clusterFrequencyMs;
        this.retryWaitMs = Math.max(0, retryWaitMs);
    }

    public boolean isRequestInFlight() {
        return requestInFlight;
    }

    /** Epoch millis the most recent request was sent, 0 when none has been sent. */
    public long getLastRequestStartedAt() {
        return lastRequestStartedAt;
    }

    /** How long the most recent finished request took, 0 when none has finished. */
    public long getLastRequestDurationMs() {
        return lastRequestDurationMs;
    }

    public Outcome getLastOutcome() {
        return lastOutcome;
    }

    public String getLastError() {
        return lastError;
    }

    /** Epoch millis of the most recent successful request, 0 when none has succeeded. */
    public long getLastSuccessAt() {
        return lastSuccessAt;
    }

    public int getConsecutiveFailures() {
        return consecutiveFailures;
    }

    public int getActiveAlarms() {
        return activeAlarms;
    }

    public int getAlarmsInLastRequest() {
        return alarmsInLastRequest;
    }

    /** Active alarms the most recent request left out because of the per-request cap. */
    public int getAlarmsOmitted() {
        return alarmsOmitted;
    }

    public int getRequestTimeoutSeconds() {
        return requestTimeoutSeconds;
    }

    public int getMaxAlarmsPerRequest() {
        return maxAlarmsPerRequest;
    }

    /** The output token limit sent with each request, 0 when none is sent. */
    public int getMaxOutputTokens() {
        return maxOutputTokens;
    }

    public long getClusterFrequencyMs() {
        return clusterFrequencyMs;
    }

    /** How long the engine waits after the last failed request before the next one, 0 when it does not wait. */
    public long getRetryWaitMs() {
        return retryWaitMs;
    }

    /** Epoch millis before which no new request is sent because the last one failed, 0 when there is no wait. */
    public long getNextRequestNotBefore() {
        return retryWaitMs == 0 ? 0 : lastRequestStartedAt + lastRequestDurationMs + retryWaitMs;
    }

    /**
     * @return what an operator should know and do about the current state;
     *         empty when clustering is keeping up
     */
    public List<String> getWarnings() {
        List<String> warnings = new ArrayList<>();
        String streak = consecutiveFailures > 1 ? " (" + consecutiveFailures + " in a row)" : "";
        if (lastOutcome == Outcome.TIMEOUT) {
            warnings.add(String.format("The last clustering request timed out after %d seconds%s, so no "
                    + "new grouping was applied. Raise the timeout or lower the maximum alarms.",
                    requestTimeoutSeconds, streak));
        } else if (lastOutcome == Outcome.TRUNCATED) {
            warnings.add(maxOutputTokens > 0
                    ? String.format("The last clustering answer was cut off at the maximum output tokens "
                            + "(%d)%s, so no new grouping was applied. Raise the maximum output tokens "
                            + "(0 for no limit) or lower the maximum alarms.", maxOutputTokens, streak)
                    : String.format("The last clustering answer was cut off at the model's own output "
                            + "limit%s, so no new grouping was applied. Lower the maximum alarms.", streak));
        } else if (lastOutcome == Outcome.HTTP_ERROR || lastOutcome == Outcome.ERROR) {
            warnings.add(String.format("The last clustering request failed%s: %s.", streak,
                    lastError == null || lastError.isEmpty() ? "unknown error" : lastError));
        } else if (lastOutcome == Outcome.SUCCESS) {
            long timeoutMs = requestTimeoutSeconds * 1000L;
            if (lastRequestDurationMs >= timeoutMs * NEAR_TIMEOUT_RATIO) {
                warnings.add(String.format("The last clustering request took %d seconds, close to the "
                        + "%d second timeout. Raise the timeout or lower the maximum alarms before "
                        + "requests start to fail.", lastRequestDurationMs / 1000, requestTimeoutSeconds));
            }
            if (lastRequestDurationMs > clusterFrequencyMs) {
                warnings.add(String.format("The last clustering request took %d seconds, longer than "
                        + "the %d second re-cluster interval, so clustering runs less often than "
                        + "configured.", lastRequestDurationMs / 1000, clusterFrequencyMs / 1000));
            }
        }
        if (retryWaitMs > 0 && lastOutcome != Outcome.SUCCESS && !warnings.isEmpty()) {
            long minutes = Math.max(1, Math.round(retryWaitMs / 60_000.0));
            warnings.set(0, warnings.get(0) + String.format(
                    " ALEC waits %d minute%s before the next request.", minutes, minutes == 1 ? "" : "s"));
        }
        if (alarmsOmitted > 0) {
            warnings.add(String.format("%d of %d active alarms were left out of the last clustering "
                    + "request because of the maximum alarms limit (%d). Only the most recent alarms "
                    + "are clustered.", alarmsOmitted, alarmsOmitted + alarmsInLastRequest,
                    maxAlarmsPerRequest));
        }
        return Collections.unmodifiableList(warnings);
    }
}
