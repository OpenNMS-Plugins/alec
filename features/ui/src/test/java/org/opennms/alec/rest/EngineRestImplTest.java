/*******************************************************************************
 * This file is part of OpenNMS(R).
 *
 * Copyright (C) 2022 The OpenNMS Group, Inc.
 * OpenNMS(R) is Copyright (C) 1999-2022 The OpenNMS Group, Inc.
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
package org.opennms.alec.rest;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.equalTo;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.junit.Assert.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import javax.ws.rs.core.Response;

import org.junit.Before;
import org.junit.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.MockitoJUnitRunner;
import org.mockito.junit.jupiter.MockitoExtension;
import org.opennms.alec.data.EngineParameter;
import org.opennms.alec.data.EngineParameterImpl;
import org.opennms.alec.data.KeyEnum;
import org.opennms.alec.driver.main.Driver;
import org.opennms.alec.engine.api.DistanceMeasureFactory;
import org.opennms.alec.engine.api.EngineFactory;
import org.opennms.alec.engine.api.EngineRegistry;
import org.opennms.alec.engine.dbscan.AlarmInSpaceAndTimeDistanceMeasureFactory;
import org.opennms.alec.engine.dbscan.AlarmInSpaceTimeDistanceMeasure;
import org.opennms.alec.engine.dbscan.DBScanEngine;
import org.opennms.alec.engine.dbscan.DBScanEngineFactory;
import org.opennms.alec.engine.llm.LlmEngineFactory;
import org.opennms.integration.api.v1.distributed.KeyValueStore;
import org.osgi.framework.ServiceReference;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@RunWith(MockitoJUnitRunner.class)
@ExtendWith(MockitoExtension.class)
public class EngineRestImplTest {
    @Mock
    KeyValueStore<String> kvStore;
    @Mock
    private CompletableFuture<Long> future;
    @Mock
    private Driver driver;
    @Mock
    private EngineRegistry engineRegistry;

    private ObjectMapper objectMapper;
    private List<EngineFactory> engineFactories;

    @Before
    public void setUp() {
        objectMapper = new ObjectMapper();
        Map<String, DistanceMeasureFactory> distanceMeasureFactoryMap = new HashMap<>() {{
            put("alarminspaceandtimedistance", new AlarmInSpaceAndTimeDistanceMeasureFactory());
        }};
        DBScanEngineFactory dbScanEngineFactory = new DBScanEngineFactory(DBScanEngine.DEFAULT_ALPHA,
                DBScanEngine.DEFAULT_BETA,
                AlarmInSpaceTimeDistanceMeasure.DEFAULT_EPSILON,
                DBScanEngine.DEFAULT_DISTANCE_MEASURE,
                new AlarmInSpaceAndTimeDistanceMeasureFactory(),
                distanceMeasureFactoryMap);
        when(engineRegistry.getEngineRegistry()).thenReturn(driver);
        engineFactories = Arrays.asList(dbScanEngineFactory);
        when(driver.initAsync()).thenReturn(CompletableFuture.completedFuture(null));
    }

    @Test
    public void testGetEngineConfiguration() throws JsonProcessingException {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);
        when(kvStore.get(eq(KeyEnum.ENGINE.toString()), anyString())).thenReturn(Optional.of(getParameterAsString(getParameter().build())));

        try (Response result = underTest.getEngineConfiguration()) {
            assertThat(result.getStatus(), equalTo(Response.Status.OK.getStatusCode()));
            EngineParameter engineParameter = (EngineParameter) result.getEntity();
            assertThat(1d, equalTo(engineParameter.getAlpha()));
            assertThat(2d, equalTo(engineParameter.getBeta()));
            assertThat(3d, equalTo(engineParameter.getEpsilon()));
            assertThat("distanceMeasureName", equalTo(engineParameter.getDistanceMeasureName()));
            assertThat("dbscan", equalTo(engineParameter.getEngineName()));
        }
        verify(kvStore, times(2)).get(KeyEnum.ENGINE.toString(), ALECRestUtils.ALEC_CONFIG);
        verifyNoMoreInteractions(kvStore);
    }

    @Test
    public void testGetEngineConfigurationNoContent() {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);
        when(kvStore.get(eq(KeyEnum.ENGINE.toString()), anyString())).thenReturn(Optional.empty());

        try (Response result = underTest.getEngineConfiguration()) {
            assertThat(result.getStatus(), equalTo(Response.Status.NO_CONTENT.getStatusCode()));
        }
        verify(kvStore, times(2)).get(KeyEnum.ENGINE.toString(), ALECRestUtils.ALEC_CONFIG);
        verifyNoMoreInteractions(kvStore);
    }

    @Test
    public void testSetDbScanEngineConfiguration() throws JsonProcessingException {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);

        ServiceReference<?> engineServiceReference = mock(ServiceReference.class);

        ArgumentCaptor<String> argumentCaptor = ArgumentCaptor.forClass(String.class);

        when(kvStore.putAsync(anyString(), anyString(), anyString())).thenReturn(future);
        when(future.join()).thenReturn(1L);

        try (Response result = underTest.setEngineConfiguration(getParameter().build())) {
            assertThat(result.getStatus(), equalTo(Response.Status.OK.getStatusCode()));
        }
        verify(kvStore, times(1)).putAsync(eq(KeyEnum.ENGINE.toString()), argumentCaptor.capture(), eq(ALECRestUtils.ALEC_CONFIG));
        verify(kvStore, times(1)).get(KeyEnum.ENGINE.toString(), ALECRestUtils.ALEC_CONFIG);
        verifyNoMoreInteractions(kvStore, engineServiceReference);

        assertThat(argumentCaptor.getValue(), equalTo(getParameterAsString(getParameter().build())));
    }

    /**
     * ALEC-310: selecting the LLM engine over REST requires a stored LLM
     * configuration that matches the validation record. Stub both.
     */
    private void stubValidatedLlmConfig() throws JsonProcessingException {
        String config = objectMapper.writeValueAsString(org.opennms.alec.data.LlmConfigImpl.newBuilder()
                .baseUrl("http://10.0.0.137:8081/v1").model("qwen3.5-4b").apiKey("sk-typed").build());
        when(kvStore.get(eq(KeyEnum.LLM_CONFIG.toString()), eq(ALECRestUtils.ALEC_CONFIG)))
                .thenReturn(Optional.of(config));
        when(kvStore.get(eq(KeyEnum.LLM_VALIDATION.toString()), eq(ALECRestUtils.ALEC_CONFIG)))
                .thenReturn(Optional.of("{\"baseUrl\":\"http://10.0.0.137:8081/v1\",\"model\":\"qwen3.5-4b\","
                        + "\"apiKeyHash\":\"" + org.opennms.alec.data.LlmValidationRecord.sha256("sk-typed") + "\"}"));
    }

    @Test
    public void testSetLlmEngineRejectedWhenLlmConfigNotValidated() throws JsonProcessingException {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);
        // A stored config but no validation record (or, equivalently, a record
        // for another key/endpoint) — the exact state the bug was reported in.
        when(kvStore.get(eq(KeyEnum.LLM_CONFIG.toString()), eq(ALECRestUtils.ALEC_CONFIG)))
                .thenReturn(Optional.of("{\"baseUrl\":\"http://10.0.0.137:8081/v1\",\"model\":\"qwen3.5-4b\","
                        + "\"apiKey\":\"sk-typed\"}"));
        when(kvStore.get(eq(KeyEnum.LLM_VALIDATION.toString()), eq(ALECRestUtils.ALEC_CONFIG)))
                .thenReturn(Optional.empty());

        try (Response result = underTest.setEngineConfiguration(
                EngineParameterImpl.newBuilder().engineName("llm").build())) {
            assertThat(result.getStatus(), equalTo(Response.Status.BAD_REQUEST.getStatusCode()));
            assertThat((String) result.getEntity(), containsString("not been validated"));
        }
        verify(kvStore, times(0)).putAsync(eq(KeyEnum.ENGINE.toString()), anyString(), eq(ALECRestUtils.ALEC_CONFIG));
    }

    @Test
    public void testSetLlmEngineRejectedWhenNoLlmConfigStored() {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);
        when(kvStore.get(eq(KeyEnum.LLM_CONFIG.toString()), eq(ALECRestUtils.ALEC_CONFIG)))
                .thenReturn(Optional.empty());

        try (Response result = underTest.setEngineConfiguration(
                EngineParameterImpl.newBuilder().engineName("llm").build())) {
            assertThat(result.getStatus(), equalTo(Response.Status.BAD_REQUEST.getStatusCode()));
        }
        verify(kvStore, times(0)).putAsync(eq(KeyEnum.ENGINE.toString()), anyString(), eq(ALECRestUtils.ALEC_CONFIG));
    }

    @Test
    public void testStartupReplayOfLlmEngineBypassesTheValidationGate() throws JsonProcessingException {
        // An installation that already runs the LLM engine must keep it after a
        // restart even though nothing was ever validated (upgrade path).
        when(kvStore.get(eq(KeyEnum.ENGINE.toString()), eq(ALECRestUtils.ALEC_CONFIG)))
                .thenReturn(Optional.of("{\"engineName\":\"llm\",\"clusterFrequencyMs\":60000}"));
        when(kvStore.putAsync(anyString(), anyString(), anyString())).thenReturn(future);
        when(future.join()).thenReturn(1L);

        new EngineRestImpl(kvStore, engineRegistry, engineFactories);

        // The replay went through to persistence (and would have set the
        // driver's factory had the engine/llm bundle been present).
        verify(kvStore, times(1)).putAsync(eq(KeyEnum.ENGINE.toString()), anyString(), eq(ALECRestUtils.ALEC_CONFIG));
        verify(kvStore, times(0)).get(eq(KeyEnum.LLM_VALIDATION.toString()), eq(ALECRestUtils.ALEC_CONFIG));
    }

    @Test
    public void testSetLlmEngineClampsNullClusterFrequencyToDefault() throws JsonProcessingException {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);
        ArgumentCaptor<String> argumentCaptor = ArgumentCaptor.forClass(String.class);
        stubValidatedLlmConfig();
        when(kvStore.putAsync(anyString(), anyString(), anyString())).thenReturn(future);
        when(future.join()).thenReturn(1L);

        // No clusterFrequencyMs supplied (null) — must NOT NPE (it feeds a long
        // setter) and must persist the engine default rather than a zero tick.
        try (Response result = underTest.setEngineConfiguration(
                EngineParameterImpl.newBuilder().engineName("llm").build())) {
            assertThat(result.getStatus(), equalTo(Response.Status.OK.getStatusCode()));
        }
        verify(kvStore, times(1)).putAsync(eq(KeyEnum.ENGINE.toString()), argumentCaptor.capture(), eq(ALECRestUtils.ALEC_CONFIG));
        JsonNode stored = objectMapper.readTree(argumentCaptor.getValue());
        assertThat(stored.get("clusterFrequencyMs").asLong(),
                equalTo(LlmEngineFactory.DEFAULT_CLUSTER_FREQUENCY_MS));
    }

    @Test
    public void testSetLlmEngineClampsNonPositiveClusterFrequencyToDefault() throws JsonProcessingException {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);
        ArgumentCaptor<String> argumentCaptor = ArgumentCaptor.forClass(String.class);
        stubValidatedLlmConfig();
        when(kvStore.putAsync(anyString(), anyString(), anyString())).thenReturn(future);
        when(future.join()).thenReturn(1L);

        try (Response result = underTest.setEngineConfiguration(
                EngineParameterImpl.newBuilder().engineName("llm").clusterFrequencyMs(0).build())) {
            assertThat(result.getStatus(), equalTo(Response.Status.OK.getStatusCode()));
        }
        verify(kvStore, times(1)).putAsync(eq(KeyEnum.ENGINE.toString()), argumentCaptor.capture(), eq(ALECRestUtils.ALEC_CONFIG));
        JsonNode stored = objectMapper.readTree(argumentCaptor.getValue());
        assertThat(stored.get("clusterFrequencyMs").asLong(),
                equalTo(LlmEngineFactory.DEFAULT_CLUSTER_FREQUENCY_MS));
    }

    @Test
    public void testSetLlmEngineStoresDefaultTimeoutAndAlarmCapWhenAbsent() throws JsonProcessingException {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);
        ArgumentCaptor<String> argumentCaptor = ArgumentCaptor.forClass(String.class);
        stubValidatedLlmConfig();
        when(kvStore.putAsync(anyString(), anyString(), anyString())).thenReturn(future);
        when(future.join()).thenReturn(1L);

        try (Response result = underTest.setEngineConfiguration(
                EngineParameterImpl.newBuilder().engineName("llm").build())) {
            assertThat(result.getStatus(), equalTo(Response.Status.OK.getStatusCode()));
        }
        verify(kvStore, times(1)).putAsync(eq(KeyEnum.ENGINE.toString()), argumentCaptor.capture(), eq(ALECRestUtils.ALEC_CONFIG));
        JsonNode stored = objectMapper.readTree(argumentCaptor.getValue());
        assertThat(stored.get("requestTimeoutSeconds").asInt(),
                equalTo(LlmEngineFactory.DEFAULT_REQUEST_TIMEOUT_SECONDS));
        assertThat(stored.get("maxAlarmsPerRequest").asInt(),
                equalTo(LlmEngineFactory.DEFAULT_MAX_ALARMS_PER_REQUEST));
        assertThat(stored.get("maxOutputTokens").asInt(), equalTo(LlmEngineFactory.NO_MAX_OUTPUT_TOKENS));
    }

    @Test
    public void testSetLlmEngineStoresTimeoutAndAlarmCap() throws JsonProcessingException {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);
        ArgumentCaptor<String> argumentCaptor = ArgumentCaptor.forClass(String.class);
        stubValidatedLlmConfig();
        when(kvStore.putAsync(anyString(), anyString(), anyString())).thenReturn(future);
        when(future.join()).thenReturn(1L);

        try (Response result = underTest.setEngineConfiguration(EngineParameterImpl.newBuilder()
                .engineName("llm").requestTimeoutSeconds(300).maxAlarmsPerRequest(50).maxOutputTokens(8192)
                .build())) {
            assertThat(result.getStatus(), equalTo(Response.Status.OK.getStatusCode()));
        }
        verify(kvStore, times(1)).putAsync(eq(KeyEnum.ENGINE.toString()), argumentCaptor.capture(), eq(ALECRestUtils.ALEC_CONFIG));
        JsonNode stored = objectMapper.readTree(argumentCaptor.getValue());
        assertThat(stored.get("requestTimeoutSeconds").asInt(), equalTo(300));
        assertThat(stored.get("maxAlarmsPerRequest").asInt(), equalTo(50));
        assertThat(stored.get("maxOutputTokens").asInt(), equalTo(8192));
    }

    @Test
    public void testSetLlmEngineRejectsOutOfRangeTimeoutAndAlarmCap() throws JsonProcessingException {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);
        stubValidatedLlmConfig();

        try (Response result = underTest.setEngineConfiguration(EngineParameterImpl.newBuilder()
                .engineName("llm").requestTimeoutSeconds(5).maxAlarmsPerRequest(5000).maxOutputTokens(100)
                .clusterFrequencyMs(10_000).build())) {
            assertThat(result.getStatus(), equalTo(Response.Status.BAD_REQUEST.getStatusCode()));
            String entity = (String) result.getEntity();
            assertThat(entity.contains("clusterFrequencyMs must be between 30000 and 86400000"), equalTo(true));
            assertThat(entity.contains("requestTimeoutSeconds must be between 10 and 900"), equalTo(true));
            assertThat(entity.contains("maxAlarmsPerRequest must be between 10 and 1000"), equalTo(true));
            assertThat(entity.contains("maxOutputTokens must be 0 (no limit) or between 256 and 200000"),
                    equalTo(true));
        }
        verify(kvStore, times(0)).putAsync(eq(KeyEnum.ENGINE.toString()), anyString(), eq(ALECRestUtils.ALEC_CONFIG));
    }

    @Test
    public void testStartupReplayFallsBackToDefaultsForOutOfRangeTimeoutAndAlarmCap() throws JsonProcessingException {
        when(kvStore.get(KeyEnum.ENGINE.toString(), ALECRestUtils.ALEC_CONFIG)).thenReturn(Optional.of(
                "{\"engineName\":\"llm\",\"clusterFrequencyMs\":60000,"
                        + "\"requestTimeoutSeconds\":0,\"maxAlarmsPerRequest\":-1,\"maxOutputTokens\":-7}"));
        ArgumentCaptor<String> argumentCaptor = ArgumentCaptor.forClass(String.class);
        when(kvStore.putAsync(anyString(), anyString(), anyString())).thenReturn(future);
        when(future.join()).thenReturn(1L);

        new EngineRestImpl(kvStore, engineRegistry, engineFactories);

        verify(kvStore, times(1)).putAsync(eq(KeyEnum.ENGINE.toString()), argumentCaptor.capture(), eq(ALECRestUtils.ALEC_CONFIG));
        JsonNode stored = objectMapper.readTree(argumentCaptor.getValue());
        assertThat(stored.get("requestTimeoutSeconds").asInt(),
                equalTo(LlmEngineFactory.DEFAULT_REQUEST_TIMEOUT_SECONDS));
        assertThat(stored.get("maxAlarmsPerRequest").asInt(),
                equalTo(LlmEngineFactory.DEFAULT_MAX_ALARMS_PER_REQUEST));
        assertThat(stored.get("maxOutputTokens").asInt(), equalTo(LlmEngineFactory.NO_MAX_OUTPUT_TOKENS));
    }

    @Test
    public void testSetEngineAlphaNullConfiguration() throws JsonProcessingException {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);

        ServiceReference<?> engineServiceReference = mock(ServiceReference.class);
        ArgumentCaptor<String> argumentCaptor = ArgumentCaptor.forClass(String.class);

        when(kvStore.putAsync(anyString(), anyString(), anyString())).thenReturn(future);
        when(future.join()).thenReturn(1L);

        try (Response result = underTest.setEngineConfiguration(getParameter().alpha(null).build())) {
            assertThat(result.getStatus(), equalTo(Response.Status.OK.getStatusCode()));
        }
        verify(kvStore, times(1)).putAsync(eq(KeyEnum.ENGINE.toString()), argumentCaptor.capture(), eq(ALECRestUtils.ALEC_CONFIG));
        verify(kvStore, times(1)).get(KeyEnum.ENGINE.toString(), ALECRestUtils.ALEC_CONFIG);
        verifyNoMoreInteractions(kvStore, engineServiceReference);

        assertThat(argumentCaptor.getValue(), equalTo(getParameterAsString(getParameter().alpha(DBScanEngine.DEFAULT_ALPHA).build())));
    }

    @Test
    public void statusIsEmptyUnlessTheLlmEngineIsActive() {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);
        when(driver.getEngineFactory()).thenReturn(engineFactories.get(0));
        assertThat(underTest.getEngineStatus().getStatus(), equalTo(204));

        // Active, but no engine has been created yet.
        LlmEngineFactory llmFactory = new LlmEngineFactory(kvStore, objectMapper);
        when(driver.getEngineFactory()).thenReturn(llmFactory);
        assertThat(underTest.getEngineStatus().getStatus(), equalTo(204));
    }

    @Test
    public void statusReportsTheLlmEnginesRequests() throws Exception {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);
        LlmEngineFactory llmFactory = new LlmEngineFactory(kvStore, objectMapper);
        org.opennms.alec.engine.api.Engine engine = llmFactory.createEngine(new com.codahale.metrics.MetricRegistry());
        when(driver.getEngineFactory()).thenReturn(llmFactory);

        Response response = underTest.getEngineStatus();
        assertThat(response.getStatus(), equalTo(200));
        com.fasterxml.jackson.databind.JsonNode json = objectMapper.valueToTree(response.getEntity());
        assertThat(json.path("lastOutcome").asText(), equalTo("NONE"));
        assertThat(json.path("requestInFlight").asBoolean(), equalTo(false));
        assertThat(json.path("requestTimeoutSeconds").asInt(), equalTo(120));
        assertThat(json.path("maxOutputTokens").asInt(), equalTo(0));
        assertThat(json.path("warnings").isArray(), equalTo(true));

        // A stopped engine has no status to report.
        engine.destroy();
        assertThat(underTest.getEngineStatus().getStatus(), equalTo(204));
    }

    @Test
    public void testReEvaluateAllOpenAlarmsTriggersDriverReinit() {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);

        try (Response result = underTest.reEvaluateAllOpenAlarms()) {
            assertThat(result.getStatus(), equalTo(Response.Status.OK.getStatusCode()));
        }
        verify(driver, times(1)).destroy();
        verify(driver, times(1)).initAsync();
    }

    @Test
    public void testReEvaluateAllOpenAlarmsReturnsErrorWhenInitIsReplaced() {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);
        final CompletableFuture<Void> replaced = new CompletableFuture<>();
        replaced.cancel(false);
        when(driver.initAsync()).thenReturn(replaced);

        try (Response result = underTest.reEvaluateAllOpenAlarms()) {
            assertThat(result.getStatus(), equalTo(Response.Status.INTERNAL_SERVER_ERROR.getStatusCode()));
        }
    }

    @Test
    public void testSetDbScanAppliesAlphaBetaEpsilonToFactory() throws JsonProcessingException {
        EngineRestImpl underTest = new EngineRestImpl(kvStore, engineRegistry, engineFactories);

        when(kvStore.putAsync(anyString(), anyString(), anyString())).thenReturn(future);
        when(future.join()).thenReturn(1L);

        EngineParameter custom = EngineParameterImpl.newBuilder()
                .alpha(42d)
                .beta(0.7d)
                .epsilon(250d)
                .distanceMeasureName("alarminspaceandtimedistance")
                .engineName("dbscan")
                .build();

        try (Response result = underTest.setEngineConfiguration(custom)) {
            assertThat(result.getStatus(), equalTo(Response.Status.OK.getStatusCode()));
        }

        DBScanEngineFactory dbScanFactory = (DBScanEngineFactory) engineFactories.stream()
                .filter(f -> "dbscan".equals(f.getName()))
                .findFirst()
                .orElseThrow();
        assertThat(dbScanFactory.getAlpha(), equalTo(42d));
        assertThat(dbScanFactory.getBeta(), equalTo(0.7d));
        assertThat(dbScanFactory.getEpsilon(), equalTo(250d));
    }

    // --- validateDbscanParameters ---

    @Test
    public void validateDbscanRejectsNaNInfiniteAndNonPositiveEpsilon() {
        assertThat(EngineRestImpl.validateDbscanParameters(
                getParameter().epsilon(Double.NaN).build()).getStatus(), equalTo(400));
        assertThat(EngineRestImpl.validateDbscanParameters(
                getParameter().alpha(Double.POSITIVE_INFINITY).build()).getStatus(), equalTo(400));
        assertThat(EngineRestImpl.validateDbscanParameters(
                getParameter().epsilon(0d).build()).getStatus(), equalTo(400));
        assertThat(EngineRestImpl.validateDbscanParameters(
                getParameter().epsilon(-5d).build()).getStatus(), equalTo(400));
    }

    @Test
    public void validateDbscanRejectsZeroHellingerBias() {
        // bias == 0 zeroes the variance for first-occurrence alarm pairs and
        // degenerates the Hellinger term — reject up front instead of letting
        // clustering silently misbehave.
        Response r = EngineRestImpl.validateDbscanParameters(
                getParameter().distanceMeasureName("hellinger")
                        .hellingerW(100d).hellingerBias(0d).build());
        assertThat(r.getStatus(), equalTo(400));
        assertThat(String.valueOf(r.getEntity()), containsString("hellingerBias"));
    }

    @Test
    public void validateDbscanAcceptsSaneParametersAndOmittedHellingerVars() {
        // Typical full save.
        assertThat(EngineRestImpl.validateDbscanParameters(
                getParameter().distanceMeasureName("hellinger")
                        .hellingerW(4851.28d).hellingerBias(-1986d).build()), nullValue());
        // W/bias omitted entirely — factory keeps its current values.
        assertThat(EngineRestImpl.validateDbscanParameters(getParameter().build()), nullValue());
    }

    private EngineParameterImpl.Builder getParameter() {
        return EngineParameterImpl.newBuilder()
                .alpha(1d)
                .beta(2d)
                .epsilon(3d)
                .distanceMeasureName("distanceMeasureName")
                .engineName("dbscan");
    }

    private String getParameterAsString(EngineParameter engineParameter) throws JsonProcessingException {
        return objectMapper.writeValueAsString(engineParameter);
    }
}