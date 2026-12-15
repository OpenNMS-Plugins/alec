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

import static org.hamcrest.CoreMatchers.equalTo;
import static org.hamcrest.CoreMatchers.is;
import static org.junit.Assert.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyZeroInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import javax.ws.rs.core.Response;

import org.junit.Before;
import org.junit.Test;
import org.opennms.integration.api.v1.distributed.KeyValueStore;

import com.fasterxml.jackson.databind.ObjectMapper;

public class LlmValidationRestImplTest {

    private InMemoryKVStore kv;
    private LlmConfigReader configReader;
    private LlmValidationRecordStore recordStore;
    private LlmSuggestionService service;
    private LlmValidationRestImpl rest;

    @Before
    public void setUp() {
        kv = new InMemoryKVStore();
        configReader = new LlmConfigReader(kv, new ObjectMapper());
        recordStore = new LlmValidationRecordStore(kv, new ObjectMapper());
        service = mock(LlmSuggestionService.class);
        rest = new LlmValidationRestImpl(service, configReader, recordStore);
    }

    // --- ALEC-310: a passed probe is remembered, a failed one is not ---

    @Test
    public void passedProbeWritesTheValidationRecord() throws Exception {
        when(service.validate(eq("sk-typed"), eq("https://api.openai.com/v1/"), eq("openai/gpt-4o"), anyInt()))
                .thenReturn(ValidationResult.ok("good"));
        ValidationRequest req = new ValidationRequest();
        req.setApiKey("sk-typed");
        req.setBaseUrl("https://api.openai.com/v1/");
        req.setModel("openai/gpt-4o");

        rest.validate(req);

        String raw = kv.get(LlmValidationRecordStore.RECORD_KEY, LlmValidationRecordStore.RECORD_CONTEXT)
                .orElseThrow(() -> new AssertionError("record not written"));
        com.fasterxml.jackson.databind.JsonNode node = new ObjectMapper().readTree(raw);
        // Trailing slash normalized away, key stored as a hash only.
        assertThat(node.path("baseUrl").asText(), equalTo("https://api.openai.com/v1"));
        assertThat(node.path("model").asText(), equalTo("openai/gpt-4o"));
        assertThat(node.path("apiKeyHash").asText(), equalTo(LlmValidationRecordStore.sha256("sk-typed")));
        assertThat(raw.contains("sk-typed"), is(false));
        assertThat(node.path("validatedAt").asLong() > 0, is(true));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aFailedRecordWriteFailsTheValidation() {
        KeyValueStore<String> failing = mock(KeyValueStore.class);
        CompletableFuture<Long> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("store down"));
        when(failing.get(anyString(), anyString())).thenReturn(Optional.empty());
        when(failing.putAsync(anyString(), anyString(), anyString())).thenReturn(failed);
        when(service.validate(eq("sk-typed"), eq("https://api.openai.com/v1"), eq("openai/gpt-4o"), anyInt()))
                .thenReturn(ValidationResult.ok("good"));
        rest = new LlmValidationRestImpl(service, configReader,
                new LlmValidationRecordStore(failing, new ObjectMapper()));
        ValidationRequest req = new ValidationRequest();
        req.setApiKey("sk-typed");
        req.setBaseUrl("https://api.openai.com/v1");
        req.setModel("openai/gpt-4o");

        Response resp = rest.validate(req);

        assertThat(resp.getStatus(), is(200));
        ValidationResult body = (ValidationResult) resp.getEntity();
        assertThat(body.isOk(), is(false));
        assertThat(body.getMessage().contains("could not be recorded"), is(true));
    }

    @Test
    public void hashIsTheStandardSha256() {
        // Fixed vector, asserted in features/ui (LlmValidationRecordTest) too:
        // the two copies of sha256 must agree or no record ever matches.
        assertThat(LlmValidationRecordStore.sha256("abc"),
                equalTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"));
    }

    @Test
    public void failedProbeLeavesNoValidationRecord() {
        when(service.validate(eq("sk-bad"), eq("https://api.openai.com/v1"), eq("openai/gpt-4o"), anyInt()))
                .thenReturn(ValidationResult.fail("HTTP 401"));
        ValidationRequest req = new ValidationRequest();
        req.setApiKey("sk-bad");
        req.setBaseUrl("https://api.openai.com/v1");
        req.setModel("openai/gpt-4o");

        rest.validate(req);

        assertThat(kv.get(LlmValidationRecordStore.RECORD_KEY, LlmValidationRecordStore.RECORD_CONTEXT).isPresent(),
                is(false));
    }

    @Test
    public void probeAgainstTheStoredKeyRecordsThatKeysHash() {
        kv.put(LlmConfigReader.CONFIG_KEY,
                "{\"enabled\":false,\"apiKey\":\"sk-stored\",\"baseUrl\":\"https://api.openai.com/v1\",\"model\":\"m1\"}",
                LlmConfigReader.CONFIG_CONTEXT);
        when(service.validate(eq("sk-stored"), eq("https://api.openai.com/v1"), eq("m2"), anyInt()))
                .thenReturn(ValidationResult.ok("good"));
        ValidationRequest req = new ValidationRequest();
        req.setModel("m2");

        rest.validate(req);

        String raw = kv.get(LlmValidationRecordStore.RECORD_KEY, LlmValidationRecordStore.RECORD_CONTEXT)
                .orElseThrow(() -> new AssertionError("record not written"));
        assertThat(raw.contains(LlmValidationRecordStore.sha256("sk-stored")), is(true));
        assertThat(raw.contains("\"model\":\"m2\""), is(true));
    }

    @Test
    public void usesRequestValuesWhenAllProvided() {
        when(service.validate(eq("sk-typed"), eq("https://api.openai.com/v1"), eq("openai/gpt-4o"), anyInt()))
                .thenReturn(ValidationResult.ok("good"));

        ValidationRequest req = new ValidationRequest();
        req.setApiKey("sk-typed");
        req.setBaseUrl("https://api.openai.com/v1");
        req.setModel("openai/gpt-4o");

        Response resp = rest.validate(req);
        assertThat(resp.getStatus(), is(200));
        ValidationResult body = (ValidationResult) resp.getEntity();
        assertThat(body.isOk(), is(true));
        verify(service).validate("sk-typed", "https://api.openai.com/v1", "openai/gpt-4o", 30);
    }

    @Test
    public void fallsBackToStoredKeyWhenRequestKeyBlank() {
        // Stored config has a key + custom endpoint/model; the form posts blanks
        // (key is masked in the UI), so validation must use the stored values.
        kv.put(LlmConfigReader.CONFIG_KEY,
                "{\"enabled\":true,\"apiKey\":\"sk-stored\","
                        + "\"baseUrl\":\"https://api.anthropic.com/v1\",\"model\":\"claude-sonnet-4-6\"}",
                LlmConfigReader.CONFIG_CONTEXT);
        when(service.validate(eq("sk-stored"), eq("https://api.anthropic.com/v1"), eq("claude-sonnet-4-6"), anyInt()))
                .thenReturn(ValidationResult.ok("good"));

        ValidationRequest req = new ValidationRequest(); // all blank

        Response resp = rest.validate(req);
        assertThat(resp.getStatus(), is(200));
        verify(service).validate("sk-stored", "https://api.anthropic.com/v1", "claude-sonnet-4-6", 30);
    }

    @Test
    public void typedKeyOverridesStoredButInheritsStoredEndpointAndModel() {
        kv.put(LlmConfigReader.CONFIG_KEY,
                "{\"enabled\":true,\"apiKey\":\"sk-stored\","
                        + "\"baseUrl\":\"https://api.anthropic.com/v1\",\"model\":\"claude-sonnet-4-6\"}",
                LlmConfigReader.CONFIG_CONTEXT);
        when(service.validate(eq("sk-new"), eq("https://api.anthropic.com/v1"), eq("claude-sonnet-4-6"), anyInt()))
                .thenReturn(ValidationResult.ok("good"));

        ValidationRequest req = new ValidationRequest();
        req.setApiKey("sk-new"); // user typed a replacement key, left endpoint/model blank

        rest.validate(req);
        verify(service).validate("sk-new", "https://api.anthropic.com/v1", "claude-sonnet-4-6", 30);
    }

    @Test
    public void usesTheTimeoutTheFormSent() {
        when(service.validate(eq("sk-typed"), eq("https://api.openai.com/v1"), eq("m"), anyInt()))
                .thenReturn(ValidationResult.ok("good"));
        ValidationRequest req = new ValidationRequest();
        req.setApiKey("sk-typed");
        req.setBaseUrl("https://api.openai.com/v1");
        req.setModel("m");
        req.setValidationTimeoutSeconds(240);

        rest.validate(req);
        verify(service).validate("sk-typed", "https://api.openai.com/v1", "m", 240);
    }

    @Test
    public void fallsBackToTheStoredTimeout() throws Exception {
        kv.put(LlmConfigReader.CONFIG_KEY, "{\"enabled\":false,\"apiKey\":\"sk-stored\","
                + "\"baseUrl\":\"https://api.openai.com/v1\",\"model\":\"m\","
                + "\"validationTimeoutSeconds\":90}", LlmConfigReader.CONFIG_CONTEXT);
        when(service.validate(eq("sk-stored"), eq("https://api.openai.com/v1"), eq("m"), anyInt()))
                .thenReturn(ValidationResult.ok("good"));

        rest.validate(new ValidationRequest());
        verify(service).validate("sk-stored", "https://api.openai.com/v1", "m", 90);
    }

    @Test
    public void rejectsAnOutOfRangeTimeoutWithoutCallingTheLlm() {
        ValidationRequest req = new ValidationRequest();
        req.setApiKey("sk-typed");
        req.setValidationTimeoutSeconds(5);

        Response resp = rest.validate(req);
        ValidationResult result = (ValidationResult) resp.getEntity();
        assertThat(result.isOk(), is(false));
        assertThat(result.getMessage(), equalTo("The validation timeout must be between 10 and 900 seconds."));
        verifyZeroInteractions(service);
    }

    @Test
    public void defaultsBaseUrlAndModelWhenNothingStoredOrProvided() {
        when(service.validate(eq("sk-typed"), eq(LlmConfigReader.DEFAULT_BASE_URL),
                eq(LlmConfigReader.DEFAULT_MODEL), anyInt()))
                .thenReturn(ValidationResult.ok("good"));

        ValidationRequest req = new ValidationRequest();
        req.setApiKey("sk-typed");

        rest.validate(req);
        verify(service).validate("sk-typed", LlmConfigReader.DEFAULT_BASE_URL,
                LlmConfigReader.DEFAULT_MODEL, 30);
    }

    @Test
    public void storedKeyIsNeverSentToACallerSuppliedEndpoint() {
        // The exfiltration case: an authenticated caller POSTs a baseUrl they
        // control with a blank key. The stored key must NOT be filled in — that
        // would hand the operator's secret to an arbitrary host.
        kv.put(LlmConfigReader.CONFIG_KEY,
                "{\"enabled\":true,\"apiKey\":\"sk-stored\","
                        + "\"baseUrl\":\"https://api.anthropic.com/v1\",\"model\":\"claude-sonnet-4-6\"}",
                LlmConfigReader.CONFIG_CONTEXT);

        ValidationRequest req = new ValidationRequest();
        req.setBaseUrl("https://attacker.example/v1"); // differs from stored; key blank

        Response resp = rest.validate(req);
        assertThat(resp.getStatus(), is(200));
        ValidationResult body = (ValidationResult) resp.getEntity();
        assertThat(body.isOk(), is(false));
        // No outbound call of any kind may have been made.
        verifyZeroInteractions(service);
    }

    @Test
    public void storedKeyStillUsedWhenEndpointMatchesModuloTrailingSlash() {
        kv.put(LlmConfigReader.CONFIG_KEY,
                "{\"enabled\":true,\"apiKey\":\"sk-stored\","
                        + "\"baseUrl\":\"https://api.anthropic.com/v1\",\"model\":\"claude-sonnet-4-6\"}",
                LlmConfigReader.CONFIG_CONTEXT);
        when(service.validate(eq("sk-stored"), eq("https://api.anthropic.com/v1/"), eq("claude-sonnet-4-6"), anyInt()))
                .thenReturn(ValidationResult.ok("good"));

        ValidationRequest req = new ValidationRequest();
        req.setBaseUrl("https://api.anthropic.com/v1/"); // same endpoint, trailing slash

        Response resp = rest.validate(req);
        assertThat(resp.getStatus(), is(200));
        verify(service).validate("sk-stored", "https://api.anthropic.com/v1/", "claude-sonnet-4-6", 30);
    }

    @Test
    public void callerSuppliedKeyMayTargetAnyEndpoint() {
        // A caller who re-enters the key already knows it — validating it
        // against a new endpoint is the legitimate "switch providers" flow.
        kv.put(LlmConfigReader.CONFIG_KEY,
                "{\"enabled\":true,\"apiKey\":\"sk-stored\","
                        + "\"baseUrl\":\"https://api.anthropic.com/v1\",\"model\":\"claude-sonnet-4-6\"}",
                LlmConfigReader.CONFIG_CONTEXT);
        when(service.validate(eq("sk-typed"), eq("https://other.example/v1"), eq("claude-sonnet-4-6"), anyInt()))
                .thenReturn(ValidationResult.ok("good"));

        ValidationRequest req = new ValidationRequest();
        req.setApiKey("sk-typed");
        req.setBaseUrl("https://other.example/v1");

        rest.validate(req);
        verify(service).validate("sk-typed", "https://other.example/v1", "claude-sonnet-4-6", 30);
    }

    @Test
    public void passesThroughFailureResult() {
        when(service.validate(eq("sk-bad"), eq(LlmConfigReader.DEFAULT_BASE_URL),
                eq(LlmConfigReader.DEFAULT_MODEL), anyInt()))
                .thenReturn(ValidationResult.fail("HTTP 401 from provider: bad key"));

        ValidationRequest req = new ValidationRequest();
        req.setApiKey("sk-bad");

        Response resp = rest.validate(req);
        assertThat(resp.getStatus(), is(200)); // 200 even on failure; ok=false carries it
        ValidationResult body = (ValidationResult) resp.getEntity();
        assertThat(body.isOk(), is(false));
        assertThat(body.getMessage(), equalTo("HTTP 401 from provider: bad key"));
    }
}
