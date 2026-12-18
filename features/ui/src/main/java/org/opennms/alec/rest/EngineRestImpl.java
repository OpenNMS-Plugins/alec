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

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import javax.ws.rs.core.Response;

import org.opennms.alec.data.EngineParameter;
import org.opennms.alec.data.EngineParameterImpl;
import org.opennms.alec.data.KeyEnum;
import org.opennms.alec.data.LlmConfig;
import org.opennms.alec.data.LlmConfigImpl;
import org.opennms.alec.data.LlmValidationRecord;
import org.opennms.alec.driver.main.Driver;
import org.opennms.alec.engine.api.EngineFactory;
import org.opennms.alec.engine.api.EngineRegistry;
import org.opennms.alec.engine.dbscan.DBScanEngineFactory;
import org.opennms.alec.engine.llm.LlmClusterStatus;
import org.opennms.alec.engine.llm.LlmEngineFactory;
import org.opennms.integration.api.v1.distributed.KeyValueStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

public class EngineRestImpl implements EngineRest {

    private static final Logger LOG = LoggerFactory.getLogger(EngineRestImpl.class);

    private final ObjectMapper objectMapper;
    private final KeyValueStore<String> kvStore;
    private final List<EngineFactory> engineFactories;
    private final Driver driver;

    public EngineRestImpl(KeyValueStore<String> kvStore,
                          EngineRegistry engineRegistry,
                          List<EngineFactory> engineFactories) {
        this.kvStore = kvStore;
        this.driver = (Driver) engineRegistry.getEngineRegistry();
        this.engineFactories = engineFactories;
        objectMapper = new ObjectMapper();

        EngineParameter engineParameter = (EngineParameter) getEngineConfiguration().getEntity();
        if(engineParameter != null) {
            // Startup replay of the persisted choice: bypasses the REST-only
            // validation gate below so an existing installation keeps the
            // engine it had, whatever the state of the validation record.
            applyEngineConfiguration(engineParameter);
        }
    }

    @Override
    public Response setEngineConfiguration(EngineParameter engineParameter) {
        LOG.debug("Set engine configuration: {}", engineParameter);
        // ALEC-310: LLM-based clustering may only be selected against an LLM
        // configuration that passed "Validate key" (the record is the server's
        // own memory of the probe, so the UI cannot claim it).
        if (engineParameter != null && "llm".equals(engineParameter.getEngineName())) {
            Response rejected = requireValidatedLlm();
            if (rejected != null) {
                return rejected;
            }
            Response invalid = validateLlmParameters(engineParameter);
            if (invalid != null) {
                return invalid;
            }
        }
        return applyEngineConfiguration(engineParameter);
    }

    /**
     * @return a 400 when the stored LLM configuration is missing or is not the
     *         combination that last passed validation, else null
     */
    private Response requireValidatedLlm() {
        try {
            Optional<String> raw = kvStore.get(KeyEnum.LLM_CONFIG.toString(), ALECRestUtils.ALEC_CONFIG);
            LlmConfig config = raw.isPresent() ? objectMapper.readValue(raw.get(), LlmConfigImpl.class) : null;
            if (config == null
                    || !LlmValidationRecord.isValidated(kvStore, objectMapper, ALECRestUtils.ALEC_CONFIG, config)) {
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity("Cannot select LLM-based clustering: the LLM configuration has not been "
                                + "validated — use Validate key on the LLM Setup tab first")
                        .build();
            }
            return null;
        } catch (JsonProcessingException e) {
            return ALECRestUtils.somethingWentWrong(e);
        }
    }

    private Response applyEngineConfiguration(EngineParameter engineParameter) {
        try {
            String engineName = engineParameter.getEngineName();
            // LLM-based clustering: handled separately because its EngineFactory
            // ships in the engine/llm bundle (ALEC-301 phase 3b). Until that bundle
            // is installed there is no "llm" factory — we still persist the chosen
            // clustering frequency/prompt so the settings are ready, and activate
            // the engine if/when the factory becomes available.
            if ("llm".equals(engineName)) {
                return configureAndStoreLlm(engineParameter, driver);
            }
            Optional<EngineFactory> factory = engineFactories.stream()
                    .filter(engineFactory -> engineName.equals(engineFactory.getName()))
                    .findFirst();
            if (factory.isPresent() && "dbscan".equals(engineName)) {
                return configureAndStoreDBScan(engineParameter, driver, (DBScanEngineFactory) factory.get().getEngineFactory());
            }
            return Response.serverError().entity("No Engine found !!").build();
        } catch (Exception e) {
            return ALECRestUtils.somethingWentWrong(e);
        }
    }

    @Override
    public Response getEngineStatus() {
        EngineFactory active = driver.getEngineFactory();
        if (!(active instanceof LlmEngineFactory)) {
            return Response.noContent().build();
        }
        LlmClusterStatus status = ((LlmEngineFactory) active).getStatus();
        return status == null ? Response.noContent().build() : Response.ok().entity(status).build();
    }

    @Override
    public Response getEngineConfiguration() {
        LOG.debug("Get engine configuration");
        try {
            Optional<String> engineConfiguration = kvStore.get(KeyEnum.ENGINE.toString(), ALECRestUtils.ALEC_CONFIG);
            if (engineConfiguration.isPresent()) {
                return Response.ok().entity(objectMapper.readValue(engineConfiguration.get(), EngineParameter.class)).build();
            } else {
                return Response.noContent().build();
            }
        } catch (JsonProcessingException e) {
            return ALECRestUtils.somethingWentWrong(e);
        }
    }

    /**
     * Range/sanity validation for a DBSCAN save. Rejecting here (400) beats the
     * alternative — NaN distances make Commons Math DBSCAN silently stop
     * producing situations while the save still returns 200.
     *
     * @return a 400 Response describing the problem, or null when valid
     */
    static Response validateDbscanParameters(EngineParameter p) {
        StringBuilder problems = new StringBuilder();
        requireFinite(problems, "alpha", p.getAlpha(), false);
        requireFinite(problems, "beta", p.getBeta(), false);
        requireFinite(problems, "epsilon", p.getEpsilon(), true);
        requireFinite(problems, "hellingerW", p.getHellingerW(), false);
        requireFinite(problems, "hellingerBias", p.getHellingerBias(), false);
        // A zero bias yields zero variance for any first-occurrence alarm pair
        // (var = ((t - firstT)·w + bias)² with t == firstT), driving the
        // Hellinger formula to 0/0. The distance measure now guards the NaN,
        // but a zero bias still degenerates the tuning — reject it up front.
        if (p.getHellingerBias() != null && p.getHellingerBias() == 0d) {
            problems.append(problems.length() > 0 ? "; " : "")
                    .append("hellingerBias must be non-zero");
        }
        if (problems.length() == 0) {
            return null;
        }
        return Response.status(Response.Status.BAD_REQUEST)
                .entity("Invalid DBSCAN parameters: " + problems)
                .build();
    }

    /**
     * Range validation for an LLM clustering save. Absent values are fine: the
     * engine default is used and stored.
     *
     * @return a 400 Response describing the problem, or null when valid
     */
    static Response validateLlmParameters(EngineParameter p) {
        StringBuilder problems = new StringBuilder();
        // Absent or non-positive means "use the default"; see configureAndStoreLlm.
        Integer frequency = p.getClusterFrequencyMs();
        if (frequency != null && frequency > 0 && !LlmEngineFactory.isValidClusterFrequencyMs(frequency)) {
            problems.append(String.format("clusterFrequencyMs must be between %d and %d",
                    LlmEngineFactory.MIN_CLUSTER_FREQUENCY_MS, LlmEngineFactory.MAX_CLUSTER_FREQUENCY_MS));
        }
        Integer timeout = p.getRequestTimeoutSeconds();
        if (timeout != null && !LlmEngineFactory.isValidRequestTimeoutSeconds(timeout)) {
            problems.append(problems.length() > 0 ? "; " : "")
                    .append(String.format("requestTimeoutSeconds must be between %d and %d",
                    LlmEngineFactory.MIN_REQUEST_TIMEOUT_SECONDS, LlmEngineFactory.MAX_REQUEST_TIMEOUT_SECONDS));
        }
        Integer maxAlarms = p.getMaxAlarmsPerRequest();
        if (maxAlarms != null && !LlmEngineFactory.isValidMaxAlarmsPerRequest(maxAlarms)) {
            problems.append(problems.length() > 0 ? "; " : "")
                    .append(String.format("maxAlarmsPerRequest must be between %d and %d",
                            LlmEngineFactory.MIN_MAX_ALARMS_PER_REQUEST,
                            LlmEngineFactory.MAX_MAX_ALARMS_PER_REQUEST));
        }
        Integer maxOutputTokens = p.getMaxOutputTokens();
        if (maxOutputTokens != null && !LlmEngineFactory.isValidMaxOutputTokens(maxOutputTokens)) {
            problems.append(problems.length() > 0 ? "; " : "")
                    .append(String.format("maxOutputTokens must be 0 (no limit) or between %d and %d",
                            LlmEngineFactory.MIN_MAX_OUTPUT_TOKENS,
                            LlmEngineFactory.MAX_MAX_OUTPUT_TOKENS));
        }
        if (problems.length() == 0) {
            return null;
        }
        return Response.status(Response.Status.BAD_REQUEST)
                .entity("Invalid LLM clustering parameters: " + problems)
                .build();
    }

    private static void requireFinite(StringBuilder problems, String name, Double value,
                                      boolean strictlyPositive) {
        if (value == null) {
            return; // absent is fine — the factory keeps its current value
        }
        if (value.isNaN() || value.isInfinite()) {
            problems.append(problems.length() > 0 ? "; " : "")
                    .append(name).append(" must be a finite number");
        } else if (strictlyPositive && value <= 0d) {
            problems.append(problems.length() > 0 ? "; " : "")
                    .append(name).append(" must be greater than zero");
        }
    }

    private Response storeEngineParameter(EngineParameter engineParameter) throws JsonProcessingException {
        CompletableFuture<Long> future = kvStore.putAsync(KeyEnum.ENGINE.toString(),
                objectMapper.writeValueAsString(engineParameter),
                ALECRestUtils.ALEC_CONFIG);
        return Response.ok(future.join()).build();
    }

    private Response configureAndStoreLlm(EngineParameter engineParameter, Driver driver) {
        Optional<EngineFactory> llmFactoryOpt = engineFactories.stream()
                .filter(f -> "llm".equals(f.getName()))
                .findFirst();
        // getClusterFrequencyMs() is a nullable Integer ("null when unset") and
        // feeds a long setter (setClusterFrequencyMs) plus the engine's tick
        // resolution — a null NPEs and a 0/negative would set a zero-interval
        // tick. A REST save is range-checked before it gets here; null/<=0 gets
        // the engine default and anything else is clamped into range. Clamping
        // (not a 400) is deliberate: the constructor replays persisted config
        // through this path at startup and swallows any error Response, so a
        // bad persisted record must still yield a usable engine rather than
        // silently leave the wrong one running.
        Integer requestedFreq = engineParameter.getClusterFrequencyMs();
        long clusterFrequencyMs = (requestedFreq == null || requestedFreq <= 0)
                ? LlmEngineFactory.DEFAULT_CLUSTER_FREQUENCY_MS
                : Math.max(LlmEngineFactory.MIN_CLUSTER_FREQUENCY_MS,
                        Math.min(LlmEngineFactory.MAX_CLUSTER_FREQUENCY_MS, requestedFreq.longValue()));
        // Same reasoning for the request timeout and alarm cap: a REST save is
        // range-checked before it gets here, so only a persisted record replayed
        // at startup can be absent (written before these settings existed) or
        // out of range. Fall back to the default rather than fail the engine.
        Integer requestedTimeout = engineParameter.getRequestTimeoutSeconds();
        int requestTimeoutSeconds =
                (requestedTimeout == null || !LlmEngineFactory.isValidRequestTimeoutSeconds(requestedTimeout))
                        ? LlmEngineFactory.DEFAULT_REQUEST_TIMEOUT_SECONDS
                        : requestedTimeout;
        Integer requestedMaxAlarms = engineParameter.getMaxAlarmsPerRequest();
        int maxAlarmsPerRequest =
                (requestedMaxAlarms == null || !LlmEngineFactory.isValidMaxAlarmsPerRequest(requestedMaxAlarms))
                        ? LlmEngineFactory.DEFAULT_MAX_ALARMS_PER_REQUEST
                        : requestedMaxAlarms;
        Integer requestedMaxOutputTokens = engineParameter.getMaxOutputTokens();
        int maxOutputTokens =
                (requestedMaxOutputTokens == null
                        || !LlmEngineFactory.isValidMaxOutputTokens(requestedMaxOutputTokens))
                        ? LlmEngineFactory.DEFAULT_MAX_OUTPUT_TOKENS
                        : requestedMaxOutputTokens;

        if (llmFactoryOpt.isPresent()) {
            LlmEngineFactory factory = (LlmEngineFactory) llmFactoryOpt.get().getEngineFactory();
            factory.setClusterFrequencyMs(clusterFrequencyMs);
            factory.setClusterPrompt(engineParameter.getClusterPrompt());
            factory.setRequestTimeoutSeconds(requestTimeoutSeconds);
            factory.setMaxAlarmsPerRequest(maxAlarmsPerRequest);
            factory.setMaxOutputTokens(maxOutputTokens);
            driver.setEngineFactory(llmFactoryOpt.get().getEngineFactory());
            Response response = driverInit(driver);
            if (response != null) {
                return response;
            }
        } else {
            LOG.info("LLM clustering selected but the engine/llm bundle is not installed yet; "
                    + "persisting settings — the engine will activate when the bundle is present.");
        }
        try {
            return storeEngineParameter(EngineParameterImpl.newBuilder()
                    .engineName("llm")
                    .clusterFrequencyMs((int) clusterFrequencyMs)
                    .clusterPrompt(engineParameter.getClusterPrompt())
                    .requestTimeoutSeconds(requestTimeoutSeconds)
                    .maxAlarmsPerRequest(maxAlarmsPerRequest)
                    .maxOutputTokens(maxOutputTokens)
                    .build());
        } catch (JsonProcessingException e) {
            return ALECRestUtils.somethingWentWrong(e);
        }
    }

    private Response configureAndStoreDBScan(EngineParameter engineParameter, Driver driver, DBScanEngineFactory dbScanEngineFactory) {
        Response invalid = validateDbscanParameters(engineParameter);
        if (invalid != null) {
            return invalid;
        }
        dbScanEngineFactory.setAlpha(engineParameter.getAlpha());
        dbScanEngineFactory.setBeta(engineParameter.getBeta());
        dbScanEngineFactory.setEpsilon(engineParameter.getEpsilon());
        dbScanEngineFactory.setDistanceMeasureFactoryName(engineParameter.getDistanceMeasureName());
        // Hellinger-specific tunables: only apply when the caller actually
        // supplied them. EngineParameter#getHellingerW/Bias deliberately return
        // null (no default substitution) when the save omits them, so an
        // omitting save preserves the factory's current values instead of
        // silently resetting an operator's tuned ones.
        if (engineParameter.getHellingerW() != null) {
            dbScanEngineFactory.setHellingerW(engineParameter.getHellingerW());
        }
        if (engineParameter.getHellingerBias() != null) {
            dbScanEngineFactory.setHellingerBias(engineParameter.getHellingerBias());
        }
        driver.setEngineFactory(dbScanEngineFactory);
        Response response = driverInit(driver);
        if(response != null) {
            return response;
        }
        try {
            return storeEngineParameter(EngineParameterImpl.newBuilder()
                    .alpha(dbScanEngineFactory.getAlpha())
                    .beta(dbScanEngineFactory.getBeta())
                    .epsilon(dbScanEngineFactory.getEpsilon())
                    .hellingerW(dbScanEngineFactory.getHellingerW())
                    .hellingerBias(dbScanEngineFactory.getHellingerBias())
                    .distanceMeasureName(dbScanEngineFactory.getDistanceMeasureFactoryName())
                    .engineName(dbScanEngineFactory.getName())
                    .build());
        } catch (JsonProcessingException e) {
            return ALECRestUtils.somethingWentWrong(e);
        }
    }

    @Override
    public Response reEvaluateAllOpenAlarms() {
        Response failure = driverInit(driver);
        if (failure != null) {
            return failure;
        }
        return Response.ok("Engine driver re-initialized; current alarms re-evaluated").build();
    }

    private Response driverInit(Driver driver) {
        driver.destroy();
        CompletableFuture<Void> future = driver.initAsync();
        try {
            future.get();
        } catch (InterruptedException e) {
            LOG.error("Engine creation interrupted", e);
            Thread.currentThread().interrupt();
            return ALECRestUtils.somethingWentWrong(e);
        } catch (ExecutionException e) {
            LOG.error("Engine creation failed", e.getCause());
            return ALECRestUtils.somethingWentWrong(e);
        } catch (CancellationException e) {
            // A later destroy or initialization replaced this initialization
            LOG.warn("Engine creation was replaced by a later destroy or initialization");
            return ALECRestUtils.somethingWentWrong(e);
        }

        return null;
    }
}
