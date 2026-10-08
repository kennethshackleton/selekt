/*
 * Copyright 2026 Bloomberg Finance L.P.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.bloomberg.selekt.cluster.internal

import java.time.Clock
import java.util.concurrent.TimeUnit

/**
 * Cluster time used to stamp work-claim operations.
 *
 * Replicated time advances from the latest replicated timestamp this node has observed by the local monotonic time
 * elapsed since observing it. A follower observes a timestamp only after the leader stamped it, so this estimate never
 * runs ahead of real time: a leader whose wall clock is fast cannot expire leases early, and one whose wall clock is
 * slow does not freeze time. The wall clock only seeds the very first timestamp of a cluster.
 *
 * Thread-safe.
 */
internal class ReplicatedClock(
    private val wallClock: Clock = Clock.systemUTC(),
    private val monotonicNanos: () -> Long = System::nanoTime
) {
    private var offsetMillis: Long? = null
    private var latestEpochMillis = 0L

    /** Anchors replicated time to a timestamp that has been applied, restored or stamped locally. */
    @Synchronized
    fun observe(timestampEpochMillis: Long) {
        if (timestampEpochMillis <= 0L) {
            return
        }
        val offset = timestampEpochMillis - monotonicMillis()
        offsetMillis = offsetMillis?.let { maxOf(it, offset) } ?: offset
        latestEpochMillis = maxOf(latestEpochMillis, timestampEpochMillis)
    }

    /** Returns the next timestamp; never lower than any timestamp previously observed or returned. */
    @Synchronized
    fun stamp(): Long {
        val now = monotonicMillis()
        val offset = offsetMillis ?: (wallClock.millis() - now).also { offsetMillis = it }
        latestEpochMillis = maxOf(latestEpochMillis, now + offset)
        return latestEpochMillis
    }

    private fun monotonicMillis() = TimeUnit.NANOSECONDS.toMillis(monotonicNanos())
}
