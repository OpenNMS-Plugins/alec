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

package org.opennms.alec.rest;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import javax.ws.rs.core.Response;

import org.opennms.alec.data.LlmConfig;
import org.opennms.alec.data.LlmConfigImpl;
import org.opennms.alec.data.LlmConfigStatus;
import org.opennms.alec.data.LlmValidationRecord;
import org.opennms.alec.data.KeyEnum;
import org.opennms.integration.api.v1.distributed.KeyValueStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

public class LlmRestImpl implements LlmRest {

    private static final Logger LOG = LoggerFactory.getLogger(LlmRestImpl.class);

    private final ObjectMapper objectMapper;
    private final KeyValueStore<String> kvStore;

    public LlmRestImpl(KeyValueStore<String> kvStore) {
        this.kvStore = kvStore;
        this.objectMapper = new ObjectMapper();
    }

    @Override
    public Response getConfiguration() {
        LOG.debug("Get LLM configuration");
        try {
            LlmConfig persisted = readPersisted().orElse(null);
            return Response.ok().entity(LlmConfigStatus.from(persisted, isValidated(persisted))).build();
        } catch (JsonProcessingException e) {
            return configIoError(e);
        }
    }

    @Override
    public Response setConfiguration(LlmConfig request) {
        // Never log the request object as-is — it carries the API key.
        // LlmConfigImpl#toString masks it, but defend in depth anyway.
        LOG.debug("Set LLM configuration: enabled={}, providingNewKey={}, clearApiKey={}",
                request != null && request.isEnabled(),
                request != null && request.getApiKey() != null && !request.getApiKey().isEmpty(),
                request != null && request.isClearApiKey());

        if (request == null) {
            return Response.status(Response.Status.BAD_REQUEST).entity("Missing request body").build();
        }
        Integer rcaTimeout = request.getRcaRequestTimeoutSeconds();
        if (rcaTimeout != null && !LlmConfigImpl.isValidRcaRequestTimeoutSeconds(rcaTimeout)) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(String.format("rcaRequestTimeoutSeconds must be between %d and %d",
                            LlmConfigImpl.MIN_RCA_REQUEST_TIMEOUT_SECONDS,
                            LlmConfigImpl.MAX_RCA_REQUEST_TIMEOUT_SECONDS))
                    .build();
        }
        Integer validationTimeout = request.getValidationTimeoutSeconds();
        if (validationTimeout != null && !LlmConfigImpl.isValidValidationTimeoutSeconds(validationTimeout)) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(String.format("validationTimeoutSeconds must be between %d and %d",
                            LlmConfigImpl.MIN_RCA_REQUEST_TIMEOUT_SECONDS,
                            LlmConfigImpl.MAX_RCA_REQUEST_TIMEOUT_SECONDS))
                    .build();
        }
        Integer rcaMaxOutputTokens = request.getRcaMaxOutputTokens();
        if (rcaMaxOutputTokens != null && !LlmConfigImpl.isValidRcaMaxOutputTokens(rcaMaxOutputTokens)) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(String.format("rcaMaxOutputTokens must be 0 (no limit) or between %d and %d",
                            LlmConfigImpl.MIN_RCA_MAX_OUTPUT_TOKENS,
                            LlmConfigImpl.MAX_RCA_MAX_OUTPUT_TOKENS))
                    .build();
        }

        try {
            LlmConfig existing = readPersisted().orElse(null);
            LlmConfig merged = merge(existing, request);
            // Validation: the documented invariant is that the feature cannot be
            // enabled until endpoint, model AND key are all present. Enforce all
            // three here (not just the key) — merge() cannot produce a config
            // that is enabled yet unusable, whatever partial body was POSTed.
            if (merged.isEnabled()) {
                StringBuilder missing = new StringBuilder();
                if (isBlank(merged.getApiKey())) {
                    missing.append("an API key");
                }
                if (isBlank(merged.getBaseUrl())) {
                    missing.append(missing.length() > 0 ? ", " : "").append("an endpoint URL");
                }
                if (isBlank(merged.getModel())) {
                    missing.append(missing.length() > 0 ? ", " : "").append("a model");
                }
                if (missing.length() > 0) {
                    return Response.status(Response.Status.BAD_REQUEST)
                            .entity("Cannot enable LLM integration without " + missing)
                            .build();
                }
            }
            // ALEC-310: the endpoint/model/key must have passed "Validate key"
            // — the record is the server's own memory of a successful probe, so
            // a UI cannot claim it. Compared against the MERGED config so a
            // changed key (or a stored key validated with another endpoint)
            // does not ride on an older validation.
            boolean validated = isValidated(merged);
            if (merged.isEnabled() && !validated) {
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity("Cannot enable LLM Root Cause Analysis: the LLM configuration has not been "
                                + "validated — use Validate key on the LLM Setup tab first")
                        .build();
            }
            // A running LLM engine reads this configuration on every pass without
            // looking at the record, so while the stored engine is "llm" a key
            // that is cleared or not validated must not get in: a new key would
            // start going out right away, and a cleared one would stop
            // clustering silently with the engine still shown as "llm".
            if ((request.isClearApiKey() || !validated) && isLlmEngineStored()) {
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity("Cannot save an LLM configuration that is "
                                + (request.isClearApiKey() ? "cleared" : "not validated")
                                + " while LLM-based clustering is selected — switch the correlation "
                                + "engine to Clustering, or use Validate key on the LLM Setup tab first")
                        .build();
            }
            if (request.isClearApiKey()) {
                // Erasing the key erases the memory of its validation too: the
                // record holds the endpoint/model and the key's hash, and a
                // cleared key must leave no trace. The UI tells the user to
                // move to the non-LLM options (the engine endpoint refuses the
                // LLM engine without a validated configuration).
                kvStore.delete(KeyEnum.LLM_VALIDATION.toString(), ALECRestUtils.ALEC_CONFIG);
                validated = false;
            }
            persist(merged);
            return Response.ok().entity(LlmConfigStatus.from(merged, validated)).build();
        } catch (JsonProcessingException e) {
            return configIoError(e);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /**
     * 500 for a config (de)serialization failure. Deliberately NOT
     * {@link ALECRestUtils#somethingWentWrong}: Jackson exception messages embed
     * a snippet of the source document — here the persisted config blob, which
     * contains the API key — so neither the response body nor the log line may
     * carry {@code e.getMessage()}. {@code getOriginalMessage()} excludes the
     * location/source part.
     */
    private static Response configIoError(JsonProcessingException e) {
        LOG.error("LLM config (de)serialization failed: {}", e.getOriginalMessage());
        return Response.serverError()
                .entity("The stored LLM configuration could not be read or written")
                .build();
    }

    /**
     * Merge a POST request onto the persisted record. Rules:
     * <ul>
     *   <li>Every String field has preserve-when-absent semantics: a field that
     *       is ABSENT from the request body (null after deserialization) keeps
     *       its stored value; a field explicitly sent — including as {@code ""} —
     *       replaces it. A partial POST (e.g. {@code {"enabled":true}}) can
     *       therefore never silently wipe the endpoint/model/prompt.</li>
     *   <li>{@code clearApiKey=true} wipes the stored key (and forces enabled=false).</li>
     *   <li>A non-empty {@code apiKey} in the request replaces the stored key.</li>
     *   <li>An empty/null {@code apiKey} leaves the stored key untouched — UI can
     *       toggle the enabled flag without re-sending the secret.</li>
     *   <li>{@code enabled}/{@code autoEvaluate} are carried through from the
     *       request (booleans can't express "absent"; the UI always sends them).</li>
     *   <li>The merged result is normalized: endpoint/model/defaults are never
     *       null (blank at minimum) and a blank system prompt falls back to the
     *       built-in default — persisted records always carry concrete values.</li>
     * </ul>
     */
    static LlmConfig merge(LlmConfig existing, LlmConfig request) {
        // null = "field not provided" -> preserve stored value.
        String baseUrl = choose(request.getBaseUrl(), existing == null ? null : existing.getBaseUrl());
        String model = choose(request.getModel(), existing == null ? null : existing.getModel());
        String defaultBaseUrl = choose(request.getDefaultBaseUrl(),
                existing == null ? null : existing.getDefaultBaseUrl());
        String defaultModel = choose(request.getDefaultModel(),
                existing == null ? null : existing.getDefaultModel());
        String systemPrompt = choose(request.getSystemPrompt(),
                existing == null ? null : existing.getSystemPrompt());

        LlmConfigImpl.Builder builder = LlmConfigImpl.newBuilder()
                .autoEvaluate(request.isAutoEvaluate())
                .baseUrl(nz(baseUrl))
                .model(nz(model))
                .defaultBaseUrl(nz(defaultBaseUrl))
                .defaultModel(nz(defaultModel))
                // Blank means "use the default" so clearing the textarea in the
                // UI doesn't persist an empty system message.
                .systemPrompt(isBlank(systemPrompt) ? LlmConfigImpl.DEFAULT_SYSTEM_PROMPT : systemPrompt)
                // Request limits: the request's value when provided, else the
                // stored one; always persisted as a concrete, in-range value.
                .rcaRequestTimeoutSeconds(LlmConfigImpl.rcaRequestTimeoutOrDefault(
                        request.getRcaRequestTimeoutSeconds() != null
                                ? request.getRcaRequestTimeoutSeconds()
                                : existing == null ? null : existing.getRcaRequestTimeoutSeconds()))
                .rcaMaxOutputTokens(LlmConfigImpl.rcaMaxOutputTokensOrDefault(
                        request.getRcaMaxOutputTokens() != null
                                ? request.getRcaMaxOutputTokens()
                                : existing == null ? null : existing.getRcaMaxOutputTokens()))
                .validationTimeoutSeconds(LlmConfigImpl.validationTimeoutOrDefault(
                        request.getValidationTimeoutSeconds() != null
                                ? request.getValidationTimeoutSeconds()
                                : existing == null ? null : existing.getValidationTimeoutSeconds()));

        if (request.isClearApiKey()) {
            // Clearing the key disables the integration but preserves the user's
            // autoEvaluate / endpoint / model preferences (and recorded defaults)
            // so re-enabling later doesn't surprise them. The endpoint/model/
            // prompt were already applied to the builder above with preserve-
            // when-absent semantics; carry the token budgets through too.
            return builder
                    .enabled(false)
                    .dailyTokenLimit(request.getDailyTokenLimit())
                    .monthlyTokenLimit(request.getMonthlyTokenLimit())
                    .apiKey(null)
                    .build();
        }

        String requestKey = request.getApiKey();
        if (requestKey != null && !requestKey.isEmpty()) {
            builder.apiKey(requestKey);
        } else if (existing != null) {
            builder.apiKey(existing.getApiKey());
        }
        // Token budgets are primitive longs (can't express "absent"); the UI
        // always submits the current values, so carry them through like the
        // enabled/autoEvaluate flags.
        builder.dailyTokenLimit(request.getDailyTokenLimit());
        builder.monthlyTokenLimit(request.getMonthlyTokenLimit());
        return builder.enabled(request.isEnabled()).build();
    }

    /** Request value when provided (non-null, "" counts as provided), else stored. */
    private static String choose(String requested, String storedValue) {
        return requested != null ? requested : storedValue;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /**
     * Is {@code config} the endpoint/model/key combination that last passed
     * "Validate key"? See {@link LlmValidationRecord}. False for a null config.
     */
    private boolean isValidated(LlmConfig config) {
        return config != null
                && LlmValidationRecord.isValidated(kvStore, objectMapper, ALECRestUtils.ALEC_CONFIG, config);
    }

    /** Is LLM-based clustering the persisted engine choice? */
    private boolean isLlmEngineStored() throws JsonProcessingException {
        Optional<String> raw = kvStore.get(KeyEnum.ENGINE.toString(), ALECRestUtils.ALEC_CONFIG);
        return raw.isPresent() && "llm".equals(objectMapper.readTree(raw.get()).path("engineName").asText(""));
    }

    private Optional<LlmConfig> readPersisted() throws JsonProcessingException {
        Optional<String> raw = kvStore.get(KeyEnum.LLM_CONFIG.toString(), ALECRestUtils.ALEC_CONFIG);
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(objectMapper.readValue(raw.get(), LlmConfigImpl.class));
    }

    private void persist(LlmConfig config) throws JsonProcessingException {
        CompletableFuture<Long> future = kvStore.putAsync(KeyEnum.LLM_CONFIG.toString(),
                objectMapper.writeValueAsString(config),
                ALECRestUtils.ALEC_CONFIG);
        future.join();
    }
}
