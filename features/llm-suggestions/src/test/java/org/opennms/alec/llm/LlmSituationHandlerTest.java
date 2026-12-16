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
import static org.hamcrest.CoreMatchers.is;
import static org.junit.Assert.assertThat;
import static org.junit.Assert.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.junit.Before;
import org.junit.Test;
import org.opennms.alec.datasource.api.Situation;

import com.fasterxml.jackson.databind.ObjectMapper;

public class LlmSituationHandlerTest {

    private InMemoryKVStore kv;
    private LlmConfigReader configReader;
    private SuggestionStore store;
    private UsageStore usageStore;
    private LlmSuggestionService service;
    private LlmSituationHandler handler;
    private long mockNow;

    @Before
    public void setUp() {
        kv = new InMemoryKVStore();
        ObjectMapper om = new ObjectMapper();
        configReader = new LlmConfigReader(kv, om);
        store = new SuggestionStore(kv, om);
        usageStore = new UsageStore(kv, om);
        service = mock(LlmSuggestionService.class);
        mockNow = 1_000L;
        handler = new LlmSituationHandler(configReader, service, store, usageStore, () -> mockNow);
    }

    // --- guardrails ---

    @Test
    public void nullSituationIsANoOp() {
        handler.onSituation(null);
        verify(service, never()).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());
    }

    @Test
    public void storageKeyIsTheUuidNotTheLongId() {
        // Engine emits an in-memory ImmutableSituation BEFORE OpenNMS persists
        // it; at that point getLongId() returns 0. Keying off getLongId would
        // collapse every just-emitted situation to "0", and subsequent
        // emissions would short-circuit on "already pending/ready for 0".
        // The UUID-shaped reduction key (getId) is stable from the moment the
        // situation is created.
        writeConfig(true, "sk-ant-key");
        when(service.requestSuggestions(any(), eq("sk-ant-key"), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(new CompletableFuture<>());

        Situation s = mock(Situation.class);
        when(s.getLongId()).thenReturn(0L);          // unpersisted at emit time
        when(s.getId()).thenReturn("uei.opennms.org/alarms/situation:some-uuid");

        handler.onSituation(s);

        assertThat("stored under the UUID, not the long id",
                store.get("uei.opennms.org/alarms/situation:some-uuid").isPresent(),
                is(true));
        assertThat("long-id key is NOT used (would be 0 at emit time)",
                store.get("0").isPresent(), is(false));
    }

    @Test
    public void skipsWhenNoConfigPersisted() {
        handler.onSituation(stubSituation(1L));
        verify(service, never()).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());
        assertThat(store.get(stubKey(1L)).isPresent(), is(false));
    }

    @Test
    public void skipsWhenConfigDisabledEvenWithApiKey() {
        writeConfig(false, "sk-ant-key");
        handler.onSituation(stubSituation(1L));
        verify(service, never()).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());
        // Disabled = clean off-switch. We don't even leave a 'pending' breadcrumb.
        assertFalse(store.get(stubKey(1L)).isPresent());
    }

    @Test
    public void skipsWhenConfigEnabledButApiKeyMissing() {
        writeConfig(true, "");
        handler.onSituation(stubSituation(1L));
        verify(service, never()).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());
    }

    // --- existing-record gates ---

    @Test
    public void skipsWhenExistingRecordIsPending() {
        writeConfig(true, "sk-ant-key");
        store.putPending(stubKey(1L), 500L, LlmConfigReader.DEFAULT_MODEL);
        handler.onSituation(stubSituation(1L));
        verify(service, never()).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());
    }

    @Test
    public void refiresWhenPendingRecordIsStale() {
        // A crash/restart between putPending and completion leaves a pending
        // record no in-flight call will ever resolve. Once it is older than
        // PENDING_STALE_MS it must stop blocking auto-evaluation.
        writeConfig(true, "sk-ant-key");
        store.putPending(stubKey(1L), 500L, LlmConfigReader.DEFAULT_MODEL);
        mockNow = 500L + LlmSituationHandler.PENDING_STALE_MS + 1;
        when(service.requestSuggestions(any(), eq("sk-ant-key"), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(new CompletableFuture<>()); // new call in flight

        handler.onSituation(stubSituation(1L));

        verify(service).requestSuggestions(any(), eq("sk-ant-key"), any(), any(), any(), anyInt(), anyInt());
        // A fresh pending record replaces the stale one.
        SuggestionRecord r = store.get(stubKey(1L)).orElseThrow();
        assertThat(r.getStatus(), equalTo(SuggestionRecord.STATUS_PENDING));
        assertThat(r.getRequestedAt(), equalTo(mockNow));
    }

    @Test
    public void pendingRecordJustUnderStaleThresholdStillBlocks() {
        writeConfig(true, "sk-ant-key");
        store.putPending(stubKey(1L), 500L, LlmConfigReader.DEFAULT_MODEL);
        mockNow = 500L + LlmSituationHandler.PENDING_STALE_MS; // age == threshold: not yet stale
        handler.onSituation(stubSituation(1L));
        verify(service, never()).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());
    }

    @Test
    public void queuedCallIsNotStaleUntilTwiceTheRequestTimeoutHasPassed() {
        kv.put(LlmConfigReader.CONFIG_KEY, "{\"enabled\":true,\"autoEvaluate\":true,"
                + "\"apiKey\":\"sk-ant-key\",\"rcaRequestTimeoutSeconds\":900}", LlmConfigReader.CONFIG_CONTEXT);
        store.putPending(stubKey(1L), 500L, LlmConfigReader.DEFAULT_MODEL);
        when(service.requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(new CompletableFuture<>());

        // Queued for one timeout, then running for most of another.
        mockNow = 500L + 1_800_000L;
        handler.onSituation(stubSituation(1L));
        verify(service, never()).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());

        mockNow = 500L + 1_860_001L;
        handler.onSituation(stubSituation(1L));
        verify(service).requestSuggestions(any(), any(), any(), any(), any(), eq(900), anyInt());
    }

    @Test
    public void failedAnalysisIsRetriedAfterABackoffAndOnlyThreeTimes() {
        writeConfig(true, "sk-ant-key");
        CompletableFuture<Suggestions> failing = new CompletableFuture<>();
        failing.completeExceptionally(new LlmApiException("boom"));
        when(service.requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(failing);
        Situation situation = stubSituation(1L);

        mockNow = 1_000L;
        handler.onSituation(situation); // attempt 1 fails
        SuggestionRecord r = store.get(stubKey(1L)).orElseThrow();
        assertThat(r.getAttempts(), equalTo(1));
        assertThat(r.getError(), equalTo("boom"));

        mockNow += LlmSituationHandler.RETRY_BACKOFF_MS - 1;
        handler.onSituation(situation); // too soon
        verify(service, times(1)).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());

        mockNow += 1;
        handler.onSituation(situation); // attempt 2 fails
        verify(service, times(2)).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());

        mockNow += 2 * LlmSituationHandler.RETRY_BACKOFF_MS - 1;
        handler.onSituation(situation); // backoff doubled
        verify(service, times(2)).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());

        mockNow += 1;
        handler.onSituation(situation); // attempt 3 fails: the last automatic one
        r = store.get(stubKey(1L)).orElseThrow();
        assertThat(r.getAttempts(), equalTo(3));
        assertThat(r.getError(), equalTo("boom" + LlmSituationHandler.RETRIES_STOPPED));

        mockNow += 24 * 3_600_000L;
        handler.onSituation(situation);
        verify(service, times(3)).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());

        handler.forceReanalyze(situation); // Re-evaluate starts the count again
        verify(service, times(4)).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());
        assertThat(store.get(stubKey(1L)).orElseThrow().getAttempts(), equalTo(1));
    }

    @Test
    public void refusedRequestDoesNotUseUpAnAttempt() {
        writeConfig(true, "sk-ant-key");
        CompletableFuture<Suggestions> refused = new CompletableFuture<>();
        refused.completeExceptionally(LlmApiException.refused("Too many in-flight LLM requests; dropping"));
        when(service.requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(refused);
        Situation situation = stubSituation(1L);

        for (int i = 1; i <= 5; i++) {
            mockNow += LlmSituationHandler.RETRY_BACKOFF_MS;
            handler.onSituation(situation);
            verify(service, times(i)).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());
            SuggestionRecord r = store.get(stubKey(1L)).orElseThrow();
            assertThat(r.getAttempts(), equalTo(0));
            assertThat(r.getError(), equalTo("Too many in-flight LLM requests; dropping"));
        }
    }

    @Test
    public void stalePendingRecordOnItsLastAttemptIsMarkedFailed() {
        writeConfig(true, "sk-ant-key");
        store.putPending(stubKey(1L), 500L, LlmConfigReader.DEFAULT_MODEL, LlmSituationHandler.MAX_AUTO_ATTEMPTS);
        mockNow = 500L + LlmSituationHandler.PENDING_STALE_MS + 1;

        handler.onSituation(stubSituation(1L));

        verify(service, never()).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());
        SuggestionRecord r = store.get(stubKey(1L)).orElseThrow();
        assertThat(r.getStatus(), equalTo(SuggestionRecord.STATUS_FAILED));
        assertThat(r.getError(), equalTo("The analysis did not finish." + LlmSituationHandler.RETRIES_STOPPED));
        assertThat(r.getAttempts(), equalTo(LlmSituationHandler.MAX_AUTO_ATTEMPTS));
    }

    @Test
    public void tokensBilledForACutOffAnswerCountTowardsTheBudget() {
        writeConfig(true, "sk-ant-key");
        mockNow = System.currentTimeMillis();
        CompletableFuture<Suggestions> cutOff = new CompletableFuture<>();
        cutOff.completeExceptionally(new LlmApiException("cut off")
                .withUsage(new Suggestions.TokenUsage(1200L, 4096L, 0L, 0L)));
        when(service.requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(cutOff);

        handler.onSituation(stubSituation(1L));

        assertThat(usageStore.tokensUsedSince(mockNow - 1), equalTo(5296L));
    }

    @Test
    public void skipsWhenExistingRecordIsReady() {
        writeConfig(true, "sk-ant-key");
        store.putReady(stubKey(1L), 500L, 600L, LlmConfigReader.DEFAULT_MODEL,
                Arrays.asList("c"), Arrays.asList("r"));
        handler.onSituation(stubSituation(1L));
        verify(service, never()).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());
    }

    @Test
    public void retriesWhenExistingRecordIsFailed() {
        writeConfig(true, "sk-ant-key");
        store.putFailed(stubKey(1L), 500L, 600L, LlmConfigReader.DEFAULT_MODEL, "old error");
        when(service.requestSuggestions(any(), eq("sk-ant-key"), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(new CompletableFuture<>()); // pending, never completes
        mockNow = 600L + LlmSituationHandler.RETRY_BACKOFF_MS; // past the retry backoff

        handler.onSituation(stubSituation(1L));

        verify(service).requestSuggestions(any(), eq("sk-ant-key"), any(), any(), any(), anyInt(), anyInt());
        // Pending record overwrites the previous failed one.
        SuggestionRecord r = store.get(stubKey(1L)).orElseThrow();
        assertThat(r.getStatus(), equalTo(SuggestionRecord.STATUS_PENDING));
        assertThat(r.getRequestedAt(), equalTo(mockNow));
        assertThat(r.getAttempts(), equalTo(2));
    }

    // --- happy path: pending -> ready ---

    @Test
    public void writesPendingSynchronouslyAndThenReadyWhenServiceCompletes() {
        writeConfig(true, "sk-ant-key");
        CompletableFuture<Suggestions> future = new CompletableFuture<>();
        when(service.requestSuggestions(any(), eq("sk-ant-key"), any(), any(), any(), anyInt(), anyInt())).thenReturn(future);

        // Step 1: pending appears immediately, before the future resolves.
        handler.onSituation(stubSituation(1L));
        SuggestionRecord pending = store.get(stubKey(1L)).orElseThrow();
        assertThat(pending.getStatus(), equalTo(SuggestionRecord.STATUS_PENDING));
        assertThat(pending.getRequestedAt(), equalTo(1_000L));
        assertThat(pending.getModel(), equalTo(LlmConfigReader.DEFAULT_MODEL));

        // Step 2: simulate the service completing.
        mockNow = 1_500L;
        future.complete(new Suggestions(
                Arrays.asList("link saturation", "QoS misconfig"),
                Arrays.asList("check counters", "open vendor ticket"),
                Suggestions.TokenUsage.empty()));

        SuggestionRecord ready = store.get(stubKey(1L)).orElseThrow();
        assertThat(ready.getStatus(), equalTo(SuggestionRecord.STATUS_READY));
        assertThat(ready.getRootCauses().size(), equalTo(2));
        assertThat(ready.getResolutions().size(), equalTo(2));
        assertThat(ready.getCompletedAt(), equalTo(1_500L));
        assertThat("requestedAt is preserved across the transition",
                ready.getRequestedAt(), equalTo(1_000L));
    }

    // --- failure path: pending -> failed ---

    @Test
    public void writesFailedWhenServiceFutureCompletesExceptionally() {
        writeConfig(true, "sk-ant-key");
        CompletableFuture<Suggestions> future = new CompletableFuture<>();
        when(service.requestSuggestions(any(), eq("sk-ant-key"), any(), any(), any(), anyInt(), anyInt())).thenReturn(future);

        handler.onSituation(stubSituation(1L));
        mockNow = 1_500L;
        future.completeExceptionally(new LlmApiException("HTTP 401: invalid api key"));

        SuggestionRecord failed = store.get(stubKey(1L)).orElseThrow();
        assertThat(failed.getStatus(), equalTo(SuggestionRecord.STATUS_FAILED));
        assertThat(failed.getError(), containsString("HTTP 401"));
        assertThat(failed.getCompletedAt(), equalTo(1_500L));
        assertThat(failed.getRootCauses().isEmpty(), is(true));
    }

    // --- autoEvaluate flag ---

    @Test
    public void onSituationSkipsWhenAutoEvaluateIsFalse() {
        // User opted out of automatic analysis — handler must not fire even
        // though everything else (enabled + key) is in place.
        writeConfigWithAutoEval(true, "sk-ant-key", false);
        handler.onSituation(stubSituation(1L));
        verify(service, never()).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());
        assertThat("no record written when auto-eval is off",
                store.get(stubKey(1L)).isPresent(), is(false));
    }

    @Test
    public void forceReanalyzeBypassesAutoEvaluateFlag() {
        // Re-evaluate button must work even when auto-eval is disabled —
        // that's the whole point of having the manual fallback.
        writeConfigWithAutoEval(true, "sk-ant-key", false);
        CompletableFuture<Suggestions> future = new CompletableFuture<>();
        when(service.requestSuggestions(any(), eq("sk-ant-key"), any(), any(), any(), anyInt(), anyInt())).thenReturn(future);

        Situation s = stubSituation(7L);
        handler.forceReanalyze(s);

        verify(service).requestSuggestions(any(), eq("sk-ant-key"), any(), any(), any(), anyInt(), anyInt());
        assertThat(store.get(stubKey(7L)).orElseThrow().getStatus(),
                equalTo(SuggestionRecord.STATUS_PENDING));
    }

    @Test
    public void forceReanalyzeStillRespectsDisabledOrMissingKey() {
        // Re-evaluate is not a back door — if the integration is disabled
        // or the key is missing, the REST endpoint already 400s, and this
        // method is a defense in depth.
        writeConfig(false, "sk-ant-key");
        handler.forceReanalyze(stubSituation(1L));
        verify(service, never()).requestSuggestions(any(), any(), any(), any(), any(), anyInt(), anyInt());
    }

    // --- usage recording on completion ---

    @Test
    public void recordsSuccessUsageRowOnReady() {
        writeConfig(true, "sk-ant-key");
        CompletableFuture<Suggestions> future = new CompletableFuture<>();
        when(service.requestSuggestions(any(), eq("sk-ant-key"), any(), any(), any(), anyInt(), anyInt())).thenReturn(future);

        // Use real wall-clock for usage recording — UsageStore.aggregate filters
        // by ts vs System.currentTimeMillis(), so a 1970-era mockNow would fall
        // outside the 1-day window even immediately after writing it.
        mockNow = System.currentTimeMillis();
        handler.onSituation(stubSituation(1L));
        future.complete(new Suggestions(
                Arrays.asList("cause"),
                Arrays.asList("res"),
                new Suggestions.TokenUsage(200L, 50L, 100L, 20L)));

        UsageReport report = usageStore.aggregate(1);
        assertThat(report.getCalls(), equalTo(1L));
        assertThat(report.getSuccessfulCalls(), equalTo(1L));
        assertThat(report.getFailedCalls(), equalTo(0L));
        assertThat(report.getInputTokens(), equalTo(200L));
        assertThat(report.getOutputTokens(), equalTo(50L));
        assertThat(report.getCacheReadInputTokens(), equalTo(100L));
        assertThat(report.getCacheCreationInputTokens(), equalTo(20L));
    }

    @Test
    public void recordsFailureUsageRowWithZeroTokens() {
        writeConfig(true, "sk-ant-key");
        CompletableFuture<Suggestions> future = new CompletableFuture<>();
        when(service.requestSuggestions(any(), eq("sk-ant-key"), any(), any(), any(), anyInt(), anyInt())).thenReturn(future);

        mockNow = System.currentTimeMillis();
        handler.onSituation(stubSituation(2L));
        future.completeExceptionally(new LlmApiException("timeout"));

        UsageReport report = usageStore.aggregate(1);
        assertThat(report.getCalls(), equalTo(1L));
        assertThat(report.getSuccessfulCalls(), equalTo(0L));
        assertThat(report.getFailedCalls(), equalTo(1L));
        assertThat("failure rows carry zero tokens", report.getTotalTokens(), equalTo(0L));
    }

    // --- helpers ---

    private void writeConfig(boolean enabled, String apiKey) {
        // Existing tests assume auto-evaluate is on (the project default), so
        // writeConfig keeps that behavior; writeConfigWithAutoEval is the
        // explicit form for the new field.
        writeConfigWithAutoEval(enabled, apiKey, true);
    }

    private void writeConfigWithAutoEval(boolean enabled, String apiKey, boolean autoEvaluate) {
        String json = "{\"enabled\":" + enabled
                + ",\"autoEvaluate\":" + autoEvaluate
                + ",\"apiKey\":\"" + apiKey + "\"}";
        kv.put(LlmConfigReader.CONFIG_KEY, json, LlmConfigReader.CONFIG_CONTEXT);
    }

    private static Situation stubSituation(long longId) {
        Situation s = mock(Situation.class);
        when(s.getLongId()).thenReturn(longId);
        when(s.getId()).thenReturn(stubKey(longId));
        return s;
    }

    /** The handler keys off getId() — this is the test-mock equivalent. */
    private static String stubKey(long longId) {
        return "uei.opennms.org/alarms/situation:test-" + longId;
    }

    @SuppressWarnings("unused")
    private static <T> Optional<T> unused() {
        return Optional.empty();
    }
}
