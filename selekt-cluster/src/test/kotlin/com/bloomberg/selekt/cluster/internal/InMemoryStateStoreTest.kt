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
import com.bloomberg.selekt.cluster.internal.protocol.TransactionChangeset
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimCommand
import com.google.protobuf.ByteString
import java.nio.file.Path
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import org.junit.jupiter.api.io.TempDir

internal class InMemoryStateStoreTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `deduplication and snapshot round trip preserve results and applied position`() {
        val requestId = UUID.randomUUID()
        val operation = operation(requestId, "first")
        val snapshot = temporaryDirectory.resolve("snapshot.bin")
        val original = InMemoryStateStore()

        assertContentEquals(
            "first".toByteArray(),
            original.apply(operation, AppliedPosition(1, 1)).deterministicResult
        )
        assertContentEquals(
            "first".toByteArray(),
            original.apply(operation(requestId, "different"), AppliedPosition(1, 2)).deterministicResult
        )
        original.writeSnapshot(snapshot, AppliedPosition(1, 2))

        val restored = InMemoryStateStore()
        assertEquals(AppliedPosition(1, 2), restored.restoreSnapshot(snapshot))
        assertContentEquals("first".toByteArray(), restored.query(requestId.toBytes().hex()))
    }

    @Test
    fun `rejections and backwards timestamps advance the applied position without effects`() {
        val store = InMemoryStateStore()
        val claim = ReplicatedOperation.newBuilder()
            .setRequestId(ByteString.copyFrom(UUID.randomUUID().toBytes()))
            .setLeaderTimestampEpochMillis(100)
            .setWorkClaim(WorkClaimCommand.getDefaultInstance())
            .build()
        store.apply(claim, AppliedPosition(1, 1))

        val backwards = claim.toBuilder().setLeaderTimestampEpochMillis(50).build()
        assertEquals(LEADER_TIMESTAMP_BACKWARDS, store.apply(backwards, AppliedPosition(1, 2)).deterministicError)
        assertEquals("invalid", store.recordRejection(claim, AppliedPosition(1, 3), "invalid").deterministicError)

        assertEquals(AppliedPosition(1, 3), store.lastApplied)
        assertEquals(100L, store.lastLeaderTimestampEpochMillis)
    }

    private fun operation(requestId: UUID, result: String) = ReplicatedOperation.newBuilder()
        .setRequestId(ByteString.copyFrom(requestId.toBytes()))
        .setTransactionChangeset(
            TransactionChangeset.newBuilder().setDeterministicResult(ByteString.copyFromUtf8(result))
        )
        .build()

    private fun ByteArray.hex(): ByteArray = joinToString("") { "%02x".format(it.toInt() and 0xff) }.toByteArray()
}
