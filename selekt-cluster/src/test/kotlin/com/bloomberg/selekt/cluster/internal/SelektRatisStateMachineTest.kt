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

import com.bloomberg.selekt.cluster.ClusterDatabaseState
import com.bloomberg.selekt.cluster.internal.protocol.OperationResult
import com.bloomberg.selekt.cluster.internal.protocol.ReplicatedOperation
import com.bloomberg.selekt.cluster.internal.protocol.TransactionChangeset
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimAction
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimCommand
import com.google.protobuf.ByteString
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.apache.ratis.proto.RaftProtos.LogEntryProto
import org.apache.ratis.proto.RaftProtos.StateMachineLogEntryProto
import org.apache.ratis.protocol.ClientId
import org.apache.ratis.protocol.Message
import org.apache.ratis.protocol.RaftClientRequest
import org.apache.ratis.protocol.RaftGroupId
import org.apache.ratis.protocol.RaftPeerId
import org.apache.ratis.server.RaftServer
import org.apache.ratis.server.storage.FileInfo
import org.apache.ratis.server.storage.RaftStorage
import org.apache.ratis.server.storage.RaftStorageDirectory
import org.apache.ratis.statemachine.TransactionContext
import org.apache.ratis.statemachine.impl.SingleFileSnapshotInfo
import org.apache.ratis.util.MD5FileUtil
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

internal class SelektRatisStateMachineTest {
    private val generation = UUID.fromString("607d0f28-3d9d-4dcb-935f-c638eb1d13d3")

    @Test
    fun restartPublishesSqlitePositionBeyondTheLatestRaftSnapshot(@TempDir directory: Path) {
        val store = InMemoryStateStore()
        store.apply(operation(), AppliedPosition(1, 7))
        val server = mock<RaftServer> { on { id } doReturn RaftPeerId.valueOf("node-1") }
        val storageDirectory = mock<RaftStorageDirectory> { on { stateMachineDir } doReturn directory.toFile() }
        val raftStorage = mock<RaftStorage> { on { storageDir } doReturn storageDirectory }
        val group = RaftGroupId.randomId()
        val original = stateMachine(store)
        original.initialize(server, group, raftStorage)
        assertEquals(7L, checkNotNull(original.latestSnapshot).termIndex.index)
        original.applyTransaction(transaction(operation(), term = 1, index = 9)).join()
        assertEquals(7L, checkNotNull(original.latestSnapshot).termIndex.index)

        val recovered = stateMachine(store)
        recovered.initialize(server, group, raftStorage)

        // Ratis constructs its updater from latestSnapshot; lastAppliedTermIndex alone does not prevent replay.
        assertEquals(9L, checkNotNull(recovered.latestSnapshot).termIndex.index)
        assertEquals(9L, recovered.lastAppliedTermIndex.index)
        assertEquals(AppliedPosition(1, 9), store.lastApplied)
        recovered.applyTransaction(transaction(operation(), term = 2, index = 10)).join()
        assertEquals(AppliedPosition(2, 10), store.lastApplied)
    }

    @Test
    fun initializationRestoresASnapshotAheadOfTheLocalDatabase(@TempDir directory: Path) {
        val server = mock<RaftServer> { on { id } doReturn RaftPeerId.valueOf("node-1") }
        val storageDirectory = mock<RaftStorageDirectory> { on { stateMachineDir } doReturn directory.toFile() }
        val raftStorage = mock<RaftStorage> { on { storageDir } doReturn storageDirectory }
        val store = InMemoryStateStore()
        store.apply(operation(), AppliedPosition(2, 7))
        stateMachine(store).initialize(server, RaftGroupId.randomId(), raftStorage)
        val empty = InMemoryStateStore()
        val recovered = stateMachine(empty)

        recovered.initialize(server, RaftGroupId.randomId(), raftStorage)

        assertEquals(AppliedPosition(2, 7), empty.lastApplied)
        assertEquals(7L, checkNotNull(recovered.latestSnapshot).termIndex.index)
        assertEquals(7L, recovered.lastAppliedTermIndex.index)
    }

    @Test
    fun `environmental apply failure is thrown synchronously for Ratis fail-stop`() {
        val failure = SQLiteStoreException(5, "database is locked")
        val store = mockStateStore()
        doThrow(failure).whenever(store).apply(org.mockito.kotlin.any(), org.mockito.kotlin.any())
        val stateMachine = stateMachine(store)

        val thrown = assertFailsWith<SQLiteStoreException> {
            stateMachine.applyTransaction(transaction(operation(), term = 2, index = 7))
        }

        assertSame(failure, thrown)
    }

    @Test
    fun `committed entry with invalid content is recorded as a rejection instead of halting`() {
        val store = mockStateStore()
        whenever(
            store.recordRejection(org.mockito.kotlin.any(), org.mockito.kotlin.any(), org.mockito.kotlin.any())
        ).thenReturn(AppliedOperationResult(deterministicError = "invalid"))
        val stateMachine = stateMachine(store)
        val unstamped = workOperation()

        val message = stateMachine.applyTransaction(transaction(unstamped, term = 2, index = 7)).join()

        assertEquals("invalid", OperationResult.parseFrom(message.content.toByteArray()).error)
        verify(store).recordRejection(
            org.mockito.kotlin.eq(unstamped),
            org.mockito.kotlin.eq(AppliedPosition(2, 7)),
            org.mockito.kotlin.argThat { isNotEmpty() }
        )
        verify(store, never()).apply(org.mockito.kotlin.any(), org.mockito.kotlin.any())
    }

    @Test
    fun `committed oversized result is durably rejected against the leader stamped limit`() {
        val store = mockStateStore()
        whenever(
            store.recordRejection(org.mockito.kotlin.any(), org.mockito.kotlin.any(), org.mockito.kotlin.any())
        ).thenReturn(AppliedOperationResult(deterministicError = "oversized"))
        val oversized = operation().toBuilder()
            .setMaximumTransactionBytes(4)
            .setMaximumWorkClaimLeaseMillis(60_000)
            .setTransactionChangeset(
                operation().transactionChangeset.toBuilder()
                    .setDeterministicResult(ByteString.copyFrom(ByteArray(5)))
            )
            .build()

        val message = stateMachine(store).applyTransaction(transaction(oversized, term = 2, index = 7)).join()

        assertEquals("oversized", OperationResult.parseFrom(message.content.toByteArray()).error)
        verify(store).recordRejection(
            org.mockito.kotlin.eq(oversized),
            org.mockito.kotlin.eq(AppliedPosition(2, 7)),
            org.mockito.kotlin.argThat { contains("Deterministic result") }
        )
        verify(store, never()).apply(org.mockito.kotlin.any(), org.mockito.kotlin.any())
    }

    @Test
    fun `committed entry for another cluster still fails stop`() {
        val store = mockStateStore()
        val stateMachine = stateMachine(store)

        assertFailsWith<IllegalArgumentException> {
            stateMachine.applyTransaction(transaction(operation().toBuilder().setClusterId("other").build(), 2, 7))
        }
        verify(store, never()).recordRejection(
            org.mockito.kotlin.any(),
            org.mockito.kotlin.any(),
            org.mockito.kotlin.any()
        )
    }

    @Test
    fun `leader asks the store to validate a proposal before appending it`() {
        val store = mockStateStore()
        val proposal = operation().toBuilder().clearRequestRetentionEntries().clearWorkClaimRetentionEntries().build()
        doThrow(InvalidOperationException("malformed")).whenever(store).validateProposal(proposal)
        val request = RaftClientRequest.newBuilder()
            .setClientId(ClientId.randomId())
            .setServerId(RaftPeerId.valueOf("node-1"))
            .setGroupId(RaftGroupId.randomId())
            .setCallId(1)
            .setMessage(
                Message.valueOf(org.apache.ratis.thirdparty.com.google.protobuf.ByteString.copyFrom(proposal.toByteArray()))
            )
            .setType(RaftClientRequest.writeRequestType())
            .build()

        val context = stateMachine(store).startTransaction(request)

        assertIs<InvalidOperationException>(context.exception)
    }

    @Test
    fun `snapshot file must match its recorded checksum`(@TempDir directory: Path) {
        val file = directory.resolve("snapshot.1_7")
        Files.write(file, byteArrayOf(1, 2, 3))
        val recorded = SingleFileSnapshotInfo(FileInfo(file, MD5FileUtil.computeMd5ForFile(file.toFile())), 1, 7)

        assertEquals(file, recorded.verifiedPath())
        assertEquals(file, SingleFileSnapshotInfo(FileInfo(file, null), 1, 7).verifiedPath())
        Files.write(file, byteArrayOf(1, 2, 4))
        assertFailsWith<IllegalStateException> { recorded.verifiedPath() }
    }

    @Test
    fun `durable deterministic rejection completes normally`() {
        val store = mockStateStore()
        whenever(store.apply(org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenReturn(
            AppliedOperationResult(deterministicError = "rejected")
        )
        val stateMachine = stateMachine(store)

        val message = stateMachine.applyTransaction(transaction(operation(), term = 2, index = 7)).join()
        val result = OperationResult.parseFrom(message.content.toByteArray())

        assertEquals("rejected", result.error)
        assertEquals(7L, result.appliedIndex)
    }

    @Test
    fun `committed apply publishes the durable database state`() {
        val store = mockStateStore()
        whenever(store.schemaVersion).thenReturn(1L, 2L)
        whenever(store.lastApplied).thenReturn(AppliedPosition(1, 3), AppliedPosition(2, 7))
        whenever(store.apply(org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenReturn(AppliedOperationResult())
        val stateMachine = stateMachine(store)
        assertEquals(ClusterDatabaseState(1, 1, 3), stateMachine.databaseState())

        stateMachine.applyTransaction(transaction(operation(), term = 2, index = 7)).join()

        assertEquals(ClusterDatabaseState(2, 2, 7), stateMachine.databaseState())
    }

    @Test
    fun `snapshot restore is serialized with speculative JDBC writers`() {
        val store = mockStateStore()
        val snapshot = Path.of("snapshot.db")
        val position = AppliedPosition(2, 7)
        whenever(store.restoreSnapshot(snapshot)).thenReturn(position)
        var coordinated = false
        val stateMachine = SelektRatisStateMachine(
            clusterId = "cache",
            databaseGenerationId = generation,
            settings = settings(),
            store = store,
            applyCoordinator = {
                coordinated = true
                it.run()
            }
        )

        assertEquals(position, stateMachine.restoreSnapshot(snapshot))
        assertTrue(coordinated)
    }

    @Test
    fun `leader stamps work claims from replicated time rather than its wall clock`() {
        val store = mockStateStore()
        whenever(store.lastLeaderTimestampEpochMillis).thenReturn(150)
        val clock = mock<Clock> {
            on { millis() } doReturn 3_600_000
        }
        var monotonicMillis = 10L
        val stateMachine = stateMachine(store, clock) { monotonicMillis * 1_000_000 }

        val first = stampedOperation(stateMachine.preAppendTransaction(proposalTransaction(workOperation())))
        monotonicMillis += 50
        whenever(clock.millis()).thenReturn(100)
        val second = stampedOperation(stateMachine.preAppendTransaction(proposalTransaction(workOperation())))

        assertEquals(150, first.leaderTimestampEpochMillis)
        assertEquals(200, second.leaderTimestampEpochMillis)
        assertEquals(1_000, first.workClaim.leaseDurationMillis)
        assertEquals(100, first.requestRetentionEntries)
        assertEquals(100, first.workClaimRetentionEntries)
        assertEquals(1_024, first.maximumTransactionBytes)
        assertEquals(60_000, first.maximumWorkClaimLeaseMillis)
    }

    @Test
    fun `replica validates committed entries against the leader's stamped limits`() {
        val store = mockStateStore()
        whenever(store.apply(org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenReturn(AppliedOperationResult())
        val stricter = settings().copy(operationLimits = ReplicatedOperationLimits(1024, 10_000))
        val follower = stateMachine(store, settings = stricter)
        val command = workOperation().workClaim.toBuilder().setLeaseDurationMillis(30_000)
        val committed = workOperation().toBuilder()
            .setWorkClaim(command)
            .setLeaderTimestampEpochMillis(100)
            .setRequestRetentionEntries(100)
            .setWorkClaimRetentionEntries(100)
            .setMaximumTransactionBytes(1_024)
            .setMaximumWorkClaimLeaseMillis(60_000)
            .build()

        val message = follower.applyTransaction(transaction(committed, term = 2, index = 7)).join()

        assertEquals(7L, OperationResult.parseFrom(message.content.toByteArray()).appliedIndex)
    }

    @Test
    fun `leader rejects proposer supplied operation limits`() {
        val stateMachine = stateMachine(mockStateStore())
        val operation = workOperation().toBuilder().setMaximumWorkClaimLeaseMillis(Long.MAX_VALUE).build()

        assertFailsWith<IllegalArgumentException> {
            stateMachine.preAppendTransaction(proposalTransaction(operation))
        }
    }

    @Test
    fun `leader rejects a proposer supplied timestamp`() {
        val stateMachine = stateMachine(mockStateStore())
        val operation = workOperation().toBuilder().setLeaderTimestampEpochMillis(1).build()

        assertFailsWith<IllegalArgumentException> {
            stateMachine.preAppendTransaction(proposalTransaction(operation))
        }
    }

    @Test
    fun `leader rejects proposer supplied retention policy`() {
        val stateMachine = stateMachine(mockStateStore())
        val operation = workOperation().toBuilder().setRequestRetentionEntries(1).build()

        assertFailsWith<IllegalArgumentException> {
            stateMachine.preAppendTransaction(proposalTransaction(operation))
        }
    }

    @Test
    fun `leader rejects an over-limit lease before append`() {
        val stateMachine = stateMachine(mockStateStore())
        val command = workOperation().workClaim.toBuilder().setLeaseDurationMillis(60_001)
        val operation = workOperation().toBuilder().setWorkClaim(command).build()

        assertFailsWith<IllegalArgumentException> {
            stateMachine.preAppendTransaction(proposalTransaction(operation))
        }
    }

    private fun stateMachine(
        store: ReplicatedStateStore,
        clock: Clock = Clock.systemUTC(),
        settings: SelektStateMachineSettings = settings(),
        monotonicNanos: () -> Long = System::nanoTime
    ) = SelektRatisStateMachine(
        clusterId = "cache",
        databaseGenerationId = generation,
        settings = settings,
        store = store,
        applyCoordinator = { it.run() },
        replicatedClock = ReplicatedClock(clock, monotonicNanos)
    )

    private fun mockStateStore() = mock<ReplicatedStateStore> {
        on { lastApplied } doReturn AppliedPosition(0, 0)
    }

    private fun operation(): ReplicatedOperation = ReplicatedOperation.newBuilder()
        .setProtocolVersion(PROTOCOL_VERSION)
        .setClusterId("cache")
        .setDatabaseGenerationId(ByteString.copyFrom(generation.toBytes()))
        .setRequestId(ByteString.copyFrom(UUID.randomUUID().toBytes()))
        .setRequestRetentionEntries(100)
        .setWorkClaimRetentionEntries(100)
        .setTransactionChangeset(
            TransactionChangeset.newBuilder().setChangeset(ByteString.copyFrom(byteArrayOf(1)))
        )
        .build()

    private fun settings() = SelektStateMachineSettings(
        operationLimits = ReplicatedOperationLimits(1024, 60_000),
        retention = ReplicatedStateRetention(100, 100),
        snapshotRetentionFileCount = 2
    )

    private fun workOperation(): ReplicatedOperation = ReplicatedOperation.newBuilder()
        .setProtocolVersion(PROTOCOL_VERSION)
        .setClusterId("cache")
        .setDatabaseGenerationId(ByteString.copyFrom(generation.toBytes()))
        .setRequestId(ByteString.copyFrom(UUID.randomUUID().toBytes()))
        .setWorkClaim(
            WorkClaimCommand.newBuilder()
                .setAction(WorkClaimAction.GET_OR_CLAIM)
                .setKey("artifact")
                .setOwner("worker")
                .setLeaseDurationMillis(1_000)
        )
        .build()

    private fun proposalTransaction(operation: ReplicatedOperation): TransactionContext {
        val stateMachineEntry = StateMachineLogEntryProto.newBuilder()
            .setLogData(org.apache.ratis.thirdparty.com.google.protobuf.ByteString.copyFrom(operation.toByteArray()))
            .build()
        return mock {
            on { stateMachineLogEntry } doReturn stateMachineEntry
            on { clientRequest } doReturn mock<RaftClientRequest>()
        }
    }

    private fun stampedOperation(transaction: TransactionContext): ReplicatedOperation =
        ReplicatedOperation.parseFrom(transaction.stateMachineLogEntry.logData.toByteArray())

    private fun transaction(operation: ReplicatedOperation, term: Long, index: Long): TransactionContext {
        val stateMachineEntry = StateMachineLogEntryProto.newBuilder()
            .setLogData(org.apache.ratis.thirdparty.com.google.protobuf.ByteString.copyFrom(operation.toByteArray()))
            .build()
        val logEntry = LogEntryProto.newBuilder()
            .setTerm(term)
            .setIndex(index)
            .setStateMachineLogEntry(stateMachineEntry)
            .build()
        return mock<TransactionContext> {
            on { this.logEntry } doReturn logEntry
            on { this.stateMachineLogEntry } doReturn stateMachineEntry
        }
    }
}
