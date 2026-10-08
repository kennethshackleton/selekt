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

package com.bloomberg.selekt.cluster

import com.bloomberg.selekt.SQL_OK
import com.bloomberg.selekt.SQL_ROW
import com.bloomberg.selekt.externalSQLiteSingleton
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** Exercises real Ratis gRPC servers and native SQLite databases. */
internal class SelektClusterNodeIntegrationTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    private val sqlite = externalSQLiteSingleton()

    @Test
    fun `three voters durably reject a wrongly typed changeset and continue applying`() {
        val generation = UUID.randomUUID()
        val members = List(3) { index ->
            SelektClusterMember(
                "typed-node-${index + 1}",
                InetSocketAddress("127.0.0.1", availablePort())
            )
        }
        val nodes = members.mapIndexed { index, member ->
            val database = temporaryDirectory.resolve("typed-node-${index + 1}.db")
            NodeFixture(
                member.nodeId,
                database,
                temporaryDirectory.resolve("typed-node-${index + 1}-raft"),
                SelektClusterNode.open(
                    SelektClusterConfiguration(
                        clusterId = "typed-changeset-test",
                        databaseGenerationId = generation,
                        nodeId = member.nodeId,
                        databasePath = database,
                        raftDirectory = temporaryDirectory.resolve("typed-node-${index + 1}-raft"),
                        bindAddress = member.address,
                        members = members,
                        allowInsecureTransport = true,
                        requestTimeout = Duration.ofSeconds(10)
                    )
                )
            )
        }
        try {
            nodes.forEach { it.node.start() }
            val leader = awaitLeader(nodes)
            val schema = leader.node.submitSchemaCommand(
                UUID.randomUUID(),
                0,
                1,
                "CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)"
            )
            awaitApplied(nodes, schema.appliedIndex)

            val rejection = assertFailsWith<ClusterOperationRejectedException> {
                leader.node.submitChangeset(
                    UUID.randomUUID(),
                    WRONGLY_TYPED_CHANGESET,
                    leader.node.databaseState()
                )
            }

            assertContains(checkNotNull(rejection.message), "SQLite code 20")
            awaitApplied(nodes, leader.node.databaseState().appliedIndex)
            assertTrue(nodes.all { it.node.status().alive })
            val later = leader.node.submitSchemaCommand(
                UUID.randomUUID(),
                1,
                2,
                "CREATE TABLE after_rejection(id INTEGER PRIMARY KEY)"
            )
            awaitApplied(nodes, later.appliedIndex)
            assertTrue(nodes.all { it.node.status().alive })
        } finally {
            nodes.asReversed().forEach { runCatching(it.node::close) }
        }
    }

    @Test
    @Suppress("LongMethod")
    fun `three voters and a listener replicate and commit after leader failover`() {
        val generation = UUID.randomUUID()
        val ports = List(4) { availablePort() }
        val members = ports.mapIndexed { index, port ->
            SelektClusterMember(
                "node-${index + 1}",
                InetSocketAddress("127.0.0.1", port),
                if (index == 3) SelektClusterMemberRole.LISTENER else SelektClusterMemberRole.VOTER
            )
        }
        val nodes = members.mapIndexed { index, member ->
            val database = temporaryDirectory.resolve("node-${index + 1}.db")
            val raftDirectory = temporaryDirectory.resolve("node-${index + 1}-raft")
            NodeFixture(
                member.nodeId,
                database,
                raftDirectory,
                SelektClusterNode.open(
                    SelektClusterConfiguration(
                        clusterId = "integration-test",
                        databaseGenerationId = generation,
                        nodeId = member.nodeId,
                        databasePath = database,
                        raftDirectory = raftDirectory,
                        bindAddress = member.address,
                        members = members,
                        allowInsecureTransport = true,
                        requestTimeout = Duration.ofSeconds(10),
                        snapshotRetentionFileCount = 1
                    )
                )
            )
        }
        val source = temporaryDirectory.resolve("source.db")
        try {
            nodes.forEach { it.node.start() }
            val firstLeader = awaitLeader(nodes)
            val schemaCommit = firstLeader.node.submitSchemaCommand(
                UUID.randomUUID(),
                0,
                1,
                "CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)"
            )
            firstLeader.node.linearizableReadBarrier()
            assertTrue(firstLeader.node.status().appliedIndex >= schemaCommit.appliedIndex)
            val firstSubmitter = nodes.first().node
            val firstDatabaseState = firstSubmitter.databaseState()
            val firstCommit = firstSubmitter.submitChangeset(
                UUID.randomUUID(),
                captureChangeset(source, "INSERT INTO cache_entries VALUES(7, 'first')", createSchema = true),
                firstDatabaseState
            )
            awaitApplied(nodes, firstCommit.appliedIndex)
            nodes.forEach { assertEquals("first", readValue(it.database)) }

            // A malformed changeset is refused before append and must never halt a replica.
            val malformed = runCatching {
                firstSubmitter.submitChangeset(
                    UUID.randomUUID(),
                    byteArrayOf(0x54, 0x7f, 0x01, 0x02),
                    firstSubmitter.databaseState()
                )
            }
            assertTrue(malformed.isFailure)
            assertTrue(nodes.all { it.node.status().alive })
            val afterMalformedDatabaseState = firstSubmitter.databaseState()
            val afterMalformed = firstSubmitter.submitChangeset(
                UUID.randomUUID(),
                captureChangeset(source, "INSERT INTO cache_entries VALUES(70, 'after-malformed')"),
                afterMalformedDatabaseState
            )
            awaitApplied(nodes, afterMalformed.appliedIndex)

            val claimed = firstLeader.node.getOrClaimWork(
                UUID.randomUUID(),
                "com.example:artifact:1.0",
                "discoverer-a",
                Duration.ofSeconds(10)
            )
            assertEquals(ClusterWorkClaimStatus.CLAIMED, claimed.status)
            assertTrue(claimed.fencingToken > 0)
            val held = nodes.first { it !== firstLeader }.node.getOrClaimWork(
                UUID.randomUUID(),
                claimed.key,
                "discoverer-b",
                Duration.ofSeconds(10)
            )
            assertEquals(ClusterWorkClaimStatus.HELD, held.status)
            assertEquals("discoverer-a", held.owner)
            val completed = firstLeader.node.completeClaimedWork(
                UUID.randomUUID(),
                claimed.key,
                claimed.owner,
                claimed.fencingToken,
                "cached-result".toByteArray()
            )
            assertEquals(ClusterWorkClaimStatus.COMPLETED, completed.status)
            val cacheHit = nodes.last().node.getOrClaimWork(
                UUID.randomUUID(),
                claimed.key,
                "discoverer-c",
                Duration.ofSeconds(10)
            )
            assertEquals(ClusterWorkClaimStatus.COMPLETED, cacheHit.status)
            assertContentEquals("cached-result".toByteArray(), cacheHit.completedValue)
            val firstSnapshot = firstLeader.node.takeSnapshot()
            assertTrue(firstSnapshot > 0)
            firstLeader.node.getOrClaimWork(
                UUID.randomUUID(),
                claimed.key,
                "discoverer-d",
                Duration.ofSeconds(10)
            )
            assertTrue(firstLeader.node.takeSnapshot() > firstSnapshot)
            assertEquals(1, snapshotFileCount(firstLeader.raftDirectory))

            firstLeader.node.close()
            val survivors = nodes.filterNot { it === firstLeader }
            val replacementLeader = awaitLeader(survivors)
            val secondDatabaseState = replacementLeader.node.databaseState()
            val secondCommit = replacementLeader.node.submitChangeset(
                UUID.randomUUID(),
                captureChangeset(source, "UPDATE cache_entries SET value='after-failover' WHERE id=7"),
                secondDatabaseState
            )
            replacementLeader.node.linearizableReadBarrier()
            assertTrue(replacementLeader.node.status().appliedIndex >= secondCommit.appliedIndex)
            awaitApplied(survivors, secondCommit.appliedIndex)
            survivors.forEach { assertEquals("after-failover", readValue(it.database)) }
        } finally {
            nodes.asReversed().forEach { runCatching(it.node::close) }
        }
    }

    private fun awaitLeader(nodes: List<NodeFixture>): NodeFixture = await("a ready leader") {
        nodes.firstOrNull { runCatching { it.node.status().leaderReady }.getOrDefault(false) }
    }

    private fun awaitApplied(nodes: List<NodeFixture>, index: Long) {
        await("all replicas to apply index $index") {
            true.takeIf {
                nodes.all { runCatching { it.node.status().appliedIndex >= index }.getOrDefault(false) }
            }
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

    private fun captureChangeset(database: Path, mutation: String, createSchema: Boolean = false): ByteArray {
        val db = open(database)
        var session = 0L
        try {
            if (createSchema) {
                checkCode(sqlite.exec(db, "CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)"))
            }
            val sessionHolder = LongArray(1)
            checkCode(sqlite.sessionCreate(db, "main", sessionHolder))
            session = sessionHolder[0]
            checkCode(sqlite.sessionAttach(session, "cache_entries"))
            checkCode(sqlite.exec(db, "BEGIN IMMEDIATE"))
            checkCode(sqlite.exec(db, mutation))
            checkCode(sqlite.exec(db, "COMMIT"))
            val changesetHolder = arrayOfNulls<ByteArray>(1)
            checkCode(sqlite.sessionChangeset(session, changesetHolder))
            return assertNotNull(changesetHolder[0])
        } finally {
            if (session != 0L) {
                sqlite.sessionDelete(session)
            }
            checkCode(sqlite.closeV2(db))
        }
    }

    private fun readValue(database: Path): String {
        val db = open(database)
        try {
            val sql = "SELECT value FROM cache_entries WHERE id=7"
            val statement = LongArray(1)
            checkCode(sqlite.prepareV2(db, sql, sql.length, statement))
            try {
                assertEquals(SQL_ROW, sqlite.step(statement[0]))
                return assertNotNull(sqlite.columnText(statement[0], 0))
            } finally {
                checkCode(sqlite.finalize(statement[0]))
            }
        } finally {
            checkCode(sqlite.closeV2(db))
        }
    }

    private fun open(path: Path): Long {
        val holder = LongArray(1)
        checkCode(sqlite.openV2(path.toString(), OPEN_READWRITE_OR_CREATE, holder))
        return holder[0]
    }

    private fun availablePort(): Int = ServerSocket(0).use {
        it.reuseAddress = true
        assertTrue(it.localPort > 0)
        it.localPort
    }

    private fun checkCode(code: Int) = assertEquals(SQL_OK, code)

    private fun snapshotFileCount(raftDirectory: Path): Int = Files.walk(raftDirectory).use { paths ->
        paths.filter { SNAPSHOT_FILE.matches(it.fileName.toString()) }.count().toInt()
    }

    private data class NodeFixture(
        val nodeId: String,
        val database: Path,
        val raftDirectory: Path,
        val node: SelektClusterNode
    )

    private companion object {
        val WRONGLY_TYPED_CHANGESET = byteArrayOf(
            0x54, 0x02, 0x01, 0x00, 0x74, 0x00,
            0x12, 0x00,
            0x03, 0x03, 0x61, 0x62, 0x63,
            0x03, 0x01, 0x78
        )

        const val OPEN_READWRITE_OR_CREATE = 6
        val SNAPSHOT_FILE = Regex("snapshot\\.\\d+_\\d+")
    }
}
