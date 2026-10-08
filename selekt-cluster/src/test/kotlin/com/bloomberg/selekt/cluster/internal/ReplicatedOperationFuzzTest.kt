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

import com.bloomberg.selekt.cluster.ClusterCommitException
import com.bloomberg.selekt.cluster.ClusterCommitResult
import com.bloomberg.selekt.cluster.internal.protocol.ReplicatedOperation
import com.bloomberg.selekt.cluster.internal.protocol.SchemaCommand
import com.bloomberg.selekt.cluster.internal.protocol.TransactionChangeset
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimAction
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimCommand
import com.code_intelligence.jazzer.junit.FuzzTest
import com.google.protobuf.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.provider.MethodSource

@Timeout(value = CLUSTER_FUZZ_TEST_TIMEOUT_MINUTES, unit = TimeUnit.MINUTES)
internal class ReplicatedOperationFuzzTest {
    @MethodSource("inputs")
    @FuzzTest
    fun fuzzReplicatedOperation(input: ByteArray) {
        if (input.size > MAX_INPUT_SIZE) return
        try {
            exerciseParsedOperation(ReplicatedOperation.parseFrom(input))
        } catch (_: InvalidProtocolBufferException) {
            // Arbitrary wire bytes need not encode a protobuf message.
        }

        val client = structuredOperation(ClusterFuzzCursor(input))
        verdict(client, leaderStamped = false, LIMITS)
        val stamped = client.toBuilder()
            .setRequestRetentionEntries(17)
            .setWorkClaimRetentionEntries(19)
            .setMaximumTransactionBytes(4_096)
            .setMaximumWorkClaimLeaseMillis(10_000)
            .apply { if (client.hasWorkClaim()) leaderTimestampEpochMillis = 1_000 }
            .build()
        assertEquals(
            verdict(stamped, leaderStamped = true, ReplicatedOperationLimits(1, 1)),
            verdict(stamped, leaderStamped = true, ReplicatedOperationLimits(8_192, 20_000))
        )
        assertContentEquals(stamped.identityDigest(), stamped.identityDigest())
        val restamped = stamped.toBuilder()
            .setRequestRetentionEntries(1)
            .setWorkClaimRetentionEntries(1)
            .apply { if (stamped.hasWorkClaim()) leaderTimestampEpochMillis = 2_000 }
            .build()
        assertContentEquals(stamped.identityDigest(), restamped.identityDigest())

        try {
            ClusterCommitResult(UUID(0, 1), 1, 1, input).toWorkClaimResult()
        } catch (_: ClusterCommitException) {
            // Invalid post-commit work-claim results must have explicit unknown-outcome semantics.
        }
    }

    private fun exerciseParsedOperation(operation: ReplicatedOperation) {
        operation.identityDigest()
        verdict(operation, leaderStamped = false, LIMITS)
        verdict(operation, leaderStamped = true, LIMITS)
    }

    private fun verdict(
        operation: ReplicatedOperation,
        leaderStamped: Boolean,
        limits: ReplicatedOperationLimits
    ): String = try {
        operation.validate(CLUSTER_ID, GENERATION, limits, leaderStamped)
        "accepted"
    } catch (failure: IllegalArgumentException) {
        "${failure::class.qualifiedName}:${failure.message}"
    }

    private fun structuredOperation(cursor: ClusterFuzzCursor): ReplicatedOperation {
        val builder = ReplicatedOperation.newBuilder()
            .setProtocolVersion(PROTOCOL_VERSION)
            .setClusterId(CLUSTER_ID)
            .setDatabaseGenerationId(ByteString.copyFrom(GENERATION.toBytes()))
            .setRequestId(ByteString.copyFrom(ByteArray(16) { cursor.nextByte().toByte() }))
        when (cursor.nextInt(3)) {
            0 -> builder.transactionChangeset = TransactionChangeset.newBuilder()
                .setChangeset(ByteString.copyFrom(cursor.nextBytes(64)))
                .setDeterministicResult(ByteString.copyFrom(cursor.nextBytes(64)))
                .setExpectedSchemaVersion(cursor.nextByte().toLong())
                .setBaseAppliedTerm(cursor.nextByte().toLong())
                .setBaseAppliedIndex(cursor.nextByte().toLong())
                .build()
            1 -> builder.schemaCommand = SchemaCommand.newBuilder()
                .setExpectedSchemaVersion(cursor.nextByte().toLong())
                .setTargetSchemaVersion(cursor.nextByte().toLong())
                .setSql(cursor.nextBytes(64).toString(Charsets.UTF_8))
                .build()
            else -> builder.workClaim = WorkClaimCommand.newBuilder()
                .setActionValue(cursor.nextByte())
                .setKey(cursor.nextBytes(32).toString(Charsets.UTF_8))
                .setOwner(cursor.nextBytes(32).toString(Charsets.UTF_8))
                .setLeaseDurationMillis(cursor.nextByte().toLong())
                .setFencingToken(cursor.nextByte().toLong())
                .setCompletedValue(ByteString.copyFrom(cursor.nextBytes(64)))
                .build()
        }
        return builder.build()
    }

    companion object {
        private const val MAX_INPUT_SIZE = 64 * 1024
        private const val CLUSTER_ID = "fuzz-cluster"
        private val GENERATION = UUID.fromString("14c35d92-4dc6-427c-bb88-8d06a05fe860")
        private val LIMITS = ReplicatedOperationLimits(4_096, 10_000)

        @JvmStatic
        fun inputs(): Stream<ByteArray> = Stream.of(
            byteArrayOf(),
            byteArrayOf(0x08, PROTOCOL_VERSION.toByte()),
            ReplicatedOperation.newBuilder()
                .setProtocolVersion(PROTOCOL_VERSION)
                .setClusterId(CLUSTER_ID)
                .setDatabaseGenerationId(ByteString.copyFrom(GENERATION.toBytes()))
                .setRequestId(ByteString.copyFrom(UUID(0, 1).toBytes()))
                .setWorkClaim(
                    WorkClaimCommand.newBuilder()
                        .setAction(WorkClaimAction.GET_OR_CLAIM)
                        .setKey("artifact")
                        .setOwner("worker")
                        .setLeaseDurationMillis(100)
                )
                .build()
                .toByteArray()
        )
    }
}
