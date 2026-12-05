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

package com.bloomberg.selekt.jdbc.driver

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class EncryptionReleaseContractTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun encryptedDatabaseCanBeCreatedReopenedAndRejectsTheWrongKey() {
        val path = directory.resolve("encrypted.db")
        withConnection(path) { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE saved(value TEXT)")
                it.executeUpdate("INSERT INTO saved VALUES('encrypted 🌍')")
            }
        }
        assertFalse(Files.readAllBytes(path).take(16).toByteArray().contentEquals("SQLite format 3\u0000".toByteArray()))
        withConnection(path) { connection ->
            assertEquals("encrypted 🌍", connection.scalar("SELECT value FROM saved"))
            assertEquals("ok", connection.scalar("PRAGMA integrity_check"))
            connection.createStatement().use {
                it.executeQuery("PRAGMA cipher_integrity_check").use { rows -> assertFalse(rows.next()) }
            }
        }
        withSource(path, "C".repeat(32)) { source ->
            assertFailsWith<SQLException> {
                source.connection.use { it.scalar("SELECT value FROM saved") }
            }
        }
    }

    @Test
    fun existingEncryptedFixtureRemainsReadable() {
        val path = directory.resolve("compatibility.db")
        checkNotNull(javaClass.classLoader.getResourceAsStream("databases/sample.sqlcipher.db")).use {
            Files.copy(it, path)
        }
        withSource(path, "B".repeat(32)) { source ->
            source.connection.use { connection ->
                assertEquals("1", connection.scalar("SELECT count(*) FROM Users"))
                assertEquals("ok", connection.scalar("PRAGMA integrity_check"))
            }
        }
    }

    private fun withConnection(path: Path, action: (Connection) -> Unit) {
        withSource(path) { source -> source.connection.use(action) }
    }

    private fun withSource(
        path: Path,
        key: String = "exactly-32-bytes-of-key-data!!!!",
        action: (SelektDataSource) -> Unit
    ) {
        val source = source(path, key)
        try {
            action(source)
        } finally {
            source.close()
        }
    }

    private fun source(path: Path, key: String = "exactly-32-bytes-of-key-data!!!!") = SelektDataSource().apply {
        databasePath = path.toString()
        setEncryption(EncryptionKeySource.Literal(key.toCharArray()))
    }

    private fun Connection.scalar(sql: String): String = createStatement().use { statement ->
        statement.executeQuery(sql).use { rows ->
            assertTrue(rows.next())
            rows.getString(1)
        }
    }
}
