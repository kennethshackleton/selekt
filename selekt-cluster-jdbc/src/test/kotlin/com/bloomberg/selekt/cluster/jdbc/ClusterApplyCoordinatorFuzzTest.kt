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

package com.bloomberg.selekt.cluster.jdbc

import com.code_intelligence.jazzer.junit.FuzzTest
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.stream.Stream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.provider.MethodSource

@Timeout(value = CLUSTER_JDBC_FUZZ_TEST_TIMEOUT_MINUTES, unit = TimeUnit.MINUTES)
internal class ClusterApplyCoordinatorFuzzTest {
    @MethodSource("inputs")
    @FuzzTest
    fun fuzzApplyCoordinator(input: ByteArray) {
        if (input.size > MAX_INPUT_SIZE) return
        exerciseSequentialProgram(input)
        exerciseWriterApplyRace(input.firstOrNull()?.toInt()?.and(1) == 1)
    }

    private fun exerciseSequentialProgram(input: ByteArray) {
        val coordinator = ClusterApplyCoordinator(acquireTimeout = Duration.ofMillis(5))
        val cursor = ClusterJdbcFuzzCursor(input)
        var held = false
        var applications = 0
        while (cursor.hasRemaining) {
            when (cursor.nextByte() % OPERATIONS) {
                0 -> held = acquire(coordinator, held)
                1 -> {
                    coordinator.releaseSpeculativeWriter()
                    held = false
                }
                2 -> checkConnectionAcquisition(coordinator, held)
                else -> applications += coordinateIfAvailable(coordinator, held)
            }
        }
        if (held) {
            coordinator.releaseSpeculativeWriter()
        }
        assertFalse(coordinator.isHeldByCurrentThread())
        coordinator.coordinate { ++applications }
        assertTrue(applications > 0)
    }

    private fun acquire(coordinator: ClusterApplyCoordinator, held: Boolean): Boolean {
        if (held) {
            assertFailsWith<IllegalStateException> { coordinator.acquireSpeculativeWriter() }
        } else {
            assertTrue(coordinator.acquireSpeculativeWriter())
        }
        return true
    }

    private fun checkConnectionAcquisition(coordinator: ClusterApplyCoordinator, held: Boolean) {
        if (held) {
            coordinator.transactionConnectionAcquired {}
            assertTrue(coordinator.isHeldByCurrentThread())
        } else {
            assertFailsWith<IllegalStateException> { coordinator.transactionConnectionAcquired {} }
        }
    }

    private fun coordinateIfAvailable(coordinator: ClusterApplyCoordinator, held: Boolean): Int {
        if (held) return 0
        coordinator.coordinate {}
        return 1
    }

    private fun exerciseWriterApplyRace(awaitRevocation: Boolean) {
        val coordinator = ClusterApplyCoordinator(
            acquireTimeout = Duration.ofMillis(100),
            transactionLease = Duration.ofMillis(5),
            revocationTimeout = Duration.ofMillis(100)
        )
        assertTrue(coordinator.acquireSpeculativeWriter())
        val revoked = CountDownLatch(1)
        val applied = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        coordinator.transactionConnectionAcquired { revoked.countDown() }
        val thread = Thread {
            try {
                coordinator.coordinate { applied.countDown() }
            } catch (caught: Throwable) {
                failure.set(caught)
            }
        }
        thread.start()
        if (awaitRevocation) {
            assertTrue(revoked.await(1, TimeUnit.SECONDS))
            assertTrue(coordinator.isRevoked())
        }
        coordinator.releaseSpeculativeWriter()
        assertTrue(applied.await(1, TimeUnit.SECONDS))
        thread.join(TimeUnit.SECONDS.toMillis(1))
        assertFalse(thread.isAlive)
        assertNull(failure.get())
        coordinator.coordinate {}
        assertEquals(false, coordinator.isHeldByCurrentThread())
    }

    companion object {
        private const val MAX_INPUT_SIZE = 128
        private const val OPERATIONS = 4

        @JvmStatic
        fun inputs(): Stream<ByteArray> = Stream.of(
            byteArrayOf(),
            byteArrayOf(0, 2, 1, 3),
            byteArrayOf(1, 3, 0, 0, 2, 1),
            ByteArray(64, Int::toByte)
        )
    }
}
