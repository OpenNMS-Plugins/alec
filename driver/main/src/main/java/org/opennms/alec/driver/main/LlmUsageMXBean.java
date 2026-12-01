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

package org.opennms.alec.driver.main;

/**
 * LLM token usage as one JMX MBean with a fixed name, so OpenNMS can collect
 * it whichever correlation engine is running. The totals only ever grow while
 * ALEC is up, which is what a collector needs to treat them as counters.
 */
public interface LlmUsageMXBean {

    String OBJECT_NAME = "org.opennms.alec:type=LlmUsage";

    long getTokens();

    long getInputTokens();

    long getOutputTokens();

    long getCacheReadTokens();

    long getCacheCreationTokens();

    long getTokensRca();

    long getTokensClustering();

    long getTokensValidation();

    long getCalls();

    long getFailedCalls();

    long getCallsRca();

    long getCallsClustering();

    long getCallsValidation();

    double getTokenRate1m();

    double getTokenRate5m();
}
