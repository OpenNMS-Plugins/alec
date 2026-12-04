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

import java.util.EnumMap;
import java.util.Map;

import org.opennms.alec.engine.api.llm.LlmUsageMetrics;
import org.opennms.alec.engine.api.llm.TokenUsage;

/** Test sink that remembers what was recorded; the gauges themselves live in the driver bundle. */
class RecordingLlmUsageMetrics implements LlmUsageMetrics {

    private final Map<Consumer, Long> tokens = new EnumMap<>(Consumer.class);
    private long calls;
    private long failedCalls;

    @Override
    public synchronized void recordRound(Consumer consumer, TokenUsage usage) {
        if (usage != null) {
            tokens.merge(consumer, usage.getTotalTokens(), Long::sum);
        }
    }

    @Override
    public synchronized void recordCall(Consumer consumer, boolean success) {
        calls++;
        if (!success) {
            failedCalls++;
        }
    }

    synchronized long getTotalTokens() {
        return tokens.values().stream().mapToLong(Long::longValue).sum();
    }

    synchronized long getTokens(Consumer consumer) {
        return tokens.getOrDefault(consumer, 0L);
    }

    synchronized long getCalls() {
        return calls;
    }

    synchronized long getFailedCalls() {
        return failedCalls;
    }
}
