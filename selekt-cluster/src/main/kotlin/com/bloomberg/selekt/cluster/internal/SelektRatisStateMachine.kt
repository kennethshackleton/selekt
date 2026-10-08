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
import com.bloomberg.selekt.cluster.StateMachineApplyCoordinator
import com.bloomberg.selekt.cluster.internal.protocol.ReplicatedOperation
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.CompletableFuture
import org.apache.ratis.protocol.Message
import org.apache.ratis.protocol.RaftClientRequest
import org.apache.ratis.protocol.RaftGroupId
import org.apache.ratis.server.RaftServer
import org.apache.ratis.server.protocol.TermIndex
import org.apache.ratis.server.storage.FileInfo
import org.apache.ratis.server.storage.RaftStorage
import org.apache.ratis.statemachine.SnapshotInfo
import org.apache.ratis.statemachine.SnapshotRetentionPolicy
import org.apache.ratis.statemachine.StateMachineStorage
import org.apache.ratis.statemachine.TransactionContext
import org.apache.ratis.statemachine.impl.BaseStateMachine
import org.apache.ratis.statemachine.impl.SimpleStateMachineStorage
import org.apache.ratis.statemachine.impl.SingleFileSnapshotInfo
import org.apache.ratis.util.MD5FileUtil

internal data class SelektStateMachineSettings(
    val operationLimits: ReplicatedOperationLimits,
    val retention: ReplicatedStateRetention,
    val snapshotRetentionFileCount: Int
)

internal class SelektRatisStateMachine(
    private val clusterId: String,
    private val databaseGenerationId: UUID,
    private val settings: SelektStateMachineSettings,
    private val store: ReplicatedStateStore,
    private val applyCoordinator: StateMachineApplyCoordinator,
    private val replicatedClock: ReplicatedClock = ReplicatedClock()
) : BaseStateMachine() {
    private val lock = Any()
    private val storage = SimpleStateMachineStorage()

    @Volatile
    private var databaseState = store.databaseState()

    init {
        replicatedClock.observe(store.lastLeaderTimestampEpochMillis)
    }

    override fun initialize(server: RaftServer, groupId: RaftGroupId, raftStorage: RaftStorage) {
        super.initialize(server, groupId, raftStorage)
        storage.init(raftStorage)
        val snapshot = storage.loadLatestSnapshot()
        snapshot?.takeIf { it.termIndex.index > store.lastApplied.index }
            ?.let { snapshot ->
                val restored = restoreSnapshot(snapshot.verifiedPath())
                require(restored == snapshot.termIndex.toAppliedPosition()) {
                    "Snapshot contents and filename have different applied positions."
                }
            }
        store.lastApplied.takeIf { it.index > 0 }?.let {
            setLastAppliedTermIndex(TermIndex.valueOf(it.term, it.index))
            // SQLite may have durably applied entries after the latest Raft snapshot before a process crash.
            // Ratis starts replay from getLatestSnapshot(), not getLastAppliedTermIndex(). Publish that durable
            // position before its updater starts, so it neither reapplies transactions nor moves the index back.
            if (snapshot == null || it.index > snapshot.termIndex.index) {
                takeSnapshot()
            }
        }
    }

    override fun startTransaction(request: RaftClientRequest): TransactionContext = try {
        store.validateProposal(parseAndValidate(request.message.content.toByteArray(), leaderStamped = false))
        super.startTransaction(request)
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        // Ratis replies with a non-retryable StateMachineException only when the rejection is carried in the
        // context; a thrown exception reaches the client as a transport failure that it retries indefinitely.
        TransactionContext.newBuilder()
            .setStateMachine(this)
            .setClientRequest(request)
            .build()
            .apply { setException(failure) }
    }

    override fun preAppendTransaction(transaction: TransactionContext): TransactionContext {
        val operation = parseAndValidate(
            transaction.stateMachineLogEntry.logData.toByteArray(),
            leaderStamped = false
        )
        // Every replica validates the committed entry against the leader's policy, not its own configuration.
        val builder = operation.toBuilder()
            .setRequestRetentionEntries(settings.retention.requestEntries)
            .setWorkClaimRetentionEntries(settings.retention.workClaimEntries)
            .setMaximumTransactionBytes(settings.operationLimits.maximumTransactionBytes.toLong())
            .setMaximumWorkClaimLeaseMillis(settings.operationLimits.maximumWorkClaimLeaseMillis)
        if (operation.hasWorkClaim()) {
            // Unlike startTransaction, Ratis invokes this callback in strict Raft log order.
            builder.leaderTimestampEpochMillis = replicatedClock.stamp()
        }
        val stamped = builder.build()
        validate(stamped, leaderStamped = true)
        val logEntry = transaction.stateMachineLogEntry.toBuilder()
            .setLogData(org.apache.ratis.thirdparty.com.google.protobuf.ByteString.copyFrom(stamped.toByteArray()))
            .build()
        return TransactionContext.newBuilder()
            .setStateMachine(this)
            .setClientRequest(checkNotNull(transaction.clientRequest) { "Leader transaction has no client request." })
            .setStateMachineLogEntry(logEntry)
            .setStateMachineContext(transaction.stateMachineContext)
            .build()
    }

    override fun applyTransaction(transaction: TransactionContext): CompletableFuture<Message> {
        val logEntry = checkNotNull(transaction.logEntry) { "Committed transaction has no log entry." }
        val position = AppliedPosition(logEntry.term, logEntry.index)
        val operation = ReplicatedOperation.parseFrom(transaction.stateMachineLogEntry.logData.toByteArray())
        // Content that every replica judges identically is recorded as a rejection; halting here would halt every
        // replica on the same committed entry, permanently.
        val invalid = try {
            validate(operation, leaderStamped = true)
            null
        } catch (failure: InvalidOperationException) {
            failure.message ?: "Invalid operation."
        }
        val reply = synchronized(lock) {
            var applied: AppliedOperationResult? = null
            applyCoordinator.coordinate {
                applied = invalid?.let { store.recordRejection(operation, position, it) } ?: store.apply(operation, position)
                if (invalid == null && operation.hasWorkClaim()) {
                    replicatedClock.observe(operation.leaderTimestampEpochMillis)
                }
                databaseState = store.databaseState()
            }
            updateLastAppliedTermIndex(position.term, position.index)
            resultMessage(operation.requestId, position.term, position.index, checkNotNull(applied)).toByteArray()
        }
        return CompletableFuture.completedFuture(Message.valueOf(ByteBuffer.wrap(reply)))
    }

    override fun query(request: Message): CompletableFuture<Message> = try {
        val response = synchronized(lock) { store.query(request.content.toByteArray()) }
        CompletableFuture.completedFuture(Message.valueOf(ByteBuffer.wrap(response)))
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        CompletableFuture.failedFuture(failure)
    }

    override fun takeSnapshot(): Long = synchronized(lock) {
        val position = store.lastApplied
        if (position.index <= 0) {
            return@synchronized INVALID_LOG_INDEX
        }
        val destination = storage.getSnapshotFile(position.term, position.index).toPath()
        val temporary = destination.resolveSibling("${destination.fileName}.tmp")
        Files.deleteIfExists(temporary)
        try {
            store.writeSnapshot(temporary, position)
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            val digest = MD5FileUtil.computeAndSaveMd5ForFile(destination.toFile())
            storage.updateLatestSnapshot(
                SingleFileSnapshotInfo(FileInfo(destination, digest), position.term, position.index)
            )
            storage.cleanupOldSnapshots(object : SnapshotRetentionPolicy {
                override fun getNumSnapshotsRetained(): Int = settings.snapshotRetentionFileCount
            })
            position.index
        } catch (failure: IOException) {
            Files.deleteIfExists(temporary)
            throw failure
        }
    }

    override fun reinitialize() {
        val snapshot = checkNotNull(storage.loadLatestSnapshot()) { "No snapshot is available for reinitialization." }
        val restored = synchronized(lock) { restoreSnapshot(snapshot.verifiedPath()) }
        require(restored == snapshot.termIndex.toAppliedPosition()) {
            "Restored snapshot position does not match its manifest."
        }
        setLastAppliedTermIndex(TermIndex.valueOf(restored.term, restored.index))
    }

    override fun getStateMachineStorage(): StateMachineStorage = storage

    override fun getLatestSnapshot(): SnapshotInfo? = storage.latestSnapshot

    override fun close() {
        store.close()
        super.close()
    }

    internal fun restoreSnapshot(path: Path): AppliedPosition {
        var restored: AppliedPosition? = null
        applyCoordinator.coordinate {
            restored = store.restoreSnapshot(path)
            replicatedClock.observe(store.lastLeaderTimestampEpochMillis)
            databaseState = store.databaseState()
        }
        return checkNotNull(restored)
    }

    internal fun databaseState(): ClusterDatabaseState = databaseState

    private fun parseAndValidate(bytes: ByteArray, leaderStamped: Boolean): ReplicatedOperation =
        ReplicatedOperation.parseFrom(bytes).also { validate(it, leaderStamped) }

    private fun validate(operation: ReplicatedOperation, leaderStamped: Boolean) = operation.validate(
        clusterId,
        databaseGenerationId,
        settings.operationLimits,
        leaderStamped
    )

    private fun TermIndex.toAppliedPosition() = AppliedPosition(term, index)


    private companion object {
        const val INVALID_LOG_INDEX = -1L
    }
}

private fun ReplicatedStateStore.databaseState(): ClusterDatabaseState {
    val position = lastApplied
    return ClusterDatabaseState(
        schemaVersion = schemaVersion,
        appliedTerm = position.term,
        appliedIndex = position.index
    )
}

/** Returns the snapshot's file after checking it against its recorded checksum, when one was recorded. */
internal fun SingleFileSnapshotInfo.verifiedPath(): Path {
    val path = file.path
    file.fileDigest?.let { recorded ->
        check(MD5FileUtil.computeMd5ForFile(path.toFile()) == recorded) {
            "Snapshot $path does not match its recorded checksum."
        }
    }
    return path
}
