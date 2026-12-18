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

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.equalTo;
import static org.junit.Assert.assertThat;

import java.util.List;

import org.junit.Test;
import org.opennms.alec.engine.llm.LlmClusterStatus.Outcome;

public class LlmClusterStatusTest {

    private static LlmClusterStatus status(Outcome outcome, String error, long durationMs,
                                           int failures, int inRequest, int omitted) {
        return new LlmClusterStatus(false, 1L, durationMs, outcome, error, 0L, failures,
                inRequest + omitted, inRequest, omitted, 120, 200, 0, 300_000L, 0L);
    }

    @Test
    public void noWarningsWhenClusteringKeepsUp() {
        assertThat(status(Outcome.NONE, null, 0, 0, 0, 0).getWarnings().size(), equalTo(0));
        assertThat(status(Outcome.SUCCESS, null, 20_000, 0, 50, 0).getWarnings().size(), equalTo(0));
    }

    @Test
    public void timeoutNamesTheLimitAndTheStreak() {
        List<String> warnings = status(Outcome.TIMEOUT, "timeout", 120_000, 3, 200, 0).getWarnings();
        assertThat(warnings.size(), equalTo(1));
        assertThat(warnings.get(0), containsString("timed out after 120 seconds (3 in a row)"));
        assertThat(warnings.get(0), containsString("Raise the timeout or lower the maximum alarms"));
    }

    @Test
    public void truncatedAnswerNamesTheTokenLimit() {
        LlmClusterStatus capped = new LlmClusterStatus(false, 1L, 90_000, Outcome.TRUNCATED, "cut off",
                0L, 1, 200, 200, 0, 300, 200, 4096, 300_000L, 0L);
        assertThat(capped.getWarnings().size(), equalTo(1));
        assertThat(capped.getWarnings().get(0),
                containsString("cut off at the maximum output tokens (4096)"));
        assertThat(capped.getWarnings().get(0), containsString("0 for no limit"));

        List<String> uncapped = status(Outcome.TRUNCATED, "cut off", 90_000, 1, 200, 0).getWarnings();
        assertThat(uncapped.size(), equalTo(1));
        assertThat(uncapped.get(0), containsString("model's own output limit"));
        assertThat(uncapped.get(0), containsString("Lower the maximum alarms"));
    }

    @Test
    public void failureReportsTheError() {
        List<String> warnings = status(Outcome.HTTP_ERROR, "HTTP 429", 500, 1, 200, 0).getWarnings();
        assertThat(warnings.size(), equalTo(1));
        assertThat(warnings.get(0), equalTo("The last clustering request failed: HTTP 429."));
    }

    @Test
    public void successCloseToTheTimeoutWarnsBeforeRequestsFail() {
        List<String> warnings = status(Outcome.SUCCESS, null, 100_000, 0, 200, 0).getWarnings();
        assertThat(warnings.size(), equalTo(1));
        assertThat(warnings.get(0), containsString("took 100 seconds, close to the 120 second timeout"));
    }

    @Test
    public void successSlowerThanTheIntervalWarns() {
        LlmClusterStatus slow = new LlmClusterStatus(false, 1L, 90_000, Outcome.SUCCESS, null, 1L, 0,
                50, 50, 0, 600, 200, 0, 60_000L, 0L);
        List<String> warnings = slow.getWarnings();
        assertThat(warnings.size(), equalTo(1));
        assertThat(warnings.get(0), containsString("longer than the 60 second re-cluster interval"));
    }

    @Test
    public void omittedAlarmsAreReported() {
        List<String> warnings = status(Outcome.SUCCESS, null, 20_000, 0, 200, 150).getWarnings();
        assertThat(warnings.size(), equalTo(1));
        assertThat(warnings.get(0),
                containsString("150 of 350 active alarms were left out of the last clustering request"));
    }

    @Test
    public void failureWarningSaysTheNextRequestIsDelayed() {
        LlmClusterStatus failing = new LlmClusterStatus(false, 1_000L, 120_000, Outcome.TIMEOUT, "timeout",
                0L, 2, 200, 200, 0, 120, 200, 0, 300_000L, 120_000L);
        assertThat(failing.getWarnings().size(), equalTo(1));
        assertThat(failing.getWarnings().get(0), containsString("(2 in a row)"));
        assertThat(failing.getWarnings().get(0),
                containsString("ALEC waits 2 minutes before the next request."));
        assertThat(failing.getRetryWaitMs(), equalTo(120_000L));
        assertThat(failing.getNextRequestNotBefore(), equalTo(241_000L));

        LlmClusterStatus first = new LlmClusterStatus(false, 1_000L, 500, Outcome.HTTP_ERROR, "HTTP 429",
                0L, 1, 200, 200, 0, 120, 200, 0, 300_000L, 60_000L);
        assertThat(first.getWarnings().get(0), equalTo(
                "The last clustering request failed: HTTP 429. ALEC waits 1 minute before the next request."));

        assertThat(status(Outcome.SUCCESS, null, 20_000, 0, 50, 0).getNextRequestNotBefore(), equalTo(0L));
    }
}
