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

import java.util.Objects;
import java.util.Optional;

import javax.ws.rs.core.Response;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class LlmValidationRestImpl implements LlmValidationRest {

    private static final Logger LOG = LoggerFactory.getLogger(LlmValidationRestImpl.class);

    private final LlmSuggestionService suggestionService;
    private final LlmConfigReader configReader;
    private final LlmValidationRecordStore recordStore;

    public LlmValidationRestImpl(LlmSuggestionService suggestionService, LlmConfigReader configReader,
                                 LlmValidationRecordStore recordStore) {
        this.suggestionService = Objects.requireNonNull(suggestionService);
        this.configReader = Objects.requireNonNull(configReader);
        this.recordStore = Objects.requireNonNull(recordStore);
    }

    @Override
    public Response validate(ValidationRequest request) {
        ValidationRequest req = request == null ? new ValidationRequest() : request;
        Optional<LlmConfigReader.Config> stored = configReader.read();

        // Endpoint/model: use what the form sent, else the persisted value.
        String storedUrl = stored.map(LlmConfigReader.Config::getBaseUrl)
                .orElse(LlmConfigReader.DEFAULT_BASE_URL);
        String baseUrl = firstNonBlank(req.getBaseUrl(), storedUrl);
        String model = firstNonBlank(req.getModel(),
                stored.map(LlmConfigReader.Config::getModel).orElse(LlmConfigReader.DEFAULT_MODEL));

        // The key: a blank key in the request means "use the one already
        // stored" so the UI can validate without re-sending the secret — but
        // ONLY when the target endpoint is the one the key was saved with.
        // Falling back to the stored key for a caller-supplied endpoint would
        // let any authenticated REST caller exfiltrate the operator's key by
        // pointing "validation" at a host they control.
        String requestKey = req.getApiKey() == null ? "" : req.getApiKey().trim();
        String apiKey;
        if (!requestKey.isEmpty()) {
            apiKey = requestKey;
        } else if (sameEndpoint(baseUrl, storedUrl)) {
            apiKey = stored.map(LlmConfigReader.Config::getApiKey).orElse("");
        } else {
            return Response.ok().entity(ValidationResult.fail(
                    "The endpoint differs from the saved one — re-enter the API key to validate "
                            + "a new endpoint. (The stored key is only ever sent to the endpoint "
                            + "it was saved with.)")).build();
        }

        // The timeout the form sent (it is tested before it is saved), else the
        // stored one.
        int timeoutSeconds;
        Integer requestedTimeout = req.getValidationTimeoutSeconds();
        if (requestedTimeout == null) {
            timeoutSeconds = stored.map(LlmConfigReader.Config::getValidationTimeoutSeconds)
                    .orElse(LlmSuggestionService.DEFAULT_VALIDATION_TIMEOUT_SECONDS);
        } else if (LlmSuggestionServiceImpl.isValidRequestTimeoutSeconds(requestedTimeout)) {
            timeoutSeconds = requestedTimeout;
        } else {
            return Response.ok().entity(ValidationResult.fail(String.format(
                    "The validation timeout must be between %d and %d seconds.",
                    LlmSuggestionServiceImpl.MIN_REQUEST_TIMEOUT_SECONDS,
                    LlmSuggestionServiceImpl.MAX_REQUEST_TIMEOUT_SECONDS))).build();
        }

        // Never log the key; the result message is key-free by construction.
        LOG.debug("Validating LLM config: baseUrl={}, model={}, keyProvided={}, timeout={}s",
                baseUrl, model, !apiKey.isEmpty(), timeoutSeconds);

        ValidationResult result = suggestionService.validate(apiKey, baseUrl, model, timeoutSeconds);
        if (result.isOk()) {
            // The server's own memory that THIS combination works: the
            // configuration and engine endpoints compare it against what is
            // being saved before letting an LLM feature be enabled.
            // A probe that cannot be remembered cannot enable anything, so it
            // is reported as failed rather than as a pass that does not stick.
            if (!recordStore.record(baseUrl, model, apiKey)) {
                result = ValidationResult.fail("The LLM answered, but the validation could not be "
                        + "recorded — try Validate key again.");
            }
        }
        return Response.ok().entity(result).build();
    }

    /** Endpoint equality for the stored-key rule: trim + ignore trailing slashes. */
    static boolean sameEndpoint(String a, String b) {
        return LlmValidationRecordStore.normalizeUrl(a).equals(LlmValidationRecordStore.normalizeUrl(b));
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.trim().isEmpty()) {
            return a.trim();
        }
        return b == null ? "" : b;
    }
}
