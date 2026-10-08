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

import com.bloomberg.selekt.SQL_DONE
import com.bloomberg.selekt.SQL_OK
import com.bloomberg.selekt.SQL_ROW
import com.bloomberg.selekt.externalSQLiteSingleton
import com.code_intelligence.jazzer.junit.FuzzTest
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.provider.MethodSource

/** Stateful system fuzzing against real Ratis servers and native SQLite replicas. */
@Timeout(value = 5, unit = TimeUnit.MINUTES)
@Suppress("LongMethod", "NestedBlockDepth", "TooManyFunctions")
internal class LiveClusterFuzzTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    private val sqlite = externalSQLiteSingleton()
    private lateinit var runDirectory: Path

    @MethodSource("inputs")
    @FuzzTest
    fun fuzzLiveCluster(input: ByteArray) {
        if (input.size > MAX_INPUT_SIZE) return
        runDirectory = Files.createTempDirectory(temporaryDirectory, "live-cluster-")
        val generation = UUID.randomUUID()
        val members = List(NODE_COUNT) { index ->
            SelektClusterMember("fuzz-node-${index + 1}", InetSocketAddress("127.0.0.1", availablePort()))
        }
        val fixtures = members.mapIndexed { index, member ->
            val configuration = SelektClusterConfiguration(
                clusterId = "live-cluster-fuzz",
                databaseGenerationId = generation,
                nodeId = member.nodeId,
                databasePath = runDirectory.resolve("node-${index + 1}.db"),
                raftDirectory = runDirectory.resolve("node-${index + 1}-raft"),
                bindAddress = member.address,
                members = members,
                allowInsecureTransport = true,
                requestTimeout = Duration.ofSeconds(10),
                snapshotRetentionFileCount = 1
            )
            NodeFixture(configuration, SelektClusterNode.open(configuration))
        }.toMutableList()
        val model = sortedMapOf<Int, String>()
        val cursor = ProgramCursor(input)
        var operation = 0
        var nextRowId = 1

        try {
            fixtures.forEach { it.start() }
            val leader = awaitLeader(fixtures)
            val schema = leader.node.submitSchemaCommand(
                requestId(operation++),
                0,
                1,
                "CREATE TABLE fuzz_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)"
            )
            awaitApplied(fixtures, schema.appliedIndex)

            while (cursor.hasRemaining && operation < MAX_OPERATIONS) {
                val action = cursor.nextInt(ACTION_COUNT)
                val selected = selectActive(fixtures, cursor.nextInt(NODE_COUNT))
                when (action) {
                    INSERT -> {
                        val mutation = mutation(nextRowId++, operation)
                        selected.node.submitChangeset(
                            requestId(operation),
                            mutation.changeset,
                            selected.node.databaseState()
                        )
                        model[mutation.id] = mutation.value
                    }
                    REPLAY -> {
                        val mutation = mutation(nextRowId++, operation)
                        val id = requestId(operation)
                        val base = selected.node.databaseState()
                        val first = selected.node.submitChangeset(id, mutation.changeset, base)
                        val replayNode = selectActive(fixtures, cursor.nextInt(NODE_COUNT))
                        val replay = replayNode.node.submitChangeset(id, mutation.changeset, base)
                        assertEquals(first.requestId, replay.requestId)
                        assertTrue(first.deterministicResult.contentEquals(replay.deterministicResult))
                        model[mutation.id] = mutation.value
                    }
                    MALFORMED -> {
                        val failure = runCatching {
                            selected.node.submitChangeset(
                                requestId(operation),
                                MALFORMED_CHANGESET,
                                selected.node.databaseState()
                            )
                        }
                        assertTrue(failure.isFailure)
                    }
                    STALE_BASE -> {
                        val mutation = mutation(nextRowId++, operation)
                        val current = selected.node.databaseState()
                        val stale = current.copy(appliedIndex = current.appliedIndex - 1)
                        val failure = runCatching {
                            selected.node.submitChangeset(requestId(operation), mutation.changeset, stale)
                        }
                        assertTrue(failure.exceptionOrNull() is ClusterOperationRejectedException)
                    }
                    FORBIDDEN_SCHEMA -> {
                        val failure = runCatching {
                            selected.node.submitSchemaCommand(
                                requestId(operation),
                                1,
                                2,
                                "CREATE TABLE _selekt_cluster_fuzz_$operation(id INTEGER PRIMARY KEY)"
                            )
                        }
                        assertTrue(failure.isFailure)
                    }
                    LINEARIZABLE_READ -> {
                        val barrier = runCatching { selected.node.linearizableReadBarrier() }
                        if (barrier.isSuccess) {
                            assertEquals(model, readRows(selected.configuration.databasePath))
                        }
                    }
                    LOCAL_READ -> assertEquals(model, readRows(selected.configuration.databasePath))
                    SNAPSHOT -> assertTrue(selected.node.takeSnapshot() > 0)
                    WORK_CLAIM -> {
                        val key = "artifact-$operation"
                        val owner = "worker-${cursor.nextInt(NODE_COUNT)}"
                        val claimed = selected.node.getOrClaimWork(
                            requestId(operation),
                            key,
                            owner,
                            Duration.ofSeconds(10)
                        )
                        assertEquals(ClusterWorkClaimStatus.CLAIMED, claimed.status)
                        val observer = selectActive(fixtures, cursor.nextInt(NODE_COUNT))
                        val observed = observer.node.getOrClaimWork(
                            requestId(operation + MAX_OPERATIONS),
                            key,
                            "$owner-observer",
                            Duration.ofSeconds(10)
                        )
                        assertEquals(ClusterWorkClaimStatus.HELD, observed.status)
                        assertEquals(owner, observed.owner)
                    }
                    TRANSFER_LEADERSHIP -> transferLeadership(fixtures, cursor.nextInt(NODE_COUNT))
                    STOP_NODE -> stopOneNode(fixtures, selected)
                    RESTART_NODE -> restartOneNode(fixtures, cursor.nextInt(NODE_COUNT))
                    REUSE_REQUEST_ID -> {
                        val first = mutation(nextRowId++, operation)
                        val second = mutation(nextRowId++, operation + MAX_OPERATIONS)
                        val id = requestId(operation)
                        selected.node.submitChangeset(id, first.changeset, selected.node.databaseState())
                        model[first.id] = first.value
                        awaitConvergence(fixtures, model)
                        val other = selectActive(fixtures, cursor.nextInt(NODE_COUNT))
                        val failure = runCatching {
                            other.node.submitChangeset(id, second.changeset, other.node.databaseState())
                        }
                        assertTrue(failure.exceptionOrNull() is ClusterOperationRejectedException)
                    }
                }
                ++operation
                awaitConvergence(fixtures, model)
            }
        } finally {
            fixtures.asReversed().forEach(NodeFixture::close)
            deleteRunDirectory()
        }
    }

    private fun mutation(id: Int, discriminator: Int): Mutation {
        val value = "value-$id-$discriminator"
        val source = runDirectory.resolve("source-$id-$discriminator.db")
        return Mutation(id, value, captureInsertChangeset(source, id, value))
    }

    private fun captureInsertChangeset(database: Path, id: Int, value: String): ByteArray {
        val db = open(database)
        var session = 0L
        try {
            checkCode(sqlite.exec(db, "CREATE TABLE fuzz_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)"))
            val sessionHolder = LongArray(1)
            checkCode(sqlite.sessionCreate(db, "main", sessionHolder))
            session = sessionHolder[0]
            checkCode(sqlite.sessionAttach(session, "fuzz_entries"))
            checkCode(sqlite.exec(db, "BEGIN IMMEDIATE"))
            checkCode(sqlite.exec(db, "INSERT INTO fuzz_entries VALUES($id, '$value')"))
            checkCode(sqlite.exec(db, "COMMIT"))
            val changeset = arrayOfNulls<ByteArray>(1)
            checkCode(sqlite.sessionChangeset(session, changeset))
            return assertNotNull(changeset[0])
        } finally {
            if (session != 0L) sqlite.sessionDelete(session)
            checkCode(sqlite.closeV2(db))
        }
    }

    private fun readRows(database: Path): Map<Int, String> {
        val db = open(database, OPEN_READONLY)
        val result = sortedMapOf<Int, String>()
        try {
            val sql = "SELECT id, value FROM fuzz_entries ORDER BY id"
            val statement = LongArray(1)
            checkCode(sqlite.prepareV2(db, sql, sql.length, statement))
            try {
                while (true) {
                    when (val code = sqlite.step(statement[0])) {
                        SQL_ROW -> result[sqlite.columnInt(statement[0], 0)] = assertNotNull(
                            sqlite.columnText(statement[0], 1)
                        )
                        SQL_DONE -> return result
                        else -> error("Unexpected SQLite step result $code")
                    }
                }
            } finally {
                checkCode(sqlite.finalize(statement[0]))
            }
        } finally {
            checkCode(sqlite.closeV2(db))
        }
    }

    private fun awaitConvergence(fixtures: List<NodeFixture>, model: Map<Int, String>) {
        val active = fixtures.filter(NodeFixture::active)
        val leader = awaitLeader(active)
        awaitApplied(active, leader.node.status().appliedIndex)
        active.forEach {
            assertTrue(it.node.status().alive)
            assertEquals(model, readRows(it.configuration.databasePath))
        }
    }

    private fun transferLeadership(fixtures: List<NodeFixture>, preferred: Int) {
        val active = fixtures.filter(NodeFixture::active)
        val leader = awaitLeader(active)
        val target = selectActive(active.filterNot { it === leader }, preferred)
        leader.node.transferLeadership(target.configuration.nodeId, Duration.ofSeconds(10))
        await("leadership transfer to ${target.configuration.nodeId}") {
            target.takeIf { runCatching { it.node.status().leaderReady }.getOrDefault(false) }
        }
    }

    private fun stopOneNode(fixtures: List<NodeFixture>, selected: NodeFixture) {
        if (fixtures.count(NodeFixture::active) <= 2) return
        selected.close()
        awaitLeader(fixtures)
    }

    private fun restartOneNode(fixtures: List<NodeFixture>, preferred: Int) {
        val stopped = fixtures.filterNot(NodeFixture::active)
        if (stopped.isEmpty()) return
        stopped[preferred % stopped.size].start()
        val leaderIndex = awaitLeader(fixtures).node.status().appliedIndex
        awaitApplied(fixtures, leaderIndex)
    }

    private fun selectActive(fixtures: List<NodeFixture>, preferred: Int): NodeFixture {
        val active = fixtures.filter(NodeFixture::active)
        return active[preferred % active.size]
    }

    private fun awaitLeader(fixtures: List<NodeFixture>): NodeFixture = await("a ready leader") {
        fixtures.filter(NodeFixture::active)
            .firstOrNull { runCatching { it.node.status().leaderReady }.getOrDefault(false) }
    }

    private fun awaitApplied(fixtures: List<NodeFixture>, index: Long) {
        await("all active replicas to apply index $index") {
            true.takeIf {
                fixtures.filter(NodeFixture::active).all {
                    runCatching { it.node.status().appliedIndex >= index }.getOrDefault(false)
                }
            }
        }
    }

    private fun <T : Any> await(description: String, action: () -> T?): T {
        val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (System.nanoTime() < deadline) {
            val result = action()
            if (result != null) return result
            Thread.sleep(50)
        }
        error("Timed out waiting for $description.")
    }

    private fun open(path: Path, flags: Int = OPEN_READWRITE_OR_CREATE): Long {
        val holder = LongArray(1)
        checkCode(sqlite.openV2(path.toString(), flags, holder))
        return holder[0]
    }

    private fun availablePort(): Int = ServerSocket(0).use {
        it.reuseAddress = true
        assertTrue(it.localPort > 0)
        it.localPort
    }

    private fun checkCode(code: Int) = assertEquals(SQL_OK, code)

    private fun deleteRunDirectory() {
        Files.walk(runDirectory).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    private fun requestId(operation: Int) = UUID(0x5e1eL, operation.toLong() + 1)

    private class NodeFixture(
        val configuration: SelektClusterConfiguration,
        var node: SelektClusterNode
    ) {
        var active = false
            private set

        fun start() {
            if (active) return
            if (runCatching { node.start() }.isFailure) {
                node = SelektClusterNode.open(configuration)
                node.start()
            }
            active = true
        }

        fun close() {
            if (!active) return
            runCatching(node::close)
            active = false
        }
    }

    private class ProgramCursor(private val input: ByteArray) {
        private var offset = 0

        val hasRemaining: Boolean
            get() = offset < input.size

        fun nextInt(bound: Int): Int {
            require(bound > 0)
            return if (hasRemaining) input[offset++].toInt().and(0xff) % bound else 0
        }
    }

    private data class Mutation(val id: Int, val value: String, val changeset: ByteArray)

    private companion object {
        const val NODE_COUNT = 3
        const val MAX_INPUT_SIZE = 64
        const val MAX_OPERATIONS = 24
        const val ACTION_COUNT = 13
        const val INSERT = 0
        const val REPLAY = 1
        const val MALFORMED = 2
        const val STALE_BASE = 3
        const val FORBIDDEN_SCHEMA = 4
        const val LINEARIZABLE_READ = 5
        const val LOCAL_READ = 6
        const val SNAPSHOT = 7
        const val WORK_CLAIM = 8
        const val TRANSFER_LEADERSHIP = 9
        const val STOP_NODE = 10
        const val RESTART_NODE = 11
        const val REUSE_REQUEST_ID = 12
        const val OPEN_READONLY = 1
        const val OPEN_READWRITE_OR_CREATE = 6
        val MALFORMED_CHANGESET = byteArrayOf(0x54, 0x7f, 0x01, 0x02)

        @JvmStatic
        fun inputs(): Stream<ByteArray> = Stream.of(
            program(INSERT, 0, LINEARIZABLE_READ, 0, LOCAL_READ, 1),
            program(MALFORMED, 1, STALE_BASE, 2, FORBIDDEN_SCHEMA, 0, INSERT, 2),
            program(REPLAY, 0, 2, WORK_CLAIM, 1, 2, SNAPSHOT, 2, REUSE_REQUEST_ID, 1, 0),
            program(STOP_NODE, 0, INSERT, 1, LOCAL_READ, 1, RESTART_NODE, 0, TRANSFER_LEADERSHIP, 2)
        )

        private fun program(vararg values: Int) = values.map(Int::toByte).toByteArray()
    }
}
