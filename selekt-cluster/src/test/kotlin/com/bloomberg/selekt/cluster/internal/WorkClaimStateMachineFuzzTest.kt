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

import com.bloomberg.selekt.cluster.internal.protocol.ReplicatedOperation
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimAction
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimCommand
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimResult
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimStatus
import com.code_intelligence.jazzer.junit.FuzzTest
import com.google.protobuf.ByteString
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.provider.MethodSource

@Timeout(value = CLUSTER_FUZZ_TEST_TIMEOUT_MINUTES, unit = TimeUnit.MINUTES)
internal class WorkClaimStateMachineFuzzTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @MethodSource("inputs")
    @FuzzTest
    fun fuzzWorkClaimStateMachine(input: ByteArray) {
        if (input.size > MAX_INPUT_SIZE) return
        val directory = Files.createTempDirectory(temporaryDirectory, "work-claim-")
        try {
            exerciseProgram(directory, input)
        } finally {
            deleteFuzzDirectory(directory)
        }
    }

    private fun exerciseProgram(directory: Path, input: ByteArray) {
        val cursor = ClusterFuzzCursor(input)
        val model = ClaimModel()
        SqliteChangesetStateStore(directory.resolve("claims.db"), CLUSTER_ID, GENERATION).use { store ->
            var index = 0L
            var timestamp = 1L
            while (cursor.hasRemaining && index < MAX_OPERATIONS * 2) {
                timestamp += cursor.nextInt(4)
                val command = modelCommand(cursor, timestamp)
                val requestId = UUID(0, index + 1)
                val operation = workOperation(requestId, command)

                val expected = model.apply(command)
                val result = WorkClaimResult.parseFrom(
                    store.apply(operation, AppliedPosition(1, ++index)).deterministicResult
                )
                assertResult(expected, result)

                val replay = WorkClaimResult.parseFrom(
                    store.apply(operation, AppliedPosition(1, ++index)).deterministicResult
                )
                assertResult(expected, replay)
                assertEquals(AppliedPosition(1, index), store.lastApplied)
            }
        }
    }

    private fun modelCommand(cursor: ClusterFuzzCursor, timestamp: Long) = ModelCommand(
        action = WorkClaimAction.forNumber(cursor.nextInt(3)),
        owner = if (cursor.nextByte() and 1 == 0) "worker-a" else "worker-b",
        timestamp = timestamp,
        lease = (cursor.nextInt(8) + 1).toLong(),
        token = (cursor.nextInt(6) + 1).toLong(),
        value = cursor.nextBytes(MAX_VALUE_BYTES)
    )

    private fun workOperation(
        requestId: UUID,
        command: ModelCommand
    ): ReplicatedOperation = ReplicatedOperation.newBuilder()
        .setRequestId(ByteString.copyFrom(requestId.toBytes()))
        .setLeaderTimestampEpochMillis(command.timestamp)
        .setRequestRetentionEntries(1_000)
        .setWorkClaimRetentionEntries(1_000)
        .setWorkClaim(
            WorkClaimCommand.newBuilder()
                .setAction(command.action)
                .setKey(KEY)
                .setOwner(command.owner)
                .setLeaseDurationMillis(command.lease)
                .setFencingToken(command.token)
                .setCompletedValue(ByteString.copyFrom(command.value))
        )
        .build()

    private fun assertResult(expected: ModelResult, actual: WorkClaimResult) {
        assertEquals(expected.status, actual.status)
        assertEquals(KEY, actual.key)
        assertEquals(expected.owner, actual.owner)
        assertEquals(expected.token, actual.fencingToken)
        assertEquals(expected.expiresAt, actual.expiresAtEpochMillis)
        assertContentEquals(expected.value, actual.completedValue.toByteArray())
        assertTrue(actual.fencingToken >= 0)
    }

    private class ClaimModel {
        private var claim: ModelClaim? = null

        fun apply(command: ModelCommand): ModelResult = when (command.action) {
            WorkClaimAction.GET_OR_CLAIM -> getOrClaim(command)
            WorkClaimAction.COMPLETE -> complete(command)
            WorkClaimAction.RELEASE -> release(command)
            WorkClaimAction.UNRECOGNIZED -> error("The fuzzer generates only recognized actions.")
        }

        private fun getOrClaim(command: ModelCommand): ModelResult {
            val current = claim
            return when {
                current?.value != null -> current.result(WorkClaimStatus.COMPLETED)
                current != null && current.expiresAt > command.timestamp && current.owner == command.owner -> {
                    current.expiresAt = maxOf(current.expiresAt, command.timestamp + command.lease)
                    current.result(WorkClaimStatus.CLAIMED)
                }
                current != null && current.expiresAt > command.timestamp -> current.result(WorkClaimStatus.HELD)
                else -> acquire(command, current)
            }
        }

        private fun acquire(command: ModelCommand, current: ModelClaim?): ModelResult {
            val acquired = ModelClaim(
                command.owner,
                (current?.token ?: 0) + 1,
                command.timestamp + command.lease,
                null
            )
            claim = acquired
            return acquired.result(WorkClaimStatus.CLAIMED)
        }

        private fun complete(command: ModelCommand): ModelResult {
            val current = claim
            return when {
                current == null -> rejectedWithoutClaim()
                current.value != null -> current.result(WorkClaimStatus.COMPLETED)
                current.owner != command.owner || current.token != command.token ||
                    current.expiresAt < command.timestamp -> current.result(WorkClaimStatus.REJECTED)
                else -> {
                    current.expiresAt = 0
                    current.value = command.value.copyOf()
                    current.result(WorkClaimStatus.COMPLETED)
                }
            }
        }

        private fun release(command: ModelCommand): ModelResult {
            val current = claim
            return when {
                current == null -> rejectedWithoutClaim()
                current.value != null || current.owner != command.owner || current.token != command.token ->
                    current.result(WorkClaimStatus.REJECTED)
                else -> {
                    current.owner = ""
                    current.expiresAt = 0
                    current.result(WorkClaimStatus.RELEASED, command.owner)
                }
            }
        }

        private fun rejectedWithoutClaim() = ModelResult(WorkClaimStatus.REJECTED, "", 0, 0, byteArrayOf())
    }

    private data class ModelCommand(
        val action: WorkClaimAction,
        val owner: String,
        val timestamp: Long,
        val lease: Long,
        val token: Long,
        val value: ByteArray
    )

    private data class ModelClaim(
        var owner: String,
        val token: Long,
        var expiresAt: Long,
        var value: ByteArray?
    ) {
        fun result(status: WorkClaimStatus, resultOwner: String = owner) = ModelResult(
            status,
            resultOwner,
            token,
            expiresAt,
            value?.copyOf() ?: byteArrayOf()
        )
    }

    private data class ModelResult(
        val status: WorkClaimStatus,
        val owner: String,
        val token: Long,
        val expiresAt: Long,
        val value: ByteArray
    )

    companion object {
        private const val MAX_INPUT_SIZE = 256
        private const val MAX_OPERATIONS = 32
        private const val MAX_VALUE_BYTES = 16
        private const val CLUSTER_ID = "work-claim-fuzz"
        private const val KEY = "artifact"
        private val GENERATION = UUID.fromString("db05d85c-b91a-4a9e-9434-62d0f1539c17")

        @JvmStatic
        fun inputs(): Stream<ByteArray> = Stream.of(
            byteArrayOf(),
            byteArrayOf(1, 0, 0, 4, 0, 0, 0),
            ByteArray(64, Int::toByte),
            byteArrayOf(0, 0, 0, 0, 0, 1, 'v'.code.toByte(), 0, 0, 1, 0, 0, 0)
        )
    }
}
