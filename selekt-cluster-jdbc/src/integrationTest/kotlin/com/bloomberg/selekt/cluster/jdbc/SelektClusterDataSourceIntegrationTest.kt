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
import com.bloomberg.selekt.cluster.ClusterCommitResult
import com.bloomberg.selekt.cluster.SelektClusterConfiguration
import com.bloomberg.selekt.cluster.SelektClusterMember
import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** Exercises JDBC transaction capture, Raft commit, replica apply, and leader failover end to end. */
internal class SelektClusterDataSourceIntegrationTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    @Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth")
    fun `jdbc transactions replicate and continue after leader failover`() {
        val generation = UUID.randomUUID()
        val members = List(3) { index ->
            SelektClusterMember("node-${index + 1}", InetSocketAddress("127.0.0.1", availablePort()))
        }
        val sources = members.mapIndexed { index, member ->
            SelektClusterDataSource(
                SelektClusterConfiguration(
                    clusterId = "jdbc-integration-test",
                    databaseGenerationId = generation,
                    nodeId = member.nodeId,
                    databasePath = temporaryDirectory.resolve("node-${index + 1}.db"),
                    raftDirectory = temporaryDirectory.resolve("node-${index + 1}-raft"),
                    bindAddress = member.address,
                    members = members,
                    allowInsecureTransport = true,
                    requestTimeout = Duration.ofSeconds(10)
                )
            )
        }
        try {
            val firstLeader = awaitLeader(sources)
            val follower = sources.first { it !== firstLeader }
            assertFailsWith<java.sql.SQLNonTransientConnectionException> { follower.connection }
            firstLeader.submitSchemaCommand(
                0,
                1,
                "CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)"
            )
            awaitReplicas(sources, firstLeader.status().appliedIndex)

            firstLeader.connection.use { connection ->
                connection.autoCommit = false
                connection.createStatement().use {
                    assertEquals(1, it.executeUpdate("INSERT INTO cache_entries VALUES(50, 'contended')"))
                }
                val beforeSchema = firstLeader.status().appliedIndex
                val executor = Executors.newSingleThreadExecutor()
                try {
                    val pendingSchema = executor.submit<ClusterCommitResult> {
                        firstLeader.submitSchemaCommand(
                            1,
                            2,
                            "CREATE TABLE contended_schema(id INTEGER PRIMARY KEY)"
                        )
                    }
                    val followers = sources.filterNot { it === firstLeader }
                    await("followers to apply the schema queued behind leader speculation") {
                        true.takeIf {
                            followers.all {
                                runCatching { it.status().appliedIndex > beforeSchema }.getOrDefault(false)
                            }
                        }
                    }
                    assertEquals(beforeSchema, firstLeader.status().appliedIndex)
                    assertTrue(!pendingSchema.isDone)

                    // Reading inside the transaction must not wait for the apply that the transaction blocks.
                    connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT value FROM cache_entries WHERE id=50").use {
                            assertTrue(it.next())
                            assertEquals("contended", it.getString(1))
                        }
                    }
                    assertFailsWith<IllegalStateException> { firstLeader.linearizableReadBarrier() }

                    val staleTransaction = assertFailsWith<java.sql.SQLTransactionRollbackException> {
                        connection.commit()
                    }
                    assertEquals("40001", staleTransaction.sqlState)
                    val schemaResult = pendingSchema.get(10, TimeUnit.SECONDS)
                    awaitReplicas(sources, maxOf(schemaResult.appliedIndex, firstLeader.status().appliedIndex))
                } finally {
                    executor.shutdownNow()
                }
            }

            firstLeader.connection.use { connection ->
                listOf(
                    ";ATTACH ':memory:' AS injected",
                    ";PRAGMA foreign_keys=OFF",
                    "SELECT 1; ATTACH ':memory:' AS injected",
                    "ATTACH ':memory:' AS injected",
                    "PRAGMA foreign_keys=OFF",
                    "BEGIN",
                    "CREATE TABLE injected(value INTEGER)",
                    "SELECT * FROM _SELEKT_CLUSTER_METADATA"
                ).forEach { sql ->
                    assertFailsWith<java.sql.SQLException> {
                        connection.createStatement().use { it.execute(sql) }
                    }
                }
                listOf(";PRAGMA foreign_keys=OFF", "PRAGMA foreign_keys=OFF").forEach { sql ->
                    assertFailsWith<java.sql.SQLException> {
                        connection.prepareStatement(sql)
                    }
                }

                connection.autoCommit = false
                connection.createStatement().use {
                    assertEquals(1, it.executeUpdate("INSERT INTO cache_entries VALUES(99, 'must-roll-back')"))
                    assertFailsWith<java.sql.SQLFeatureNotSupportedException> {
                        it.executeQuery(";COMMIT")
                    }
                }
                connection.rollback()

                connection.autoCommit = false
                connection.createStatement().use {
                    assertEquals(1, it.executeUpdate("INSERT INTO cache_entries VALUES(97, 'outer-rollback')"))
                }
                val savepoint = connection.setSavepoint("cluster_savepoint")
                connection.createStatement().use {
                    assertEquals(1, it.executeUpdate("INSERT INTO cache_entries VALUES(98, 'savepoint-rollback')"))
                }
                connection.rollback(savepoint)
                connection.releaseSavepoint(connection.setSavepoint("cluster_release"))
                connection.rollback()
            }

            firstLeader.connection.use { connection ->
                assertEquals(
                    1,
                    connection.prepareStatement("INSERT INTO cache_entries VALUES(?, ?)").use { statement ->
                        statement.setInt(1, 1)
                        statement.setString(2, "auto-commit")
                        statement.executeUpdate()
                    }
                )

                connection.autoCommit = false
                connection.prepareStatement("INSERT INTO cache_entries VALUES(?, ?)").use { statement ->
                    statement.setInt(1, 2)
                    statement.setString(2, "rolled-back")
                    assertEquals(1, statement.executeUpdate())
                }
                connection.rollback()

                connection.prepareStatement("UPDATE cache_entries SET value=? WHERE id=?").use { statement ->
                    statement.setString(1, "manual-commit")
                    statement.setInt(2, 1)
                    assertEquals(1, statement.executeUpdate())
                }
                connection.commit()
                connection.prepareStatement("SELECT value FROM cache_entries WHERE id=?").use { statement ->
                    statement.setInt(1, 1)
                    statement.executeQuery().use { rows ->
                        assertTrue(rows.next())
                        assertEquals("manual-commit", rows.getString(1))
                    }
                }
            }
            awaitReplicas(sources, firstLeader.status().appliedIndex)
            sources.forEach {
                assertEquals(
                    listOf(1 to "manual-commit"),
                    readEntries(it.configuration.databasePath)
                )
                assertEquals(1, countSchemaObject(it.configuration.databasePath, "contended_schema"))
            }

            firstLeader.close()
            val survivors = sources.filterNot { it === firstLeader }
            val replacementLeader = awaitLeader(survivors)
            replacementLeader.connection.use { connection ->
                assertEquals(
                    1,
                    connection.createStatement().use { statement ->
                        statement.executeUpdate("UPDATE cache_entries SET value='after-failover' WHERE id=1")
                    }
                )
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT value FROM cache_entries WHERE id=1").use { rows ->
                        assertTrue(rows.next())
                        assertEquals("after-failover", rows.getString(1))
                    }
                }
                assertFailsWith<java.sql.SQLException> {
                    connection.createStatement().use { statement ->
                        statement.executeUpdate("CREATE TABLE must_not_exist(id INTEGER)")
                    }
                }
                val mutatingQuery = assertFailsWith<java.sql.SQLFeatureNotSupportedException> {
                    connection.createStatement().use { statement ->
                        statement.executeQuery(
                            "INSERT INTO cache_entries VALUES(2, 'must-not-commit') RETURNING id"
                        )
                    }
                }
                assertTrue(mutatingQuery.message.orEmpty().contains("must use executeUpdate() or execute()"))
            }
            awaitReplicas(survivors, replacementLeader.status().appliedIndex)
            survivors.forEach {
                assertEquals(
                    listOf(1 to "after-failover"),
                    readEntries(it.configuration.databasePath)
                )
            }
        } finally {
            sources.asReversed().forEach { runCatching(it::close) }
        }
    }

    @Test
    fun `local cache reads remain available without quorum and misses can be explicitly fenced`() {
        val generation = UUID.randomUUID()
        val members = List(3) { index ->
            SelektClusterMember("local-${index + 1}", InetSocketAddress("127.0.0.1", availablePort()))
        }
        val sources = members.mapIndexed { index, member ->
            SelektClusterDataSource(
                SelektClusterConfiguration(
                    clusterId = "jdbc-local-read-test",
                    databaseGenerationId = generation,
                    nodeId = member.nodeId,
                    databasePath = temporaryDirectory.resolve("local-${index + 1}.db"),
                    raftDirectory = temporaryDirectory.resolve("local-${index + 1}-raft"),
                    bindAddress = member.address,
                    members = members,
                    allowInsecureTransport = true,
                    requestTimeout = Duration.ofMillis(500)
                ),
                ClusterReadConsistency.LOCAL
            )
        }
        try {
            val leader = awaitLeader(sources)
            leader.submitSchemaCommand(
                0,
                1,
                "CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)"
            )
            leader.connection.use { connection ->
                connection.createStatement().use {
                    assertEquals(1, it.executeUpdate("INSERT INTO cache_entries VALUES(1, 'immutable')"))
                }
            }
            awaitReplicas(sources, leader.status().appliedIndex)

            assertEquals("immutable", readClusterValue(leader, 1))
            assertNull(readClusterValue(leader, 2))
            assertNull(
                leader.readLinearizably { connection ->
                    readClusterValue(connection, 2)
                }
            )

            sources.filterNot { it === leader }.forEach(SelektClusterDataSource::close)
            assertEquals("immutable", readClusterValue(leader, 1))
        } finally {
            sources.asReversed().forEach { runCatching(it::close) }
        }
    }

    @Test
    fun `rowid tables replicate and nullable primary key schemas fail closed`() {
        val generation = UUID.randomUUID()
        val members = List(3) { index ->
            SelektClusterMember("rowid-${index + 1}", InetSocketAddress("127.0.0.1", availablePort()))
        }
        val sources = members.mapIndexed { index, member ->
            SelektClusterDataSource(
                SelektClusterConfiguration(
                    clusterId = "jdbc-rowid-test",
                    databaseGenerationId = generation,
                    nodeId = member.nodeId,
                    databasePath = temporaryDirectory.resolve("rowid-${index + 1}.db"),
                    raftDirectory = temporaryDirectory.resolve("rowid-${index + 1}-raft"),
                    bindAddress = member.address,
                    members = members,
                    allowInsecureTransport = true,
                    requestTimeout = Duration.ofSeconds(10)
                )
            )
        }
        try {
            val leader = awaitLeader(sources)
            leader.submitSchemaCommand(0, 1, "CREATE TABLE cache_entries(value TEXT NOT NULL)")
            leader.connection.use { connection ->
                connection.createStatement().use { statement ->
                    assertEquals(1, statement.executeUpdate("INSERT INTO cache_entries VALUES('one')"))
                    assertEquals(1, statement.executeUpdate("INSERT INTO cache_entries VALUES('two')"))
                    assertEquals(1, statement.executeUpdate("UPDATE cache_entries SET value='updated' WHERE rowid=1"))
                    assertEquals(1, statement.executeUpdate("DELETE FROM cache_entries WHERE rowid=2"))
                    assertEquals(1, statement.executeUpdate("INSERT INTO cache_entries VALUES('three')"))
                }
            }
            awaitReplicas(sources, leader.status().appliedIndex)
            sources.forEach { source ->
                assertEquals(
                    listOf(1L to "updated", 2L to "three"),
                    readRowIdEntries(source.configuration.databasePath)
                )
            }

            assertFailsWith<ClusterCommitException> {
                leader.submitSchemaCommand(1, 2, "CREATE TABLE unsafe(id TEXT PRIMARY KEY, value TEXT)")
            }
            sources.forEach { source ->
                assertEquals(0, countSchemaObject(source.configuration.databasePath, "unsafe"))
            }
            val recovery = leader.submitSchemaCommand(
                1,
                2,
                "CREATE TABLE after_rejection(id INTEGER PRIMARY KEY, value TEXT)"
            )
            awaitReplicas(sources, recovery.appliedIndex)
            sources.forEach { source ->
                assertEquals(1, countSchemaObject(source.configuration.databasePath, "after_rejection"))
            }
        } finally {
            sources.asReversed().forEach { runCatching(it::close) }
        }
    }

    @Test
    @Suppress("LongMethod", "NestedBlockDepth")
    fun `an abandoned transaction is forcibly rolled back without stopping its replica`() {
        val generation = UUID.randomUUID()
        val members = List(3) { index ->
            SelektClusterMember("lease-${index + 1}", InetSocketAddress("127.0.0.1", availablePort()))
        }
        val sources = members.mapIndexed { index, member ->
            SelektClusterDataSource(
                SelektClusterConfiguration(
                    clusterId = "jdbc-lease-test",
                    databaseGenerationId = generation,
                    nodeId = member.nodeId,
                    databasePath = temporaryDirectory.resolve("lease-${index + 1}.db"),
                    raftDirectory = temporaryDirectory.resolve("lease-${index + 1}-raft"),
                    bindAddress = member.address,
                    members = members,
                    allowInsecureTransport = true,
                    requestTimeout = Duration.ofSeconds(2),
                    transactionLease = Duration.ofSeconds(1)
                )
            )
        }
        val executor = Executors.newSingleThreadExecutor()
        var abandonedConnection: java.sql.Connection? = null
        try {
            val stuckLeader = awaitLeader(sources)
            stuckLeader.submitSchemaCommand(0, 1, "CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT)")
            val connection = stuckLeader.connection.also { abandonedConnection = it }
            connection.autoCommit = false
            connection.createStatement().use {
                assertEquals(1, it.executeUpdate("INSERT INTO cache_entries VALUES(1, 'abandoned')"))
            }
            // Leave the transaction idle. The apply coordinator must end its native transaction after the lease and
            // grace period instead of allowing the resulting state-machine apply failure to stop this replica.
            val schema = executor.submit<ClusterCommitResult> {
                stuckLeader.submitSchemaCommand(1, 2, "CREATE TABLE after_stall(id INTEGER PRIMARY KEY)")
            }
            val schemaResult = schema.get(10, TimeUnit.SECONDS)
            awaitReplicas(sources, schemaResult.appliedIndex)
            assertTrue(stuckLeader.status().alive)
            sources.forEach { source ->
                assertEquals(1, countSchemaObject(source.configuration.databasePath, "after_stall"))
                assertEquals(emptyList(), readEntries(source.configuration.databasePath))
            }

            val revoked = assertFailsWith<java.sql.SQLException> { connection.commit() }
            assertTrue(revoked.message.orEmpty().contains("rolled back the replicated transaction"))
            connection.rollback()
            connection.close()
            abandonedConnection = null

            val servingLeader = awaitLeader(sources)
            servingLeader.connection.use { other ->
                other.createStatement().use {
                    assertEquals(1, it.executeUpdate("INSERT INTO cache_entries VALUES(2, 'served')"))
                }
            }
            awaitReplicas(sources, servingLeader.status().appliedIndex)
            sources.forEach { source ->
                assertTrue(source.status().alive)
                assertEquals(
                    listOf(2 to "served"),
                    readEntries(source.configuration.databasePath)
                )
            }
        } finally {
            runCatching { abandonedConnection?.close() }
            executor.shutdownNow()
            sources.forEach { runCatching(it::close) }
        }
    }

    private fun awaitLeader(sources: List<SelektClusterDataSource>): SelektClusterDataSource =
        await("a ready JDBC leader") {
            sources.firstOrNull { runCatching { it.status().leaderReady }.getOrDefault(false) }
        }

    private fun awaitReplicas(sources: List<SelektClusterDataSource>, index: Long) {
        await("all replicas to apply index $index") {
            true.takeIf {
                sources.all { runCatching { it.status().appliedIndex >= index }.getOrDefault(false) }
            }
        }
    }

    @Suppress("NestedBlockDepth")
    private fun readClusterValue(source: SelektClusterDataSource, id: Int): String? =
        source.connection.use { connection ->
            readClusterValue(connection, id)
        }

    @Suppress("NestedBlockDepth")
    private fun readClusterValue(connection: java.sql.Connection, id: Int): String? =
        connection.prepareStatement("SELECT value FROM cache_entries WHERE id=?").use { statement ->
            statement.setInt(1, id)
            statement.executeQuery().use { rows ->
                if (rows.next()) rows.getString(1) else null
            }
        }

    @Suppress("NestedBlockDepth")
    private fun readEntries(path: Path): List<Pair<Int, String>> {
        val local = SelektDataSource().apply { databasePath = path.toString() }
        return try {
            local.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT id, value FROM cache_entries ORDER BY id").use { rows ->
                        buildList {
                            while (rows.next()) {
                                add(rows.getInt(1) to rows.getString(2))
                            }
                        }
                    }
                }
            }
        } finally {
            local.close()
        }
    }

    @Suppress("NestedBlockDepth")
    private fun readRowIdEntries(path: Path): List<Pair<Long, String>> {
        val local = SelektDataSource().apply { databasePath = path.toString() }
        return try {
            local.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT rowid, value FROM cache_entries ORDER BY rowid").use { rows ->
                        buildList {
                            while (rows.next()) {
                                add(rows.getLong(1) to rows.getString(2))
                            }
                        }
                    }
                }
            }
        } finally {
            local.close()
        }
    }

    @Suppress("NestedBlockDepth")
    private fun countSchemaObject(path: Path, name: String): Int {
        val local = SelektDataSource().apply { databasePath = path.toString() }
        return try {
            local.connection.use { connection ->
                connection.prepareStatement("SELECT count(*) FROM sqlite_schema WHERE name=?").use { statement ->
                    statement.setString(1, name)
                    statement.executeQuery().use { rows ->
                        assertTrue(rows.next())
                        rows.getInt(1)
                    }
                }
            }
        } finally {
            local.close()
        }
    }

    private fun <T : Any> await(description: String, action: () -> T?): T {
        val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (System.nanoTime() < deadline) {
            action()?.let { return it }
            Thread.sleep(50)
        }
        error("Timed out waiting for $description.")
    }

    private fun availablePort(): Int = ServerSocket(0).use {
        it.reuseAddress = true
        assertTrue(it.localPort > 0)
        it.localPort
    }
}
