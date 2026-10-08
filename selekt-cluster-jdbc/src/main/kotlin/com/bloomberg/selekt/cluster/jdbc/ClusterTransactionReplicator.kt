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

import com.bloomberg.selekt.SQLTransactionReplicator
import com.bloomberg.selekt.cluster.ClusterCommitException
import com.bloomberg.selekt.cluster.ClusterDatabaseState
import com.bloomberg.selekt.cluster.ClusterOperationRejectedException
import com.bloomberg.selekt.cluster.ClusterReadException
import com.bloomberg.selekt.cluster.SelektClusterNode
import com.bloomberg.selekt.cluster.SelektClusterStatus
import com.bloomberg.selekt.cluster.StateMachineApplyCoordinator
import java.sql.SQLFeatureNotSupportedException
import java.sql.SQLNonTransientConnectionException
import java.sql.SQLNonTransientException
import java.sql.SQLRecoverableException
import java.sql.SQLTimeoutException
import java.sql.SQLTransactionRollbackException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import javax.annotation.concurrent.GuardedBy
import kotlin.concurrent.withLock

/**
 * Serializes speculative JDBC writers with committed state-machine application on the same SQLite database.
 *
 * A writer waits at most [acquireTimeout] for the gate. A committed apply that has waited [transactionLease] revokes
 * and interrupts the exact writer acquisition holding it back. The holder then has [revocationTimeout] to release
 * the gate; otherwise its physical SQLite transaction is forcibly rolled back and the writer generation is detached.
 * If forced rollback is unavailable or fails, the final wait is bounded by another [revocationTimeout] and
 * [onUnrecoverableStall] is notified before application fails closed.
 */
internal class ClusterApplyCoordinator(
    private val acquireTimeout: Duration = Duration.ofSeconds(DEFAULT_ACQUIRE_TIMEOUT_SECONDS),
    private val transactionLease: Duration = Duration.ofSeconds(DEFAULT_TRANSACTION_LEASE_SECONDS),
    private val revocationTimeout: Duration = acquireTimeout
) : StateMachineApplyCoordinator {
    private data class WriterAcquisition(val generation: Long) {
        @Volatile
        var revoked = false

        @Volatile
        var interrupt: (() -> Unit)? = null

        var forceRollback: (() -> Unit)? = null
        var forciblyReleased = false
        var forceReleaseRequested = false
        var forceRollbackAttempted = false
        var forceRollbackFailure: Throwable? = null
    }

    private val lock = ReentrantLock(true)
    private val gateChanged = lock.newCondition()
    private val threadWriter = ThreadLocal<WriterAcquisition>()

    @GuardedBy("lock")
    private var activeWriter: WriterAcquisition? = null

    @GuardedBy("lock")
    private var nextWriterGeneration = 0L

    @GuardedBy("lock")
    private var applyInProgress = false

    @GuardedBy("lock")
    private var applyWaiters = 0

    @Volatile
    var onStalledApply: () -> Unit = {}

    @Volatile
    var onUnrecoverableStall: (Throwable?) -> Unit = {}

    /** Returns `false` if the gate could not be acquired within the acquisition timeout. */
    fun acquireSpeculativeWriter(): Boolean {
        check(threadWriter.get() == null) { "The current thread already owns the speculative writer gate." }
        lock.lockInterruptibly()
        try {
            if (!awaitGate(acquireTimeout.toNanos()) { activeWriter != null || applyInProgress || applyWaiters > 0 }) {
                return false
            }
            val writer = WriterAcquisition(++nextWriterGeneration)
            activeWriter = writer
            threadWriter.set(writer)
            return true
        } finally {
            lock.unlock()
        }
    }

    fun transactionConnectionAcquired(interrupt: () -> Unit) = transactionConnectionAcquired(interrupt, null)

    fun transactionConnectionAcquired(interrupt: () -> Unit, forceRollback: (() -> Unit)?) {
        val writer = checkNotNull(threadWriter.get()) {
            "The current thread does not own the speculative writer gate."
        }
        lock.withLock {
            check(activeWriter === writer) { "Writer generation ${writer.generation} does not own the apply gate." }
            writer.interrupt = interrupt
            writer.forceRollback = forceRollback
            if (writer.forceReleaseRequested) {
                gateChanged.signalAll()
            }
        }
    }

    fun isRevoked(): Boolean = threadWriter.get()?.revoked == true

    fun isHeldByCurrentThread(): Boolean = threadWriter.get() != null

    fun releaseForReplication() {
        releaseWriter(required = true)
    }

    fun releaseSpeculativeWriter() {
        releaseWriter(required = false)
    }

    override fun coordinate(operation: Runnable) {
        acquireApplyGate()
        try {
            operation.run()
        } finally {
            lock.withLock {
                applyInProgress = false
                gateChanged.signalAll()
            }
        }
    }

    private fun acquireApplyGate() {
        try {
            lock.lockInterruptibly()
            try {
                acquireApplyGateWhileLocked()
            } finally {
                lock.unlock()
            }
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while waiting for a speculative writer.", failure)
        }
    }

    @GuardedBy("lock")
    private fun acquireApplyGateWhileLocked() {
        ++applyWaiters
        try {
            if (!awaitGate(transactionLease.toNanos()) { activeWriter != null || applyInProgress }) {
                revokeStalledWriter()
                if (!awaitGate(revocationTimeout.toNanos()) { activeWriter != null || applyInProgress }) {
                    activeWriter?.forceReleaseRequested = true
                    awaitForcedWriterRelease()
                }
            }
            applyInProgress = true
        } finally {
            --applyWaiters
        }
    }

    @GuardedBy("lock")
    private fun revokeStalledWriter() {
        val writer = activeWriter ?: return
        writer.revoked = true
        writer.interrupt?.let { runCatching(it) }
        runCatching(onStalledApply)
    }

    @GuardedBy("lock")
    private fun forceReleaseStalledWriter() {
        activeWriter?.takeUnless(WriterAcquisition::forceRollbackAttempted)?.let(::attemptForceRelease)
    }

    @GuardedBy("lock")
    private fun attemptForceRelease(writer: WriterAcquisition) {
        writer.forceRollback?.let { forceRollback ->
            writer.forceRollbackAttempted = true
            val result = runCatching(forceRollback)
            if (result.isSuccess) {
                check(activeWriter === writer) { "Writer generation changed while the apply gate was locked." }
                writer.forciblyReleased = true
                activeWriter = null
                gateChanged.signalAll()
            } else {
                writer.forceRollbackFailure = result.exceptionOrNull()
            }
        }
    }

    @GuardedBy("lock")
    private fun awaitGate(timeoutNanos: Long, blocked: () -> Boolean): Boolean {
        var remainingNanos = timeoutNanos
        while (blocked()) {
            if (remainingNanos <= 0L) {
                return false
            }
            remainingNanos = gateChanged.awaitNanos(remainingNanos)
        }
        return true
    }

    @GuardedBy("lock")
    private fun awaitForcedWriterRelease() {
        var remainingNanos = revocationTimeout.toNanos()
        while (activeWriter != null || applyInProgress) {
            forceReleaseStalledWriter()
            if (activeWriter == null && !applyInProgress) {
                return
            }
            if (remainingNanos <= 0L) {
                val failure = activeWriter?.forceRollbackFailure
                runCatching { onUnrecoverableStall(failure) }
                throw IllegalStateException(
                    "Could not safely release a revoked speculative writer; the local replica must stop.",
                    failure
                )
            }
            remainingNanos = gateChanged.awaitNanos(remainingNanos)
        }
    }

    private fun releaseWriter(required: Boolean) {
        val writer = threadWriter.get()
        if (writer == null) {
            check(!required) { "The current thread does not own the speculative writer gate." }
            threadWriter.remove()
            return
        }
        lock.withLock {
            if (!writer.forciblyReleased) {
                check(activeWriter === writer) { "Writer generation ${writer.generation} does not own the apply gate." }
                activeWriter = null
                gateChanged.signalAll()
            }
        }
        threadWriter.remove()
    }
}

internal class ClusterTransactionReplicator(
    private val node: SelektClusterNode,
    private val readConsistency: ClusterReadConsistency,
    private val applyCoordinator: ClusterApplyCoordinator = ClusterApplyCoordinator()
) : SQLTransactionReplicator {
    private val linearizableReadScopeDepth = ThreadLocal.withInitial { 0 }
    private val transactionDatabaseState = ThreadLocal<ClusterDatabaseState>()
    private val transactionTerm = ThreadLocal<Long>()
    private val transactionReadsAwaitConfirmation = ThreadLocal.withInitial { false }

    override val requiresStatementAuthorizer = true

    override fun beforeTransaction() {
        if (applyCoordinator.isHeldByCurrentThread()) {
            throw SQLNonTransientException(
                "A clustered write transaction is already open on this thread; finish it before starting another.",
                "25001"
            )
        }
        val acquired = try {
            applyCoordinator.acquireSpeculativeWriter()
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SQLNonTransientConnectionException("Interrupted while waiting for the cluster writer.", "57014", failure)
        }
        if (!acquired) {
            throw SQLTimeoutException("Timed out waiting for the cluster writer.", "HYT00")
        }
        try {
            transactionTerm.set(requireReadyLeader().term)
            transactionDatabaseState.set(node.databaseState())
        } catch (failure: Throwable) {
            clearTransactionState()
            applyCoordinator.releaseSpeculativeWriter()
            throw failure
        }
    }

    override fun transactionConnectionAcquired(interrupt: () -> Unit, forceRollback: () -> Unit) {
        applyCoordinator.transactionConnectionAcquired(interrupt, forceRollback)
    }

    override fun replicate(changeset: ByteArray) {
        requireNotRevoked()
        if (changeset.isEmpty()) {
            if (transactionReadsAwaitConfirmation.get()) {
                applyCoordinator.releaseForReplication()
                confirmTransactionReads()
            }
            return
        }
        val databaseState = checkNotNull(transactionDatabaseState.get()) {
            "No database state was captured for the speculative transaction."
        }
        applyCoordinator.releaseForReplication()
        try {
            node.submitChangeset(
                requestId = UUID.randomUUID(),
                changeset = changeset,
                databaseState = databaseState
            )
        } catch (failure: ClusterOperationRejectedException) {
            throw SQLTransactionRollbackException(
                "Cluster transaction was rejected and was not applied.",
                SQLSTATE_SERIALIZATION_FAILURE,
                failure
            )
        } catch (failure: ClusterCommitException) {
            throw SQLRecoverableException(
                "Cluster commit failed; its outcome may be unknown.",
                "08007",
                failure
            )
        } catch (failure: IllegalStateException) {
            throw SQLNonTransientConnectionException(CLUSTER_UNAVAILABLE, SQLSTATE_CONNECTION_FAILURE, failure)
        } catch (failure: IllegalArgumentException) {
            throw SQLNonTransientException(
                "The transaction's changeset exceeds the cluster's maximum transaction size.",
                SQLSTATE_PROGRAM_LIMIT_EXCEEDED,
                failure
            )
        }
    }

    override fun afterTransaction() {
        try {
            applyCoordinator.releaseSpeculativeWriter()
        } finally {
            clearTransactionState()
        }
    }

    private fun requireNotRevoked() {
        if (applyCoordinator.isRevoked()) {
            throw SQLTransactionRollbackException(
                "The transaction held the cluster writer beyond the transaction lease while Raft application " +
                    "waited, and was revoked.",
                SQLSTATE_SERIALIZATION_FAILURE
            )
        }
    }

    private fun clearTransactionState() {
        transactionDatabaseState.remove()
        transactionTerm.remove()
        transactionReadsAwaitConfirmation.remove()
    }

    private fun confirmTransactionReads() {
        // While the transaction held the apply gate this leader could not apply, and so could not acknowledge, any
        // write; its reads saw current state unless leadership changed. A barrier proving leadership in the
        // transaction's starting term rules that out.
        awaitLinearizableRead()
        val status = requireReadyLeader()
        if (status.term != transactionTerm.get()) {
            throw SQLTransactionRollbackException(
                "Leadership changed during the transaction; the reads it returned may be stale.",
                SQLSTATE_SERIALIZATION_FAILURE
            )
        }
    }

    /** Throws if the current thread holds the apply gate, because [operation] would wait on an apply it blocks. */
    internal fun requireNoOpenWriteTransaction(operation: String) {
        check(!applyCoordinator.isHeldByCurrentThread()) {
            "$operation waits for Raft application and cannot run while this thread has an open clustered JDBC " +
                "write transaction; commit or roll back first."
        }
    }

    override fun beforePrepare(sql: String) {
        requireNotRevoked()
        requireReadyLeader()
        validateStatementBoundary(sql)
    }

    override fun beforeStatement(sql: String, readOnly: Boolean) {
        requireNotRevoked()
        requireReadyLeader()
        validateStatementBoundary(sql)
        if (readOnly && readConsistency == ClusterReadConsistency.LINEARIZABLE && !inLinearizableReadScope()) {
            if (applyCoordinator.isHeldByCurrentThread()) {
                // A barrier would wait for an apply this transaction blocks; confirm once at commit instead.
                transactionReadsAwaitConfirmation.set(true)
            } else {
                awaitLinearizableRead()
            }
        }
    }

    private fun validateStatementBoundary(sql: String) {
        val statementOffset = skipWhitespaceAndComments(sql, 0)
        if (statementOffset == sql.length || sql[statementOffset] == ';' || sql[statementOffset] == '\u0000') {
            throw SQLFeatureNotSupportedException(
                "Clustered JDBC requires exactly one non-empty SQL statement.",
                SQLSTATE_FEATURE_NOT_SUPPORTED
            )
        }
        if (sql.hasExecutableTail(statementOffset)) {
            throw SQLFeatureNotSupportedException(
                "Clustered JDBC accepts exactly one SQL statement.",
                SQLSTATE_FEATURE_NOT_SUPPORTED
            )
        }
    }

    internal fun <T> readLinearizably(operation: () -> T): T {
        awaitLinearizableRead()
        val previousDepth = linearizableReadScopeDepth.get()
        linearizableReadScopeDepth.set(previousDepth + 1)
        return try {
            operation()
        } finally {
            restoreLinearizableReadScope(previousDepth)
        }
    }

    private fun restoreLinearizableReadScope(previousDepth: Int) {
        if (previousDepth == 0) {
            linearizableReadScopeDepth.remove()
        } else {
            linearizableReadScopeDepth.set(previousDepth)
        }
    }

    internal fun awaitLinearizableRead() {
        try {
            node.linearizableReadBarrier()
        } catch (failure: ClusterReadException) {
            throw SQLNonTransientConnectionException(
                "The local node could not complete a linearizable read barrier.",
                SQLSTATE_CONNECTION_FAILURE,
                failure
            )
        } catch (failure: IllegalStateException) {
            throw SQLNonTransientConnectionException(
                CLUSTER_UNAVAILABLE,
                SQLSTATE_CONNECTION_FAILURE,
                failure
            )
        }
    }

    private fun inLinearizableReadScope(): Boolean = linearizableReadScopeDepth.get() > 0

    @Suppress("TooGenericExceptionCaught")
    private fun requireReadyLeader(): SelektClusterStatus {
        val status = try {
            node.status()
        } catch (failure: Exception) {
            throw SQLNonTransientConnectionException(
                CLUSTER_UNAVAILABLE,
                SQLSTATE_CONNECTION_FAILURE,
                failure
            )
        }
        if (!status.leaderReady) {
            throw SQLNonTransientConnectionException(
                "Clustered JDBC is leader-only; local node ${status.nodeId} is not the ready leader " +
                    "(leader=${status.leaderId ?: "unknown"}).",
                SQLSTATE_CONNECTION_FAILURE
            )
        }
        return status
    }

    private companion object {
        const val CLUSTER_UNAVAILABLE = "Cluster node is unavailable."
        const val SQLSTATE_CONNECTION_FAILURE = "08006"
        const val SQLSTATE_FEATURE_NOT_SUPPORTED = "0A000"
        const val SQLSTATE_SERIALIZATION_FAILURE = "40001"
        const val SQLSTATE_PROGRAM_LIMIT_EXCEEDED = "54000"
    }
}

private fun Char.isSqliteWhitespace(): Boolean = this == ' ' || this in '\t'..'\r'

private fun skipWhitespaceAndComments(sql: String, start: Int): Int {
    var offset = start
    while (offset < sql.length) {
        offset = when {
            sql[offset].isSqliteWhitespace() -> offset + 1
            sql.startsWith("--", offset) -> sql.indexOf('\n', offset + 2).takeIf { it >= 0 } ?: sql.length
            sql.startsWith("/*", offset) -> sql.indexOf("*/", offset + 2).takeIf { it >= 0 }?.plus(2) ?: sql.length
            else -> return offset
        }
    }
    return offset
}

@Suppress("CyclomaticComplexMethod", "ReturnCount")
private fun String.hasExecutableTail(start: Int): Boolean {
    var offset = start
    var quoteEnd: Char? = null
    while (offset < length) {
        val character = this[offset]
        when {
            quoteEnd != null && character == quoteEnd ->
                if (offset + 1 < length && this[offset + 1] == quoteEnd && quoteEnd != ']') {
                    ++offset
                } else {
                    quoteEnd = null
                }
            quoteEnd != null -> Unit
            startsWith("--", offset) -> offset = indexOf('\n', offset + 2).takeIf { it >= 0 } ?: length
            startsWith("/*", offset) -> offset = indexOf("*/", offset + 2).takeIf { it >= 0 }?.plus(1) ?: length
            character == '\'' || character == '"' || character == '`' -> quoteEnd = character
            character == '[' -> quoteEnd = ']'
            character == '\u0000' -> return true
            character == ';' -> return skipWhitespaceAndComments(this, offset + 1) < length
        }
        ++offset
    }
    return false
}

private const val DEFAULT_ACQUIRE_TIMEOUT_SECONDS = 10L
private const val DEFAULT_TRANSACTION_LEASE_SECONDS = 30L
