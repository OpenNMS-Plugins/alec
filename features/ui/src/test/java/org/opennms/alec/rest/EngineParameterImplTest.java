package org.opennms.alec.rest;

import static org.hamcrest.CoreMatchers.equalTo;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.junit.Assert.assertThat;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.opennms.alec.data.EngineParameter;
import org.opennms.alec.data.EngineParameterImpl;
import org.opennms.alec.engine.dbscan.DBScanEngine;
import org.opennms.alec.engine.dbscan.HellingerDistanceMeasure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

@RunWith(JUnit4.class)
public class EngineParameterImplTest {

    private static final Logger LOG = LoggerFactory.getLogger(EngineParameterImplTest.class);
    private ObjectMapper objectMapper;

    @Before
    public void setUp() {
        objectMapper = new ObjectMapper();
    }

    @Test
    public void serializeSimpleString() throws JsonProcessingException {
        EngineParameter parameter = EngineParameterImpl.newBuilder()
                .alpha(1d)
                .beta(2d)
                .epsilon(3d)
                .distanceMeasureName("test")
                .engineName("dbscan")
                .build();
        String json = objectMapper.writeValueAsString(parameter);
        LOG.info("Serializing a plain String: {}", json);

        assertThat(json, equalTo("{\"engineName\":\"dbscan\",\"distanceMeasureName\":\"test\",\"alpha\":1.0,\"beta\":2.0,\"epsilon\":3.0,\"hellingerW\":null,\"hellingerBias\":null,\"remoteUri\":null,\"token\":null,\"remote\":false,\"clusterFrequencyMs\":null,\"clusterPrompt\":null,\"requestTimeoutSeconds\":null,\"maxAlarmsPerRequest\":null,\"maxOutputTokens\":null}"));
    }

    @Test
    public void deserializeSimpleStringBuilder() throws JsonProcessingException {
        String json = "{\"alpha\":1.0,\"beta\":2.0,\"epsilon\":3.0,\"distanceMeasureName\":\"test\",\"engineName\":\"dbscan\"}";
        EngineParameter engineParameter = objectMapper.readValue(json, EngineParameter.class);
        LOG.info("Deserialize parameter: {}", engineParameter.toString());

        assertThat(1d, equalTo(engineParameter.getAlpha()));
        assertThat(2d, equalTo(engineParameter.getBeta()));
        assertThat(3d, equalTo(engineParameter.getEpsilon()));
        assertThat("test", equalTo(engineParameter.getDistanceMeasureName()));
        assertThat("dbscan", equalTo(engineParameter.getEngineName()));
    }

    @Test
    public void deserializeDefaultStringBuilder() throws JsonProcessingException {
        String json = "{\"engineName\":\"dbscan\"}";
        EngineParameter engineParameter = objectMapper.readValue(json, EngineParameter.class);
        LOG.info("Deserialize parameter: {}", engineParameter.toString());

        assertThat(DBScanEngine.DEFAULT_ALPHA, equalTo(engineParameter.getAlpha()));
        assertThat(DBScanEngine.DEFAULT_BETA, equalTo(engineParameter.getBeta()));
        // The DBScan default distance measure is "hellinger" — its default
        // epsilon (150.0) flows through getEpsilon()'s fallback now. Prior
        // to ALEC-296 the default was "alarminspaceandtimedistance", which
        // didn't match any switch case in getEpsilon() and so returned null
        // by coincidence; that older expectation was relying on a no-match
        // fallthrough rather than an intentional null.
        assertThat(HellingerDistanceMeasure.DEFAULT_EPSILON, equalTo(engineParameter.getEpsilon()));
        assertThat(DBScanEngine.DEFAULT_DISTANCE_MEASURE, equalTo(engineParameter.getDistanceMeasureName()));
        assertThat("dbscan", equalTo(engineParameter.getEngineName()));
    }

    @Test
    public void deserializeDefaultHellingerStringBuilder() throws JsonProcessingException {
        String json = "{\"engineName\":\"dbscan\",\"distanceMeasureName\":\"hellinger\"}";
        EngineParameter engineParameter = objectMapper.readValue(json, EngineParameter.class);
        LOG.info("Deserialize parameter: {}", engineParameter.toString());

        assertThat(DBScanEngine.DEFAULT_ALPHA, equalTo(engineParameter.getAlpha()));
        assertThat(DBScanEngine.DEFAULT_BETA, equalTo(engineParameter.getBeta()));
        assertThat(HellingerDistanceMeasure.DEFAULT_EPSILON, equalTo(engineParameter.getEpsilon()));
        assertThat("hellinger", equalTo(engineParameter.getDistanceMeasureName()));
        assertThat("dbscan", equalTo(engineParameter.getEngineName()));
    }

    @Test
    public void hellingerWAndBiasStayNullWhenOmitted() throws JsonProcessingException {
        // Deliberately NO default substitution for W/bias (unlike epsilon):
        // EngineRestImpl applies them to the factory only when non-null, so a
        // hellinger save that omits them must surface null — substituting the
        // defaults here would make every omitting save silently reset an
        // operator's tuned values.
        String json = "{\"engineName\":\"dbscan\",\"distanceMeasureName\":\"hellinger\"}";
        EngineParameter engineParameter = objectMapper.readValue(json, EngineParameter.class);

        assertThat(engineParameter.getHellingerW(), nullValue());
        assertThat(engineParameter.getHellingerBias(), nullValue());

        // Explicitly supplied values still round-trip.
        String withVars = "{\"engineName\":\"dbscan\",\"distanceMeasureName\":\"hellinger\","
                + "\"hellingerW\":123.5,\"hellingerBias\":-42.0}";
        EngineParameter explicit = objectMapper.readValue(withVars, EngineParameter.class);
        assertThat(123.5d, equalTo(explicit.getHellingerW()));
        assertThat(-42.0d, equalTo(explicit.getHellingerBias()));
    }

    @Test
    public void deserializeIgnoresUnknownFields() throws JsonProcessingException {
        // Persisted JSON from a future version (e.g. ALEC-297's noPathDistance)
        // must not cause deserialization to fail; the unknown field is simply
        // dropped, otherwise the alec.features.ui bundle won't start when
        // upgraded/downgraded across schema versions.
        String json = "{\"engineName\":\"dbscan\",\"distanceMeasureName\":\"alarminspaceandtimedistance\","
                + "\"alpha\":1.0,\"beta\":2.0,\"epsilon\":3.0,\"noPathDistance\":100.0,"
                + "\"someFutureField\":\"whatever\"}";
        EngineParameter engineParameter = objectMapper.readValue(json, EngineParameter.class);

        assertThat(1d, equalTo(engineParameter.getAlpha()));
        assertThat(2d, equalTo(engineParameter.getBeta()));
        assertThat(3d, equalTo(engineParameter.getEpsilon()));
        assertThat("alarminspaceandtimedistance", equalTo(engineParameter.getDistanceMeasureName()));
        assertThat("dbscan", equalTo(engineParameter.getEngineName()));
    }
}