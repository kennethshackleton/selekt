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

import com.bloomberg.selekt.cluster.ClusterOperationRejectedException
import com.bloomberg.selekt.cluster.SelektClusterConfiguration
import com.bloomberg.selekt.cluster.SelektClusterMember
import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import java.net.InetSocketAddress
import java.nio.file.Paths
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLNonTransientConnectionException
import java.sql.SQLRecoverableException
import java.sql.SQLTimeoutException
import java.sql.SQLTransactionRollbackException
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Separate JVM entry point: stdin controls faults while concurrent JDBC requests execute on independent threads. */
internal object JepsenNodeProcess {
    @JvmStatic
    fun main(arguments: Array<String>) {
        val configuration = configuration(arguments)
        JepsenNetwork().use { network ->
            SelektClusterDataSource(configuration).use { source ->
                source.busyTimeout = 500
                NodeControl(source, network, configuration).use { control ->
                    reply("ready", "OK", "")
                    serve(control)
                }
            }
        }
    }

    private fun serve(control: NodeControl) {
        generateSequence(::readlnOrNull).forEach { if (!control.handle(it)) return }
    }

    private fun configuration(arguments: Array<String>): SelektClusterConfiguration {
        val directory = Paths.get(arguments[0])
        val index = arguments[1].toInt()
        val members = arguments[3].split(",").mapIndexed { ordinal, port ->
            // Keep the advertised numeric address from being reverse-resolved to dual-stack "localhost" by Ratis.
            SelektClusterMember("jepsen-" + ordinal, InetSocketAddress.createUnresolved("127.0.0.1", port.toInt()))
        }
        return SelektClusterConfiguration(
            clusterId = "jepsen-test",
            databaseGenerationId = UUID.fromString(arguments[2]),
            nodeId = members[index].nodeId,
            databasePath = directory.resolve("replica.db"),
            raftDirectory = directory.resolve("raft"),
            bindAddress = InetSocketAddress("127.0.0.1", members[index].address.port),
            members = members,
            allowInsecureTransport = true,
            requestTimeout = Duration.ofMillis(800),
            operationDeadline = Duration.ofSeconds(10),
            transactionLease = Duration.ofSeconds(5),
            snapshotThresholdEntries = 8,
            snapshotRetentionFileCount = 2
        )
    }

    private class NodeControl(
        private val source: SelektClusterDataSource,
        private val network: JepsenNetwork,
        private val configuration: SelektClusterConfiguration
    ) : AutoCloseable {
        private val executor = Executors.newFixedThreadPool(6)
        private val holdReply = AtomicBoolean(false)
        private val releaseReply = Semaphore(0)

        fun handle(line: String): Boolean {
            val fields = line.split("\t", limit = 3)
            val id = fields[0]
            val action = fields[1]
            val payload = decode(fields.getOrElse(2) { "" })
            if (action == "STOP") return false
            if (action == "OP") {
                executor.submit { respond(id) { operation(id, payload) } }
            } else {
                respond(id) { control(action, payload) }
            }
            return true
        }

        private fun operation(id: String, payload: String): String {
            val result = execute(source, JepsenCommand.decode(payload)).joinToString(",")
            if (holdReply.compareAndSet(true, false)) {
                reply("applied", "OK", id)
                check(releaseReply.tryAcquire(30, TimeUnit.SECONDS)) { "Withheld reply was not released" }
            }
            return result
        }

        private fun control(action: String, payload: String): String = when (action) {
            "STATUS" -> source.status().let {
                listOf(it.leaderReady, it.alive, it.appliedIndex, it.term, network.dropped.get()).joinToString(",")
            }
            "NETWORK" -> { network.configure(payload); "" }
            "HOLD_REPLY" -> { holdReply.set(true); "" }
            "INITIALIZE" -> { initializeTables(); "" }
            "SNAPSHOT" -> source.takeSnapshot().toString()
            "SCHEMA" -> {
                val schema = payload.split("|", limit = 4)
                source.submitSchemaCommand(
                    schema[0].toLong(), schema[1].toLong(), schema[3], UUID.fromString(schema[2])
                ).appliedIndex.toString()
            }
            "DUMP" -> localDump(configuration.databasePath.toString())
            else -> error("Unknown Jepsen control: " + action)
        }

        private fun initializeTables() {
            source.connection.use { connection ->
                connection.autoCommit = false
                update(connection, "INSERT INTO registers VALUES(1, 0)")
                update(connection, "INSERT INTO bank VALUES(0, 100)")
                update(connection, "INSERT INTO bank VALUES(1, 100)")
                connection.commit()
            }
        }

        override fun close() {
            releaseReply.release()
            executor.shutdown()
            check(executor.awaitTermination(15, TimeUnit.SECONDS)) { "JDBC workers did not terminate" }
        }
    }

    private fun respond(id: String, action: () -> String) {
        try {
            reply(id, "OK", action())
        } catch (failure: Exception) {
            val outcome = when {
                failure is SQLTransactionRollbackException || failure is ClusterOperationRejectedException -> "FAIL"
                failure is SQLNonTransientConnectionException || failure is SQLRecoverableException ||
                    failure is SQLTimeoutException -> "INFO"
                failure is SQLException && failure.errorCode in listOf(5, 6, 9) -> "INFO"
                else -> "ERROR"
            }
            reply(id, outcome, failure.stackTraceToString())
        }
    }

    @Synchronized
    private fun reply(id: String, outcome: String, payload: String) {
        println("JEPSEN\t" + id + "\t" + outcome + "\t" + encode(payload))
        System.out.flush()
    }

    internal fun encode(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    internal fun decode(text: String): String = String(Base64.getDecoder().decode(text), Charsets.UTF_8)

    private fun execute(source: SelektClusterDataSource, command: JepsenCommand): List<Int> = when (command.function) {
        JepsenFunction.READ -> source.readLinearizably { query(it, "SELECT value FROM registers WHERE id=1") }
        JepsenFunction.BALANCES -> source.readLinearizably { query(it, "SELECT balance FROM bank ORDER BY id") }
        JepsenFunction.CONTENTS -> source.readLinearizably { query(it, "SELECT id FROM ledger ORDER BY id") }
        JepsenFunction.WRITE -> source.connection.use {
            update(it, "UPDATE registers SET value=? WHERE id=1", command.value)
            emptyList()
        }
        JepsenFunction.CAS -> source.connection.use {
            listOf(update(it, "UPDATE registers SET value=? WHERE id=1 AND value=?", command.value, command.expected))
        }
        JepsenFunction.APPEND -> source.connection.use {
            listOf(update(it, "INSERT INTO ledger VALUES(?)", command.id))
        }
        JepsenFunction.TRANSFER -> transfer(source, command)
        JepsenFunction.ROLLBACK -> source.connection.use {
            it.autoCommit = false
            update(it, "UPDATE registers SET value=? WHERE id=1", -command.id)
            update(it, "UPDATE bank SET balance=balance+1 WHERE id=0")
            update(it, "INSERT INTO ledger VALUES(?)", command.id)
            it.rollback()
            emptyList()
        }
    }

    private fun transfer(source: SelektClusterDataSource, command: JepsenCommand): List<Int> =
        source.connection.use { connection ->
            connection.autoCommit = false
            // Acquire the speculative writer before reading; the transaction's reads are confirmed at commit.
            update(connection, "UPDATE bank SET balance=balance WHERE id=?", command.expected)
            val balance = query(connection, "SELECT balance FROM bank WHERE id=" + command.expected).single()
            if (balance < command.value) {
                connection.rollback()
                listOf(0)
            } else {
                update(connection, "UPDATE bank SET balance=balance-? WHERE id=?", command.value, command.expected)
                update(connection, "UPDATE bank SET balance=balance+? WHERE id=?", command.value, 1 - command.expected)
                update(connection, "INSERT INTO ledger VALUES(?)", command.id)
                connection.commit()
                listOf(1)
            }
        }

    private fun update(connection: Connection, sql: String, vararg values: Int): Int =
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setInt(index + 1, value) }
            statement.executeUpdate()
        }

    private fun query(connection: Connection, sql: String): List<Int> =
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                buildList { while (rows.next()) add(rows.getInt(1)) }
            }
        }

    private fun localDump(path: String): String {
        val source = SelektDataSource()
        source.databasePath = path
        try {
            return source.connection.use { connection ->
                connection.isReadOnly = true
                listOf(
                    query(connection, "SELECT value FROM registers WHERE id=1"),
                    query(connection, "SELECT balance FROM bank ORDER BY id"),
                    query(connection, "SELECT id FROM ledger ORDER BY id")
                ).joinToString(";") { it.joinToString(",") }
            }
        } finally {
            source.close()
        }
    }
}
