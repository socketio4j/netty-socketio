/**
 * Copyright (c) 2025 The Socketio4j Project
 * Parent project : Copyright (c) 2012-2025 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.socketio4j.socketio.metrics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Percentage.withPercentage;

@DisplayName("HyperLogLog Cardinality Sketch Tests")
class HyperLogLogTest {

    @Test
    @DisplayName("Should return zero for an empty sketch and preserve snapshot immutability")
    void shouldReturnZeroWhenEmptyAndKeepSnapshotsImmutable() {
        HyperLogLog hll = new HyperLogLog();
        HyperLogLog emptySnapshot = hll.snapshot();

        assertThat(emptySnapshot.cardinality()).isZero();
        assertThat(hll.currentCardinality()).isZero();

        hll.addRaw(HyperLogLog.hash64("chat:unknown_1"));
        HyperLogLog singleSnapshot = hll.snapshot();

        assertThat(emptySnapshot.cardinality()).isZero();
        assertThat(singleSnapshot.cardinality()).isEqualTo(1L);

        for (int i = 2; i <= 500; i++) {
            hll.addRaw(HyperLogLog.hash64("chat:unknown_" + i));
        }
        assertThat(singleSnapshot.cardinality()).isEqualTo(1L);
        assertThat(hll.snapshot().cardinality()).isCloseTo(500L, withPercentage(3.0));
    }

    @Test
    @DisplayName("Should be idempotent for repeated identical event names")
    void shouldBeIdempotentForDuplicates() {
        HyperLogLog hll = new HyperLogLog();
        long repeatedHash = HyperLogLog.hash64("default:repeated_event_name");
        for (int i = 0; i < 25_000; i++) {
            hll.addRaw(repeatedHash);
        }

        assertThat(hll.snapshot().cardinality()).isEqualTo(1L);
    }

    @Test
    @DisplayName("Should accurately estimate distinct cardinalities across small, medium and large ranges")
    void shouldEstimateDistinctCardinalitiesWithinExpectedErrorBounds() {
        int[] cardinalities = new int[]{1, 10, 1_000, 10_000, 75_000};
        for (int expected : cardinalities) {
            HyperLogLog hll = new HyperLogLog();
            for (int i = 0; i < expected; i++) {
                hll.addRaw(HyperLogLog.hash64("ns:event_" + expected + "_" + i));
            }
            long actual = hll.snapshot().cardinality();
            if (expected <= 10) {
                assertThat(actual).isEqualTo(expected);
            } else {
                assertThat(actual).isCloseTo(expected, withPercentage(3.0));
            }
        }
    }

    @Test
    @DisplayName("Should hash empty, block-aligned, unaligned and UTF-8 strings deterministically")
    void shouldHashAllStringLengthsDeterministically() {
        String[] inputs = new String[]{
                "",
                "a",
                "ab",
                "abc",
                "abcd",
                "abcde",
                "abcdef",
                "abcdefg",
                "abcdefgh",
                "abcdefghijklmnop",
                "abcdefghijklmnopq",
                "chat:\uD83D\uDE80-\u4E2D\u6587-event"
        };
        for (int i = 0; i < inputs.length; i++) {
            long first = HyperLogLog.hash64(inputs[i]);
            long second = HyperLogLog.hash64(inputs[i]);
            assertThat(first).isEqualTo(second);
            for (int j = i + 1; j < inputs.length; j++) {
                assertThat(first).isNotEqualTo(HyperLogLog.hash64(inputs[j]));
            }
        }
    }
}
