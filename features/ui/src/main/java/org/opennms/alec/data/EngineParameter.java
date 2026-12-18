package org.opennms.alec.data;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

@JsonDeserialize(builder = EngineParameterImpl.Builder.class)
@JsonPropertyOrder({"engineName", "distanceMeasureName", "alpha", "beta", "epsilon",
        "hellingerW", "hellingerBias", "remoteUri", "token", "remote",
        "clusterFrequencyMs", "clusterPrompt", "requestTimeoutSeconds", "maxAlarmsPerRequest",
        "maxOutputTokens"})
public interface EngineParameter {
    Double getAlpha();

    Double getBeta();

    Double getEpsilon();

    Double getHellingerW();

    Double getHellingerBias();

    String getDistanceMeasureName();

    String getEngineName();

    String getRemoteUri();

    String getToken();

    boolean isRemote();

    /**
     * For the LLM-based clustering engine ({@code engineName == "llm"}): how
     * often, in milliseconds, ALEC asks the LLM to re-cluster alarms. Null for
     * other engines.
     */
    Integer getClusterFrequencyMs();

    /**
     * For the LLM-based clustering engine: the operator-editable prompt that
     * frames the clustering request. Blank/null means the engine uses its
     * built-in default. Null for other engines.
     */
    String getClusterPrompt();

    /**
     * For the LLM-based clustering engine: how long, in seconds, ALEC waits for
     * the LLM to answer one clustering request. Null means the engine default.
     */
    Integer getRequestTimeoutSeconds();

    /**
     * For the LLM-based clustering engine: the most alarms sent in one
     * clustering request. Null means the engine default.
     */
    Integer getMaxAlarmsPerRequest();

    /**
     * For the LLM-based clustering engine: the output token limit sent with a
     * clustering request. 0 sends none; null means the engine default.
     */
    Integer getMaxOutputTokens();
}
