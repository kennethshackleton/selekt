/*
 * Copyright 2024 Bloomberg Finance L.P.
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

package com.bloomberg.selekt

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class ExternalSQLiteTest {
    private companion object {
        val sqlite = externalSQLiteSingleton()

        const val SQL_OPEN_READONLY = 1
        const val SQL_OPEN_READWRITE = SQL_OPEN_READONLY shl 1
        const val SQL_OPEN_CREATE = SQL_OPEN_READWRITE shl 1
        const val SQL_OPEN_READWRITE_OR_CREATE = SQL_OPEN_READWRITE or SQL_OPEN_CREATE
        const val SQL_OPEN_FULL_MUTEX = 0x00010000
        const val SQL_ABORT = 4
        const val SQL_CONSTRAINT = 19
        const val SQL_ROW = 100
        const val SQL_INTEGER = 1
        const val SQL_TEXT = 3
        const val SQL_BLOB = 4
        const val SQL_NULL = 5
        const val KEY_SIZE = 32
        const val BLOB_SLAB_THRESHOLD = 2_048
        val DIRECT_ASCII_BIND_BOUNDARIES = intArrayOf(64, 256)
    }

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `externalSQLiteSingleton creates instance`() {
        assertNotNull(sqlite)
    }

    @Test
    fun `externalSQLiteSingleton creates singleton`() {
        assertSame(sqlite, externalSQLiteSingleton())
    }

    @Test
    fun `libVersion returns non-empty string`() {
        val version = sqlite.libVersion()
        assertNotNull(version)
        assertTrue(version.isNotEmpty())
    }

    @Test
    fun `libVersionNumber returns positive integer`() {
        assertTrue(sqlite.libVersionNumber() > 0)
    }

    @Test
    fun `threadsafe returns non-zero value`() {
        assertTrue(sqlite.threadsafe() > 0)
    }

    @Test
    fun `can open and close database`() {
        val dbPath = File(tempDir, "test.db").absolutePath
        val dbHolder = LongArray(1)
        val openResult = sqlite.openV2(dbPath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        assertEquals(SQL_OK, openResult)
        assertTrue(dbHolder[0] > 0L)
        assertEquals(SQL_OK, sqlite.closeV2(dbHolder[0]))
    }

    @Test
    fun `native path rejects embedded NUL without opening its prefix`() {
        val truncatedFile = File(tempDir, "truncated.db")
        val dbHolder = LongArray(1)

        assertNativeCStringRejected {
            sqlite.openV2("${truncatedFile.absolutePath}\u0000ignored.db", SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        }
        assertEquals(0L, dbHolder.single())
        assertFalse(truncatedFile.exists())
    }

    @Test
    fun `native SQL and parameter names reject embedded NUL`() {
        val dbHolder = LongArray(1)
        assertEquals(SQL_OK, sqlite.openV2(":memory:", SQL_OPEN_READWRITE_OR_CREATE, dbHolder))
        try {
            // Keep this above the JNI SIMD scan threshold so the bounded path is covered.
            val rejectedSql = "SELECT ${"1".repeat(64)}\u0000; SELECT 2"
            assertNativeCStringRejected { sqlite.exec(dbHolder.single(), rejectedSql) }

            val rejectedStatementHolder = LongArray(1)
            assertNativeCStringRejected {
                sqlite.prepareV2(
                    dbHolder.single(),
                    rejectedSql,
                    rejectedSql.length,
                    rejectedStatementHolder
                )
            }
            assertEquals(0L, rejectedStatementHolder.single())

            val statementHolder = LongArray(1)
            val sql = "SELECT :value"
            assertEquals(SQL_OK, sqlite.prepareV2(dbHolder.single(), sql, sql.length, statementHolder))
            try {
                assertNativeCStringRejected {
                    sqlite.bindParameterIndex(statementHolder.single(), ":value\u0000ignored")
                }
            } finally {
                sqlite.finalize(statementHolder.single())
            }
        } finally {
            sqlite.closeV2(dbHolder.single())
        }
    }

    @Test
    fun `native schema table and column names reject embedded NUL`() {
        val dbHolder = LongArray(1)
        assertEquals(SQL_OK, sqlite.openV2(":memory:", SQL_OPEN_READWRITE_OR_CREATE, dbHolder))
        try {
            listOf(
                Triple("main\u0000ignored", "items", "value"),
                Triple("main", "items\u0000ignored", "value"),
                Triple("main", "items", "value\u0000ignored")
            ).forEach { (schema, table, column) ->
                val blobHolder = LongArray(1)
                assertNativeCStringRejected {
                    sqlite.blobOpen(dbHolder.single(), schema, table, column, 1L, 0, blobHolder)
                }
                assertEquals(0L, blobHolder.single())
            }
        } finally {
            sqlite.closeV2(dbHolder.single())
        }
    }

    @Test
    fun `can prepare and finalize statement`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT 1"
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
            assertTrue(statementHolder[0] > 0L)
            assertEquals(SQL_OK, sqlite.finalize(statementHolder[0]))
        } finally {
            sqlite.closeV2(db)
        }
    }

    private fun assertNativeCStringRejected(block: () -> Unit) {
        val failure = assertFailsWith<IllegalArgumentException>(block = block)
        assertEquals("Native C strings must not contain NUL.", failure.message)
    }

    @Test
    fun `can execute simple query`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT 42"
            sqlite.prepareV2(db, sql, sql.length, statementHolder)
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(42, sqlite.columnInt(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `session captures inserts updates and deletes as a valid changeset`() {
        val changeset = captureChangeset(
            "session-capture.db",
            "CREATE TABLE t(id INTEGER PRIMARY KEY, value TEXT NOT NULL)",
            "INSERT INTO t VALUES(1, 'a'); INSERT INTO t VALUES(2, 'b'); UPDATE t SET value='c' WHERE id=1;" +
                "DELETE FROM t WHERE id=2"
        )

        assertTrue(changeset.isNotEmpty())
        assertEquals(SQL_OK, sqlite.changesetValidate(changeset))
        assertContentEquals(ByteArray(0), captureChangeset("session-empty.db", "CREATE TABLE t(id INTEGER PRIMARY KEY)", "SELECT 1"))
    }

    @Test
    fun `rowid capture records tables without declared primary keys`() {
        val schema = "CREATE TABLE notes(value TEXT NOT NULL)"
        val mutation = "INSERT INTO notes VALUES('one'); UPDATE notes SET value='two' WHERE rowid=1"

        assertContentEquals(ByteArray(0), captureChangeset("rowid-off.db", schema, mutation))
        val changeset = captureChangeset("rowid-on.db", schema, mutation, rowId = true)
        assertTrue(changeset.isNotEmpty())
        assertEquals(SQL_OK, sqlite.changesetValidate(changeset))
    }

    @Test
    fun `session changeset can be applied and rejects conflicts`() {
        val sourceHolder = LongArray(1)
        val replicaHolder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(File(tempDir, "source.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, sourceHolder)
        )
        assertEquals(
            SQL_OK,
            sqlite.openV2(File(tempDir, "replica.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, replicaHolder)
        )
        val source = sourceHolder[0]
        val replica = replicaHolder[0]
        var session = 0L
        try {
            val schema = "CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)"
            assertEquals(SQL_OK, sqlite.exec(source, schema))
            assertEquals(SQL_OK, sqlite.exec(replica, schema))

            val sessionHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.sessionCreate(source, "main", sessionHolder))
            session = sessionHolder[0]
            assertTrue(session != 0L)
            assertEquals(SQL_OK, sqlite.sessionAttach(session, "cache_entries"))

            assertEquals(SQL_OK, sqlite.exec(source, "BEGIN IMMEDIATE"))
            assertEquals(SQL_OK, sqlite.exec(source, "INSERT INTO cache_entries VALUES(7, 'replicated')"))
            assertEquals(SQL_OK, sqlite.exec(source, "COMMIT"))

            val changesetHolder = arrayOfNulls<ByteArray>(1)
            assertEquals(SQL_OK, sqlite.sessionChangeset(session, changesetHolder))
            val changeset = assertNotNull(changesetHolder[0])
            assertTrue(changeset.isNotEmpty())
            assertEquals(SQL_OK, sqlite.changesetApplyStrict(replica, changeset))

            val statementHolder = LongArray(1)
            val query = "SELECT value FROM cache_entries WHERE id=7"
            assertEquals(SQL_OK, sqlite.prepareV2(replica, query, query.length, statementHolder))
            try {
                assertEquals(SQL_ROW, sqlite.step(statementHolder[0]))
                assertEquals("replicated", sqlite.columnText(statementHolder[0], 0))
            } finally {
                assertEquals(SQL_OK, sqlite.finalize(statementHolder[0]))
            }

            assertEquals(SQL_ABORT, sqlite.changesetApplyStrict(replica, changeset))
        } finally {
            if (session != 0L) {
                sqlite.sessionDelete(session)
            }
            assertEquals(SQL_OK, sqlite.closeV2(replica))
            assertEquals(SQL_OK, sqlite.closeV2(source))
        }
    }

    @Test
    fun `online restore remains visible through an existing connection`() {
        val destinationPath = File(tempDir, "restore-destination.db").absolutePath
        val sourcePath = File(tempDir, "restore-source.db").absolutePath
        val destinationHolder = LongArray(1)
        val observerHolder = LongArray(1)
        val sourceHolder = LongArray(1)
        assertEquals(SQL_OK, sqlite.openV2(destinationPath, SQL_OPEN_READWRITE_OR_CREATE, destinationHolder))
        assertEquals(SQL_OK, sqlite.openV2(destinationPath, SQL_OPEN_READWRITE_OR_CREATE, observerHolder))
        assertEquals(SQL_OK, sqlite.openV2(sourcePath, SQL_OPEN_READWRITE_OR_CREATE, sourceHolder))
        val destination = destinationHolder[0]
        val observer = observerHolder[0]
        val source = sourceHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.exec(destination, "PRAGMA journal_mode=WAL"))
            assertEquals(SQL_OK, sqlite.exec(destination, "CREATE TABLE state(value TEXT NOT NULL)"))
            assertEquals(SQL_OK, sqlite.exec(destination, "INSERT INTO state VALUES('old')"))
            assertEquals(SQL_OK, sqlite.exec(source, "CREATE TABLE state(value TEXT NOT NULL)"))
            assertEquals(SQL_OK, sqlite.exec(source, "INSERT INTO state VALUES('restored')"))
            assertEquals("old", scalarText(observer, "SELECT value FROM state"))

            assertEquals(SQL_OK, sqlite.restoreDatabaseFrom(destination, sourcePath))

            assertEquals("restored", scalarText(observer, "SELECT value FROM state"))
            assertEquals("wal", scalarText(destination, "PRAGMA journal_mode"))
        } finally {
            assertEquals(SQL_OK, sqlite.closeV2(source))
            assertEquals(SQL_OK, sqlite.closeV2(observer))
            assertEquals(SQL_OK, sqlite.closeV2(destination))
        }
    }

    @Test
    fun `strict changeset apply rejects reserved and unknown tables before applying any row`() {
        val reservedChangeset = captureChangeset(
            "reserved-source.db",
            "CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL);" +
                "CREATE TABLE _SeLeKt_ClUsTeR_Requests(id INTEGER PRIMARY KEY, value TEXT NOT NULL)",
            "INSERT INTO cache_entries VALUES(1, 'application');" +
                "INSERT INTO _SeLeKt_ClUsTeR_Requests VALUES(1, 'forged')"
        )
        val unknownChangeset = captureChangeset(
            "unknown-source.db",
            "CREATE TABLE unknown_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)",
            "INSERT INTO unknown_entries VALUES(1, 'unknown')"
        )
        val replicaHolder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(File(tempDir, "protected-replica.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, replicaHolder)
        )
        val replica = replicaHolder[0]
        try {
            assertEquals(
                SQL_OK,
                sqlite.exec(
                    replica,
                    "CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL);" +
                        "CREATE TABLE _selekt_cluster_requests(id INTEGER PRIMARY KEY, value TEXT NOT NULL)"
                )
            )

            assertEquals(SQL_AUTH, sqlite.changesetApplyStrict(replica, reservedChangeset))
            assertEquals("0:0", scalarText(replica, "SELECT count(*) || ':' || " +
                "(SELECT count(*) FROM _selekt_cluster_requests) FROM cache_entries"))
            assertEquals(SQL_AUTH, sqlite.changesetApplyStrict(replica, unknownChangeset))
        } finally {
            assertEquals(SQL_OK, sqlite.closeV2(replica))
        }
    }

    @Test
    fun `strict changeset apply rejects incompatible column and primary key layouts before applying any row`() {
        val changeset = captureChangeset(
            "incompatible-source.db",
            "CREATE TABLE compatible(id INTEGER PRIMARY KEY, value TEXT NOT NULL);" +
                "CREATE TABLE drifted(id INTEGER PRIMARY KEY, value TEXT NOT NULL)",
            "INSERT INTO compatible VALUES(1, 'valid');" +
                "INSERT INTO drifted VALUES(1, 'must-not-apply')"
        )
        listOf(
            "CREATE TABLE drifted(id INTEGER PRIMARY KEY)",
            "CREATE TABLE drifted(id INTEGER NOT NULL, value TEXT PRIMARY KEY NOT NULL)"
        ).forEachIndexed { index, driftedSchema ->
            val replicaHolder = LongArray(1)
            assertEquals(
                SQL_OK,
                sqlite.openV2(
                    File(tempDir, "incompatible-replica-$index.db").absolutePath,
                    SQL_OPEN_READWRITE_OR_CREATE,
                    replicaHolder
                )
            )
            val replica = replicaHolder[0]
            try {
                assertEquals(
                    SQL_OK,
                    sqlite.exec(
                        replica,
                        "CREATE TABLE compatible(id INTEGER PRIMARY KEY, value TEXT NOT NULL);$driftedSchema"
                    )
                )

                assertEquals(SQL_SCHEMA, sqlite.changesetApplyStrict(replica, changeset))
                assertEquals("0", scalarText(replica, "SELECT count(*) FROM compatible"))
            } finally {
                assertEquals(SQL_OK, sqlite.closeV2(replica))
            }
        }
    }

    @Test
    fun `strict changeset apply accepts compatible trailing target columns`() {
        val changeset = captureChangeset(
            "compatible-source.db",
            "CREATE TABLE entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)",
            "INSERT INTO entries VALUES(1, 'applied')"
        )
        val replicaHolder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(
                File(tempDir, "compatible-replica.db").absolutePath,
                SQL_OPEN_READWRITE_OR_CREATE,
                replicaHolder
            )
        )
        val replica = replicaHolder[0]
        try {
            assertEquals(
                SQL_OK,
                sqlite.exec(
                    replica,
                    "CREATE TABLE entries(" +
                        "id INTEGER PRIMARY KEY, value TEXT NOT NULL, added TEXT NOT NULL DEFAULT 'default')"
                )
            )

            assertEquals(SQL_OK, sqlite.changesetApplyStrict(replica, changeset))
            assertEquals("applied:default", scalarText(replica, "SELECT value || ':' || added FROM entries"))
        } finally {
            assertEquals(SQL_OK, sqlite.closeV2(replica))
        }
    }

    @Test
    fun `rowid session changeset replicates tables without declared primary keys`() {
        val sourceHolder = LongArray(1)
        val replicaHolder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(File(tempDir, "rowid-source.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, sourceHolder)
        )
        assertEquals(
            SQL_OK,
            sqlite.openV2(File(tempDir, "rowid-replica.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, replicaHolder)
        )
        val source = sourceHolder[0]
        val replica = replicaHolder[0]
        var session = 0L
        try {
            val schema = "CREATE TABLE cache_entries(value TEXT NOT NULL)"
            assertEquals(SQL_OK, sqlite.exec(source, schema))
            assertEquals(SQL_OK, sqlite.exec(replica, schema))
            assertEquals(SQL_OK, sqlite.exec(source, "INSERT INTO cache_entries VALUES('one'), ('two')"))
            assertEquals(SQL_OK, sqlite.exec(replica, "INSERT INTO cache_entries VALUES('one'), ('two')"))

            val sessionHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.sessionCreate(source, "main", sessionHolder))
            session = sessionHolder[0]
            assertEquals(SQL_OK, sqlite.sessionEnableRowId(session))
            assertEquals(SQL_OK, sqlite.sessionAttach(session, "cache_entries"))
            assertEquals(SQL_OK, sqlite.exec(source, "UPDATE cache_entries SET value='updated' WHERE rowid=1"))
            assertEquals(SQL_OK, sqlite.exec(source, "DELETE FROM cache_entries WHERE rowid=2"))
            assertEquals(SQL_OK, sqlite.exec(source, "INSERT INTO cache_entries VALUES('three')"))

            val changesetHolder = arrayOfNulls<ByteArray>(1)
            assertEquals(SQL_OK, sqlite.sessionChangeset(session, changesetHolder))
            val changeset = assertNotNull(changesetHolder[0])
            assertTrue(changeset.isNotEmpty())
            assertEquals(SQL_OK, sqlite.changesetApplyStrict(replica, changeset))
            assertEquals("1:updated,2:three", scalarText(replica, "SELECT group_concat(rowid || ':' || value) FROM cache_entries"))
        } finally {
            if (session != 0L) {
                sqlite.sessionDelete(session)
            }
            assertEquals(SQL_OK, sqlite.closeV2(replica))
            assertEquals(SQL_OK, sqlite.closeV2(source))
        }
    }

    @Test
    fun `cluster replication schema validation rejects nullable explicit primary keys`() {
        val dbHolder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(File(tempDir, "schema-validation.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        )
        val db = dbHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE no_pk(value TEXT)"))
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE integer_pk(id INTEGER PRIMARY KEY, value TEXT)"))
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE text_pk(id TEXT PRIMARY KEY NOT NULL, value TEXT)"))
            assertEquals(
                SQL_OK,
                sqlite.exec(db, "CREATE TABLE composite_pk(a TEXT, b TEXT, PRIMARY KEY(a, b)) WITHOUT ROWID")
            )
            assertEquals(SQL_OK, sqlite.validateClusterReplicationSchema(db))

            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE nullable_pk(id TEXT PRIMARY KEY, value TEXT)"))
            assertEquals(SQL_CONSTRAINT, sqlite.validateClusterReplicationSchema(db))
        } finally {
            assertEquals(SQL_OK, sqlite.closeV2(db))
        }
    }

    @Test
    fun `cluster replication schema validation rejects descending integer primary key`() {
        val dbHolder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(File(tempDir, "descending-pk.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        )
        val db = dbHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE unsafe(id INTEGER PRIMARY KEY DESC, value TEXT)"))
            assertEquals(SQL_CONSTRAINT, sqlite.validateClusterReplicationSchema(db))
        } finally {
            assertEquals(SQL_OK, sqlite.closeV2(db))
        }
    }

    @Test
    fun `cluster replication schema validation rejects application virtual tables`() {
        val dbHolder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(File(tempDir, "virtual-table.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        )
        val db = dbHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE VIRTUAL TABLE unsafe USING fts5(value)"))
            assertEquals(SQL_CONSTRAINT, sqlite.validateClusterReplicationSchema(db))
        } finally {
            assertEquals(SQL_OK, sqlite.closeV2(db))
        }
    }

    @Test
    fun `cluster replication schema validation rejects triggers and temporary objects`() {
        val dbHolder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(File(tempDir, "forbidden-schema.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        )
        val db = dbHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE entries(id INTEGER PRIMARY KEY)"))
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TRIGGER unsafe AFTER INSERT ON entries BEGIN SELECT 1; END"))
            assertEquals(SQL_CONSTRAINT, sqlite.validateClusterReplicationSchema(db))
            assertEquals(SQL_OK, sqlite.exec(db, "DROP TRIGGER unsafe"))
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TEMP TABLE transient(id INTEGER PRIMARY KEY)"))
            assertEquals(SQL_CONSTRAINT, sqlite.validateClusterReplicationSchema(db))
        } finally {
            assertEquals(SQL_OK, sqlite.closeV2(db))
        }
    }

    private fun scalarText(db: Long, sql: String): String? {
        val statementHolder = LongArray(1)
        assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
        try {
            assertEquals(SQL_ROW, sqlite.step(statementHolder[0]))
            return sqlite.columnText(statementHolder[0], 0)
        } finally {
            assertEquals(SQL_OK, sqlite.finalize(statementHolder[0]))
        }
    }

    @Test
    fun `cluster schema execution permits only single application DDL statements`() {
        val holder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(File(tempDir, "schema-policy.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, holder)
        )
        val db = holder[0]
        try {
            assertEquals(
                SQL_OK,
                sqlite.exec(
                    db,
                    "CREATE TABLE _selekt_cluster_requests(request_id BLOB PRIMARY KEY);" +
                        "CREATE TABLE counted(id INTEGER PRIMARY KEY AUTOINCREMENT, v TEXT);" +
                        "INSERT INTO counted(v) VALUES('x')"
                )
            )
            listOf(
                "CREATE TABLE t(id INTEGER PRIMARY KEY, a TEXT NOT NULL DEFAULT ';', b INT)",
                "CREATE INDEX t_a ON t(a)",
                "CREATE INDEX t_lower ON t(lower(a)) WHERE b > 0",
                "CREATE VIEW t_view AS SELECT a FROM t",
                "ALTER TABLE t ADD COLUMN c INT",
                "ALTER TABLE t RENAME COLUMN b TO bb",
                "ALTER TABLE t DROP COLUMN c",
                "ALTER TABLE t RENAME TO renamed",
                "REINDEX t_a",
                "  -- leading comment\n DROP INDEX t_a;  ",
                "DROP VIEW t_view",
                "DROP TABLE counted"
            ).forEach { sql -> assertEquals(SQL_OK, sqlite.clusterSchemaExec(db, sql), sql) }
            assertRejectedClusterSchemaCommands(db)

            assertEquals(
                "renamed",
                scalarText(db, "SELECT group_concat(name) FROM sqlite_schema WHERE type IN ('table', 'view') " +
                    "AND name NOT LIKE 'sqlite%' AND name NOT LIKE '\\_selekt%' ESCAPE '\\'")
            )
            assertEquals("0", scalarText(db, "SELECT count(*) FROM sqlite_schema WHERE name IN ('leak', 'schema_leak')"))
            // The authorizer is removed afterwards, so ordinary access on the connection is unaffected.
            assertEquals(SQL_OK, sqlite.exec(db, "PRAGMA foreign_keys=ON"))
        } finally {
            assertEquals(SQL_OK, sqlite.closeV2(db))
        }
    }

    private fun assertRejectedClusterSchemaCommands(db: Long) {
        listOf(
            "CREATE TRIGGER audit AFTER INSERT ON renamed BEGIN SELECT 1; END",
            "CREATE TEMP TABLE scratch(x)",
            "CREATE TABLE copied AS SELECT a FROM renamed",
            "CREATE VIRTUAL TABLE docs USING fts5(body)",
            "DROP TABLE _selekt_cluster_requests",
            "DROP TABLE _SELEKT_CLUSTER_REQUESTS",
            "ALTER TABLE _Selekt_Cluster_Requests ADD COLUMN extra INT",
            "CREATE INDEX reserved_index ON _selekt_cluster_requests(request_id)",
            "CREATE TABLE _selekt_cluster_shadow(id INTEGER PRIMARY KEY)",
            "CREATE VIEW leak AS SELECT * FROM _selekt_cluster_requests",
            "CREATE VIEW schema_leak AS SELECT sql FROM sqlite_schema",
            "ANALYZE",
            "PRAGMA foreign_keys=OFF",
            "ATTACH ':memory:' AS other",
            "BEGIN",
            "DELETE FROM renamed",
            "SELECT 1"
        ).forEach { sql -> assertEquals(SQL_AUTH, sqlite.clusterSchemaExec(db, sql) and 0xff, sql) }
        listOf(
            "",
            "-- only a comment",
            "CREATE TABLE one(id INTEGER PRIMARY KEY); CREATE TABLE two(id INTEGER PRIMARY KEY)",
            "CREATE TABLE three(id INTEGER PRIMARY KEY); DROP TABLE renamed"
        ).forEach { sql -> assertEquals(SQL_MISUSE, sqlite.clusterSchemaExec(db, sql), sql) }
    }

    @Test
    fun `changeset validation parses every record without a database`() {
        val wide = captureChangeset(
            "validate-wide.db",
            "CREATE TABLE t(id INTEGER PRIMARY KEY, value TEXT NOT NULL)",
            "INSERT INTO t VALUES(1, 'a'); UPDATE t SET value='b' WHERE id=1; INSERT INTO t VALUES(2, 'c');" +
                "DELETE FROM t WHERE id=2"
        )
        val narrow = captureChangeset(
            "validate-narrow.db",
            "CREATE TABLE t(id INTEGER PRIMARY KEY)",
            "INSERT INTO t VALUES(1)"
        )

        assertEquals(SQL_OK, sqlite.changesetValidate(wide))
        assertEquals(SQL_OK, sqlite.changesetValidate(narrow))
        assertEquals(SQL_OK, sqlite.changesetValidate(ByteArray(0)))
        assertEquals(SQL_CORRUPT, sqlite.changesetValidate(byteArrayOf(0x54, 0x7f, 0x01, 0x02)))
        assertEquals(SQL_CORRUPT, sqlite.changesetValidate(byteArrayOf(0x58)))
        assertEquals(SQL_CORRUPT, sqlite.changesetValidate(wide.copyOf(wide.size - 1)))
        assertEquals(SQL_CORRUPT, sqlite.changesetValidate(wide + narrow))
    }

    private fun captureChangeset(fileName: String, schema: String, mutation: String, rowId: Boolean = false): ByteArray {
        val holder = LongArray(1)
        assertEquals(SQL_OK, sqlite.openV2(File(tempDir, fileName).absolutePath, SQL_OPEN_READWRITE_OR_CREATE, holder))
        val db = holder[0]
        var session = 0L
        try {
            assertEquals(SQL_OK, sqlite.exec(db, schema))
            val sessionHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.sessionCreate(db, "main", sessionHolder))
            session = sessionHolder[0]
            if (rowId) {
                assertEquals(SQL_OK, sqlite.sessionEnableRowId(session))
            }
            assertEquals(SQL_OK, sqlite.sessionAttach(session, null))
            assertEquals(SQL_OK, sqlite.exec(db, mutation))
            val changesetHolder = arrayOfNulls<ByteArray>(1)
            assertEquals(SQL_OK, sqlite.sessionChangeset(session, changesetHolder))
            return assertNotNull(changesetHolder[0])
        } finally {
            if (session != 0L) {
                sqlite.sessionDelete(session)
            }
            assertEquals(SQL_OK, sqlite.closeV2(db))
        }
    }

    @Test
    fun `dbstat virtual table is available`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE dbstat_probe (payload TEXT)"))
            assertEquals(SQL_OK, sqlite.exec(db, "INSERT INTO dbstat_probe VALUES ('payload')"))

            val statementHolder = LongArray(1)
            val sql = "SELECT count(*) FROM dbstat WHERE name = 'dbstat_probe' AND pagetype = 'leaf'"
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertTrue(sqlite.columnInt(statement, 0) > 0)
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `update and delete support order by and limit`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE values_to_limit (id INTEGER, marker INTEGER)"))
            assertEquals(
                SQL_OK,
                sqlite.exec(db, "INSERT INTO values_to_limit VALUES (1, 0), (2, 0), (3, 0), (4, 0), (5, 0)")
            )
            assertEquals(
                SQL_OK,
                sqlite.exec(db, "UPDATE values_to_limit SET marker = 1 ORDER BY id DESC LIMIT 2")
            )
            assertEquals(
                SQL_OK,
                sqlite.exec(db, "DELETE FROM values_to_limit ORDER BY id LIMIT 1 OFFSET 1")
            )

            val statementHolder = LongArray(1)
            val sql = "SELECT group_concat(id || ':' || marker, ',') " +
                "FROM (SELECT id, marker FROM values_to_limit ORDER BY id)"
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals("1:0,3:0,4:1,5:1", sqlite.columnText(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `percentile aggregates are available`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT percentile(value, 50), median(value) " +
                "FROM (SELECT 1 AS value UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4)"
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(2.5, sqlite.columnDouble(statement, 0))
                assertEquals(2.5, sqlite.columnDouble(statement, 1))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `progress handler can be replaced and cleared`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        val firstCalls = AtomicInteger()
        val secondCalls = AtomicInteger()
        val thirdCalls = AtomicInteger()
        val sql = """
            WITH RECURSIVE counter(value) AS (
                VALUES(0)
                UNION ALL
                SELECT value + 1 FROM counter WHERE value < 100
            )
            SELECT sum(value) FROM counter
        """.trimIndent()
        try {
            sqlite.progressHandler(db, 1) {
                firstCalls.incrementAndGet()
                0
            }
            assertEquals(SQL_OK, sqlite.exec(db, sql))
            assertTrue(firstCalls.get() > 0)
            val firstCallsAfterReplacement = firstCalls.get()
            sqlite.progressHandler(db, 1) {
                secondCalls.incrementAndGet()
                0
            }
            assertEquals(SQL_OK, sqlite.exec(db, sql))
            assertEquals(firstCallsAfterReplacement, firstCalls.get())
            assertTrue(secondCalls.get() > 0)
            val secondCallsAfterClearing = secondCalls.get()
            sqlite.progressHandler(db, 0, null)
            assertEquals(SQL_OK, sqlite.exec(db, sql))
            assertEquals(secondCallsAfterClearing, secondCalls.get())
            sqlite.progressHandler(db, 1) {
                thirdCalls.incrementAndGet()
                0
            }
            assertEquals(SQL_OK, sqlite.exec(db, sql))
            assertTrue(thirdCalls.get() > 0)
        } finally {
            sqlite.progressHandler(db, 0, null)
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `clearing progress handler releases its object graph`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val retained = registerProgressHandlerWithRetainedObject(db)
            sqlite.progressHandler(db, 0, null)
            repeat(50) {
                if (retained.get() == null) {
                    return
                }
                System.gc()
                Thread.sleep(10)
            }
            assertNull(retained.get(), "Cleared progress handler still retains its object graph")
        } finally {
            sqlite.progressHandler(db, 0, null)
            sqlite.closeV2(db)
        }
    }

    private fun registerProgressHandlerWithRetainedObject(db: Long): WeakReference<ByteArray> {
        val retained = ByteArray(1)
        sqlite.progressHandler(db, 1) {
            retained[0].toInt()
        }
        return WeakReference(retained)
    }

    @Test
    fun `native cursor window preserves an empty blob on every backend`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT x''"
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
            val statement = statementHolder[0]
            try {
                val nativeSQLite = assertIs<INativeCursorWindowSQLite>(sqlite)
                val buffer = assertNotNull(nativeSQLite.fillCursorWindow(statement, 0, 1, true))
                    .order(ByteOrder.nativeOrder())
                try {
                    assertEquals(1, buffer.getInt(0))
                    assertEquals(1, buffer.getInt(Int.SIZE_BYTES))
                    val rowOffset = buffer.getInt(buffer.capacity() - Int.SIZE_BYTES)
                    assertEquals(SQL_BLOB, buffer[rowOffset].toInt())
                    assertEquals(0, buffer.getInt(rowOffset + 1))
                    buffer.position(1)
                } finally {
                    nativeSQLite.freeCursorWindow(buffer)
                }
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `native cursor window keeps an unbounded row limit within the byte cap on every backend`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "unbounded-window.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT 1"
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
            val statement = statementHolder[0]
            try {
                val nativeSQLite = assertIs<INativeCursorWindowSQLite>(sqlite)
                val buffer = assertNotNull(
                    nativeSQLite.fillCursorWindow(statement, 0, Int.MAX_VALUE, true, 128)
                ).order(ByteOrder.nativeOrder())
                try {
                    assertEquals(1, buffer.getInt(0))
                    assertEquals(1, buffer.getInt(Int.SIZE_BYTES))
                    assertEquals(21, buffer.capacity())
                } finally {
                    nativeSQLite.freeCursorWindow(buffer)
                }
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `native cursor window rejects a row exceeding its byte limit on every backend`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "bounded-window.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT zeroblob(256)"
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
            try {
                assertFailsWith<IllegalStateException> {
                    assertIs<INativeCursorWindowSQLite>(sqlite)
                        .fillCursorWindow(statementHolder[0], 0, 1, true, 128)
                }
            } finally {
                sqlite.finalize(statementHolder[0])
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `native cursor window rejects buffers without live exact ownership on every backend`() {
        val nativeSQLite = assertIs<INativeCursorWindowSQLite>(sqlite)
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "ownership.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.prepareV2(db, "SELECT 1", 8, statementHolder))
            val statement = statementHolder[0]
            try {
                val buffer = assertNotNull(nativeSQLite.fillCursorWindow(statement, 0, 1, true))
                assertFailsWith<IllegalArgumentException> {
                    nativeSQLite.freeCursorWindow(ByteBuffer.allocate(16))
                }
                assertFailsWith<IllegalArgumentException> {
                    nativeSQLite.freeCursorWindow(ByteBuffer.allocateDirect(16))
                }
                assertFailsWith<IllegalArgumentException> {
                    nativeSQLite.freeCursorWindow(buffer.duplicate())
                }
                assertFailsWith<IllegalArgumentException> {
                    nativeSQLite.freeCursorWindow(buffer.asReadOnlyBuffer())
                }
                buffer.position(1)
                assertFailsWith<IllegalArgumentException> {
                    nativeSQLite.freeCursorWindow(buffer.slice())
                }

                nativeSQLite.freeCursorWindow(buffer)
                assertFailsWith<IllegalArgumentException> {
                    nativeSQLite.freeCursorWindow(buffer)
                }

                assertEquals(SQL_OK, sqlite.reset(statement))
                val replacement = assertNotNull(nativeSQLite.fillCursorWindow(statement, 0, 1, true))
                assertFailsWith<IllegalArgumentException> {
                    nativeSQLite.freeCursorWindow(buffer)
                }
                nativeSQLite.freeCursorWindow(replacement)
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `native cursor window ownership is consumed atomically on every backend`() {
        val nativeSQLite = assertIs<INativeCursorWindowSQLite>(sqlite)
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "concurrent-ownership.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.prepareV2(db, "SELECT 1", 8, statementHolder))
            val statement = statementHolder[0]
            try {
                val buffer = assertNotNull(nativeSQLite.fillCursorWindow(statement, 0, 1, true))
                val ready = CountDownLatch(2)
                val start = CountDownLatch(1)
                val failures = Collections.synchronizedList(mutableListOf<Throwable?>())
                val threads = List(2) {
                    thread {
                        ready.countDown()
                        start.await()
                        failures += runCatching { nativeSQLite.freeCursorWindow(buffer) }.exceptionOrNull()
                    }
                }
                val readyInTime = ready.await(5, TimeUnit.SECONDS)
                start.countDown()
                assertTrue(readyInTime)
                threads.forEach {
                    it.join(5_000)
                    assertFalse(it.isAlive)
                }

                assertEquals(1, failures.count { it == null })
                assertEquals(1, failures.count { it is IllegalArgumentException })
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `native cursor window preserves SQLite step errors on every backend`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE Foo (bar INTEGER UNIQUE)"))
            assertEquals(SQL_OK, sqlite.exec(db, "INSERT INTO Foo VALUES (1)"))
            val statementHolder = LongArray(1)
            val sql = "INSERT INTO Foo VALUES (1) RETURNING bar"
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
            val statement = statementHolder[0]
            try {
                val nativeSQLite = assertIs<INativeCursorWindowSQLite>(sqlite)
                assertNull(nativeSQLite.fillCursorWindow(statement, 0, 1, true))
                assertEquals(SQL_CONSTRAINT, sqlite.errorCode(db))
                assertEquals(SQL_CONSTRAINT, sqlite.extendedErrorCode(db) and 0xFF)
                assertTrue(sqlite.errorMessage(db).contains("UNIQUE constraint failed"))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `vec1 extension is available`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT vec1_info()"
            sqlite.prepareV2(db, sql, sql.length, statementHolder)
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertTrue(checkNotNull(sqlite.columnText(statement, 0)).startsWith("version "))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `vec1 computes l2 squared distance on real database`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT vec1_l2_distance(vec1_from_json('[1,2]'), vec1_from_json('[4,6]'))"
            sqlite.prepareV2(db, sql, sql.length, statementHolder)
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
                val distance = sqlite.columnDouble(statement, 0)
                assertTrue(abs(distance - 25.0) < 1e-9, "Expected squared distance 25.0, got $distance")
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `vec1 vector json round trip works on real database`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = """
                SELECT
                    json_array_length(vec1_to_json(vec1_from_json('[1,2,3]'))),
                    json_extract(vec1_to_json(vec1_from_json('[1,2,3]')), '$[1]')
            """.trimIndent()
            sqlite.prepareV2(db, sql, sql.length, statementHolder)
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(3, sqlite.columnInt(statement, 0))
                val element = sqlite.columnDouble(statement, 1)
                assertTrue(abs(element - 2.0) < 1e-9, "Expected element 2.0, got $element")
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `vec1 virtual table returns nearest neighbors in distance order`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.run {
                assertEquals(SQL_OK, exec(db, "CREATE VIRTUAL TABLE vnn USING vec1(embedding)"))
                assertEquals(SQL_OK, exec(db, "INSERT INTO vnn(embedding) VALUES(vec1_from_json('[0,0]'))"))
                assertEquals(SQL_OK, exec(db, "INSERT INTO vnn(embedding) VALUES(vec1_from_json('[1,0]'))"))
                assertEquals(SQL_OK, exec(db, "INSERT INTO vnn(embedding) VALUES(vec1_from_json('[2,0]'))"))
                assertEquals(SQL_OK, exec(db, "INSERT INTO vnn(embedding) VALUES(vec1_from_json('[5,0]'))"))
            }
            val statementHolder = LongArray(1)
            val sql = """
                SELECT rowid, vec1_l2_distance(vec1_from_json('[0,0]'), embedding) AS d
                FROM vnn
                WHERE cmd = vec1_from_json('[0,0]') AND arg = 3
                ORDER BY d
            """.trimIndent()
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
            val statement = statementHolder[0]
            try {
                sqlite.run {
                    assertEquals(SQL_ROW, step(statement))
                    assertEquals(1L, columnInt64(statement, 0))
                    assertTrue(abs(columnDouble(statement, 1) - 0.0) < 1e-9)
                    assertEquals(SQL_ROW, step(statement))
                    assertEquals(2L, columnInt64(statement, 0))
                    assertTrue(abs(columnDouble(statement, 1) - 1.0) < 1e-9)
                    assertEquals(SQL_ROW, step(statement))
                    assertEquals(3L, columnInt64(statement, 0))
                    assertTrue(abs(columnDouble(statement, 1) - 4.0) < 1e-9)
                }
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `vec1 JSON rebuilds preserve nearest neighbors across reopen`() {
        val databaseFile = File(tempDir, "vec1-rebuild.db")
        val expectedInitial = listOf(2L, 3L, 1L, 4L)
        val expectedAfterInsert = listOf(2L, 5L, 3L, 1L, 4L)
        val query =
            "SELECT rowid FROM vectors " +
                "WHERE cmd=vec1_from_json('[1.1,0]') AND arg=5"

        withOpenDatabase(databaseFile) { db ->
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE VIRTUAL TABLE vectors USING vec1(embedding)"))
            listOf("[0,0]", "[1,0]", "[2,0]", "[5,0]").forEach { vector ->
                assertEquals(
                    SQL_OK,
                    sqlite.exec(db, "INSERT INTO vectors(embedding) VALUES(vec1_from_json('$vector'))")
                )
            }
            assertEquals(expectedInitial, queryRowIds(db, query))

            assertEquals(
                SQL_OK,
                sqlite.exec(db, "INSERT INTO vectors(cmd, arg) VALUES('rebuild', '{\"index\":\"flat\"}')")
            )
            assertEquals(expectedInitial, queryRowIds(db, query))
            assertEquals(
                SQL_OK,
                sqlite.exec(db, "INSERT INTO vectors(embedding) VALUES(vec1_from_json('[1.5,0]'))")
            )
            assertEquals(expectedAfterInsert, queryRowIds(db, query))

            assertEquals(
                SQL_OK,
                sqlite.exec(db, "INSERT INTO vectors(cmd, arg) VALUES('rebuild', '{\"index\":\"none\"}')")
            )
            assertEquals(expectedAfterInsert, queryRowIds(db, query))
        }

        withOpenDatabase(databaseFile) { db ->
            assertEquals(expectedAfterInsert, queryRowIds(db, query))
            assertEquals(
                SQL_OK,
                sqlite.exec(db, "INSERT INTO vectors(cmd, arg) VALUES('rebuild', '{\"index\":\"flat\"}')")
            )
            assertEquals(expectedAfterInsert, queryRowIds(db, query))
        }
    }

    private fun withOpenDatabase(file: File, block: (Long) -> Unit) {
        val holder = LongArray(1)
        assertEquals(SQL_OK, sqlite.openV2(file.absolutePath, SQL_OPEN_READWRITE_OR_CREATE, holder))
        try {
            block(holder[0])
        } finally {
            sqlite.closeV2(holder[0])
        }
    }

    private fun queryRowIds(db: Long, sql: String): List<Long> {
        val holder = LongArray(1)
        assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, holder))
        return try {
            buildList {
                var result = sqlite.step(holder[0])
                while (result == SQL_ROW) {
                    add(sqlite.columnInt64(holder[0], 0))
                    result = sqlite.step(holder[0])
                }
                assertEquals(SQL_DONE, result, sqlite.errorMessage(db))
            }
        } finally {
            sqlite.finalize(holder[0])
        }
    }

    @Test
    fun `can bind and retrieve text`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT ?"
            sqlite.prepareV2(db, sql, sql.length, statementHolder)
            val statement = statementHolder[0]
            try {
                val testText = "Hello, SQLite!"
                val bindResult = sqlite.bindText(statement, 1, testText)
                assertEquals(SQL_OK, bindResult)
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(testText, sqlite.columnText(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can bind and retrieve double`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_OK, sqlite.bindDouble(statement, 1, 3.14159))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(3.14159, sqlite.columnDouble(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can bind and retrieve int64`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                val largeValue = Long.MAX_VALUE
                assertEquals(SQL_OK, sqlite.bindInt64(statement, 1, largeValue))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(largeValue, sqlite.columnInt64(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can bind and retrieve null`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_OK, sqlite.bindNull(statement, 1))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(SQL_NULL, sqlite.columnType(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can bind and retrieve blob`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                val blob = byteArrayOf(1, 2, 3, 4, 5)
                val original = blob.copyOf()
                assertEquals(SQL_OK, sqlite.bindBlob(statement, 1, blob, blob.size))
                assertContentEquals(original, blob)
                assertEquals(SQL_ROW, sqlite.step(statement))
                val result = sqlite.columnBlob(statement, 0)
                assertNotNull(result)
                assertEquals(blob.toList(), result.toList())
                assertContentEquals(original, blob)
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `columnBytes reports text and blob lengths without materialising values`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "column-bytes.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?, ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                val text = "café"
                val blob = ByteArray(256)
                assertEquals(SQL_OK, sqlite.bindText(statement, 1, text))
                assertEquals(SQL_OK, sqlite.bindBlob(statement, 2, blob, blob.size))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(text.toByteArray(Charsets.UTF_8).size, sqlite.columnBytes(statement, 0))
                assertEquals(blob.size, sqlite.columnBytes(statement, 1))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindBlob rejects invalid declared lengths`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                val blob = byteArrayOf(1, 2, 3)
                assertFailsWith<IndexOutOfBoundsException> {
                    sqlite.bindBlob(statement, 1, blob, -1)
                }
                assertFailsWith<IndexOutOfBoundsException> {
                    sqlite.bindBlob(statement, 1, blob, blob.size + 1)
                }
                assertContentEquals(byteArrayOf(1, 2, 3), blob)
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindBlob accepts zero and partial declared lengths`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?, ?, ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                val blob = byteArrayOf(1, 2, 3)
                assertEquals(SQL_OK, sqlite.bindBlob(statement, 1, blob, 0))
                assertEquals(SQL_OK, sqlite.bindBlob(statement, 2, blob, 2))
                assertEquals(SQL_OK, sqlite.bindBlob(statement, 3, byteArrayOf(), 0))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(SQL_BLOB, sqlite.columnType(statement, 0))
                assertContentEquals(byteArrayOf(), sqlite.columnBlob(statement, 0))
                assertContentEquals(byteArrayOf(1, 2), sqlite.columnBlob(statement, 1))
                assertEquals(SQL_BLOB, sqlite.columnType(statement, 2))
                assertContentEquals(byteArrayOf(), sqlite.columnBlob(statement, 2))
                assertContentEquals(byteArrayOf(1, 2, 3), blob)
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindBlob preserves values at native slab boundary`() {
        val atBoundary = ByteArray(BLOB_SLAB_THRESHOLD, Int::toByte)
        val aboveBoundary = ByteArray(BLOB_SLAB_THRESHOLD + 1, Int::toByte)
        withStatement("SELECT ?, ?") { statement ->
            assertEquals(SQL_OK, sqlite.bindBlob(statement, 1, atBoundary, atBoundary.size))
            assertEquals(SQL_OK, sqlite.bindBlob(statement, 2, aboveBoundary, aboveBoundary.size))
            assertEquals(SQL_ROW, sqlite.step(statement))
            assertContentEquals(atBoundary, sqlite.columnBlob(statement, 0))
            assertContentEquals(aboveBoundary, sqlite.columnBlob(statement, 1))
        }
    }

    @Test
    fun `large bindBlob takes ownership independently of the source array`() {
        val blob = ByteArray(BLOB_SLAB_THRESHOLD + 1, Int::toByte)
        val expected = blob.copyOf()
        withStatement("SELECT ?") { statement ->
            assertEquals(SQL_OK, sqlite.bindBlob(statement, 1, blob, blob.size))
            blob.fill(0)
            assertEquals(SQL_ROW, sqlite.step(statement))
            assertContentEquals(expected, sqlite.columnBlob(statement, 0))
        }
    }

    @Test
    fun `can bind and retrieve text with unicode`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                val text = "Hello\u0000 世界 🌍 Привет"
                assertEquals(SQL_OK, sqlite.bindText(statement, 1, text))
                assertEquals(SQL_ROW, sqlite.step(statement))
                val result = sqlite.columnText(statement, 0)
                assertNotNull(result)
                assertEquals(text, result)
                assertEquals(text.toList(), result.toList())
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `ASCII text binding covers ASCII and Unicode boundaries without changing rejected bindings`() =
        withStatement("SELECT ?") { statement ->
            val handle = sqlite.newStatementHandle(statement)
            listOf("\u0000", "\u007F", "ascii\u0000text").forEach { ascii ->
                assertEquals(SQL_OK, sqlite.bindTextAscii(handle, 1, ascii), ascii)
                assertEquals(SQL_ROW, sqlite.step(statement), ascii)
                assertEquals(ascii, sqlite.columnText(statement, 0), ascii)
                assertEquals(SQL_OK, sqlite.reset(statement), ascii)
            }
            val retained = "retained"
            assertEquals(SQL_OK, sqlite.bindTextAscii(statement, 1, retained))
            listOf(
                "\u0080",
                "\u07FF",
                "\u0800",
                "\uFFFF",
                "\uD800\uDC00",
                "\uD83C\uDF0D",
                "\uDBFF\uDFFF",
                "ascii café suffix"
            ).forEach { unicode ->
                assertEquals(SQL_MISMATCH, sqlite.bindTextAscii(statement, 1, unicode), unicode)
            }
            assertEquals(SQL_ROW, sqlite.step(statement))
            assertEquals(retained, sqlite.columnText(statement, 0))
        }

    @Test
    fun `statement handle reuses ASCII storage`() =
        withStatement("SELECT ?") { statement ->
            val handle = sqlite.newStatementHandle(statement)
            val utf8TextParameters = BooleanArray(2)
            assertEquals(SQL_OK, sqlite.bindText(handle, 1, "first", utf8TextParameters))
            assertEquals(SQL_MISMATCH, sqlite.bindTextAscii(handle, 1, "café"))
            assertEquals(SQL_ROW, sqlite.step(handle))
            assertEquals("first", sqlite.columnText(handle, 0))
            assertEquals(SQL_OK, sqlite.reset(handle))

            val maximumDirectText = "x".repeat(DIRECT_ASCII_BIND_BOUNDARIES.min())
            assertEquals(SQL_OK, sqlite.bindText(handle, 1, maximumDirectText, utf8TextParameters))
            assertEquals(SQL_ROW, sqlite.step(handle))
            assertEquals(maximumDirectText, sqlite.columnText(handle, 0))
        }

    @Test
    fun `ASCII text binding preserves direct and bulk boundary behaviour`() = withStatement("SELECT ?") { statement ->
        DIRECT_ASCII_BIND_BOUNDARIES.flatMap { boundary ->
            listOf(boundary - 1, boundary, boundary + 1)
        }.distinct().forEach { length ->
            val ascii = "a".repeat(length)
            assertEquals(SQL_OK, sqlite.bindTextAscii(statement, 1, ascii))
            assertEquals(SQL_ROW, sqlite.step(statement))
            assertEquals(ascii, sqlite.columnText(statement, 0))
            assertEquals(SQL_OK, sqlite.reset(statement))
        }
        val retained = "retained"
        assertEquals(SQL_OK, sqlite.bindTextAscii(statement, 1, retained))
        DIRECT_ASCII_BIND_BOUNDARIES.forEach { boundary ->
            listOf(boundary - 1, boundary).forEach { asciiPrefixLength ->
                val unicode = "a".repeat(asciiPrefixLength) + "é"
                assertEquals(SQL_MISMATCH, sqlite.bindTextAscii(statement, 1, unicode))
            }
        }
        assertEquals(SQL_ROW, sqlite.step(statement))
        assertEquals(retained, sqlite.columnText(statement, 0))
        assertEquals(SQL_OK, sqlite.reset(statement))
        DIRECT_ASCII_BIND_BOUNDARIES.forEach { boundary ->
            listOf(boundary - 1, boundary).forEach { asciiPrefixLength ->
                val malformed = "a".repeat(asciiPrefixLength) + "\uD800"
                val expected = malformed.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8)
                assertEquals(SQL_OK, sqlite.bindTextAscii(statement, 1, malformed))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(expected, sqlite.columnText(statement, 0))
                assertEquals(SQL_OK, sqlite.reset(statement))
            }
        }
    }

    @Test
    fun `empty text remains distinct from SQL null`() = withStatement("SELECT ?, NULL") { statement ->
        assertEquals(SQL_OK, sqlite.bindText(statement, 1, ""))
        assertEquals(SQL_ROW, sqlite.step(statement))
        assertEquals("", sqlite.columnText(statement, 0))
        assertNull(sqlite.columnText(statement, 1))
        assertEquals(SQL_OK, sqlite.reset(statement))
        assertEquals(SQL_OK, sqlite.bindTextAscii(statement, 1, ""))
        assertEquals(SQL_ROW, sqlite.step(statement))
        assertEquals("", sqlite.columnText(statement, 0))
    }

    @Test
    fun `columnText preserves ASCII boundary and fallback values`() = withStatementHandle("SELECT ?") { statement ->
        val values = listOf(
            "",
            "a".repeat(63),
            "a".repeat(64),
            "a".repeat(65),
            "a\u0000b",
            "é",
            "€",
            "mixed ASCII, café, and €",
            "ASCII after UTF-8"
        )
        val results = values.map { expected ->
            assertEquals(SQL_OK, sqlite.bindText(statement, 1, expected))
            assertEquals(SQL_ROW, sqlite.step(statement))
            val result = sqlite.columnText(statement, 0)
            assertEquals(expected, result)
            assertEquals(SQL_OK, sqlite.reset(statement))
            result
        }
        assertEquals(values, results)
    }

    @Test
    fun `columnTexts preserves values and retained results across descriptor growth`() =
        withStatementHandle("SELECT 'skip', ?, ?, ?, ?, ?, ?, ?, ?") { statement ->
            val expected = listOf(
                "",
                "a".repeat(63),
                "a".repeat(64),
                "a".repeat(65),
                "a\u0000b",
                "é € mixed ASCII and UTF-8",
                "🌍",
                null
            )
            expected.forEachIndexed { index, value ->
                if (value == null) {
                    assertEquals(SQL_OK, sqlite.bindNull(statement, index + 1))
                } else {
                    assertEquals(SQL_OK, sqlite.bindText(statement, index + 1, value))
                }
            }
            assertEquals(SQL_ROW, sqlite.step(statement))

            val firstPair = arrayOfNulls<String>(2)
            sqlite.columnTexts(statement, 1, firstPair)
            assertEquals(expected.take(2), firstPair.toList())

            val destination = arrayOfNulls<String>(expected.size)
            sqlite.columnTexts(statement, 1, destination)
            assertEquals(expected, destination.toList())
            val retained = destination.copyOf()

            assertEquals(SQL_OK, sqlite.reset(statement))
            expected.indices.forEach { index ->
                assertEquals(SQL_OK, sqlite.bindText(statement, index + 1, "replacement-$index"))
            }
            assertEquals(SQL_ROW, sqlite.step(statement))
            sqlite.columnTexts(statement, 1, destination)

            assertEquals(expected, retained.toList())
            assertEquals(expected.indices.map { "replacement-$it" }, destination.toList())
            sqlite.columnTexts(statement, 0, emptyArray())
        }

    @Test
    fun `columnTexts preserves a column after switching from ASCII to exact UTF-8 decoding`() =
        withStatementHandle("SELECT ?, ?, ?, ?") { statement ->
            val rows = listOf(
                listOf("first", "all ASCII", "a\u0000b", "x".repeat(64)),
                listOf("second", "café", "€", "mixed ASCII and 🌍"),
                listOf("third", "ASCII again", "plain", "x".repeat(65))
            )
            val destination = arrayOfNulls<String>(4)
            rows.forEach { expected ->
                expected.forEachIndexed { index, value ->
                    assertEquals(SQL_OK, sqlite.bindText(statement, index + 1, value))
                }
                assertEquals(SQL_ROW, sqlite.step(statement))
                sqlite.columnTexts(statement, 0, destination)
                assertEquals(expected, destination.toList())
                assertEquals(SQL_OK, sqlite.reset(statement))
            }
        }

    @Test
    fun `columnTextValues preserves unread storage classes and nulls`() =
        withStatementHandle("SELECT 'text', NULL, 42, x'610062'") { statement ->
            assertEquals(SQL_ROW, sqlite.step(statement))
            val destination = arrayOf<String?>("old", "old", "old", "old")
            val loaded = BooleanArray(4)

            sqlite.columnTextValues(statement, 0, destination, loaded)

            assertEquals(listOf("text", null, null, null), destination.toList())
            assertEquals(listOf(true, true, false, false), loaded.toList())
            assertEquals(SQL_INTEGER, sqlite.columnType(statement, 2))
            assertEquals(SQL_BLOB, sqlite.columnType(statement, 3))
            assertEquals("42", sqlite.columnText(statement, 2))
            assertEquals("a\u0000b", sqlite.columnText(statement, 3))
        }

    @Test
    fun `columnTextValues requires matching destinations`() = withStatementHandle("SELECT 1") { statement ->
        assertFailsWith<IllegalArgumentException> {
            sqlite.columnTextValues(statement, 0, arrayOfNulls(1), BooleanArray(0))
        }
    }

    @Test
    fun `columnTextValues disables batching after general UTF-8`() =
        withStatementHandle("SELECT 'é', 'ascii', 'ascii', 'ascii'") { statement ->
            assertEquals(SQL_ROW, sqlite.step(statement))
            val batchedSQLite = sqlite as? IBatchedTextValuesSQLite
            assumeTrue(batchedSQLite != null, "Packed text reads are implemented by the JNI backend.")
            checkNotNull(batchedSQLite)
            assertTrue(batchedSQLite.useBatchedTextValues(statement))

            sqlite.columnTextValues(statement, 0, arrayOfNulls(4), BooleanArray(4))

            assertFalse(batchedSQLite.useBatchedTextValues(statement))
        }

    @Test
    fun `malformed surrogates bind identically through ASCII and UTF-8 paths`() =
        withStatement("SELECT ?") { statement ->
            listOf(
                "high-min \uD800 surrogate",
                "high-max \uDBFF surrogate",
                "low-min \uDC00 surrogate",
                "low-max \uDFFF surrogate",
                "reversed \uDC00\uD800 pair"
            ).forEach { malformed ->
                val expected = malformed.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8)
                assertEquals(SQL_OK, sqlite.bindText(statement, 1, malformed), malformed)
                assertEquals(SQL_ROW, sqlite.step(statement), malformed)
                assertEquals(expected, sqlite.columnText(statement, 0), malformed)
                assertEquals(SQL_OK, sqlite.reset(statement), malformed)
                assertEquals(SQL_OK, sqlite.bindTextAscii(statement, 1, malformed), malformed)
                assertEquals(SQL_ROW, sqlite.step(statement), malformed)
                assertEquals(expected, sqlite.columnText(statement, 0), malformed)
                assertEquals(SQL_OK, sqlite.reset(statement), malformed)
            }
        }

    @Test
    fun `adaptive text binding retains independent modes and error transitions`() =
        withStatement("SELECT ?, ?") { statement ->
            val handle = sqlite.newStatementHandle(statement)
            val utf8TextParameters = BooleanArray(3)
            assertEquals(SQL_OK, sqlite.bindText(handle, 1, "café", utf8TextParameters))
            assertTrue(utf8TextParameters[1])
            assertEquals(SQL_OK, sqlite.bindText(handle, 2, "ascii", utf8TextParameters))
            assertFalse(utf8TextParameters[2])
            assertEquals(SQL_ROW, sqlite.step(statement))
            assertEquals("café", sqlite.columnText(statement, 0))
            assertEquals("ascii", sqlite.columnText(statement, 1))
            assertEquals(SQL_OK, sqlite.reset(statement))
            assertEquals(SQL_OK, sqlite.bindText(handle, 1, "ascii later", utf8TextParameters))
            assertTrue(utf8TextParameters[1])
            assertEquals(SQL_ROW, sqlite.step(statement))
            assertEquals("ascii later", sqlite.columnText(statement, 0))
            assertEquals(SQL_OK, sqlite.reset(statement))
            val asciiErrorModes = BooleanArray(1)
            assertEquals(SQL_RANGE, sqlite.bindText(handle, 0, "ascii", asciiErrorModes))
            assertFalse(asciiErrorModes[0])
            assertEquals(SQL_RANGE, sqlite.bindText(handle, 0, "café", asciiErrorModes))
            assertTrue(asciiErrorModes[0])
        }

    @Test
    fun `adaptive array rows use ASCII and permanent UTF-8 modes on each runtime`() =
        withStatement("SELECT ?, ?") { statement ->
            val handle = sqlite.newStatementHandle(statement)
            val utf8TextParameters = BooleanArray(3)
            assertEquals(
                SQL_OK,
                sqlite.bindRow(handle, arrayOf("café", "ascii"), utf8TextParameters)
            )
            assertTrue(utf8TextParameters[1])
            assertFalse(utf8TextParameters[2])
            assertEquals(SQL_ROW, sqlite.step(statement))
            assertEquals("café", sqlite.columnText(statement, 0))
            assertEquals("ascii", sqlite.columnText(statement, 1))
            assertEquals(SQL_OK, sqlite.reset(statement))
            assertEquals(
                SQL_OK,
                sqlite.bindRow(handle, arrayOf("ascii later", "still ascii"), utf8TextParameters)
            )
            assertTrue(utf8TextParameters[1])
            assertFalse(utf8TextParameters[2])
            assertEquals(SQL_ROW, sqlite.step(statement))
            assertEquals("ascii later", sqlite.columnText(statement, 0))
            assertEquals("still ascii", sqlite.columnText(statement, 1))
        }

    @Test
    fun `typed rows bind every tag and object case through long overload`() =
        withStatement("SELECT ?, ?, ?, ?, ?, ?, ?") { statement ->
            val fixture = TypedRowFixture()
            assertEquals(SQL_OK, bindTyped(statement, fixture))
            assertEquals(SQL_ROW, sqlite.step(statement))
            assertEquals(7, sqlite.columnInt(statement, 0))
            assertEquals(8L, sqlite.columnInt64(statement, 1))
            assertEquals(2.5, sqlite.columnDouble(statement, 2))
            assertEquals("café", sqlite.columnText(statement, 3))
            assertContentEquals(fixture.blob, sqlite.columnBlob(statement, 4))
            assertEquals(SQL_NULL, sqlite.columnType(statement, 5))
            assertEquals(SQL_NULL, sqlite.columnType(statement, 6))
        }

    @Test
    fun `adaptive typed rows cover ASCII mismatch and retained UTF-8 modes`() =
        withStatement("SELECT ?, ?, ?, ?, ?, ?, ?") { statement ->
            val fixture = TypedRowFixture()
            val handle = sqlite.newStatementHandle(statement)
            val utf8TextParameters = BooleanArray(fixture.tags.size + 1)

            assertEquals(SQL_OK, bindTyped(handle, fixture, utf8TextParameters))
            assertTrue(utf8TextParameters[4])
            assertEquals(SQL_ROW, sqlite.step(statement))
            assertEquals("café", sqlite.columnText(statement, 3))
            assertContentEquals(fixture.blob, sqlite.columnBlob(statement, 4))

            assertEquals(SQL_OK, sqlite.reset(statement))
            fixture.objects[3] = "ascii after UTF-8"
            assertEquals(SQL_OK, bindTyped(handle, fixture, utf8TextParameters))
            assertTrue(utf8TextParameters[4])
            assertEquals(SQL_ROW, sqlite.step(statement))
            assertEquals("ascii after UTF-8", sqlite.columnText(statement, 3))

            assertEquals(SQL_OK, sqlite.reset(statement))
            val asciiModes = BooleanArray(fixture.tags.size + 1)
            fixture.objects[3] = "ascii"
            assertEquals(SQL_OK, bindTyped(handle, fixture, asciiModes))
            assertFalse(asciiModes[4])
        }

    @Test
    fun `typed row binding stops on native error`() =
        withStatement("SELECT ?, ?, ?, ?, ?, ?, ?") { statement ->
            assertEquals(
                SQL_RANGE,
                sqlite.bindRowTyped(
                    statement,
                    ByteArray(8) { 1 },
                    IntArray(8),
                    LongArray(8),
                    DoubleArray(8),
                    arrayOfNulls<Any>(8),
                    8
                )
            )
        }

    @Test
    fun `packed row binds every tag from a non-zero offset`() =
        withStatement("SELECT ?, ?, ?, ?, ?, ?, ?") { statement ->
            val fixture = TypedRowFixture()
            val offset = 3
            val tags = ByteArray(offset + fixture.tags.size)
            val values = LongArray(tags.size)
            val objects = arrayOfNulls<Any>(tags.size)
            fixture.tags.copyInto(tags, offset)
            values[offset] = fixture.ints[0].toLong()
            values[offset + 1] = fixture.longs[1]
            values[offset + 2] = fixture.doubles[2].toRawBits()
            fixture.objects.copyInto(objects, offset)

            assertEquals(
                SQL_OK,
                sqlite.bindRowPacked(
                    sqlite.newStatementHandle(statement),
                    tags,
                    values,
                    objects,
                    offset,
                    fixture.tags.size,
                    BooleanArray(fixture.tags.size + 1)
                )
            )
            assertEquals(SQL_ROW, sqlite.step(statement))
            assertEquals(7, sqlite.columnInt(statement, 0))
            assertEquals(8L, sqlite.columnInt64(statement, 1))
            assertEquals(2.5, sqlite.columnDouble(statement, 2))
            assertEquals("café", sqlite.columnText(statement, 3))
            assertContentEquals(fixture.blob, sqlite.columnBlob(statement, 4))
            assertEquals(SQL_NULL, sqlite.columnType(statement, 5))
            assertEquals(SQL_NULL, sqlite.columnType(statement, 6))
        }

    @Test
    fun `packed row binds embedded NUL in ASCII text`() = withStatement("SELECT ?") { statement ->
        val value = "ascii\u0000text"
        val handle = sqlite.newStatementHandle(statement)

        assertEquals(
            SQL_OK,
            sqlite.bindRowPacked(
                handle,
                byteArrayOf(4),
                LongArray(1),
                arrayOf<Any?>(value),
                0,
                1,
                BooleanArray(2)
            )
        )
        assertEquals(SQL_ROW, sqlite.step(statement))
        assertEquals(value, sqlite.columnText(statement, 0))
    }

    private class TypedRowFixture {
        val tags = byteArrayOf(1, 2, 3, 4, 4, 4, 0)
        val ints = intArrayOf(7, 0, 0, 0, 0, 0, 0)
        val longs = longArrayOf(0, 8, 0, 0, 0, 0, 0)
        val doubles = doubleArrayOf(0.0, 0.0, 2.5, 0.0, 0.0, 0.0, 0.0)
        val blob = byteArrayOf(9, 10)
        val objects = arrayOfNulls<Any>(tags.size).also {
            it[3] = "café"
            it[4] = blob
            it[5] = Any()
        }
    }

    private fun bindTyped(statement: Long, fixture: TypedRowFixture) = sqlite.bindRowTyped(
        statement,
        fixture.tags,
        fixture.ints,
        fixture.longs,
        fixture.doubles,
        fixture.objects,
        fixture.tags.size
    )

    private fun bindTyped(
        statement: StatementHandle,
        fixture: TypedRowFixture,
        utf8TextParameters: BooleanArray
    ) = sqlite.bindRowTyped(
        statement,
        fixture.tags,
        fixture.ints,
        fixture.longs,
        fixture.doubles,
        fixture.objects,
        fixture.tags.size,
        utf8TextParameters
    )

    @Test
    fun `columnText preserves SQL nulls and embedded nulls and decodes standard UTF-8`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT CAST(X'610062F09F8C8D63' AS TEXT), CAST(X'61FF62' AS TEXT), NULL"
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals("a\u0000b🌍c", sqlite.columnText(statement, 0))
                assertEquals("a\uFFFDb", sqlite.columnText(statement, 1))
                assertNull(sqlite.columnText(statement, 2))
                val handle = sqlite.newStatementHandle(statement)
                assertEquals("a\u0000b🌍c", sqlite.columnText(handle, 0))
                assertEquals("a\uFFFDb", sqlite.columnText(handle, 1))
                assertNull(sqlite.columnText(handle, 2))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `databaseConfig supports every boolean operation accepted by the native bridge`() =
        withDatabase { db ->
            (1002..1019).forEach { operation ->
                assertEquals(
                    SQL_OK,
                    sqlite.databaseConfig(db, operation, -1),
                    operation.toString()
                )
            }
        }

    @Test
    fun `databaseConfig rejects unsupported operations`() = withDatabase { db ->
        val result = runCatching { sqlite.databaseConfig(db, Int.MAX_VALUE, -1) }
        result.onSuccess { assertEquals(SQL_ERROR, it) }
        result.onFailure { assertIs<IllegalArgumentException>(it) }
    }

    @Test
    fun `cluster statement authorizer classifies compiled statements`() = withDatabase { db ->
        assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE application_data(value INTEGER PRIMARY KEY)"))
        assertEquals(SQL_OK, sqlite.exec(db, "CREATE INDEX application_index ON application_data(value)"))
        assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE _selekt_cluster_metadata(value INTEGER)"))
        assertEquals(SQL_OK, sqlite.clusterStatementAuthorizer(db, true))

        fun prepareResult(sql: String): SQLCode {
            val statementHolder = LongArray(1)
            return sqlite.prepareV2(db, sql, sql.toByteArray(Charsets.UTF_8).size, statementHolder).also {
                if (statementHolder[0] != 0L) {
                    sqlite.finalize(statementHolder[0])
                }
            }
        }

        listOf(
            "SELECT value FROM application_data",
            "PRAGMA table_xinfo('application_data')"
        ).forEach { sql -> assertEquals(SQL_OK, prepareResult(sql), sql) }

        listOf(
            "INSERT INTO application_data VALUES (1)",
            "UPDATE application_data SET value = 2",
            "DELETE FROM application_data"
        ).forEach { sql -> assertEquals(SQL_AUTH, prepareResult(sql), sql) }

        assertEquals(SQL_OK, sqlite.clusterStatementClassificationAuthorizer(db, true))
        listOf(
            "INSERT INTO application_data VALUES (1)",
            "UPDATE application_data SET value = 2",
            "DELETE FROM application_data"
        ).forEach { sql -> assertEquals(SQL_OK, prepareResult(sql), sql) }
        assertEquals(SQL_AUTH, prepareResult("ATTACH ':memory:' AS other"))
        assertEquals(SQL_OK, sqlite.clusterStatementClassificationAuthorizer(db, false))

        listOf(
            "ATTACH ':memory:' AS other",
            "DETACH other",
            "PRAGMA foreign_keys",
            "PRAGMA table_xinfo('_SELEKT_CLUSTER_METADATA')",
            "BEGIN",
            "COMMIT",
            "ROLLBACK",
            "SAVEPOINT s",
            "RELEASE s",
            "CREATE TABLE forbidden(value INTEGER)",
            "CREATE VIEW forbidden_view AS SELECT 1",
            "CREATE INDEX forbidden_index ON application_data(value)",
            "ALTER TABLE application_data ADD COLUMN other INTEGER",
            "DROP TABLE application_data",
            "REINDEX application_index",
            "ANALYZE",
            "SELECT value FROM _SELEKT_CLUSTER_METADATA",
            "INSERT INTO _SELEKT_CLUSTER_METADATA VALUES (1)",
            "UPDATE _SELEKT_CLUSTER_METADATA SET value = 2",
            "DELETE FROM _SELEKT_CLUSTER_METADATA"
        ).forEach { sql -> assertEquals(SQL_AUTH, prepareResult(sql), sql) }

        val vacuum = LongArray(1)
        assertEquals(SQL_OK, sqlite.prepareV2(db, "VACUUM", 6, vacuum))
        assertEquals(SQL_AUTH, sqlite.step(vacuum[0]))
        sqlite.finalize(vacuum[0])

        assertEquals(SQL_OK, sqlite.clusterStatementAuthorizer(db, false))
        assertEquals(SQL_OK, prepareResult("BEGIN"))
        assertEquals(SQL_OK, prepareResult("PRAGMA foreign_keys"))
    }

    @Test
    fun `cluster statement authorizer permits session capture of application DML`() = withDatabase { db ->
        assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE application_data(value INTEGER PRIMARY KEY)"))
        val sessionHolder = LongArray(1)
        assertEquals(SQL_OK, sqlite.sessionCreate(db, "main", sessionHolder))
        val session = sessionHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.sessionAttach(session, null))
            assertEquals(SQL_OK, sqlite.clusterStatementAuthorizer(db, true))
            assertEquals(SQL_OK, sqlite.clusterStatementAuthorizer(db, false))
            assertEquals(SQL_OK, sqlite.exec(db, "BEGIN"))
            assertEquals(SQL_OK, sqlite.clusterStatementAuthorizer(db, true))
            val sql = "INSERT INTO application_data VALUES (1)"
            val statementHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
            assertEquals(SQL_DONE, sqlite.step(statementHolder[0]))
            sqlite.finalize(statementHolder[0])
            assertEquals(SQL_OK, sqlite.clusterStatementAuthorizer(db, false))
            val changesetHolder = arrayOfNulls<ByteArray>(1)
            assertEquals(SQL_OK, sqlite.sessionChangeset(session, changesetHolder))
            assertTrue(checkNotNull(changesetHolder[0]).isNotEmpty())
            assertEquals(SQL_OK, sqlite.exec(db, "ROLLBACK"))
        } finally {
            sqlite.sessionDelete(session)
        }
    }

    @Test
    fun `forced cluster rollback ends an idle transaction while the authorizer remains installed`() {
        val dbHolder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(
                File(tempDir, "forced-rollback.db").absolutePath,
                SQL_OPEN_READWRITE_OR_CREATE or SQL_OPEN_FULL_MUTEX,
                dbHolder
            )
        )
        val db = dbHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE application_data(value INTEGER PRIMARY KEY)"))
            assertEquals(SQL_OK, sqlite.exec(db, "BEGIN IMMEDIATE"))
            assertEquals(SQL_OK, sqlite.clusterStatementAuthorizer(db, true))
            assertEquals(SQL_OK, sqlite.exec(db, "INSERT INTO application_data VALUES (1)"))
            assertEquals(0, sqlite.getAutocommit(db))

            assertEquals(SQL_OK, sqlite.forceClusterTransactionRollback(db))
            assertTrue(sqlite.getAutocommit(db) != 0)
            assertEquals(SQL_OK, sqlite.forceClusterTransactionRollback(db))

            val statementHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.prepareV2(db, "SELECT count(*) FROM application_data", -1, statementHolder))
            try {
                assertEquals(SQL_ROW, sqlite.step(statementHolder[0]))
                assertEquals(0, sqlite.columnInt(statementHolder[0], 0))
            } finally {
                sqlite.finalize(statementHolder[0])
            }
            assertEquals(SQL_AUTH, sqlite.exec(db, "BEGIN"))
        } finally {
            sqlite.closeV2(db)
        }
    }

    private inline fun withDatabase(block: (Long) -> Unit) {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            block(db)
        } finally {
            sqlite.closeV2(db)
        }
    }

    private inline fun withStatement(sql: String, block: (Long) -> Unit) = withDatabase { db ->
        val statementHolder = LongArray(1)
        assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.toByteArray(Charsets.UTF_8).size, statementHolder))
        val statement = statementHolder[0]
        try {
            block(statement)
        } finally {
            sqlite.finalize(statement)
        }
    }

    private inline fun withStatementHandle(sql: String, block: (StatementHandle) -> Unit) = withDatabase { db ->
        val statementHolder = LongArray(1)
        assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.toByteArray(Charsets.UTF_8).size, statementHolder))
        val statement = sqlite.newStatementHandle(statementHolder[0])
        try {
            block(statement)
        } finally {
            sqlite.finalize(statement)
        }
    }

    @Test
    fun `can prepare with non-ascii sql`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT 1 -- Comment: 世界"
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.toByteArray(Charsets.UTF_8).size, statementHolder))
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can prepare with non-ascii sql with clause`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE t(x INTEGER)")
            val insertStatement = LongArray(1)
            sqlite.prepareV2(db, "INSERT INTO t VALUES(1)", 24, insertStatement)
            sqlite.step(insertStatement[0])
            sqlite.finalize(insertStatement[0])
            val statementHolder = LongArray(1)
            val sql = "SELECT * FROM t WHERE x = 1 -- 世界 comment"
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.toByteArray(Charsets.UTF_8).size, statementHolder))
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(1, sqlite.columnInt(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can prepare with unpaired surrogate in sql`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT 1 -- unpaired surrogate: \uD800 end"
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(1, sqlite.columnInt(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can bind zero blob`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_OK, sqlite.bindZeroBlob(statement, 1, 10))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(SQL_BLOB, sqlite.columnType(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can get column count and name`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE test (id INTEGER, name TEXT)")
            val statementHolder = LongArray(1)
            sqlite.prepareV2(db, "SELECT id, name FROM test", 26, statementHolder)
            val statement = statementHolder[0]
            try {
                assertEquals(2, sqlite.columnCount(statement))
                assertEquals("id", sqlite.columnName(statement, 0))
                assertEquals("name", sqlite.columnName(statement, 1))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can get full column metadata`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE metadata_probe (identifier INTEGER, payload TEXT)"))
            val statementHolder = LongArray(1)
            val sql = "SELECT payload AS label, identifier + 1 AS computed FROM metadata_probe"
            assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.length, statementHolder))
            val statement = statementHolder[0]
            try {
                assertEquals("label", sqlite.columnName(statement, 0))
                assertEquals("TEXT", sqlite.columnDeclType(statement, 0))
                assertEquals("main", sqlite.columnDatabaseName(statement, 0))
                assertEquals("metadata_probe", sqlite.columnTableName(statement, 0))
                assertEquals("payload", sqlite.columnOriginName(statement, 0))

                assertEquals("computed", sqlite.columnName(statement, 1))
                assertNull(sqlite.columnDeclType(statement, 1))
                assertNull(sqlite.columnDatabaseName(statement, 1))
                assertNull(sqlite.columnTableName(statement, 1))
                assertNull(sqlite.columnOriginName(statement, 1))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can clear bindings`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                sqlite.bindInt(statement, 1, 42)
                assertEquals(SQL_OK, sqlite.clearBindings(statement))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(SQL_NULL, sqlite.columnType(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can reset statement`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            sqlite.prepareV2(db, "SELECT 1", 9, statementHolder)
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(SQL_OK, sqlite.reset(statement))
                assertEquals(SQL_ROW, sqlite.step(statement))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can reset and clear bindings`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                sqlite.bindInt(statement, 1, 42)
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(SQL_OK, sqlite.resetAndClearBindings(statement))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(SQL_NULL, sqlite.columnType(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can get sql from statement`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT 1"
            sqlite.prepareV2(db, sql, sql.length, statementHolder)
            val statement = statementHolder[0]
            try {
                assertEquals(sql, sqlite.sql(statement))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can get expanded sql from statement`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                sqlite.bindInt(statement, 1, 42)
                val expanded = sqlite.expandedSql(statement)
                assertNotNull(expanded)
                assertTrue(expanded.contains("42"))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `expandedSql returns full text when parameter exceeds 64 KiB`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                val payloadSize = 128 * 1024
                val payload = "A".repeat(payloadSize)
                assertEquals(SQL_OK, sqlite.bindText(statement, 1, payload))
                val expanded = sqlite.expandedSql(statement)
                assertNotNull(expanded)
                assertTrue(
                    expanded.length >= payloadSize,
                    "expanded_sql was truncated: got ${expanded.length} chars, expected >= $payloadSize"
                )
                assertTrue(expanded.startsWith("SELECT '"))
                assertTrue(expanded.endsWith("'"))
                assertTrue(expanded.contains("A".repeat(1024)))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can get bind parameter count`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            sqlite.prepareV2(db, "SELECT ?, ?, ?", 15, statementHolder)
            val statement = statementHolder[0]
            try {
                assertEquals(3, sqlite.bindParameterCount(statement))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can check statement read only`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            sqlite.prepareV2(db, "SELECT 1", 9, statementHolder)
            val statement = statementHolder[0]
            try {
                assertTrue(sqlite.statementReadOnly(statement) != 0)
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can check statement busy`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            sqlite.prepareV2(db, "SELECT 1", 9, statementHolder)
            val statement = statementHolder[0]
            try {
                assertEquals(0, sqlite.statementBusy(statement))
                sqlite.step(statement)
                assertTrue(sqlite.statementBusy(statement) != 0)
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can execute statement and track changes`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE test (id INTEGER)")
            sqlite.exec(db, "INSERT INTO test VALUES (1)")
            assertEquals(1, sqlite.changes(db))
            sqlite.exec(db, "INSERT INTO test VALUES (2)")
            assertEquals(2, sqlite.totalChanges(db))
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can get last insert row id`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE test (id INTEGER PRIMARY KEY)")
            sqlite.exec(db, "INSERT INTO test VALUES (NULL)")
            assertTrue(sqlite.lastInsertRowId(db) > 0)
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can check autocommit status`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            assertTrue(sqlite.getAutocommit(db) != 0)
            sqlite.exec(db, "BEGIN")
            assertEquals(0, sqlite.getAutocommit(db))
            sqlite.exec(db, "COMMIT")
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can get database handle from statement`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            sqlite.prepareV2(db, "SELECT 1", 9, statementHolder)
            val statement = statementHolder[0]
            try {
                assertEquals(db, sqlite.databaseHandle(statement))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can check database read only`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            assertTrue(sqlite.databaseReadOnly(db, "main") >= 0)
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can get error code and message`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "INVALID SQL")
            assertTrue(sqlite.errorCode(db) != SQL_OK)
            val message = sqlite.errorMessage(db)
            assertNotNull(message)
            assertTrue(message.isNotEmpty())
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can get extended error code`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.extendedResultCodes(db, 1)
            sqlite.exec(db, "INVALID SQL")
            assertTrue(sqlite.extendedErrorCode(db) != SQL_OK)
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can set busy timeout`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.busyTimeout(db, 1000))
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can get transaction state`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val initialState = sqlite.transactionState(db)
            assertTrue(initialState >= 0)
            sqlite.exec(db, "CREATE TABLE IF NOT EXISTS test (id INTEGER)")
            sqlite.exec(db, "BEGIN")
            sqlite.exec(db, "INSERT INTO test VALUES (1)")
            val txState = sqlite.transactionState(db)
            assertTrue(txState > 0, "Expected transaction state > 0, got $txState")
            sqlite.exec(db, "COMMIT")
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can work with blobs`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE test (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO test VALUES (1, zeroblob(10))")
            val blobHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.blobOpen(db, "main", "test", "data", 1, 1, blobHolder))
            val blob = blobHolder[0]
            try {
                assertEquals(10, sqlite.blobBytes(blob))
                val writeData = byteArrayOf(1, 2, 3, 4, 5)
                assertEquals(SQL_OK, sqlite.blobWrite(blob, 0, writeData, 0, writeData.size))
                val readData = ByteArray(5)
                assertEquals(SQL_OK, sqlite.blobRead(blob, 0, readData, 0, readData.size))
                assertEquals(writeData.toList(), readData.toList())
            } finally {
                sqlite.blobClose(blob)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `closing writable blob propagates commit hook`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "blob-hook.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        var commits = 0
        var rollbacks = 0
        val listener = object : SQLCommitListener {
            override fun onCommit(): Int {
                commits++
                return 0
            }

            override fun onRollback() {
                rollbacks++
            }
        }
        try {
            sqlite.exec(db, "CREATE TABLE test (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO test VALUES (1, zeroblob(1))")
            assertEquals(SQL_OK, sqlite.commitHook(db, true, listener))
            val blobHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.blobOpen(db, "main", "test", "data", 1, 1, blobHolder))
            assertEquals(SQL_OK, sqlite.blobWrite(blobHolder[0], 0, byteArrayOf(1), 0, 1))
            assertEquals(SQL_OK, sqlite.blobClose(blobHolder[0]))
            assertEquals(1, commits)
            assertEquals(0, rollbacks)
        } finally {
            sqlite.commitHook(db, false, null)
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can reopen blob`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE test (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO test VALUES (1, zeroblob(10))")
            sqlite.exec(db, "INSERT INTO test VALUES (2, zeroblob(10))")
            val blobHolder = LongArray(1)
            sqlite.blobOpen(db, "main", "test", "data", 1, 1, blobHolder)
            val blob = blobHolder[0]
            try {
                assertEquals(SQL_OK, sqlite.blobReopen(blob, 2))
            } finally {
                sqlite.blobClose(blob)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can set wal auto checkpoint`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "PRAGMA journal_mode=WAL")
            assertEquals(SQL_OK, sqlite.walAutoCheckpoint(db, 1000))
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can perform wal checkpoint`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "PRAGMA journal_mode=WAL")
            assertEquals(SQL_OK, sqlite.walCheckpointV2(db, null, 0))
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can get memory used`() {
        assertTrue(sqlite.memoryUsed() >= 0)
    }

    @Test
    fun `can get soft heap limit`() {
        assertTrue(sqlite.softHeapLimit64() >= 0)
    }

    @Test
    fun `can get hard heap limit`() {
        assertTrue(sqlite.hardHeapLimit64() >= 0)
    }

    @Test
    fun `can get keyword count`() {
        assertTrue(sqlite.keywordCount() > 0)
    }

    @Test
    fun `gitCommit returns non-empty string`() {
        val commit = sqlite.gitCommit()
        assertNotNull(commit)
        assertTrue(commit.isNotEmpty())
    }

    @Test
    fun `can get column value`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            sqlite.prepareV2(db, "SELECT 42", 10, statementHolder)
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertTrue(sqlite.columnValue(statement, 0) != 0L)
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can duplicate and free value`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            sqlite.prepareV2(db, "SELECT 42", 10, statementHolder)
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(statement))
                val value = sqlite.columnValue(statement, 0)
                val dup = sqlite.valueDup(value)
                assertTrue(dup != 0L)
                sqlite.valueFree(dup)
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can check value from bind`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                sqlite.bindInt(statement, 1, 42)
                assertEquals(SQL_ROW, sqlite.step(statement))
                val value = sqlite.columnValue(statement, 0)
                assertTrue(sqlite.valueFromBind(value) != 0)
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can get database status`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val holder = IntArray(2)
            assertEquals(SQL_OK, sqlite.databaseStatus(db, 0, false, holder))
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can get statement status`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            sqlite.prepareV2(db, "SELECT 1", 9, statementHolder)
            val statement = statementHolder[0]
            try {
                sqlite.statementStatus(statement, 1, false)
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can release memory`() {
        sqlite.releaseMemory(1024)
    }

    @Test
    fun `can release database memory`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.databaseReleaseMemory(db)
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `can enable trace`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.traceV2(db, 0)
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `isInterrupted returns zero for fresh database`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            assertEquals(0, sqlite.isInterrupted(db))
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `interrupt sets interrupted flag`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.interrupt(db)
            assertTrue(sqlite.isInterrupted(db) != 0)
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `interrupt flag is cleared after completion`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.interrupt(db)
            assertTrue(sqlite.isInterrupted(db) != 0)
            sqlite.exec(db, "SELECT 1")
            assertEquals(0, sqlite.isInterrupted(db))
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `interrupt does not affect other database connections`() {
        val dbHolder1 = LongArray(1)
        val dbHolder2 = LongArray(1)
        sqlite.openV2(File(tempDir, "test1.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder1)
        sqlite.openV2(File(tempDir, "test2.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder2)
        val db1 = dbHolder1[0]
        val db2 = dbHolder2[0]
        try {
            sqlite.interrupt(db1)
            assertTrue(sqlite.isInterrupted(db1) != 0)
            assertEquals(0, sqlite.isInterrupted(db2))
        } finally {
            sqlite.closeV2(db1)
            sqlite.closeV2(db2)
        }
    }

    @Test
    fun `interrupt can be called multiple times`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.interrupt(db)
            sqlite.interrupt(db)
            assertTrue(sqlite.isInterrupted(db) != 0)
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `interrupt from another thread sets flag`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            assertEquals(0, sqlite.isInterrupted(db))
            val latch = CountDownLatch(1)
            val thread = Thread {
                sqlite.interrupt(db)
                latch.countDown()
            }
            thread.start()
            latch.await()
            assertTrue(sqlite.isInterrupted(db) != 0)
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `interrupt clears after step completes`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.interrupt(db)
            assertTrue(sqlite.isInterrupted(db) != 0)
            val statementHolder = LongArray(1)
            val sql = "SELECT 1"
            sqlite.prepareV2(db, sql, sql.length, statementHolder)
            val statement = statementHolder[0]
            try {
                sqlite.step(statement)
            } finally {
                sqlite.finalize(statement)
            }
            assertEquals(0, sqlite.isInterrupted(db), "Interrupt flag should be cleared after step")
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `blobRead rejects out of bounds offset`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE test (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO test VALUES (1, zeroblob(10))")
            val blobHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.blobOpen(db, "main", "test", "data", 1, 0, blobHolder))
            val blob = blobHolder[0]
            try {
                val buffer = ByteArray(5)
                assertFailsWith<IndexOutOfBoundsException> {
                    sqlite.blobRead(blob, 0, buffer, 3, 5)
                }
            } finally {
                sqlite.blobClose(blob)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `blobRead rejects negative offset`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE test (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO test VALUES (1, zeroblob(10))")
            val blobHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.blobOpen(db, "main", "test", "data", 1, 0, blobHolder))
            val blob = blobHolder[0]
            try {
                val buffer = ByteArray(5)
                assertFailsWith<IndexOutOfBoundsException> {
                    sqlite.blobRead(blob, 0, buffer, -1, 5)
                }
            } finally {
                sqlite.blobClose(blob)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `blobWrite rejects out of bounds offset`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE test (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO test VALUES (1, zeroblob(10))")
            val blobHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.blobOpen(db, "main", "test", "data", 1, 1, blobHolder))
            val blob = blobHolder[0]
            try {
                val buffer = byteArrayOf(1, 2, 3)
                assertFailsWith<IndexOutOfBoundsException> {
                    sqlite.blobWrite(blob, 0, buffer, 2, 3)
                }
            } finally {
                sqlite.blobClose(blob)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `blobWrite rejects negative length`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE test (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO test VALUES (1, zeroblob(10))")
            val blobHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.blobOpen(db, "main", "test", "data", 1, 1, blobHolder))
            val blob = blobHolder[0]
            try {
                val buffer = byteArrayOf(1, 2, 3)
                assertFailsWith<IllegalArgumentException> {
                    sqlite.blobWrite(blob, 0, buffer, 0, -1)
                }
            } finally {
                sqlite.blobClose(blob)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `blobRead rejects length exceeding array size`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE test (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO test VALUES (1, zeroblob(10))")
            val blobHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.blobOpen(db, "main", "test", "data", 1, 0, blobHolder))
            val blob = blobHolder[0]
            try {
                val buffer = ByteArray(0)
                assertFailsWith<IndexOutOfBoundsException> {
                    sqlite.blobRead(blob, 0, buffer, 0, 1)
                }
            } finally {
                sqlite.blobClose(blob)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `blobWrite rejects length exceeding array size`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE test (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO test VALUES (1, zeroblob(10))")
            val blobHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.blobOpen(db, "main", "test", "data", 1, 1, blobHolder))
            val blob = blobHolder[0]
            try {
                val buffer = ByteArray(2)
                assertFailsWith<IndexOutOfBoundsException> {
                    sqlite.blobWrite(blob, 0, buffer, 0, 5)
                }
            } finally {
                sqlite.blobClose(blob)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `closeV2 cleans up commit hook context`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        val listener = object : SQLCommitListener {
            override fun onCommit(): Int = 0

            override fun onRollback() = Unit
        }
        assertEquals(SQL_OK, sqlite.commitHook(db, true, listener))
        assertEquals(SQL_OK, sqlite.closeV2(db))
    }

    @Test
    fun `closeV2 succeeds without commit hook`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        assertEquals(SQL_OK, sqlite.closeV2(db))
    }

    @Test
    fun `bindRow with string`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_OK, sqlite.bindRow(statement, arrayOf("hello")))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals("hello", sqlite.columnText(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindRow with int`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_OK, sqlite.bindRow(statement, arrayOf(42)))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(42, sqlite.columnInt(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindRow with null`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_OK, sqlite.bindRow(statement, arrayOf(null)))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(SQL_NULL, sqlite.columnType(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindRow with long`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_OK, sqlite.bindRow(statement, arrayOf(Long.MAX_VALUE)))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(Long.MAX_VALUE, sqlite.columnInt64(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindRow with double`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_OK, sqlite.bindRow(statement, arrayOf(3.14)))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(3.14, sqlite.columnDouble(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindRow with blob`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                val blob = byteArrayOf(1, 2, 3)
                assertEquals(SQL_OK, sqlite.bindRow(statement, arrayOf(blob)))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(blob.toList(), sqlite.columnBlob(statement, 0)!!.toList())
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindRow with empty args`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT 1".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_OK, sqlite.bindRow(statement, emptyArray()))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals(1, sqlite.columnInt(statement, 0))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindRow with mixed types`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?, ?, ?, ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                assertEquals(SQL_OK, sqlite.bindRow(statement, arrayOf<Any?>("text", 42, 3.14, null)))
                assertEquals(SQL_ROW, sqlite.step(statement))
                assertEquals("text", sqlite.columnText(statement, 0))
                assertEquals(42, sqlite.columnInt(statement, 1))
                assertEquals(3.14, sqlite.columnDouble(statement, 2))
                assertEquals(SQL_NULL, sqlite.columnType(statement, 3))
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindRow throws on unsupported type`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length + 1, statementHolder) }
            val statement = statementHolder[0]
            try {
                assertFailsWith<IllegalArgumentException> {
                    sqlite.bindRow(statement, arrayOf<Any>(Any()))
                }
            } finally {
                sqlite.finalize(statement)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindRow in batch insert`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE t (id INTEGER, name TEXT)")
            val sql = "INSERT INTO t VALUES (?, ?)"
            val statementHolder = LongArray(1)
            sqlite.prepareV2(db, sql, sql.length + 1, statementHolder)
            val statement = statementHolder[0]
            try {
                for (i in 1..3) {
                    sqlite.reset(statement)
                    sqlite.clearBindings(statement)
                    assertEquals(SQL_OK, sqlite.bindRow(statement, arrayOf<Any?>(i, "name$i")))
                    sqlite.step(statement)
                }
            } finally {
                sqlite.finalize(statement)
            }
            val selectSql = "SELECT COUNT(*) FROM t"
            sqlite.prepareV2(db, selectSql, selectSql.length + 1, statementHolder)
            val selectStmt = statementHolder[0]
            try {
                assertEquals(SQL_ROW, sqlite.step(selectStmt))
                assertEquals(3, sqlite.columnInt(selectStmt, 0))
            } finally {
                sqlite.finalize(selectStmt)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `newDatabaseHandle returns handle with correct pointer`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val handle = sqlite.newDatabaseHandle(db)
            assertEquals(db, handle.pointer)
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `newStatementHandle returns handle with correct pointer`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT 1".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val ptr = statementHolder[0]
            try {
                val handle = sqlite.newStatementHandle(ptr)
                assertEquals(ptr, handle.pointer)
            } finally {
                sqlite.finalize(ptr)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `newBlobHandle returns handle with correct pointer`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE t (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO t VALUES (1, zeroblob(4))")
            val blobHolder = LongArray(1)
            sqlite.blobOpen(db, "main", "t", "data", 1, 1, blobHolder)
            val ptr = blobHolder[0]
            try {
                val handle = sqlite.newBlobHandle(ptr)
                assertEquals(ptr, handle.pointer)
            } finally {
                sqlite.blobClose(ptr)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `prepareV2 with DatabaseHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        val dbHandle = sqlite.newDatabaseHandle(db)
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT 1"
            assertEquals(SQL_OK, sqlite.prepareV2(dbHandle, sql, sql.length, statementHolder))
            assertTrue(statementHolder[0] > 0L)
            sqlite.finalize(statementHolder[0])
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `step and finalize with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        val dbHandle = sqlite.newDatabaseHandle(db)
        try {
            val statementHolder = LongArray(1)
            val sql = "SELECT 42"
            sqlite.prepareV2(dbHandle, sql, sql.length, statementHolder)
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                assertEquals(SQL_ROW, sqlite.step(stmtHandle))
                assertEquals(42, sqlite.columnInt(stmtHandle, 0))
            } finally {
                assertEquals(SQL_OK, sqlite.finalize(stmtHandle))
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindText with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                assertEquals(SQL_OK, sqlite.bindText(stmtHandle, 1, "hello"))
                assertEquals(SQL_ROW, sqlite.step(stmtHandle))
                assertEquals("hello", sqlite.columnText(stmtHandle, 0))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindInt with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                assertEquals(SQL_OK, sqlite.bindInt(stmtHandle, 1, 99))
                assertEquals(SQL_ROW, sqlite.step(stmtHandle))
                assertEquals(99, sqlite.columnInt(stmtHandle, 0))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindInt64 with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                assertEquals(SQL_OK, sqlite.bindInt64(stmtHandle, 1, Long.MAX_VALUE))
                assertEquals(SQL_ROW, sqlite.step(stmtHandle))
                assertEquals(Long.MAX_VALUE, sqlite.columnInt64(stmtHandle, 0))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindDouble with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                assertEquals(SQL_OK, sqlite.bindDouble(stmtHandle, 1, 2.718))
                assertEquals(SQL_ROW, sqlite.step(stmtHandle))
                assertEquals(2.718, sqlite.columnDouble(stmtHandle, 0))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindNull with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                assertEquals(SQL_OK, sqlite.bindNull(stmtHandle, 1))
                assertEquals(SQL_ROW, sqlite.step(stmtHandle))
                assertEquals(SQL_NULL, sqlite.columnType(stmtHandle, 0))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindBlob with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?, ?".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                val data = byteArrayOf(1, 2, 3)
                assertFailsWith<IndexOutOfBoundsException> {
                    sqlite.bindBlob(stmtHandle, 1, data, -1)
                }
                assertFailsWith<IndexOutOfBoundsException> {
                    sqlite.bindBlob(stmtHandle, 1, data, data.size + 1)
                }
                assertEquals(SQL_OK, sqlite.bindBlob(stmtHandle, 1, data, data.size))
                assertEquals(SQL_OK, sqlite.bindBlob(stmtHandle, 2, byteArrayOf(), 0))
                assertEquals(SQL_ROW, sqlite.step(stmtHandle))
                assertEquals(SQL_BLOB, sqlite.columnType(stmtHandle, 0))
                assertEquals(SQL_BLOB, sqlite.columnType(stmtHandle, 1))
                assertContentEquals(byteArrayOf(), sqlite.columnBlob(stmtHandle, 1))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindZeroBlob with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                assertEquals(SQL_OK, sqlite.bindZeroBlob(stmtHandle, 1, 8))
                assertEquals(SQL_ROW, sqlite.step(stmtHandle))
                assertEquals(SQL_BLOB, sqlite.columnType(stmtHandle, 0))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindParameterCount with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?, ?".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                assertEquals(2, sqlite.bindParameterCount(stmtHandle))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `bindParameterIndex with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT :val".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                assertEquals(1, sqlite.bindParameterIndex(stmtHandle, ":val"))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `clearBindings with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                sqlite.bindInt(stmtHandle, 1, 7)
                assertEquals(SQL_OK, sqlite.clearBindings(stmtHandle))
                assertEquals(SQL_ROW, sqlite.step(stmtHandle))
                assertEquals(SQL_NULL, sqlite.columnType(stmtHandle, 0))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `reset with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT 1".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                sqlite.step(stmtHandle)
                assertEquals(SQL_OK, sqlite.reset(stmtHandle))
                assertEquals(SQL_ROW, sqlite.step(stmtHandle))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `resetAndClearBindings with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                sqlite.bindInt(stmtHandle, 1, 5)
                sqlite.step(stmtHandle)
                assertEquals(SQL_OK, sqlite.resetAndClearBindings(stmtHandle))
                assertEquals(SQL_ROW, sqlite.step(stmtHandle))
                assertEquals(SQL_NULL, sqlite.columnType(stmtHandle, 0))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `columnCount with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT 1 AS a, 2 AS b, 3 AS c".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                assertEquals(3, sqlite.columnCount(stmtHandle))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `columnName with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT 1 AS myCol".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                assertEquals("myCol", sqlite.columnName(stmtHandle, 0))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `columnBlob with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT ?".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                val data = byteArrayOf(7, 8, 9)
                sqlite.bindBlob(stmtHandle, 1, data, data.size)
                assertEquals(SQL_ROW, sqlite.step(stmtHandle))
                assertEquals(data.toList(), sqlite.columnBlob(stmtHandle, 0)!!.toList())
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `statementBusy and statementReadOnly with StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT 1".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                assertEquals(0, sqlite.statementBusy(stmtHandle))
                assertTrue(sqlite.statementReadOnly(stmtHandle) != 0)
                sqlite.step(stmtHandle)
                assertTrue(sqlite.statementBusy(stmtHandle) != 0)
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `databaseHandle from StatementHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            val statementHolder = LongArray(1)
            "SELECT 1".let { sqlite.prepareV2(db, it, it.length, statementHolder) }
            val stmtHandle = sqlite.newStatementHandle(statementHolder[0])
            try {
                assertEquals(db, sqlite.databaseHandle(stmtHandle))
            } finally {
                sqlite.finalize(stmtHandle)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `blobOpen with DatabaseHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        val dbHandle = sqlite.newDatabaseHandle(db)
        try {
            sqlite.exec(db, "CREATE TABLE t (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO t VALUES (1, zeroblob(8))")
            val blobHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.blobOpen(dbHandle, "main", "t", "data", 1, 1, blobHolder))
            assertTrue(blobHolder[0] > 0L)
            sqlite.blobClose(blobHolder[0])
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `blobBytes with BlobHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE t (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO t VALUES (1, zeroblob(12))")
            val blobHolder = LongArray(1)
            sqlite.blobOpen(db, "main", "t", "data", 1, 0, blobHolder)
            val blobHandle = sqlite.newBlobHandle(blobHolder[0])
            try {
                assertEquals(12, sqlite.blobBytes(blobHandle))
            } finally {
                sqlite.blobClose(blobHandle.pointer)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `blobWrite and blobRead with BlobHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE t (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO t VALUES (1, zeroblob(5))")
            val blobHolder = LongArray(1)
            sqlite.blobOpen(db, "main", "t", "data", 1, 1, blobHolder)
            val blobHandle = sqlite.newBlobHandle(blobHolder[0])
            try {
                val src = byteArrayOf(10, 20, 30, 40, 50)
                assertEquals(SQL_OK, sqlite.blobWrite(blobHandle, 0, src, 0, src.size))
                val dst = ByteArray(5)
                assertEquals(SQL_OK, sqlite.blobRead(blobHandle, 0, dst, 0, dst.size))
                assertEquals(src.toList(), dst.toList())
            } finally {
                sqlite.blobClose(blobHandle.pointer)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `blobReopen with BlobHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE t (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO t VALUES (1, zeroblob(4))")
            sqlite.exec(db, "INSERT INTO t VALUES (2, zeroblob(4))")
            val blobHolder = LongArray(1)
            sqlite.blobOpen(db, "main", "t", "data", 1, 1, blobHolder)
            val blobHandle = sqlite.newBlobHandle(blobHolder[0])
            try {
                assertEquals(SQL_OK, sqlite.blobReopen(blobHandle, 2))
            } finally {
                sqlite.blobClose(blobHandle.pointer)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `blobClose with BlobHandle`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            sqlite.exec(db, "CREATE TABLE t (id INTEGER PRIMARY KEY, data BLOB)")
            sqlite.exec(db, "INSERT INTO t VALUES (1, zeroblob(4))")
            val blobHolder = LongArray(1)
            sqlite.blobOpen(db, "main", "t", "data", 1, 0, blobHolder)
            val blobHandle = sqlite.newBlobHandle(blobHolder[0])
            assertEquals(SQL_OK, sqlite.blobClose(blobHandle))
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `allocateSecret then freeSecret does not throw`() {
        val pointer = sqlite.allocateSecret(KEY_SIZE)
        assertTrue(pointer != 0L)
        sqlite.freeSecret(pointer, KEY_SIZE)
    }

    @Test
    fun `allocateSecret rejects non-positive size`() {
        assertFailsWith<IllegalArgumentException> { sqlite.allocateSecret(0) }
    }

    @Test
    fun `freeSecret tolerates a zero pointer`() {
        sqlite.freeSecret(0L, KEY_SIZE)
    }

    @Test
    fun `storeSecret then keyConventionallyAt opens a database created with keyConventionally`() {
        val key = ByteArray(KEY_SIZE) { 0x11 }
        val dbPath = File(tempDir, "keyed.db").absolutePath
        val dbHolder = LongArray(1)
        sqlite.openV2(dbPath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.keyConventionally(db, key, key.size))
            sqlite.exec(db, "CREATE TABLE t (id INTEGER PRIMARY KEY)")
            sqlite.exec(db, "INSERT INTO t VALUES (1)")
        } finally {
            sqlite.closeV2(db)
        }

        val pointer = sqlite.allocateSecret(KEY_SIZE)
        try {
            sqlite.storeSecret(pointer, KEY_SIZE, key, key.size)
            val reopenHolder = LongArray(1)
            sqlite.openV2(dbPath, SQL_OPEN_READWRITE_OR_CREATE, reopenHolder)
            val reopened = reopenHolder[0]
            try {
                assertEquals(SQL_OK, sqlite.keyConventionallyAt(reopened, pointer, KEY_SIZE))
                assertEquals(SQL_OK, sqlite.exec(reopened, "SELECT * FROM t"))
            } finally {
                sqlite.closeV2(reopened)
            }
        } finally {
            sqlite.freeSecret(pointer, KEY_SIZE)
        }
        assertTrue(key.all { it == 0x11.toByte() })
    }

    @Test
    fun `storeSecret rejects a length greater than capacity`() {
        val pointer = sqlite.allocateSecret(KEY_SIZE)
        try {
            assertFailsWith<IndexOutOfBoundsException> {
                sqlite.storeSecret(pointer, KEY_SIZE, ByteArray(KEY_SIZE + 1), KEY_SIZE + 1)
            }
        } finally {
            sqlite.freeSecret(pointer, KEY_SIZE)
        }
    }

    @Test
    fun `storeSecret rejects a length greater than its source`() {
        val pointer = sqlite.allocateSecret(KEY_SIZE)
        try {
            assertFailsWith<IndexOutOfBoundsException> {
                sqlite.storeSecret(pointer, KEY_SIZE, ByteArray(1), 2)
            }
        } finally {
            sqlite.freeSecret(pointer, KEY_SIZE)
        }
    }

    @Test
    fun `rawKeyAt behaves identically to keyConventionallyAt`() {
        val key = ByteArray(KEY_SIZE) { 0x22 }
        val dbPath = File(tempDir, "rawkeyed.db").absolutePath
        val dbHolder = LongArray(1)
        sqlite.openV2(dbPath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        val pointer = sqlite.allocateSecret(KEY_SIZE)
        try {
            sqlite.storeSecret(pointer, KEY_SIZE, key, key.size)
            assertEquals(SQL_OK, sqlite.rawKeyAt(db, pointer, KEY_SIZE))
            sqlite.exec(db, "CREATE TABLE t (id INTEGER PRIMARY KEY)")
        } finally {
            sqlite.closeV2(db)
            sqlite.freeSecret(pointer, KEY_SIZE)
        }
    }

    @Test
    fun `keyConventionallyAt requires a 32 byte key`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        val pointer = sqlite.allocateSecret(1)
        try {
            assertFailsWith<IllegalArgumentException> { sqlite.keyConventionallyAt(db, pointer, 1) }
        } finally {
            sqlite.closeV2(db)
            sqlite.freeSecret(pointer, 1)
        }
    }

    @Test
    fun `raw key byte array size must match its declared length`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            assertFailsWith<IllegalArgumentException> {
                sqlite.keyConventionally(db, ByteArray(1), KEY_SIZE)
            }
            assertFailsWith<IllegalArgumentException> {
                sqlite.rawKey(db, ByteArray(1), KEY_SIZE)
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `key and rekey reject invalid declared lengths without changing caller arrays`() {
        val dbHolder = LongArray(1)
        sqlite.openV2(File(tempDir, "test.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        val key = ByteArray(KEY_SIZE) { 0x55 }
        val original = key.copyOf()
        try {
            assertFailsWith<IndexOutOfBoundsException> {
                sqlite.key(db, key, -1)
            }
            assertFailsWith<IndexOutOfBoundsException> {
                sqlite.key(db, key, key.size + 1)
            }
            assertFailsWith<IndexOutOfBoundsException> {
                sqlite.rekey(db, key, -1)
            }
            assertFailsWith<IndexOutOfBoundsException> {
                sqlite.rekey(db, key, key.size + 1)
            }
            assertContentEquals(original, key)
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `key and rekey use copies without changing caller arrays`() {
        val dbPath = File(tempDir, "keyed.db").absolutePath
        val originalKey = ByteArray(KEY_SIZE) { 0x66 }
        val replacementKey = ByteArray(KEY_SIZE) { 0x77 }
        val originalKeySnapshot = originalKey.copyOf()
        val replacementKeySnapshot = replacementKey.copyOf()
        val dbHolder = LongArray(1)
        sqlite.openV2(dbPath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.key(db, originalKey, originalKey.size))
            assertContentEquals(originalKeySnapshot, originalKey)
            sqlite.exec(db, "CREATE TABLE t (id INTEGER PRIMARY KEY)")
            assertEquals(SQL_OK, sqlite.rekey(db, replacementKey, replacementKey.size))
            assertContentEquals(replacementKeySnapshot, replacementKey)
        } finally {
            sqlite.closeV2(db)
        }

        val reopenHolder = LongArray(1)
        sqlite.openV2(dbPath, SQL_OPEN_READWRITE_OR_CREATE, reopenHolder)
        val reopened = reopenHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.key(reopened, replacementKey, replacementKey.size))
            assertEquals(SQL_OK, sqlite.exec(reopened, "SELECT * FROM t"))
            assertContentEquals(replacementKeySnapshot, replacementKey)
        } finally {
            sqlite.closeV2(reopened)
        }
    }

    @Test
    fun `rekeyAt changes the key of an already keyed database`() {
        val originalKey = ByteArray(KEY_SIZE) { 0x33 }
        val newKey = ByteArray(KEY_SIZE) { 0x44 }
        val dbPath = File(tempDir, "rekeyed.db").absolutePath
        val dbHolder = LongArray(1)
        sqlite.openV2(dbPath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        val db = dbHolder[0]
        val newKeyPointer = sqlite.allocateSecret(KEY_SIZE)
        try {
            assertEquals(SQL_OK, sqlite.keyConventionally(db, originalKey, originalKey.size))
            sqlite.exec(db, "CREATE TABLE t (id INTEGER PRIMARY KEY)")
            sqlite.storeSecret(newKeyPointer, KEY_SIZE, newKey, newKey.size)
            assertEquals(SQL_OK, sqlite.rekeyAt(db, newKeyPointer, KEY_SIZE))
        } finally {
            sqlite.closeV2(db)
            sqlite.freeSecret(newKeyPointer, KEY_SIZE)
        }
        val reopenHolder = LongArray(1)
        sqlite.openV2(dbPath, SQL_OPEN_READWRITE_OR_CREATE, reopenHolder)
        val reopened = reopenHolder[0]
        try {
            assertEquals(SQL_OK, sqlite.key(reopened, newKey, newKey.size))
            assertEquals(SQL_OK, sqlite.exec(reopened, "SELECT * FROM t"))
        } finally {
            sqlite.closeV2(reopened)
        }
    }

    @Test
    fun `zero pointers produce unattached handles`() {
        assertNull(sqlite.newDatabaseHandle(0L).attachment)
        assertNull(sqlite.newStatementHandle(0L).attachment)
        assertNull(sqlite.newBlobHandle(0L).attachment)
    }

    @Test
    fun `scoped arena supports nested native string operations`() {
        assertEquals(1, sqlite.withScopedArena {
            sqlite.withScopedArena {
                val dbHolder = LongArray(1)
                assertEquals(
                    SQL_OK,
                    sqlite.openV2(File(tempDir, "scoped.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
                )
                try {
                    val statementHolder = LongArray(1)
                    assertEquals(SQL_OK, sqlite.prepareV2(dbHolder[0], "SELECT :value", 13, statementHolder))
                    try {
                        sqlite.bindParameterIndex(statementHolder[0], ":value")
                    } finally {
                        sqlite.finalize(statementHolder[0])
                    }
                } finally {
                    sqlite.closeV2(dbHolder[0])
                }
            }
        })
    }

    @Test
    fun `native status reset and named checkpoint paths`() {
        val dbHolder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(File(tempDir, "status.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        )
        val db = dbHolder[0]
        try {
            assertFailsWith<IndexOutOfBoundsException> {
                sqlite.databaseStatus(db, 0, false, IntArray(1))
            }
            assertEquals(SQL_OK, sqlite.databaseStatus(db, 0, true, IntArray(2)))
            assertEquals(SQL_OK, sqlite.walCheckpointV2(db, "main", 0))

            val statementHolder = LongArray(1)
            assertEquals(SQL_OK, sqlite.prepareV2(db, "SELECT 1", 8, statementHolder))
            try {
                assertTrue(sqlite.statementStatus(statementHolder[0], 1, true) >= 0)
                assertFailsWith<IllegalArgumentException> {
                    assertIs<INativeCursorWindowSQLite>(sqlite)
                        .fillCursorWindow(statementHolder[0], -1, 1, false)
                }
            } finally {
                sqlite.finalize(statementHolder[0])
            }
        } finally {
            sqlite.closeV2(db)
        }
    }

    @Test
    fun `secret APIs reject mismatched registered allocations`() {
        val pointer = sqlite.allocateSecret(1)
        try {
            assertFailsWith<IllegalArgumentException> { sqlite.freeSecret(pointer, 2) }
            assertFailsWith<IndexOutOfBoundsException> {
                sqlite.storeSecret(pointer, 2, byteArrayOf(1), 1)
            }

            val dbHolder = LongArray(1)
            assertEquals(
                SQL_OK,
                sqlite.openV2(File(tempDir, "secret.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
            )
            try {
                assertFailsWith<IllegalArgumentException> {
                    sqlite.keyConventionallyAt(dbHolder[0], pointer, KEY_SIZE)
                }
            } finally {
                sqlite.closeV2(dbHolder[0])
            }
        } finally {
            sqlite.freeSecret(pointer, 1)
        }
    }

    @Test
    fun `raw key accepts a correctly sized byte array`() {
        val dbHolder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(File(tempDir, "raw.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        )
        try {
            assertEquals(SQL_OK, sqlite.rawKey(dbHolder[0], ByteArray(KEY_SIZE), KEY_SIZE))
        } finally {
            sqlite.closeV2(dbHolder[0])
        }
    }
}
