// Copyright (c) 2026 WSO2 LLC. (http://www.wso2.com).
//
// WSO2 LLC. licenses this file to you under the Apache License,
// Version 2.0 (the "License"); you may not use this file except
// in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

package io.ballerina.lib.aws.sqs.observability;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.BitSet;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;

/**
 * Remembers receipt handles for at least a retention period in fixed memory: one Bloom filter per time bucket, the
 * buckets older than the retention period dropped. A handle added is always found until its bucket is dropped, so a
 * repeated settlement is never counted twice; a handle never added is found only by a rare false positive. Not
 * thread-safe: the observer guards it with its tracking lock.
 *
 * @since 5.1.0
 */
final class SqsReceiptFilter {

    private static final int HASH_FUNCTIONS = 7;

    private final Duration retention;
    private final Duration bucketWidth;
    private final int bitsPerBucket;
    // Bucket start (epoch milliseconds) to its filter, oldest first; a bucket is created when first used
    private final TreeMap<Long, BitSet> buckets = new TreeMap<>();

    SqsReceiptFilter(Duration retention, Duration bucketWidth, int bitsPerBucket) {
        this.retention = retention;
        this.bucketWidth = bucketWidth;
        this.bitsPerBucket = bitsPerBucket;
    }

    /**
     * Adds a receipt handle counted at {@code countedAt}. It is found until at least {@code countedAt} plus the
     * retention period.
     */
    void add(String receiptHandle, Instant countedAt, Instant now) {
        dropExpired(now);
        long bucketStart = bucketStart(countedAt);
        if (bucketStart + bucketWidth.toMillis() + retention.toMillis() <= now.toEpochMilli()) {
            return;
        }
        BitSet bits = buckets.computeIfAbsent(bucketStart, start -> new BitSet(bitsPerBucket));
        long[] hashes = hashes(receiptHandle);
        for (int i = 0; i < HASH_FUNCTIONS; i++) {
            bits.set(index(hashes, i));
        }
    }

    /**
     * Whether the receipt handle may have been added within the retention period. Never false for a handle added
     * within it.
     */
    boolean mightContain(String receiptHandle, Instant now) {
        dropExpired(now);
        if (buckets.isEmpty()) {
            return false;
        }
        long[] hashes = hashes(receiptHandle);
        for (BitSet bits : buckets.values()) {
            boolean all = true;
            for (int i = 0; i < HASH_FUNCTIONS && all; i++) {
                all = bits.get(index(hashes, i));
            }
            if (all) {
                return true;
            }
        }
        return false;
    }

    int bucketCount() {
        return buckets.size();
    }

    // A bucket is dropped only once every handle in it has been kept for the whole retention period
    private void dropExpired(Instant now) {
        long oldestKept = now.toEpochMilli() - retention.toMillis() - bucketWidth.toMillis();
        Iterator<Map.Entry<Long, BitSet>> iterator = buckets.entrySet().iterator();
        while (iterator.hasNext() && iterator.next().getKey() < oldestKept) {
            iterator.remove();
        }
    }

    private long bucketStart(Instant at) {
        long width = bucketWidth.toMillis();
        return Math.floorDiv(at.toEpochMilli(), width) * width;
    }

    private int index(long[] hashes, int i) {
        // Double hashing: h1 + i * h2, kept non-negative
        long combined = hashes[0] + i * hashes[1];
        return (int) Math.floorMod(combined, (long) bitsPerBucket);
    }

    // Two independent 64-bit FNV-1a hashes of the handle's UTF-8 bytes, the second with another offset basis
    private static long[] hashes(String receiptHandle) {
        byte[] bytes = receiptHandle.getBytes(StandardCharsets.UTF_8);
        long first = 0xcbf29ce484222325L;
        long second = 0x84222325cbf29ce4L;
        for (byte b : bytes) {
            first = (first ^ (b & 0xff)) * 0x100000001b3L;
            second = (second ^ (b & 0xff)) * 0x100000001b3L;
        }
        return new long[]{mix(first), mix(second) | 1L};
    }

    private static long mix(long value) {
        long z = value;
        z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL;
        z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return z ^ (z >>> 33);
    }
}
