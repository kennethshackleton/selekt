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

import com.bloomberg.selekt.cluster.ClusterCommitResult
import com.bloomberg.selekt.cluster.SelektClusterMember
import com.bloomberg.selekt.cluster.SelektClusterMemberRole
import com.bloomberg.selekt.cluster.SelektClusterMembership
import com.bloomberg.selekt.cluster.SelektClusterConfiguration
import com.bloomberg.selekt.cluster.SelektClusterNode
import com.bloomberg.selekt.cluster.SelektClusterStatus
import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import java.io.Closeable
import java.io.PrintWriter
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLNonTransientConnectionException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger
import javax.sql.DataSource

/**
 * Leader-only JDBC facade over an embedded [SelektClusterNode].
 *
 * Mutating JDBC transactions execute speculatively against the local leader, are captured as
 * SQLite Session changesets, rolled back locally, and then committed through Raft. DDL must be
 * submitted with [submitSchemaCommand].
 */
class SelektClusterDataSource private constructor(
    val configuration: SelektClusterConfiguration,
    val readConsistency: ClusterReadConsistency,
    private val node: SelektClusterNode,
    private val delegate: SelektDataSource,
    internal val applyCoordinator: ClusterApplyCoordinator
) : DataSource, Closeable {
    private val logger = Logger.getLogger(SelektClusterDataSource::class.java.name)
    private val closed = AtomicBoolean(false)
    private val clusterTransactionReplicator = ClusterTransactionReplicator(node, readConsistency, applyCoordinator)

    internal constructor(
        configuration: SelektClusterConfiguration,
        readConsistency: ClusterReadConsistency,
        node: SelektClusterNode,
        delegate: SelektDataSource
    ) : this(configuration, readConsistency, node, delegate, ClusterApplyCoordinator())

    /**
     * Hands leadership to another voter after a speculative transaction held back local Raft application beyond the
     * transaction lease, so that the cluster keeps serving even if that transaction never returns.
     */
    internal fun yieldLeadership() {
        runCatching {
            if (!node.status().leaderReady) {
                return
            }
            node.members().members
                .filter { it.role == SelektClusterMemberRole.VOTER && it.nodeId != configuration.nodeId }
                .firstOrNull { runCatching { node.transferLeadership(it.nodeId, configuration.requestTimeout) }.isSuccess }
        }
    }

    private constructor(
        configuration: SelektClusterConfiguration,
        readConsistency: ClusterReadConsistency,
        components: ClusterDataSourceComponents
    ) : this(configuration, readConsistency, components.node, components.delegate, components.applyCoordinator)

    @JvmOverloads
    constructor(
        configuration: SelektClusterConfiguration,
        readConsistency: ClusterReadConsistency = ClusterReadConsistency.LINEARIZABLE
    ) : this(configuration, readConsistency, createComponents(configuration))

    private val leadershipYielder = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "selekt-cluster-leadership-yield").apply { isDaemon = true }
    }
    private val failureStopper = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "selekt-cluster-failure-stop").apply { isDaemon = true }
    }

    init {
        try {
            applyCoordinator.onStalledApply = { leadershipYielder.execute(::yieldLeadership) }
            applyCoordinator.onUnrecoverableStall = { cause ->
                failureStopper.execute {
                    logger.log(
                        Level.SEVERE,
                        "Stopping the local cluster replica because a revoked JDBC writer could not be released safely.",
                        cause
                    )
                    close()
                }
            }
            delegate.databasePath = configuration.databasePath.toString()
            delegate.borrowWaitTimeoutMillis = maxOf(1L, configuration.requestTimeout.toMillis())
            delegate.transactionReplicator = clusterTransactionReplicator
            node.start()
        } catch (failure: Throwable) {
            leadershipYielder.shutdownNow()
            failureStopper.shutdownNow()
            runCatching(delegate::close).exceptionOrNull()?.let(failure::addSuppressed)
            runCatching(node::close).exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    var maxPoolSize: Int
        get() = delegate.maxPoolSize
        set(value) { delegate.maxPoolSize = value }

    var busyTimeout: Int
        get() = delegate.busyTimeout
        set(value) { delegate.busyTimeout = value }

    var pageCacheSizeKiB: Int?
        get() = delegate.pageCacheSizeKiB
        set(value) { delegate.pageCacheSizeKiB = value }

    var cursorWindowSize: Int
        get() = delegate.cursorWindowSize
        set(value) { delegate.cursorWindowSize = value }

    var cursorWindowByteSize: Int
        get() = delegate.cursorWindowByteSize
        set(value) { delegate.cursorWindowByteSize = value }

    var foreignKeys: Boolean
        get() = delegate.foreignKeys
        set(value) { delegate.foreignKeys = value }

    fun status(): SelektClusterStatus = node.status()

    fun members(): SelektClusterMembership = node.members()

    fun joinAsListener(
        member: SelektClusterMember,
        expectedConfigurationIndex: Long
    ): SelektClusterMembership = withoutOpenWriteTransaction("joinAsListener") {
        node.joinAsListener(member, expectedConfigurationIndex)
    }

    fun promoteToVoter(
        nodeId: String,
        expectedConfigurationIndex: Long
    ): SelektClusterMembership = withoutOpenWriteTransaction("promoteToVoter") {
        node.promoteToVoter(nodeId, expectedConfigurationIndex)
    }

    fun demoteToListener(
        nodeId: String,
        expectedConfigurationIndex: Long
    ): SelektClusterMembership = withoutOpenWriteTransaction("demoteToListener") {
        node.demoteToListener(nodeId, expectedConfigurationIndex)
    }

    fun removeMember(
        nodeId: String,
        expectedConfigurationIndex: Long
    ): SelektClusterMembership = withoutOpenWriteTransaction("removeMember") {
        node.removeMember(nodeId, expectedConfigurationIndex)
    }

    fun reconfigure(
        expectedConfigurationIndex: Long,
        desiredMembers: List<SelektClusterMember>
    ): SelektClusterMembership = withoutOpenWriteTransaction("reconfigure") {
        node.reconfigure(expectedConfigurationIndex, desiredMembers)
    }

    @JvmOverloads
    fun transferLeadership(nodeId: String, timeout: Duration = configuration.requestTimeout) {
        withoutOpenWriteTransaction("transferLeadership") {
            node.transferLeadership(nodeId, timeout)
        }
    }

    /**
     * Confirms leadership and waits until the local SQLite replica has applied the quorum-confirmed
     * commit index. Prefer [readLinearizably], which also scopes the subsequent local read safely.
     */
    fun linearizableReadBarrier() {
        requireOpenLeader()
        withoutOpenWriteTransaction("linearizableReadBarrier") {
            clusterTransactionReplicator.awaitLinearizableRead()
        }
    }

    /**
     * Executes [operation] as one linearizable read operation.
     *
     * The callback receives a fresh, read-only auto-commit connection after a single Raft read-index
     * barrier. The connection is closed when the callback returns and must not escape the callback.
     */
    fun <T> readLinearizably(operation: ClusterReadOperation<T>): T {
        requireOpenLeader()
        clusterTransactionReplicator.requireNoOpenWriteTransaction("readLinearizably")
        return delegate.connection.use { connection ->
            connection.isReadOnly = true
            clusterTransactionReplicator.readLinearizably {
                operation.execute(connection)
            }
        }
    }

    @JvmOverloads
    fun submitSchemaCommand(
        expectedVersion: Long,
        targetVersion: Long,
        sql: String,
        requestId: UUID = UUID.randomUUID()
    ): ClusterCommitResult = withoutOpenWriteTransaction("submitSchemaCommand") {
        node.submitSchemaCommand(requestId, expectedVersion, targetVersion, sql)
    }

    fun takeSnapshot(): Long = withoutOpenWriteTransaction("takeSnapshot") { node.takeSnapshot() }

    override fun getConnection(): Connection {
        requireOpenLeader()
        return delegate.connection
    }

    override fun getConnection(username: String?, password: String?): Connection {
        requireOpenLeader()
        return delegate.getConnection(username, password)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                delegate.close()
            } finally {
                leadershipYielder.shutdownNow()
                // This close may be running on failureStopper after an unrecoverable apply stall. Do not interrupt
                // that thread before Ratis has completed its own graceful shutdown.
                failureStopper.shutdown()
                node.close()
            }
        }
    }

    fun isClosed(): Boolean = closed.get()

    override fun getLogWriter(): PrintWriter? = delegate.logWriter

    override fun setLogWriter(out: PrintWriter?) {
        delegate.logWriter = out
    }

    override fun getLoginTimeout(): Int = delegate.loginTimeout

    override fun setLoginTimeout(seconds: Int) {
        delegate.loginTimeout = seconds
    }

    override fun getParentLogger(): Logger = delegate.parentLogger

    // The delegate is deliberately not exposed: reconfiguring it could bypass replication and the leader check.
    override fun <T> unwrap(iface: Class<T>): T = if (iface.isInstance(this)) {
        iface.cast(this)
    } else {
        throw SQLException("Cannot unwrap to ${iface.name}")
    }

    override fun isWrapperFor(iface: Class<*>): Boolean = iface.isInstance(this)

    private inline fun <T> withoutOpenWriteTransaction(operation: String, block: () -> T): T {
        clusterTransactionReplicator.requireNoOpenWriteTransaction(operation)
        return block()
    }

    private fun requireOpenLeader() {
        if (closed.get()) {
            throw SQLException("DataSource is closed")
        }
        val status = node.status()
        if (!status.leaderReady) {
            throw SQLNonTransientConnectionException(
                "Clustered JDBC is leader-only; local node ${status.nodeId} is not the ready leader " +
                    "(leader=${status.leaderId ?: "unknown"}).",
                "08006"
            )
        }
    }
}

private data class ClusterDataSourceComponents(
    val applyCoordinator: ClusterApplyCoordinator,
    val node: SelektClusterNode,
    val delegate: SelektDataSource
)

private fun createComponents(configuration: SelektClusterConfiguration): ClusterDataSourceComponents {
    val coordinator = ClusterApplyCoordinator(
        acquireTimeout = configuration.requestTimeout,
        transactionLease = configuration.transactionLease,
        revocationTimeout = configuration.requestTimeout
    )
    // The delegate holds no connections until first use, so creating it before the node needs no cleanup path.
    val delegate = SelektDataSource()
    val node = SelektClusterNode.open(configuration, coordinator)
    return ClusterDataSourceComponents(
        applyCoordinator = coordinator,
        node = node,
        delegate = delegate
    )
}
