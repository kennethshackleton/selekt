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

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Random
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Jepsen-style safety and recovery checks against real, killable JVM replicas. RPC partitions use Ratis hooks,
 * not a simulated consensus algorithm. Every acknowledged result must fit a legal real-time sequential history.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES)
internal class JepsenIntegrationTest {
    @TempDir
    lateinit var temporaryDirectory: Path
    private val ids = AtomicInteger()
    private val stress = System.getProperty("selekt.jepsen.profile", "smoke") == "stress"
    private val operationsPerClient get() = if (stress) 18 else 6
    private val rounds get() = if (stress) 3 else 1

    @ParameterizedTest(name = "register partition/crash history seed={0}")
    @ValueSource(longs = [7, 19, 73])
    fun registerHistoriesSurvivePartitionsAndLeaderKills(seed: Long) = withCluster("register", seed, if (seed == 73L) 5 else 3) { cluster ->
        assertOk(cluster.invoke(0, JepsenCommand(JepsenFunction.WRITE, value = 1)))
        assertEquals(listOf(1), assertOk(cluster.invoke(0, JepsenCommand(JepsenFunction.CAS, value = 2, expected = 1))))
        assertEquals(listOf(0), assertOk(cluster.invoke(0, JepsenCommand(JepsenFunction.CAS, value = 3, expected = 1))))
        repeat(rounds) { round ->
            val oldLeader = cluster.awaitLeader()
            val minority = if (cluster.replicas.size == 5) {
                setOf(oldLeader, cluster.replicas.indices.first { it != oldLeader })
            } else {
                setOf(oldLeader)
            }
            concurrent(cluster, seed + round, ::registerCommand) {
                cluster.partition(minority)
                val majorityLeader = cluster.awaitLeader(minority)
                eventuallyOk(cluster, majorityLeader) { JepsenCommand(JepsenFunction.WRITE, value = nextId()) }
                assertTrue(cluster.replicas.filterNotNull().sumOf { it.status().dropped } > 0, "Partition hooks did not run")
                cluster.configureNetwork()
            }
            cluster.converge()

            val leader = cluster.awaitLeader()
            val follower = cluster.replicas.indices.first { it != leader }
            cluster.configureNetwork(listOf(leader to follower))
            concurrent(cluster, seed + 100 + round, ::registerCommand)
            cluster.configureNetwork()

            cluster.configureNetwork(delayMillis = 15, dropEvery = 11)
            concurrent(cluster, seed + 200 + round, ::registerCommand)
            cluster.configureNetwork()

            concurrent(cluster, seed + 300 + round, ::registerCommand) {
                val victim = cluster.awaitLeader()
                cluster.crash(victim)
                cluster.awaitLeader()
                eventuallyOk(cluster) { JepsenCommand(JepsenFunction.WRITE, value = nextId()) }
                cluster.restart(victim)
            }
            cluster.converge()
        }
        finalReads(cluster)
        assertLinearizable(cluster)
        cluster.assertHealthy()
    }

    @ParameterizedTest(name = "bank/rollback/ledger history seed={0}")
    @ValueSource(longs = [11, 29])
    fun atomicTransfersAndRollbacksSurviveConcurrentLeaderCrashes(seed: Long) = withCluster("bank", seed) { cluster ->
        assertEquals(
            listOf(1),
            assertOk(cluster.invoke(0, JepsenCommand(JepsenFunction.TRANSFER, value = 17, id = nextId())))
        )
        assertEquals(
            listOf(0),
            assertOk(cluster.invoke(0, JepsenCommand(JepsenFunction.TRANSFER, value = 201, id = nextId())))
        )
        assertOk(cluster.invoke(0, JepsenCommand(JepsenFunction.ROLLBACK, id = nextId())))
        repeat(rounds) { round ->
            concurrent(cluster, seed + round, ::bankCommand) {
                val victim = cluster.awaitLeader()
                cluster.crash(victim)
                cluster.awaitLeader()
                eventuallyOk(cluster) { JepsenCommand(JepsenFunction.TRANSFER, value = 1, id = nextId()) }
                cluster.restart(victim)
            }
            cluster.converge()
            val leader = cluster.awaitLeader()
            cluster.partition(setOf(leader))
            cluster.awaitLeader(setOf(leader))
            eventuallyOk(cluster) { JepsenCommand(JepsenFunction.TRANSFER, value = 1, id = nextId()) }
            concurrent(cluster, seed + 100 + round, ::bankCommand)
            cluster.configureNetwork()
            cluster.converge()
        }
        val balances = assertOk(cluster.invoke(9, JepsenCommand(JepsenFunction.BALANCES)))
        assertEquals(200, balances.sum(), "Transfers lost or created money")
        assertTrue(balances.all { it >= 0 })
        assertEquals(listOf(0), assertOk(cluster.invoke(9, JepsenCommand(JepsenFunction.READ))), "Rollback leaked")
        finalReads(cluster)
        assertLinearizable(cluster)
        cluster.assertHealthy()
    }

    @Test
    fun committedWriteWithLostReplyRemainsVisibleAfterLeaderDeath() = withCluster("lost-reply", 401) { cluster ->
        val leader = cluster.awaitLeader()
        val replica = cluster.replica(leader)
        replica.request("HOLD_REPLY")
        val executor = Executors.newSingleThreadExecutor()
        try {
            val pending = executor.submit<JepsenOperation> {
                cluster.invoke(0, JepsenCommand(JepsenFunction.WRITE, value = 42), leader)
            }
            replica.awaitWithheldReply()
            assertTrue(!pending.isDone, "The write reply was not withheld")
            cluster.history.fault("kill after committed JDBC write and before client reply")
            cluster.crash(leader)
            assertEquals(JepsenOutcome.INFO, pending.get(10, TimeUnit.SECONDS).outcome)
            cluster.awaitLeader()
            assertEquals(listOf(42), assertOk(cluster.invoke(1, JepsenCommand(JepsenFunction.READ))))
            cluster.restart(leader)
            finalReads(cluster)
            assertLinearizable(cluster)
            cluster.assertHealthy()
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS))
        }
    }

    @Test
    fun lossOfQuorumRejectsWritesAndFencedReadsAndHealingResolvesUnknownCommits() = withCluster("quorum", 101) { cluster ->
        assertOk(cluster.invoke(0, JepsenCommand(JepsenFunction.WRITE, value = 7)))
        val leader = cluster.awaitLeader()
        cluster.configureNetwork(
            cluster.replicas.indices.flatMap { from -> cluster.replicas.indices.filter { it != from }.map { from to it } }
        )
        val withoutQuorum = listOf(
            JepsenCommand(JepsenFunction.WRITE, value = 8),
            JepsenCommand(JepsenFunction.READ),
            JepsenCommand(JepsenFunction.TRANSFER, value = 5, id = nextId()),
            JepsenCommand(JepsenFunction.APPEND, id = nextId())
        ).map { cluster.invoke(0, it, leader) }
        assertTrue(withoutQuorum.none { it.outcome == JepsenOutcome.OK }, "Operation succeeded without a quorum")
        assertTrue(cluster.replicas.filterNotNull().sumOf { it.status().dropped } > 0, "No RPCs were actually dropped")
        cluster.configureNetwork()
        cluster.awaitLeader()
        finalReads(cluster)
        // Do not convert INFO commits to failures just because the client timed out.
        assertLinearizable(cluster)
        cluster.assertHealthy()
    }

    @Test
    fun acknowledgedLedgerSurvivesLaggingReplicaSnapshotsAndFullClusterCrash() = withCluster("durability", 211) { cluster ->
        val leader = cluster.awaitLeader()
        val laggard = cluster.replicas.indices.first { it != leader }
        cluster.crash(laggard)
        val acknowledged = ArrayList<Int>()
        repeat(if (stress) 64 else 24) { index ->
            acknowledged += appendEventually(cluster)
            if (index % 8 == 7) assertTrue(cluster.replica(cluster.awaitLeader()).request("SNAPSHOT").toLong() > 0)
        }
        assertTrue(
            Files.walk(temporaryDirectory).use { paths -> paths.anyMatch { it.fileName.toString().matches(SNAPSHOT) } },
            "No durable snapshots were created"
        )
        cluster.restart(laggard)
        cluster.converge()
        // Keep acknowledged writes after the latest explicit snapshot to exercise log/WAL recovery as well.
        repeat(3) {
            acknowledged += appendEventually(cluster)
        }
        cluster.replicas.indices.forEach(cluster::crash)
        cluster.replicas.indices.forEach(cluster::restart)
        cluster.awaitLeader()
        val actual = eventuallyOk(cluster) { JepsenCommand(JepsenFunction.CONTENTS) }.result
        assertTrue(actual.containsAll(acknowledged), "Acknowledged operations were lost")
        assertEquals(actual.distinct(), actual, "Ledger contains duplicate operations")
        // INFO appends may also be durable. The complete history checker constrains their exact effects.
        finalReads(cluster)
        assertLinearizable(cluster)
        cluster.assertHealthy()
    }

    @Test
    fun durableRequestDeduplicationSurvivesLeaderDeathAndSnapshotRestart() = withCluster("dedup", 307) { cluster ->
        val originalLeader = cluster.awaitLeader()
        val request = UUID.randomUUID()
        val sql = "CREATE TABLE dedup_probe(id INTEGER PRIMARY KEY)"
        cluster.schema(originalLeader, 3, sql, request)
        assertTrue(cluster.replica(originalLeader).request("SNAPSHOT").toLong() > 0)
        cluster.crash(originalLeader)
        val replacement = cluster.awaitLeader()
        cluster.schema(replacement, 3, sql, request)
        val conflict = assertFailsWith<JepsenRemoteFailure> {
            cluster.schema(replacement, 3, "CREATE TABLE conflicting_probe(id INTEGER PRIMARY KEY)", request)
        }
        assertEquals(JepsenOutcome.FAIL, conflict.outcome)
        cluster.restart(originalLeader)
        cluster.converge()
        cluster.replicas.indices.forEach(cluster::crash)
        cluster.replicas.indices.forEach(cluster::restart)
        cluster.schema(cluster.awaitLeader(), 3, sql, request)
        cluster.schema(cluster.awaitLeader(), 4, "CREATE TABLE after_dedup(id INTEGER PRIMARY KEY)")
        cluster.assertHealthy()
    }

    private fun registerCommand(random: Random): JepsenCommand = when (random.nextInt(4)) {
        0, 1 -> JepsenCommand(JepsenFunction.READ)
        2 -> JepsenCommand(JepsenFunction.WRITE, value = nextId())
        else -> JepsenCommand(JepsenFunction.CAS, value = nextId(), expected = random.nextInt(ids.get() + 1))
    }

    private fun bankCommand(random: Random): JepsenCommand = when (random.nextInt(5)) {
        0 -> JepsenCommand(JepsenFunction.BALANCES)
        1 -> JepsenCommand(JepsenFunction.ROLLBACK, id = nextId())
        2 -> JepsenCommand(JepsenFunction.APPEND, id = nextId())
        else -> JepsenCommand(
            JepsenFunction.TRANSFER, value = random.nextInt(40) + 1, expected = random.nextInt(2), id = nextId()
        )
    }

    private fun concurrent(
        cluster: JepsenCluster,
        seed: Long,
        command: (Random) -> JepsenCommand,
        nemesis: () -> Unit = {}
    ) {
        val executor = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val invoked = CountDownLatch(3)
        try {
            val clients = (0 until 3).map { client ->
                executor.submit {
                    val random = Random(seed + client * 10_007 + seedOffset())
                    check(start.await(10, TimeUnit.SECONDS))
                    invoked.countDown()
                    repeat(operationsPerClient) {
                        cluster.invoke(client, command(random))
                        Thread.sleep(random.nextInt(5).toLong())
                    }
                }
            }
            start.countDown()
            check(invoked.await(10, TimeUnit.SECONDS))
            nemesis()
            clients.forEach { it.get(90, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS), "Client workers leaked")
        }
    }

    private fun finalReads(cluster: JepsenCluster) {
        cluster.converge()
        listOf(JepsenFunction.READ, JepsenFunction.BALANCES, JepsenFunction.CONTENTS).forEach {
            eventuallyOk(cluster) { JepsenCommand(it) }
        }
    }

    private fun appendEventually(cluster: JepsenCluster): Int =
        eventuallyOk(cluster) { JepsenCommand(JepsenFunction.APPEND, id = nextId()) }.command.id

    private fun eventuallyOk(cluster: JepsenCluster, target: Int? = null, command: () -> JepsenCommand): JepsenOperation =
        cluster.await("an acknowledged operation after recovery") {
            // Every retry has its own invocation and fresh write ID; uncertain attempts stay in the checked history.
            cluster.invoke(9, command(), target).takeIf { it.outcome == JepsenOutcome.OK }
        }

    private fun assertLinearizable(cluster: JepsenCluster) {
        cluster.history.save(cluster.artifacts)
        assertTrue(
            JepsenLinearizability.check(cluster.history.operations),
            "History is not linearizable; artifacts: " + cluster.artifacts
        )
        assertTrue(cluster.history.operations.count { it.outcome == JepsenOutcome.OK } >= 4, "Vacuous history")
    }

    private fun assertOk(operation: JepsenOperation): List<Int> {
        assertEquals(JepsenOutcome.OK, operation.outcome, operation.error)
        return operation.result
    }

    private fun nextId(): Int = ids.incrementAndGet()

    private fun seedOffset(): Long = System.getProperty("selekt.jepsen.seed", "0").toLong()

    private fun withCluster(name: String, seed: Long, count: Int = 3, action: (JepsenCluster) -> Unit) {
        val root = Files.createDirectories(Paths.get(System.getProperty("selekt.jepsen.artifacts")))
        val artifacts = Files.createTempDirectory(root, name + "-" + (seed + seedOffset()) + "-")
        Files.write(artifacts.resolve("run.txt"), listOf("seed=" + (seed + seedOffset()), "stress=" + stress))
        try {
            JepsenCluster(temporaryDirectory, artifacts, JepsenHistory(), count).use { cluster ->
                cluster.initialize()
                action(cluster)
            }
        } catch (failure: Throwable) {
            throw AssertionError("Jepsen scenario " + name + " seed=" + (seed + seedOffset()) + "; artifacts: " + artifacts, failure)
        }
    }

    private companion object {
        val SNAPSHOT = Regex("snapshot\\.\\d+_\\d+")
    }
}
