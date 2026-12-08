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

import java.nio.charset.StandardCharsets;

import com.socketio4j.socketio.annotation.Internal;

/**
 * Self-contained HyperLogLog cardinality sketch ({@code p = 14}, {@code m = 16384} registers,
 * standard error ~0.81%) and 64-bit Murmur3/SplitMix64 string hasher for distinct unknown
 * event-name estimation without external runtime dependencies.
 */
@Internal
final class HyperLogLog {

    static final int PRECISION = 14;
    private static final int REGISTER_COUNT = 1 << PRECISION;
    private static final double ALPHA_M = 0.7213 / (1.0 + 1.079 / REGISTER_COUNT);
    private static final double SMALL_RANGE_THRESHOLD = 2.5 * REGISTER_COUNT;

    private final byte[] registers;
    private final long snapshotCardinality;

    HyperLogLog() {
        this.registers = new byte[REGISTER_COUNT];
        this.snapshotCardinality = 0L;
    }

    private HyperLogLog(byte[] registers, long snapshotCardinality) {
        this.registers = registers;
        this.snapshotCardinality = snapshotCardinality;
    }

    void addRaw(long rawHash) {
        long mixed = mix64(rawHash);
        int index = (int) (mixed >>> (64 - PRECISION));
        long w = (mixed << PRECISION) | (1L << (PRECISION - 1));
        int rho = Long.numberOfLeadingZeros(w) + 1;
        int current = registers[index] & 0xFF;
        if (rho > current) {
            registers[index] = (byte) rho;
        }
    }

    HyperLogLog snapshot() {
        byte[] copy = registers.clone();
        return new HyperLogLog(copy, estimateCardinality(copy));
    }

    long cardinality() {
        return snapshotCardinality;
    }

    long currentCardinality() {
        return estimateCardinality(registers);
    }

    static long hash64(String key) {
        byte[] data = key.getBytes(StandardCharsets.UTF_8);
        int length = data.length;
        long h = 0x9E3779B97F4A7C15L ^ (length * 0xBF58476D1CE4E5B9L);
        int fullBlocks = length >>> 3;
        for (int b = 0; b < fullBlocks; b++) {
            int idx = b << 3;
            long k = readLittleEndianLong(data, idx);
            k *= 0x87C37B91114253D5L;
            k = Long.rotateLeft(k, 31);
            k *= 0x4CF5AD432745937FL;
            h ^= k;
            h = Long.rotateLeft(h, 27) * 5L + 0x52DCE729L;
        }
        int tailStart = fullBlocks << 3;
        if (tailStart < length) {
            long tail = 0L;
            for (int i = length - 1; i >= tailStart; i--) {
                tail = (tail << 8) | ((long) data[i] & 0xFFL);
            }
            tail *= 0x87C37B91114253D5L;
            tail = Long.rotateLeft(tail, 31);
            tail *= 0x4CF5AD432745937FL;
            h ^= tail;
        }
        h ^= length;
        return mix64(h);
    }

    static long mix64(long z) {
        long x = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        x = (x ^ (x >>> 27)) * 0x94D049BB133111EBL;
        return x ^ (x >>> 31);
    }

    private static long readLittleEndianLong(byte[] data, int idx) {
        return ((long) data[idx] & 0xFFL)
                | (((long) data[idx + 1] & 0xFFL) << 8)
                | (((long) data[idx + 2] & 0xFFL) << 16)
                | (((long) data[idx + 3] & 0xFFL) << 24)
                | (((long) data[idx + 4] & 0xFFL) << 32)
                | (((long) data[idx + 5] & 0xFFL) << 40)
                | (((long) data[idx + 6] & 0xFFL) << 48)
                | (((long) data[idx + 7] & 0xFFL) << 56);
    }

    private static long estimateCardinality(byte[] regs) {
        double harmonicSum = 0.0;
        int zeroRegisters = 0;
        for (int i = 0; i < REGISTER_COUNT; i++) {
            int r = regs[i] & 0xFF;
            harmonicSum += Math.scalb(1.0, -r);
            if (r == 0) {
                zeroRegisters++;
            }
        }
        if (zeroRegisters == REGISTER_COUNT) {
            return 0L;
        }
        double estimate = ALPHA_M * REGISTER_COUNT * REGISTER_COUNT / harmonicSum;
        if (estimate <= SMALL_RANGE_THRESHOLD && zeroRegisters > 0) {
            estimate = REGISTER_COUNT * Math.log((double) REGISTER_COUNT / zeroRegisters);
        }
        return Math.round(estimate);
    }
}
