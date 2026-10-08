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

import com.bloomberg.selekt.cluster.ClusterCommitException
import com.bloomberg.selekt.cluster.ClusterDatabaseState
import com.bloomberg.selekt.cluster.ClusterOperationRejectedException
import com.bloomberg.selekt.cluster.ClusterReadException
import com.bloomberg.selekt.cluster.SelektClusterNode
import com.bloomberg.selekt.cluster.SelektClusterStatus
import java.sql.SQLFeatureNotSupportedException
import java.sql.SQLNonTransientConnectionException
import java.sql.SQLNonTransientException
import java.sql.SQLRecoverableException
import java.sql.SQLTimeoutException
import java.sql.SQLTransactionRollbackException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

internal class ClusterTransactionReplicatorTest {
    private val node = mock<SelektClusterNode> {
        on { databaseState() } doReturn ClusterDatabaseState(0, 0, 0)
    }

    @Test
    fun `transaction lifecycle acquires and releases writer permit`() {
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()

        replicator.beforeTransaction()
        replicator.transactionConnectionAcquired({}, {})
        replicator.afterTransaction()
        replicator.beforeTransaction()
        replicator.afterTransaction()

        verify(node, times(2)).status()
    }

    @Test
    fun `failed leadership check releases writer permit`() {
        whenever(node.status()).thenReturn(notLeaderStatus(), readyStatus())
        val replicator = replicator()

        val failure = assertFailsWith<SQLNonTransientConnectionException> { replicator.beforeTransaction() }
        assertEquals("08006", failure.sqlState)
        assertTrue(failure.message.orEmpty().contains("leader=node-2"))
        replicator.beforeTransaction()
        replicator.afterTransaction()
    }

    @Test
    fun `interrupted writer wait restores interrupt flag`() {
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()
        replicator.beforeTransaction()
        val started = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val interrupted = AtomicBoolean()
        val thread = Thread {
            started.countDown()
            try {
                replicator.beforeTransaction()
            } catch (caught: Throwable) {
                failure.set(caught)
                interrupted.set(Thread.currentThread().isInterrupted)
            }
        }

        thread.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        thread.interrupt()
        thread.join(TimeUnit.SECONDS.toMillis(1))
        replicator.afterTransaction()

        val exception = assertIs<SQLNonTransientConnectionException>(failure.get())
        assertEquals("57014", exception.sqlState)
        assertTrue(interrupted.get())
    }

    @Test
    fun `writer gate acquisition is bounded`() {
        whenever(node.status()).thenReturn(readyStatus())
        val coordinator = ClusterApplyCoordinator(acquireTimeout = Duration.ofMillis(50))
        assertTrue(coordinator.acquireSpeculativeWriter())
        val failure = AtomicReference<Throwable>()
        val thread = Thread {
            failure.set(runCatching { replicator(coordinator = coordinator).beforeTransaction() }.exceptionOrNull())
        }

        thread.start()
        thread.join(TimeUnit.SECONDS.toMillis(5))
        coordinator.releaseSpeculativeWriter()

        val timeout = assertIs<SQLTimeoutException>(failure.get())
        assertEquals("HYT00", timeout.sqlState)
    }

    @Test
    fun `a second write transaction on one thread fails fast without leaking the gate`() {
        whenever(node.status()).thenReturn(readyStatus())
        val coordinator = ClusterApplyCoordinator()
        val replicator = replicator(coordinator = coordinator)

        replicator.beforeTransaction()
        val failure = assertFailsWith<SQLNonTransientException> { replicator.beforeTransaction() }
        assertFailsWith<IllegalStateException> { coordinator.acquireSpeculativeWriter() }
        replicator.afterTransaction()

        assertEquals("25001", failure.sqlState)
        val applied = CountDownLatch(1)
        val thread = Thread { coordinator.coordinate { applied.countDown() } }
        thread.start()
        assertTrue(applied.await(1, TimeUnit.SECONDS))
        thread.join(TimeUnit.SECONDS.toMillis(1))
    }

    @Test
    fun `an apply stalled beyond the lease revokes the transaction holding the writer`() {
        whenever(node.status()).thenReturn(readyStatus())
        val coordinator = ClusterApplyCoordinator(
            transactionLease = Duration.ofMillis(50),
            revocationTimeout = Duration.ofSeconds(1)
        )
        val stalled = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        coordinator.onStalledApply = {
            stalled.countDown()
            error("a failing stall handler must not disturb application")
        }
        val replicator = replicator(coordinator = coordinator)
        val applied = CountDownLatch(1)

        replicator.beforeTransaction()
        replicator.transactionConnectionAcquired(
            interrupt = {
                interrupted.countDown()
                error("a failing interrupt must not disturb application")
            },
            forceRollback = {}
        )
        val thread = Thread { coordinator.coordinate { applied.countDown() } }
        thread.start()
        assertTrue(stalled.await(5, TimeUnit.SECONDS))
        assertTrue(interrupted.await(1, TimeUnit.SECONDS))

        listOf<() -> Unit>(
            { replicator.beforeStatement("SELECT 1", readOnly = true) },
            { replicator.beforePrepare("SELECT 1") },
            { replicator.replicate(byteArrayOf(1)) }
        ).forEach { call ->
            assertEquals("40001", assertFailsWith<SQLTransactionRollbackException> { call() }.sqlState)
        }
        assertEquals(1L, applied.count)
        replicator.afterTransaction()
        assertTrue(applied.await(5, TimeUnit.SECONDS))
        thread.join(TimeUnit.SECONDS.toMillis(1))

        replicator.beforeTransaction()
        replicator.beforeStatement("UPDATE entries SET value=1", readOnly = false)
        replicator.afterTransaction()
    }

    @Test
    fun `an idle revoked writer is forcibly rolled back without failing apply`() {
        val coordinator = ClusterApplyCoordinator(
            transactionLease = Duration.ofMillis(20),
            revocationTimeout = Duration.ofMillis(30)
        )
        assertTrue(coordinator.acquireSpeculativeWriter())
        val interrupted = CountDownLatch(1)
        val forcedRollback = CountDownLatch(1)
        coordinator.transactionConnectionAcquired(interrupted::countDown, forcedRollback::countDown)
        val operationRan = AtomicBoolean()
        val failure = AtomicReference<Throwable>()
        val thread = Thread {
            failure.set(runCatching { coordinator.coordinate { operationRan.set(true) } }.exceptionOrNull())
        }

        thread.start()
        thread.join(TimeUnit.SECONDS.toMillis(1))

        assertTrue(!thread.isAlive)
        assertTrue(interrupted.await(1, TimeUnit.SECONDS))
        assertTrue(forcedRollback.await(1, TimeUnit.SECONDS))
        assertTrue(operationRan.get())
        assertEquals(null, failure.get())
        assertTrue(coordinator.isRevoked())
        coordinator.releaseSpeculativeWriter()

        assertTrue(coordinator.acquireSpeculativeWriter())
        coordinator.releaseSpeculativeWriter()
        coordinator.coordinate { }
    }

    @Test
    fun `failed forced rollback stops waiting and reports an unrecoverable stall`() {
        val coordinator = ClusterApplyCoordinator(
            transactionLease = Duration.ofMillis(20),
            revocationTimeout = Duration.ofMillis(30)
        )
        assertTrue(coordinator.acquireSpeculativeWriter())
        val forcedRollback = CountDownLatch(1)
        val rollbackFailure = IllegalStateException("rollback failed")
        val reportedFailure = AtomicReference<Throwable?>()
        coordinator.onUnrecoverableStall = reportedFailure::set
        coordinator.transactionConnectionAcquired(
            interrupt = {},
            forceRollback = {
                forcedRollback.countDown()
                throw rollbackFailure
            }
        )
        val operationRan = AtomicBoolean()
        val failure = AtomicReference<Throwable>()
        val thread = Thread {
            failure.set(runCatching { coordinator.coordinate { operationRan.set(true) } }.exceptionOrNull())
        }

        thread.start()
        assertTrue(forcedRollback.await(1, TimeUnit.SECONDS))
        thread.join(TimeUnit.SECONDS.toMillis(1))

        assertTrue(!thread.isAlive)
        assertTrue(!operationRan.get())
        assertSame(rollbackFailure, reportedFailure.get())
        assertSame(rollbackFailure, assertIs<IllegalStateException>(failure.get()).cause)
        coordinator.releaseSpeculativeWriter()
    }

    @Test
    fun `missing forced rollback control has a bounded final wait`() {
        val coordinator = ClusterApplyCoordinator(
            transactionLease = Duration.ofMillis(20),
            revocationTimeout = Duration.ofMillis(30)
        )
        assertTrue(coordinator.acquireSpeculativeWriter())
        val reported = CountDownLatch(1)
        coordinator.onUnrecoverableStall = { reported.countDown() }
        val failure = AtomicReference<Throwable>()
        val thread = Thread {
            failure.set(runCatching { coordinator.coordinate {} }.exceptionOrNull())
        }

        thread.start()
        thread.join(TimeUnit.SECONDS.toMillis(1))

        assertTrue(!thread.isAlive)
        assertTrue(reported.await(1, TimeUnit.SECONDS))
        assertTrue(assertIs<IllegalStateException>(failure.get()).cause == null)
        coordinator.releaseSpeculativeWriter()
    }

    @Test
    fun `forced rollback registered after the grace period still releases the writer`() {
        val coordinator = ClusterApplyCoordinator(
            transactionLease = Duration.ofMillis(20),
            revocationTimeout = Duration.ofMillis(200)
        )
        val stalled = CountDownLatch(1)
        coordinator.onStalledApply = stalled::countDown
        assertTrue(coordinator.acquireSpeculativeWriter())
        val applied = CountDownLatch(1)
        val thread = Thread { coordinator.coordinate { applied.countDown() } }

        thread.start()
        assertTrue(stalled.await(1, TimeUnit.SECONDS))
        assertTrue(!applied.await(250, TimeUnit.MILLISECONDS))
        val forcedRollback = CountDownLatch(1)
        coordinator.transactionConnectionAcquired({}, forcedRollback::countDown)

        assertTrue(forcedRollback.await(1, TimeUnit.SECONDS))
        assertTrue(applied.await(1, TimeUnit.SECONDS))
        thread.join(TimeUnit.SECONDS.toMillis(1))
        coordinator.releaseSpeculativeWriter()
    }

    @Test
    fun `revocation targets one writer generation and apply has priority over its successor`() {
        val coordinator = ClusterApplyCoordinator(
            acquireTimeout = Duration.ofSeconds(1),
            transactionLease = Duration.ofMillis(20),
            revocationTimeout = Duration.ofSeconds(1)
        )
        val stalled = CountDownLatch(1)
        val applying = CountDownLatch(1)
        val finishApply = CountDownLatch(1)
        val secondAcquired = CountDownLatch(1)
        val secondRevoked = AtomicBoolean(true)
        coordinator.onStalledApply = { stalled.countDown() }
        assertTrue(coordinator.acquireSpeculativeWriter())
        val applyThread = Thread {
            coordinator.coordinate {
                applying.countDown()
                assertTrue(finishApply.await(1, TimeUnit.SECONDS))
            }
        }
        applyThread.start()
        assertTrue(stalled.await(1, TimeUnit.SECONDS))

        val secondWriter = Thread {
            check(coordinator.acquireSpeculativeWriter())
            secondRevoked.set(coordinator.isRevoked())
            secondAcquired.countDown()
            coordinator.releaseSpeculativeWriter()
        }
        secondWriter.start()
        coordinator.releaseSpeculativeWriter()

        assertTrue(applying.await(1, TimeUnit.SECONDS))
        assertTrue(!secondAcquired.await(100, TimeUnit.MILLISECONDS))
        finishApply.countDown()
        assertTrue(secondAcquired.await(1, TimeUnit.SECONDS))
        applyThread.join(TimeUnit.SECONDS.toMillis(1))
        secondWriter.join(TimeUnit.SECONDS.toMillis(1))
        assertTrue(!secondRevoked.get())
    }

    @Test
    fun `interrupted apply wait fails stop and restores the interrupt flag`() {
        val coordinator = ClusterApplyCoordinator(transactionLease = Duration.ofMillis(10))
        val stalled = CountDownLatch(1)
        coordinator.onStalledApply = { stalled.countDown() }
        assertTrue(coordinator.acquireSpeculativeWriter())
        val failure = AtomicReference<Throwable>()
        val interrupted = AtomicBoolean()
        val thread = Thread {
            try {
                coordinator.coordinate { }
            } catch (caught: Throwable) {
                failure.set(caught)
                interrupted.set(Thread.currentThread().isInterrupted)
            }
        }

        thread.start()
        assertTrue(stalled.await(5, TimeUnit.SECONDS))
        thread.interrupt()
        thread.join(TimeUnit.SECONDS.toMillis(5))
        coordinator.releaseSpeculativeWriter()

        assertIs<IllegalStateException>(failure.get())
        assertTrue(interrupted.get())
    }

    @Test
    fun `committed apply waits for speculation and proceeds when replication starts`() {
        val coordinator = ClusterApplyCoordinator()
        val applying = CountDownLatch(1)
        val applied = CountDownLatch(1)
        coordinator.acquireSpeculativeWriter()
        val thread = Thread {
            applying.countDown()
            coordinator.coordinate { applied.countDown() }
        }

        thread.start()
        assertTrue(applying.await(1, TimeUnit.SECONDS))
        assertTrue(!applied.await(100, TimeUnit.MILLISECONDS))
        coordinator.releaseForReplication()
        assertTrue(applied.await(1, TimeUnit.SECONDS))
        thread.join(TimeUnit.SECONDS.toMillis(1))
        assertTrue(!thread.isAlive)
    }

    @Test
    fun `replicate submits changeset`() {
        val changeset = byteArrayOf(1, 2, 3)
        val databaseState = ClusterDatabaseState(7, 11, 13)
        whenever(node.status()).thenReturn(readyStatus())
        whenever(node.databaseState()).thenReturn(databaseState)
        val replicator = replicator()

        replicator.beforeTransaction()
        try {
            replicator.replicate(changeset)
        } finally {
            replicator.afterTransaction()
        }

        verify(node).submitChangeset(any(), eq(changeset), eq(databaseState), any())
    }

    @Test
    fun `replicate skips a net-empty changeset`() {
        replicator().replicate(ByteArray(0))

        verify(node, never()).submitChangeset(any(), any(), any<ClusterDatabaseState>(), any())
    }

    @Test
    fun `replicate requires a captured transaction state`() {
        val failure = assertFailsWith<IllegalStateException> {
            replicator().replicate(byteArrayOf(1))
        }

        assertTrue(failure.message.orEmpty().contains("No database state"))
        verify(node, never()).submitChangeset(any(), any(), any<ClusterDatabaseState>(), any())
    }

    @Test
    fun `commit failures preserve ambiguous outcome semantics`() {
        val cause = ClusterCommitException("failed")
        doThrow(cause).whenever(node).submitChangeset(any(), any(), any<ClusterDatabaseState>(), any())
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()

        replicator.beforeTransaction()
        val failure = try {
            assertFailsWith<SQLRecoverableException> {
                replicator.replicate(byteArrayOf(1))
            }
        } finally {
            replicator.afterTransaction()
        }

        assertEquals("08007", failure.sqlState)
        assertSame(cause, failure.cause)
    }

    @Test
    fun `deterministic rejection is a retryable transaction rollback`() {
        val cause = ClusterOperationRejectedException("stale base position")
        doThrow(cause).whenever(node).submitChangeset(any(), any(), any<ClusterDatabaseState>(), any())
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()

        replicator.beforeTransaction()
        val failure = try {
            assertFailsWith<SQLTransactionRollbackException> {
                replicator.replicate(byteArrayOf(1))
            }
        } finally {
            replicator.afterTransaction()
        }

        assertEquals("40001", failure.sqlState)
        assertSame(cause, failure.cause)
    }

    @Test
    fun `closed node during replication is a connection failure`() {
        val cause = IllegalStateException("closed")
        doThrow(cause).whenever(node).submitChangeset(any(), any(), any<ClusterDatabaseState>(), any())
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()

        replicator.beforeTransaction()
        val failure = try {
            assertFailsWith<SQLNonTransientConnectionException> {
                replicator.replicate(byteArrayOf(1))
            }
        } finally {
            replicator.afterTransaction()
        }

        assertEquals("08006", failure.sqlState)
        assertSame(cause, failure.cause)
    }

    @Test
    fun `an oversized changeset maps to a program limit failure`() {
        val cause = IllegalArgumentException("Changeset exceeds the configured transaction limit.")
        doThrow(cause).whenever(node).submitChangeset(any(), any(), any<ClusterDatabaseState>(), any())
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()

        replicator.beforeTransaction()
        val failure = try {
            assertFailsWith<SQLNonTransientException> { replicator.replicate(byteArrayOf(1)) }
        } finally {
            replicator.afterTransaction()
        }

        assertEquals("54000", failure.sqlState)
        assertSame(cause, failure.cause)
    }

    @Test
    fun `linearizable reads perform a barrier while local reads do not`() {
        whenever(node.status()).thenReturn(readyStatus())

        replicator().beforeStatement("SELECT 1", readOnly = true)
        replicator(ClusterReadConsistency.LOCAL).beforeStatement("SELECT 1", readOnly = true)
        replicator().beforeStatement("UPDATE entries SET value=1", readOnly = false)

        verify(node).linearizableReadBarrier()
    }

    @Test
    fun `reads inside a write transaction defer their barrier until commit`() {
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()

        replicator.beforeTransaction()
        replicator.beforeStatement("SELECT 1", readOnly = true)
        replicator.beforeStatement("SELECT 2", readOnly = true)
        verify(node, never()).linearizableReadBarrier()

        replicator.replicate(ByteArray(0))
        replicator.afterTransaction()

        verify(node, times(1)).linearizableReadBarrier()
    }

    @Test
    fun `read-only transaction fails commit when leadership changed`() {
        whenever(node.status()).thenReturn(readyStatus(term = 1), readyStatus(term = 2))
        val replicator = replicator()

        replicator.beforeTransaction()
        replicator.beforeStatement("SELECT 1", readOnly = true)
        val failure = assertFailsWith<SQLTransactionRollbackException> { replicator.replicate(ByteArray(0)) }
        replicator.afterTransaction()

        assertEquals("40001", failure.sqlState)
    }

    @Test
    fun `transaction without reads commits an empty changeset without a barrier`() {
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()

        replicator.beforeTransaction()
        replicator.replicate(ByteArray(0))
        replicator.afterTransaction()
        replicator.beforeStatement("SELECT 1", readOnly = true)

        verify(node, times(1)).linearizableReadBarrier()
    }

    @Test
    fun `operations waiting for Raft application are refused inside a write transaction`() {
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()
        replicator.requireNoOpenWriteTransaction("probe")

        replicator.beforeTransaction()
        val failure = assertFailsWith<IllegalStateException> { replicator.requireNoOpenWriteTransaction("probe") }
        replicator.afterTransaction()

        assertTrue(failure.message.orEmpty().startsWith("probe waits for Raft application"))
        replicator.requireNoOpenWriteTransaction("probe")
    }

    @Test
    fun `compiled statement classification is delegated to the required native authorizer`() {
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()
        assertTrue(replicator.requiresStatementAuthorizer)

        listOf(
            "SELECT * FROM _SELEKT_CLUSTER_METADATA",
            "ATTACH ':memory:' AS other",
            "PRAGMA foreign_keys",
            "BEGIN",
            "CREATE TABLE t(value INTEGER)"
        ).forEach { sql ->
            replicator.beforePrepare(sql)
            replicator.beforeStatement(sql, readOnly = false)
        }
        verify(node, never()).linearizableReadBarrier()
    }

    @Test
    fun `SQL parsing accepts whitespace comments quoted semicolons and one terminator`() {
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()

        listOf(
            "  -- comment\nSELECT 1",
            "/* comment */ SELECT 1",
            "SELECT ';'",
            "SELECT 'escaped ''; delimiter'",
            "SELECT \"quoted; identifier\"",
            "SELECT \"escaped \"\"; identifier\"",
            "SELECT `quoted; identifier`",
            "SELECT `escaped ``; identifier`",
            "SELECT [quoted; identifier]",
            "SELECT 1 /* ; block */; -- ; line\n /* trailing */",
            "SELECT 1 -- ; unterminated line comment",
            "SELECT 1 /* ; unterminated block comment",
            "SELECT"
        ).forEach {
            replicator.beforePrepare(it)
            replicator.beforeStatement(it, readOnly = true)
        }

        verify(node, times(13)).linearizableReadBarrier()
    }

    @Test
    fun `SQL parsing rejects empty leading and additional statements before prepare`() {
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()

        listOf(
            ";COMMIT",
            " -- comment\n ;ATTACH ':memory:' AS injected",
            "SELECT 1; ATTACH ':memory:' AS injected",
            "SELECT 1;;",
            "SELECT 1\u0000ATTACH ':memory:' AS injected",
            "",
            "   ",
            "-- comment only",
            "/* unterminated comment"
        ).forEach { sql ->
            val failure = assertFailsWith<SQLFeatureNotSupportedException> {
                replicator.beforePrepare(sql)
            }
            assertEquals("0A000", failure.sqlState)
        }

        verify(node, never()).linearizableReadBarrier()
    }

    @Test
    fun `scoped read performs one barrier and restores nested scope state`() {
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()

        val result = replicator.readLinearizably {
            replicator.beforeStatement("SELECT 1", readOnly = true)
            replicator.readLinearizably {
                replicator.beforeStatement("SELECT 2", readOnly = true)
            }
            "result"
        }

        assertEquals("result", result)
        verify(node, times(2)).linearizableReadBarrier()
        replicator.beforeStatement("SELECT 3", readOnly = true)
        verify(node, times(3)).linearizableReadBarrier()
    }

    @Test
    fun `failed scoped read restores automatic barriers`() {
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()

        assertFailsWith<IllegalArgumentException> {
            replicator.readLinearizably { throw IllegalArgumentException("failed") }
        }
        replicator.beforeStatement("SELECT 1", readOnly = true)

        verify(node, times(2)).linearizableReadBarrier()
    }

    @Test
    fun `failed nested scoped read restores outer scope`() {
        whenever(node.status()).thenReturn(readyStatus())
        val replicator = replicator()

        replicator.readLinearizably {
            assertFailsWith<IllegalArgumentException> {
                replicator.readLinearizably { throw IllegalArgumentException("failed") }
            }
            replicator.beforeStatement("SELECT 1", readOnly = true)
        }

        verify(node, times(2)).linearizableReadBarrier()
        replicator.beforeStatement("SELECT 2", readOnly = true)
        verify(node, times(3)).linearizableReadBarrier()
    }

    @Test
    fun `barrier failures map to connection failures`() {
        val readFailure = ClusterReadException("failed")
        doThrow(readFailure).whenever(node).linearizableReadBarrier()
        val rejected = assertFailsWith<SQLNonTransientConnectionException> {
            replicator().awaitLinearizableRead()
        }
        assertEquals("08006", rejected.sqlState)
        assertSame(readFailure, rejected.cause)

        val closed = IllegalStateException("closed")
        doThrow(closed).whenever(node).linearizableReadBarrier()
        val unavailable = assertFailsWith<SQLNonTransientConnectionException> {
            replicator().awaitLinearizableRead()
        }
        assertEquals("08006", unavailable.sqlState)
        assertSame(closed, unavailable.cause)
    }

    @Test
    fun `status failure and unknown leader map to connection failures`() {
        val statusFailure = IllegalStateException("unavailable")
        whenever(node.status()).thenThrow(statusFailure)
        val unavailable = assertFailsWith<SQLNonTransientConnectionException> {
            replicator().beforeStatement("SELECT 1", readOnly = true)
        }
        assertSame(statusFailure, unavailable.cause)

        doReturn(notLeaderStatus(leaderId = null)).whenever(node).status()
        val noLeader = assertFailsWith<SQLNonTransientConnectionException> {
            replicator().beforeStatement("SELECT 1", readOnly = true)
        }
        assertTrue(noLeader.message.orEmpty().contains("leader=unknown"))
    }

    private fun replicator(
        consistency: ClusterReadConsistency = ClusterReadConsistency.LINEARIZABLE,
        coordinator: ClusterApplyCoordinator = ClusterApplyCoordinator()
    ) = ClusterTransactionReplicator(node, consistency, coordinator)

    private fun readyStatus(term: Long = 1) = SelektClusterStatus("node-1", "LEADER", "node-1", term, 1, true, true)

    private fun notLeaderStatus(leaderId: String? = "node-2") =
        SelektClusterStatus("node-1", "FOLLOWER", leaderId, 1, 1, false, true)
}
