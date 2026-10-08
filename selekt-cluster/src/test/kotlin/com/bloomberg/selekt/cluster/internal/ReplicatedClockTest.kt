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
import kotlin.test.Test
import kotlin.test.assertEquals
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

internal class ReplicatedClockTest {
    private var monotonicMillis = 1_000L
    private val wallClock = mock<Clock> {
        on { millis() } doReturn 5_000L
    }

    private fun clock(initial: Long = 0L) = ReplicatedClock(wallClock) { monotonicMillis * 1_000_000 }.apply {
        observe(initial)
    }

    @Test
    fun `first cluster timestamp is seeded from the wall clock`() {
        val clock = clock()

        assertEquals(5_000L, clock.stamp())
        monotonicMillis += 20
        assertEquals(5_020L, clock.stamp())
    }

    @Test
    fun `a fast wall clock cannot advance replicated time`() {
        val clock = clock(initial = 200L)
        whenever(wallClock.millis()).thenReturn(3_600_000L)

        monotonicMillis += 30

        assertEquals(230L, clock.stamp())
    }

    @Test
    fun `a slow wall clock does not freeze replicated time`() {
        val clock = clock()
        clock.observe(10_000L)
        whenever(wallClock.millis()).thenReturn(1L)

        monotonicMillis += 40

        assertEquals(10_040L, clock.stamp())
    }

    @Test
    fun `replicated time never moves backwards`() {
        val clock = clock(initial = 500L)
        clock.observe(900L)
        clock.observe(100L)

        assertEquals(900L, clock.stamp())
        assertEquals(900L, clock.stamp())
        monotonicMillis += 1
        assertEquals(901L, clock.stamp())
    }

    @Test
    fun `non-positive timestamps are not anchors`() {
        val clock = clock()
        clock.observe(0L)
        clock.observe(-1L)

        assertEquals(5_000L, clock.stamp())
    }
}
