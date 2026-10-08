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
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimResult
import com.google.protobuf.ByteString
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

internal class ProtocolCodecTest {
    private val generation = UUID.fromString("607d0f28-3d9d-4dcb-935f-c638eb1d13d3")
    private val limits = ReplicatedOperationLimits(32, 1_000)

    @Test
    fun `valid operation is accepted`() {
        operation().validate("cache", generation, limits)
    }

    @Test
    fun `wrong protocol cluster generation and oversized payload fail closed`() {
        assertFailsWith<IllegalArgumentException> {
            operation().toBuilder().setProtocolVersion(PROTOCOL_VERSION + 1).build()
                .validate("cache", generation, limits)
        }
        assertFailsWith<IllegalArgumentException> {
            operation().toBuilder().setClusterId("other").build().validate("cache", generation, limits)
        }
        assertFailsWith<IllegalArgumentException> {
            operation().toBuilder().setDatabaseGenerationId(ByteString.copyFrom(UUID.randomUUID().toBytes())).build()
                .validate("cache", generation, limits)
        }
        assertFailsWith<IllegalArgumentException> {
            operation(ByteArray(33)).validate("cache", generation, limits)
        }
        assertFailsWith<IllegalArgumentException> {
            operation(ByteArray(0)).validate("cache", generation, limits)
        }
    }

    @Test
    fun `all auxiliary variable-length payloads obey the transaction limit`() {
        assertFailsWith<InvalidOperationException> {
            operation(deterministicResult = ByteArray(33))
                .validate("cache", generation, limits)
        }
        val combinedFailure = assertFailsWith<InvalidOperationException> {
            operation(changeset = ByteArray(17), deterministicResult = ByteArray(16))
                .validate("cache", generation, limits)
        }
        assertContains(checkNotNull(combinedFailure.message), "Combined")
        assertFailsWith<InvalidOperationException> {
            schemaOperation("x".repeat(33)).validate("cache", generation, limits)
        }
        assertFailsWith<InvalidOperationException> {
            workOperation(timestamp = 100, leaseDuration = 1_000, completedValue = ByteArray(33))
                .validate("cache", generation, limits)
        }

        operation(deterministicResult = ByteArray(29)).validate("cache", generation, limits)
        operation(changeset = ByteArray(16), deterministicResult = ByteArray(16))
            .validate("cache", generation, limits)
        schemaOperation("£".repeat(16)).validate("cache", generation, limits)
        workOperation(timestamp = 100, leaseDuration = 1_000, completedValue = ByteArray(32))
            .validate("cache", generation, limits)
    }

    @Test
    fun `work claim validation trusts only bounded leader-stamped time`() {
        workOperation(timestamp = 100, leaseDuration = 1_000)
            .validate("cache", generation, limits)

        assertFailsWith<IllegalArgumentException> {
            workOperation(timestamp = 100, leaseDuration = 1_001)
                .validate("cache", generation, limits)
        }
        assertFailsWith<IllegalArgumentException> {
            workOperation(timestamp = 0, leaseDuration = 1_000)
                .validate("cache", generation, limits)
        }
        assertFailsWith<IllegalArgumentException> {
            workOperation(timestamp = 100, leaseDuration = 1_000)
                .validate("cache", generation, limits, leaderStamped = false)
        }
        assertFailsWith<IllegalArgumentException> {
            workOperation(timestamp = Long.MAX_VALUE, leaseDuration = 1)
                .validate("cache", generation, limits)
        }
    }

    @Test
    fun `unstamped bounded work claim proposal is accepted`() {
        workOperation(timestamp = 0, leaseDuration = 1_000)
            .validate("cache", generation, limits, leaderStamped = false)
    }

    @Test
    fun `committed entries are validated against stamped limits rather than local limits`() {
        val stamped = workOperation(timestamp = 100, leaseDuration = 5_000).toBuilder()
            .setMaximumTransactionBytes(64)
            .setMaximumWorkClaimLeaseMillis(10_000)
            .build()
        stamped.validate("cache", generation, limits)
        operation(ByteArray(64)).toBuilder()
            .setMaximumTransactionBytes(64)
            .setMaximumWorkClaimLeaseMillis(10_000)
            .build()
            .validate("cache", generation, limits)

        assertFailsWith<IllegalArgumentException> {
            stamped.toBuilder().setMaximumWorkClaimLeaseMillis(4_999).build().validate("cache", generation, limits)
        }
        assertFailsWith<IllegalArgumentException> {
            stamped.toBuilder().setMaximumWorkClaimLeaseMillis(0).build().validate("cache", generation, limits)
        }
        assertFailsWith<IllegalArgumentException> {
            stamped.toBuilder().setMaximumTransactionBytes(MAXIMUM_REPLICATED_TRANSACTION_BYTES + 1L).build()
                .validate("cache", generation, limits)
        }
    }

    @Test
    fun `clients must not set operation limits`() {
        assertFailsWith<IllegalArgumentException> {
            workOperation(timestamp = 0, leaseDuration = 1_000).toBuilder()
                .setMaximumWorkClaimLeaseMillis(1_000)
                .build()
                .validate("cache", generation, limits, leaderStamped = false)
        }
        assertFailsWith<IllegalArgumentException> {
            workOperation(timestamp = 0, leaseDuration = 1_000).toBuilder()
                .setMaximumTransactionBytes(32)
                .build()
                .validate("cache", generation, limits, leaderStamped = false)
        }
    }

    @Test
    fun `identity digest ignores retry-variable fields but not the requested operation`() {
        val original = operation()
        val retried = original.toBuilder()
            .setRequestRetentionEntries(7)
            .setMaximumTransactionBytes(64)
            .setTransactionChangeset(
                original.transactionChangeset.toBuilder()
                    .setBaseAppliedTerm(3)
                    .setBaseAppliedIndex(9)
                    .setExpectedSchemaVersion(2)
            )
            .build()
        val claim = workOperation(timestamp = 100, leaseDuration = 1_000)

        assertContentEquals(original.identityDigest(), retried.identityDigest())
        assertContentEquals(
            claim.identityDigest(),
            claim.toBuilder().setLeaderTimestampEpochMillis(200).build().identityDigest()
        )
        assertFalse(original.identityDigest().contentEquals(operation(byteArrayOf(9)).identityDigest()))
        assertFalse(
            claim.identityDigest().contentEquals(workOperation(timestamp = 100, leaseDuration = 999).identityDigest())
        )
    }

    @Test
    fun `invalid work claim results report an unknown committed outcome`() {
        val malformed = byteArrayOf(0x0a, 0x7f)
        val unknownStatus = WorkClaimResult.newBuilder().setStatusValue(999).build().toByteArray()

        listOf(malformed, unknownStatus).forEach { bytes ->
            val failure = assertFailsWith<ClusterCommitException> {
                ClusterCommitResult(UUID.randomUUID(), 1, 2, bytes).toWorkClaimResult()
            }
            assertContains(checkNotNull(failure.message), "committed")
            assertContains(checkNotNull(failure.message), "outcome is unknown")
        }
    }

    private fun operation(
        changeset: ByteArray = byteArrayOf(1, 2, 3),
        deterministicResult: ByteArray = ByteArray(0)
    ): ReplicatedOperation =
        ReplicatedOperation.newBuilder()
            .setProtocolVersion(PROTOCOL_VERSION)
            .setClusterId("cache")
            .setDatabaseGenerationId(ByteString.copyFrom(generation.toBytes()))
            .setRequestId(ByteString.copyFrom(UUID.randomUUID().toBytes()))
            .setRequestRetentionEntries(1_000)
            .setWorkClaimRetentionEntries(1_000)
            .setTransactionChangeset(
                TransactionChangeset.newBuilder()
                    .setChangeset(ByteString.copyFrom(changeset))
                    .setDeterministicResult(ByteString.copyFrom(deterministicResult))
            )
            .build()

    private fun schemaOperation(sql: String): ReplicatedOperation = ReplicatedOperation.newBuilder()
        .setProtocolVersion(PROTOCOL_VERSION)
        .setClusterId("cache")
        .setDatabaseGenerationId(ByteString.copyFrom(generation.toBytes()))
        .setRequestId(ByteString.copyFrom(UUID.randomUUID().toBytes()))
        .setRequestRetentionEntries(1_000)
        .setWorkClaimRetentionEntries(1_000)
        .setSchemaCommand(SchemaCommand.newBuilder().setSql(sql))
        .build()

    private fun workOperation(
        timestamp: Long,
        leaseDuration: Long,
        completedValue: ByteArray = ByteArray(0)
    ): ReplicatedOperation =
        ReplicatedOperation.newBuilder()
            .setProtocolVersion(PROTOCOL_VERSION)
            .setClusterId("cache")
            .setDatabaseGenerationId(ByteString.copyFrom(generation.toBytes()))
            .setRequestId(ByteString.copyFrom(UUID.randomUUID().toBytes()))
            .apply {
                if (timestamp > 0) {
                    requestRetentionEntries = 1_000
                    workClaimRetentionEntries = 1_000
                }
            }
            .setLeaderTimestampEpochMillis(timestamp)
            .setWorkClaim(
                WorkClaimCommand.newBuilder()
                    .setAction(WorkClaimAction.GET_OR_CLAIM)
                    .setKey("artifact")
                    .setOwner("worker")
                    .setLeaseDurationMillis(leaseDuration)
                    .setCompletedValue(ByteString.copyFrom(completedValue))
            )
            .build()
}
