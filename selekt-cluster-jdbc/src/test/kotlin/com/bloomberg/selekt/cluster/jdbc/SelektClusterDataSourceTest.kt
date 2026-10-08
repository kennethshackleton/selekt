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
import com.bloomberg.selekt.cluster.ClusterCommitResult
import com.bloomberg.selekt.cluster.SelektClusterConfiguration
import com.bloomberg.selekt.cluster.SelektClusterMember
import com.bloomberg.selekt.cluster.SelektClusterMemberRole
import com.bloomberg.selekt.cluster.SelektClusterMembership
import com.bloomberg.selekt.cluster.SelektClusterNode
import com.bloomberg.selekt.cluster.SelektClusterStatus
import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLNonTransientConnectionException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.timeout
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.junit.jupiter.api.io.TempDir

internal class SelektClusterDataSourceTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    private val node = mock<SelektClusterNode>()
    private val delegate = mock<SelektDataSource>()
    private val configuration = configuration()

    @Test
    fun `construction configures delegate and starts node`() {
        val source = source()

        assertSame(configuration, source.configuration)
        assertEquals(ClusterReadConsistency.LINEARIZABLE, source.readConsistency)
        verify(delegate).databasePath = configuration.databasePath.toString()
        verify(delegate).borrowWaitTimeoutMillis = configuration.requestTimeout.toMillis()
        val replicator = argumentCaptor<SQLTransactionReplicator>()
        verify(delegate).transactionReplicator = replicator.capture()
        assertIs<ClusterTransactionReplicator>(replicator.firstValue)
        verify(node).start()
    }

    @Test
    fun `startup failure closes resources and preserves cleanup failures`() {
        val startup = IllegalStateException("startup")
        val delegateClose = IllegalArgumentException("delegate close")
        val nodeClose = UnsupportedOperationException("node close")
        doThrow(startup).whenever(node).start()
        doThrow(delegateClose).whenever(delegate).close()
        doThrow(nodeClose).whenever(node).close()

        val failure = assertFailsWith<IllegalStateException> {
            SelektClusterDataSource(configuration, ClusterReadConsistency.LOCAL, node, delegate)
        }

        assertSame(startup, failure)
        assertEquals(listOf(delegateClose, nodeClose), failure.suppressed.toList())
    }

    @Test
    fun `startup failure closes resources cleanly`() {
        val startup = IllegalStateException("startup")
        doThrow(startup).whenever(node).start()

        val failure = assertFailsWith<IllegalStateException> {
            SelektClusterDataSource(configuration, ClusterReadConsistency.LOCAL, node, delegate)
        }

        assertSame(startup, failure)
        assertTrue(failure.suppressed.isEmpty())
        verify(delegate).close()
        verify(node).close()
    }

    @Test
    fun `public constructor starts and closes a standalone node`() {
        val members = List(3) { index ->
            SelektClusterMember("node-${index + 1}", InetSocketAddress("127.0.0.1", availablePort()))
        }
        val member = members.first()
        val standaloneConfiguration = SelektClusterConfiguration(
            clusterId = "jdbc-constructor-test",
            databaseGenerationId = UUID.randomUUID(),
            nodeId = member.nodeId,
            databasePath = temporaryDirectory.resolve("standalone.db"),
            raftDirectory = temporaryDirectory.resolve("standalone-raft"),
            bindAddress = member.address,
            members = members,
            allowInsecureTransport = true
        )

        val source = SelektClusterDataSource(standaloneConfiguration)

        source.close()
        assertTrue(source.isClosed())
    }

    @Test
    fun `pool and SQLite settings delegate getters and setters`() {
        whenever(delegate.maxPoolSize).thenReturn(11)
        whenever(delegate.busyTimeout).thenReturn(12)
        whenever(delegate.pageCacheSizeKiB).thenReturn(13)
        whenever(delegate.cursorWindowSize).thenReturn(14)
        whenever(delegate.cursorWindowByteSize).thenReturn(15)
        whenever(delegate.foreignKeys).thenReturn(false)
        val source = source(ClusterReadConsistency.LOCAL)

        assertEquals(11, source.maxPoolSize)
        assertEquals(12, source.busyTimeout)
        assertEquals(13, source.pageCacheSizeKiB)
        assertEquals(14, source.cursorWindowSize)
        assertEquals(15, source.cursorWindowByteSize)
        assertFalse(source.foreignKeys)

        source.maxPoolSize = 21
        source.busyTimeout = 22
        source.pageCacheSizeKiB = null
        source.cursorWindowSize = 24
        source.cursorWindowByteSize = 25
        source.foreignKeys = true
        verify(delegate).maxPoolSize = 21
        verify(delegate).busyTimeout = 22
        verify(delegate).pageCacheSizeKiB = null
        verify(delegate).cursorWindowSize = 24
        verify(delegate).cursorWindowByteSize = 25
        verify(delegate).foreignKeys = true
    }

    @Test
    fun `status schema command and snapshot delegate to node`() {
        val status = readyStatus()
        val requestId = UUID.randomUUID()
        val commit = ClusterCommitResult(requestId, 2, 3, byteArrayOf(4))
        whenever(node.status()).thenReturn(status)
        whenever(node.submitSchemaCommand(requestId, 1, 2, "CREATE TABLE value(id INTEGER)"))
            .thenReturn(commit)
        whenever(node.takeSnapshot()).thenReturn(9)
        val source = source()

        assertSame(status, source.status())
        assertSame(commit, source.submitSchemaCommand(1, 2, "CREATE TABLE value(id INTEGER)", requestId))
        assertEquals(9, source.takeSnapshot())
    }

    @Test
    fun `cluster administration delegates to node`() {
        val member = SelektClusterMember(
            "node-4",
            InetSocketAddress("127.0.0.1", 9004),
            SelektClusterMemberRole.LISTENER
        )
        val initial = SelektClusterMembership(1, configuration.members)
        val joined = SelektClusterMembership(2, configuration.members + member)
        val promoted = SelektClusterMembership(
            3,
            joined.members.map { if (it.nodeId == member.nodeId) it.copy(role = SelektClusterMemberRole.VOTER) else it }
        )
        val demoted = SelektClusterMembership(4, joined.members)
        val removed = SelektClusterMembership(5, configuration.members)
        whenever(node.members()).thenReturn(initial)
        whenever(node.joinAsListener(member, 1)).thenReturn(joined)
        whenever(node.promoteToVoter("node-4", 2)).thenReturn(promoted)
        whenever(node.demoteToListener("node-4", 3)).thenReturn(demoted)
        whenever(node.removeMember("node-4", 4)).thenReturn(removed)
        whenever(node.reconfigure(4, configuration.members)).thenReturn(removed)
        val source = source()

        assertSame(initial, source.members())
        assertSame(joined, source.joinAsListener(member, 1))
        assertSame(promoted, source.promoteToVoter("node-4", 2))
        assertSame(demoted, source.demoteToListener("node-4", 3))
        assertSame(removed, source.removeMember("node-4", 4))
        assertSame(removed, source.reconfigure(4, configuration.members))
        source.transferLeadership("node-2")
        val timeout = Duration.ofSeconds(3)
        source.transferLeadership("node-3", timeout)

        verify(node).transferLeadership("node-2", configuration.requestTimeout)
        verify(node).transferLeadership("node-3", timeout)
    }

    @Test
    fun `schema command creates a request identifier by default`() {
        val commit = ClusterCommitResult(UUID.randomUUID(), 2, 3, byteArrayOf(4))
        whenever(node.submitSchemaCommand(any(), eq(1), eq(2), eq("CREATE TABLE value(id INTEGER)")))
            .thenReturn(commit)
        val source = source()

        assertSame(commit, source.submitSchemaCommand(1, 2, "CREATE TABLE value(id INTEGER)"))

        verify(node).submitSchemaCommand(any(), eq(1), eq(2), eq("CREATE TABLE value(id INTEGER)"))
    }

    @Test
    fun `connections are available only on ready leader`() {
        val connection = mock<Connection>()
        whenever(node.status()).thenReturn(readyStatus())
        whenever(delegate.connection).thenReturn(connection)
        whenever(delegate.getConnection("user", "password")).thenReturn(connection)
        val source = source()

        assertSame(connection, source.connection)
        assertSame(connection, source.getConnection("user", "password"))
        verify(node, times(2)).status()
    }

    @Test
    fun `follower connections report known and unknown leaders`() {
        whenever(node.status()).thenReturn(notLeaderStatus("node-2"), notLeaderStatus(null))
        val source = source()

        val known = assertFailsWith<SQLNonTransientConnectionException> { source.connection }
        assertEquals("08006", known.sqlState)
        assertTrue(known.message.orEmpty().contains("leader=node-2"))
        val unknown = assertFailsWith<SQLNonTransientConnectionException> {
            source.getConnection("user", "password")
        }
        assertTrue(unknown.message.orEmpty().contains("leader=unknown"))
        verify(delegate, never()).getConnection()
    }

    @Test
    fun `explicit barrier requires leader and delegates to Ratis`() {
        whenever(node.status()).thenReturn(readyStatus())
        val source = source()

        source.linearizableReadBarrier()

        verify(node).linearizableReadBarrier()
    }

    @Test
    fun `scoped read uses read-only connection and always closes it`() {
        whenever(node.status()).thenReturn(readyStatus())
        val first = mock<Connection>()
        val second = mock<Connection>()
        whenever(delegate.connection).thenReturn(first, second)
        val source = source(ClusterReadConsistency.LOCAL)

        val result = source.readLinearizably { connection ->
            assertSame(first, connection)
            "result"
        }
        assertEquals("result", result)
        verify(first).isReadOnly = true
        verify(first).close()
        verify(node).linearizableReadBarrier()

        val operationFailure = IllegalArgumentException("operation")
        val failure = assertFailsWith<IllegalArgumentException> {
            source.readLinearizably { throw operationFailure }
        }
        assertSame(operationFailure, failure)
        verify(second).close()
    }

    @Test
    fun `close is idempotent and closes node when delegate close fails`() {
        val delegateFailure = IllegalStateException("delegate")
        doThrow(delegateFailure).whenever(delegate).close()
        val source = source()

        assertFailsWith<IllegalStateException> { source.close() }
        source.close()

        assertTrue(source.isClosed())
        verify(delegate).close()
        verify(node).close()
    }

    @Test
    fun `closed data source rejects connections before checking node`() {
        val source = source()
        source.close()

        val failure = assertFailsWith<SQLException> { source.connection }

        assertEquals("DataSource is closed", failure.message)
        verify(node, never()).status()
    }

    @Test
    fun `JDBC housekeeping delegates and unwraps only the cluster data source`() {
        val writer = PrintWriter(System.out)
        val logger = Logger.getLogger("test")
        whenever(delegate.logWriter).thenReturn(writer)
        whenever(delegate.loginTimeout).thenReturn(7)
        whenever(delegate.parentLogger).thenReturn(logger)
        whenever(delegate.isWrapperFor(any())).thenReturn(true)
        val source = source()

        assertSame(writer, source.logWriter)
        source.logWriter = writer
        assertEquals(7, source.loginTimeout)
        source.loginTimeout = 8
        assertSame(logger, source.parentLogger)
        assertTrue(source.isWrapperFor(SelektClusterDataSource::class.java))
        assertTrue(source.isWrapperFor(DataSource::class.java))
        assertSame(source, source.unwrap(SelektClusterDataSource::class.java))
        // The delegate could otherwise be reconfigured to bypass replication.
        assertFalse(source.isWrapperFor(SelektDataSource::class.java))
        assertFailsWith<SQLException> { source.unwrap(SelektDataSource::class.java) }
        verify(delegate, never()).unwrap(any<Class<*>>())
        verify(delegate).logWriter = writer
        verify(delegate).loginTimeout = 8
    }

    @Test
    fun `unsupported unwrap and wrapper checks are rejected`() {
        val source = source()

        assertFalse(source.isWrapperFor(String::class.java))
        val failure = assertFailsWith<SQLException> { source.unwrap(String::class.java) }
        assertTrue(failure.message.orEmpty().contains(String::class.java.name))
    }

    @Test
    fun `stalled apply yields leadership to the first voter that accepts it`() {
        whenever(node.status()).thenReturn(readyStatus())
        whenever(node.members()).thenReturn(
            SelektClusterMembership(
                7,
                listOf(
                    SelektClusterMember("node-1", InetSocketAddress("127.0.0.1", 9001)),
                    SelektClusterMember(
                        "node-2",
                        InetSocketAddress("127.0.0.1", 9002),
                        SelektClusterMemberRole.LISTENER
                    ),
                    SelektClusterMember("node-3", InetSocketAddress("127.0.0.1", 9003)),
                    SelektClusterMember("node-4", InetSocketAddress("127.0.0.1", 9004))
                )
            )
        )
        doThrow(IllegalStateException("unreachable")).whenever(node)
            .transferLeadership("node-3", configuration.requestTimeout)
        val source = source()

        source.applyCoordinator.onStalledApply()

        verify(node, timeout(5_000)).transferLeadership("node-4", configuration.requestTimeout)
        verify(node).transferLeadership("node-3", configuration.requestTimeout)
        verify(node, never()).transferLeadership(eq("node-1"), any())
        verify(node, never()).transferLeadership(eq("node-2"), any())
        source.close()
    }

    @Test
    fun `yielding leadership is skipped by followers and tolerates status failures`() {
        whenever(node.status()).thenReturn(notLeaderStatus("node-2"))
        val source = source()
        source.yieldLeadership()
        whenever(node.status()).thenThrow(IllegalStateException("closed"))
        source.yieldLeadership()

        verify(node, never()).members()
        verify(node, never()).transferLeadership(any(), any())
    }

    @Test
    fun `unrecoverable apply stall stops the local replica without interrupting Ratis close`() {
        val nodeCloseWasInterrupted = AtomicBoolean(true)
        whenever(node.close()) doAnswer {
            nodeCloseWasInterrupted.set(Thread.currentThread().isInterrupted)
            Unit
        }
        val source = source()

        source.applyCoordinator.onUnrecoverableStall(IllegalStateException("forced rollback failed"))

        verify(delegate, timeout(5_000)).close()
        verify(node, timeout(5_000)).close()
        assertFalse(nodeCloseWasInterrupted.get())
        assertTrue(source.isClosed())
    }

    private fun source(
        readConsistency: ClusterReadConsistency = ClusterReadConsistency.LINEARIZABLE
    ) = SelektClusterDataSource(configuration, readConsistency, node, delegate)

    private fun readyStatus() = SelektClusterStatus("node-1", "LEADER", "node-1", 1, 1, true, true)

    private fun notLeaderStatus(leaderId: String?) =
        SelektClusterStatus("node-1", "FOLLOWER", leaderId, 1, 1, false, true)

    private fun configuration(): SelektClusterConfiguration {
        val members = List(3) { index ->
            SelektClusterMember("node-${index + 1}", InetSocketAddress("127.0.0.1", 9001 + index))
        }
        return SelektClusterConfiguration(
            clusterId = "unit-test",
            databaseGenerationId = UUID.randomUUID(),
            nodeId = "node-1",
            databasePath = Path.of("/tmp/selekt-cluster-jdbc-unit.db"),
            raftDirectory = Path.of("/tmp/selekt-cluster-jdbc-unit-raft"),
            bindAddress = members.first().address,
            members = members,
            allowInsecureTransport = true
        )
    }

    private fun availablePort(): Int = ServerSocket(0).use { socket ->
        socket.reuseAddress = true
        socket.localPort
    }
}
