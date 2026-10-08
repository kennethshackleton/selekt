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

import java.io.Closeable
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal data class JepsenStatus(
    val leaderReady: Boolean,
    val alive: Boolean,
    val appliedIndex: Long,
    val term: Long,
    val dropped: Long
)

/** Owns exactly one child process and correlates concurrent requests without serializing the JDBC workload. */
internal class JepsenReplica(
    directory: Path,
    private val index: Int,
    generation: UUID,
    ports: List<Int>,
    artifacts: Path,
    incarnation: Int
) : Closeable {
    private val sequence = AtomicLong()
    private val pending = ConcurrentHashMap<String, CompletableFuture<String>>()
    private val ready = CompletableFuture<String>()
    private val applied = LinkedBlockingQueue<String>()
    private val unexpectedFailure = AtomicReference<AssertionError?>()
    private val process = ProcessBuilder(
        Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
        "-Xms32m", "-Xmx192m", "-XX:ActiveProcessorCount=2",
        "-Dorg.slf4j.simpleLogger.defaultLogLevel=info",
        "-Dorg.slf4j.simpleLogger.showDateTime=true",
        "-cp", checkNotNull(System.getProperty("selekt.jepsen.classpath")) { "Missing Jepsen child classpath" },
        JepsenNodeProcess::class.java.name,
        Files.createDirectories(directory).toString(), index.toString(), generation.toString(), ports.joinToString(",")
    ).redirectError(ProcessBuilder.Redirect.appendTo(artifacts.resolve("node-" + index + "-" + incarnation + ".err").toFile()))
        .start()
    private val input = process.outputStream.bufferedWriter()
    private val reader = thread(isDaemon = true, name = "jepsen-node-" + index + "-output") {
        Files.newBufferedWriter(artifacts.resolve("node-" + index + "-" + incarnation + ".out"), CREATE, APPEND).use { log ->
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    log.write(line)
                    log.newLine()
                    log.flush()
                    if (line.startsWith("JEPSEN\t")) {
                        val fields = line.split("\t", limit = 4)
                        val future = if (fields[1] == "ready") ready else pending.remove(fields[1])
                        val payload = JepsenNodeProcess.decode(fields[3])
                        if (fields[1] == "applied") applied.add(payload)
                        when (fields[2]) {
                            "OK" -> future?.complete(payload)
                            "FAIL", "INFO" -> future?.completeExceptionally(
                                JepsenRemoteFailure(JepsenOutcome.valueOf(fields[2]), payload)
                            )
                            else -> {
                                val failure = AssertionError("Unexpected child failure:\n" + payload)
                                unexpectedFailure.compareAndSet(null, failure)
                                future?.completeExceptionally(failure)
                            }
                        }
                    }
                }
            } catch (failure: IOException) {
                log.write("Output stream closed: " + failure)
            } finally {
                val failure = JepsenRemoteFailure(JepsenOutcome.INFO, "Replica " + index + " exited")
                ready.completeExceptionally(failure)
                pending.values.forEach { it.completeExceptionally(failure) }
                pending.clear()
            }
        }
    }

    init {
        try {
            ready.get(45, TimeUnit.SECONDS)
        } catch (failure: Exception) {
            crash()
            throw AssertionError("Replica " + index + " failed to start; see " + artifacts, failure)
        }
    }

    @Suppress("ThrowsCount")
    fun request(action: String, payload: String = ""): String {
        unexpectedFailure.get()?.let { throw it }
        if (!process.isAlive) throw JepsenRemoteFailure(JepsenOutcome.INFO, "Replica " + index + " is down")
        val id = sequence.incrementAndGet().toString()
        val future = CompletableFuture<String>()
        pending[id] = future
        try {
            synchronized(input) {
                input.write(id + "\t" + action + "\t" + JepsenNodeProcess.encode(payload))
                input.newLine()
                input.flush()
            }
            return future.get(20, TimeUnit.SECONDS)
        } catch (failure: ExecutionException) {
            throw checkNotNull(failure.cause)
        } catch (failure: TimeoutException) {
            throw JepsenRemoteFailure(JepsenOutcome.INFO, "Client timed out: " + action)
        } catch (failure: IOException) {
            throw JepsenRemoteFailure(JepsenOutcome.INFO, "Client disconnected: " + failure.message)
        } finally {
            pending.remove(id)
        }
    }

    fun status(): JepsenStatus = request("STATUS").split(",").let {
        JepsenStatus(it[0].toBooleanStrict(), it[1].toBooleanStrict(), it[2].toLong(), it[3].toLong(), it[4].toLong())
    }

    fun awaitWithheldReply() {
        check(applied.poll(10, TimeUnit.SECONDS) != null) { "No committed operation reached the reply-loss barrier" }
    }

    fun crash() {
        process.destroyForcibly()
        check(process.waitFor(15, TimeUnit.SECONDS)) { "Killed replica did not exit" }
        reader.join(5_000)
        unexpectedFailure.get()?.let { throw it }
    }

    override fun close() {
        var interrupted = Thread.interrupted()
        try {
            if (process.isAlive) {
                synchronized(input) {
                    runCatching {
                        input.write("stop\tSTOP\t")
                        input.newLine()
                        input.flush()
                    }
                }
                process.waitFor(20, TimeUnit.SECONDS)
            }
        } catch (failure: InterruptedException) {
            interrupted = true
            throw failure
        } finally {
            try {
                if (process.isAlive) crash()
                reader.join(5_000)
                input.close()
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
        unexpectedFailure.get()?.let { throw it }
    }
}

/** Real gRPC replicas with independent SQLite files, Raft logs, JVMs and restart lifecycles. */
internal class JepsenCluster(
    private val directory: Path,
    val artifacts: Path,
    val history: JepsenHistory,
    private val nodeCount: Int = 3
) : Closeable {
    private val generation = UUID.randomUUID()
    private val ports = List(nodeCount) { ServerSocket(0) }.let { sockets ->
        try { sockets.map { it.localPort } } finally { sockets.forEach(ServerSocket::close) }
    }
    private val incarnations = IntArray(nodeCount)
    val replicas = CopyOnWriteArrayList<JepsenReplica?>(List(nodeCount) { null })
    private var network = ";0;0"

    init {
        Files.createDirectories(artifacts)
        Files.write(artifacts.resolve("cluster.txt"), listOf("generation=" + generation, "ports=" + ports))
        try {
            repeat(nodeCount, ::restart)
            awaitLeader()
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun initialize() {
        val leader = awaitLeader()
        schema(leader, 0, "CREATE TABLE registers(id INTEGER PRIMARY KEY, value INTEGER NOT NULL)")
        schema(leader, 1, "CREATE TABLE bank(id INTEGER PRIMARY KEY, balance INTEGER NOT NULL CHECK(balance>=0))")
        schema(leader, 2, "CREATE TABLE ledger(id INTEGER PRIMARY KEY)")
        replica(leader).request("INITIALIZE")
        converge()
    }

    fun schema(node: Int, version: Long, sql: String, request: UUID = UUID.randomUUID()): Long =
        replica(node).request("SCHEMA", listOf(version, version + 1, request, sql).joinToString("|")).toLong()

    fun replica(index: Int): JepsenReplica = replicas[index]
        ?: throw JepsenRemoteFailure(JepsenOutcome.FAIL, "Replica " + index + " is stopped before invocation")

    fun leader(excluding: Set<Int> = emptySet()): Int? = replicas.indices.firstOrNull {
        it !in excluding && replicas[it]?.status()?.leaderReady == true
    }

    fun awaitLeader(excluding: Set<Int> = emptySet()): Int = await("a ready leader outside " + excluding) {
        leader(excluding)
    }

    fun invoke(client: Int, command: JepsenCommand, target: Int? = null): JepsenOperation =
        history.record(client, command) {
            val node = target ?: leader()
                ?: throw JepsenRemoteFailure(JepsenOutcome.FAIL, "No ready leader before invocation")
            replica(node).request("OP", command.encode()).split(",").filter(String::isNotEmpty).map(String::toInt)
        }

    fun partition(isolated: Set<Int>) {
        val edges = buildList {
            for (from in replicas.indices) for (to in replicas.indices) {
                if (isolated.contains(from) != isolated.contains(to)) add(from to to)
            }
        }
        configureNetwork(edges)
    }

    fun configureNetwork(edges: List<Pair<Int, Int>> = emptyList(), delayMillis: Long = 0, dropEvery: Int = 0) {
        history.fault("network edges=" + edges + " delayMillis=" + delayMillis + " dropEvery=" + dropEvery)
        network = edges.joinToString(",") { "jepsen-" + it.first + ">jepsen-" + it.second } +
            ";" + delayMillis + ";" + dropEvery
        replicas.filterNotNull().forEach { it.request("NETWORK", network) }
    }

    fun crash(index: Int) {
        history.fault("kill replica " + index)
        val replica = replicas[index]
        replicas[index] = null
        replica?.crash()
        replica?.close()
    }

    fun restart(index: Int) {
        check(replicas[index] == null)
        history.fault("start replica " + index)
        val replica = JepsenReplica(
            directory.resolve("node-" + index), index, generation, ports, artifacts, incarnations[index]++
        )
        replicas[index] = replica
        replica.request("NETWORK", network)
    }

    fun converge(): String {
        val leader = awaitLeader()
        replica(leader).request("OP", JepsenCommand(JepsenFunction.READ).encode())
        val index = replica(leader).status().appliedIndex
        return await("all live replicas to converge at index " + index) {
            val active = replicas.filterNotNull()
            val statuses = active.map { it.status() }
            // A recovering Ratis division is STARTING until it has caught up; startup is not a failed state machine.
            if (statuses.any { !it.alive }) return@await null
            if (statuses.any { it.appliedIndex < index }) return@await null
            val dumps = active.map { it.request("DUMP") }
            dumps.first().takeIf { dumps.distinct().size == 1 }
        }
    }

    fun assertHealthy() {
        assertEquals(nodeCount, replicas.count { it != null })
        converge()
        assertTrue(replicas.filterNotNull().all { it.status().alive })
    }

    fun <T : Any> await(description: String, timeout: Duration = Duration.ofSeconds(30), action: () -> T?): T {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            action()?.let { return it }
            Thread.sleep(25)
        }
        error("Timed out waiting for " + description + "; artifacts: " + artifacts)
    }

    override fun close() {
        val failures = ArrayList<Throwable>()
        try {
            replicas.asReversed().forEach { replica ->
                runCatching { replica?.close() }.exceptionOrNull()?.let(failures::add)
            }
        } finally {
            history.save(artifacts)
        }
        failures.firstOrNull()?.let { failure ->
            failures.drop(1).forEach(failure::addSuppressed)
            throw failure
        }
    }
}
