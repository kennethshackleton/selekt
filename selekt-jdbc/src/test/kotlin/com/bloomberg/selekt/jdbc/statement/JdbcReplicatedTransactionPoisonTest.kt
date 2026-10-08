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

package com.bloomberg.selekt.jdbc.statement

import com.bloomberg.selekt.SQLTransactionReplicator
import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import java.io.File
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

internal class JdbcReplicatedTransactionPoisonTest {
    @TempDir
    lateinit var temporaryDirectory: File

    @ParameterizedTest
    @EnumSource(Interruption::class)
    fun `SQLite automatic rollback poisons a replicated transaction until rollback`(interruption: Interruption) {
        val database = File(temporaryDirectory, "replicated-${interruption.name.lowercase()}.db")
        DriverManager.getConnection("jdbc:sqlite:${database.absolutePath}").use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY, value INTEGER NOT NULL)")
            }
        }
        val replicator = RecordingReplicator()
        val dataSource = SelektDataSource().apply {
            databasePath = database.absolutePath
            maxPoolSize = 1
            transactionReplicator = replicator
        }

        try {
            exerciseConnection(dataSource, replicator, interruption)
        } finally {
            dataSource.close()
        }
        assertTrue(replicator.changesets.isEmpty())
    }

    private fun exerciseConnection(
        dataSource: SelektDataSource,
        replicator: RecordingReplicator,
        interruption: Interruption
    ) = dataSource.connection.use { connection ->
        connection.autoCommit = false
        connection.createStatement().use { statement ->
            statement.executeUpdate("INSERT INTO items(value) VALUES(1)")
            val failure = interrupt(interruption, statement, replicator) {
                statement.executeUpdate(RUNAWAY_INSERT)
            }
            assertTrue(
                generateSequence<Throwable>(failure) { it.cause }.any { it is SQLTimeoutException },
                "Expected interruption in cause chain: ${failure.message}"
            )

            assertFailsWith<SQLException> {
                statement.executeQuery("SELECT count(*) FROM items").use { it.next() }
            }
            assertFailsWith<SQLException> {
                statement.executeUpdate("INSERT INTO items(value) VALUES(42)")
            }
            assertFailsWith<SQLException> { connection.commit() }

            connection.rollback()
            statement.executeQuery("SELECT count(*) FROM items").use { result ->
                assertTrue(result.next())
                assertEquals(0, result.getInt(1))
            }
        }
    }

    private fun interrupt(
        interruption: Interruption,
        statement: java.sql.Statement,
        replicator: RecordingReplicator,
        operation: () -> Unit
    ): SQLException {
        if (interruption == Interruption.TIMEOUT) {
            statement.queryTimeout = 1
            return assertFailsWith<SQLException> { operation() }
        }
        val started = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val interrupter = thread(name = "cluster-transaction-${interruption.name.lowercase()}") {
            started.await(5, TimeUnit.SECONDS)
            Thread.sleep(100)
            while (!finished.get()) {
                when (interruption) {
                    Interruption.CANCEL -> statement.cancel()
                    Interruption.REVOCATION -> checkNotNull(replicator.interrupt).invoke()
                    Interruption.TIMEOUT -> error("Timeouts use the JDBC watchdog.")
                }
                Thread.sleep(25)
            }
        }
        return try {
            started.countDown()
            assertFailsWith<SQLException> { operation() }
        } finally {
            finished.set(true)
            interrupter.join(TimeUnit.SECONDS.toMillis(5))
        }
    }

    private class RecordingReplicator : SQLTransactionReplicator {
        override val requiresStatementAuthorizer = true
        val changesets = mutableListOf<ByteArray>()

        @Volatile
        var interrupt: (() -> Unit)? = null

        override fun beforeTransaction() = Unit

        override fun transactionConnectionAcquired(interrupt: () -> Unit) {
            this.interrupt = interrupt
        }

        override fun replicate(changeset: ByteArray) {
            changesets += changeset.copyOf()
        }

        override fun afterTransaction() {
            interrupt = null
        }
    }

    internal enum class Interruption {
        CANCEL,
        TIMEOUT,
        REVOCATION
    }

    private companion object {
        val RUNAWAY_INSERT = """
            WITH RECURSIVE generated(value) AS (
                SELECT 2
                UNION ALL
                SELECT value + 1 FROM generated WHERE value < 100000000
            )
            INSERT INTO items(value) SELECT value FROM generated
        """.trimIndent()
    }
}
