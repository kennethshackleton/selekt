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

package com.bloomberg.selekt.cluster.internal

import com.bloomberg.selekt.SQL_OK
import com.bloomberg.selekt.SQL_ROW
import com.bloomberg.selekt.SQL_BUSY
import com.bloomberg.selekt.SQL_ERROR
import com.bloomberg.selekt.SQL_LOCKED
import com.bloomberg.selekt.SQL_INTERRUPT
import com.bloomberg.selekt.SQL_NOT_A_DATABASE
import com.bloomberg.selekt.SQL_PERM
import com.bloomberg.selekt.SQL_PROTOCOL
import com.bloomberg.selekt.SQL_READONLY
import com.bloomberg.selekt.cluster.internal.protocol.ReplicatedOperation
import com.bloomberg.selekt.cluster.internal.protocol.SchemaCommand
import com.bloomberg.selekt.cluster.internal.protocol.TransactionChangeset
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimAction
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimCommand
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimResult
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimStatus
import com.bloomberg.selekt.externalSQLiteSingleton
import com.google.protobuf.ByteString
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

internal class SqliteChangesetStateStoreTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    private val sqlite = externalSQLiteSingleton()
    private val generation = UUID.fromString("607d0f28-3d9d-4dcb-935f-c638eb1d13d3")

    @Test
    fun `schema and changeset failures share a fail-stop classification`() {
        listOf(SQL_PERM, SQL_READONLY, SQL_INTERRUPT, SQL_PROTOCOL, SQL_NOT_A_DATABASE).forEach { code ->
            assertTrue(isEnvironmentalSQLiteFailure(code), code.toString())
            assertTrue(isEnvironmentalSQLiteFailure(code or (7 shl 8)), code.toString())
        }
        listOf(SQL_ERROR, 19, 20, 23, 25).forEach { code ->
            assertFalse(isEnvironmentalSQLiteFailure(code), code.toString())
        }
    }

    @Test
    fun `changeset metadata deduplication and snapshot are durable`() {
        val database = temporaryDirectory.resolve("replica.db")
        val snapshot = temporaryDirectory.resolve("replica.snapshot")
        val store = SqliteChangesetStateStore(database, "cache", generation)
        val schema = operation(
            UUID.randomUUID(),
            SchemaCommand.newBuilder()
                .setExpectedSchemaVersion(0)
                .setTargetSchemaVersion(1)
                .setSql("CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
                .build()
        )
        assertContentEquals(ByteArray(0), store.apply(schema, AppliedPosition(1, 1)).deterministicResult)

        val requestId = UUID.randomUUID()
        val changeset = captureInsertChangeset(temporaryDirectory.resolve("source.db"))
        val mutation = operation(
            requestId,
            TransactionChangeset.newBuilder()
                .setChangeset(ByteString.copyFrom(changeset))
                .setDeterministicResult(ByteString.copyFromUtf8("published"))
                .setExpectedSchemaVersion(1)
                .setBaseAppliedTerm(1)
                .setBaseAppliedIndex(1)
                .build()
        )
        assertContentEquals(
            "published".toByteArray(),
            store.apply(mutation, AppliedPosition(1, 2)).deterministicResult
        )
        assertContentEquals(
            "published".toByteArray(),
            store.apply(mutation, AppliedPosition(1, 3)).deterministicResult
        )
        assertEquals("replicated", readValue(database))

        store.writeSnapshot(snapshot, AppliedPosition(1, 3))
        assertTrue(snapshot.toFile().length() > 0L)
        store.close()

        SqliteChangesetStateStore(database, "cache", generation).use { reopened ->
            assertEquals(AppliedPosition(1, 3), reopened.lastApplied)
            assertEquals(AppliedPosition(1, 3), reopened.restoreSnapshot(snapshot))
            assertContentEquals("published".toByteArray(), reopened.query(requestId.toBytes()))
        }
    }

    @Test
    fun `snapshot restore remains visible through an existing database connection`() {
        val database = temporaryDirectory.resolve("live-connection.db")
        val snapshot = temporaryDirectory.resolve("live-connection.snapshot")
        val store = SqliteChangesetStateStore(database, "cache", generation)
        var observer = 0L
        try {
            val schema = operation(
                UUID.randomUUID(),
                SchemaCommand.newBuilder()
                    .setExpectedSchemaVersion(0)
                    .setTargetSchemaVersion(1)
                    .setSql("CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
                    .build()
            )
            store.apply(schema, AppliedPosition(1, 1))
            store.writeSnapshot(snapshot, AppliedPosition(1, 1))
            applyClaim(store, 2, "owner", 100, 200)

            observer = open(database)
            assertEquals(1, scalarInt(observer, "SELECT count(*) FROM _selekt_cluster_work_claims"))

            assertEquals(AppliedPosition(1, 1), store.restoreSnapshot(snapshot))

            assertEquals(0, scalarInt(observer, "SELECT count(*) FROM _selekt_cluster_work_claims"))
        } finally {
            if (observer != 0L) {
                checkCode(sqlite.closeV2(observer))
            }
            store.close()
        }
    }

    @Test
    fun `failed snapshot restore refreshes the durable applied position`() {
        val database = temporaryDirectory.resolve("failed-restore.db")
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            applyClaim(store, 1, "owner", 100, 200)

            assertFailsWith<SQLiteStoreException> {
                store.restoreSnapshot(temporaryDirectory.resolve("missing.snapshot"))
            }

            assertEquals(AppliedPosition(1, 1), store.lastApplied)
            assertEquals(1, scalarInt(database, "SELECT count(*) FROM _selekt_cluster_work_claims"))
        }
    }

    @Test
    fun `expired work claims increment fencing tokens and reject stale completion`() {
        SqliteChangesetStateStore(temporaryDirectory.resolve("claims.db"), "cache", generation).use { store ->
            val first = applyClaim(store, 1, "owner-a", 100, 200)
            assertEquals(WorkClaimStatus.CLAIMED, first.status)
            assertEquals(1, first.fencingToken)

            val held = applyClaim(store, 2, "owner-b", 150, 250)
            assertEquals(WorkClaimStatus.HELD, held.status)
            assertEquals("owner-a", held.owner)

            val replacement = applyClaim(store, 3, "owner-b", 201, 300)
            assertEquals(WorkClaimStatus.CLAIMED, replacement.status)
            assertEquals(2, replacement.fencingToken)

            val stale = applyCompletion(store, 4, "owner-a", 1, 202)
            assertEquals(WorkClaimStatus.REJECTED, stale.status)
            val completed = applyCompletion(store, 5, "owner-b", 2, 203)
            assertEquals(WorkClaimStatus.COMPLETED, completed.status)
            assertContentEquals("value".toByteArray(), completed.completedValue.toByteArray())
        }
    }

    @Test
    fun `leader timestamp is monotonic and durable`() {
        val database = temporaryDirectory.resolve("leader-time.db")
        val backwards = workOperation(
            2,
            99,
            WorkClaimCommand.newBuilder()
                .setAction(WorkClaimAction.GET_OR_CLAIM)
                .setKey("other")
                .setOwner("other")
                .setLeaseDurationMillis(100)
                .build()
        )
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            applyClaim(store, 1, "owner", 100, 200)
            assertEquals(100, store.lastLeaderTimestampEpochMillis)

            // A backwards timestamp is judged identically everywhere, so it is recorded rather than halting.
            assertEquals(LEADER_TIMESTAMP_BACKWARDS, store.apply(backwards, AppliedPosition(1, 2)).deterministicError)
            assertEquals(AppliedPosition(1, 2), store.lastApplied)
            assertEquals(100, store.lastLeaderTimestampEpochMillis)
        }

        SqliteChangesetStateStore(database, "cache", generation).use { reopened ->
            assertEquals(100, reopened.lastLeaderTimestampEpochMillis)
            assertEquals(AppliedPosition(1, 2), reopened.lastApplied)
            assertEquals(0, scalarInt(database, "SELECT count(*) FROM _selekt_cluster_work_claims WHERE owner=X'6f74686572'"))
        }
    }

    @Test
    fun `request deduplication records retain only the configured index window`() {
        val database = temporaryDirectory.resolve("request-retention.db")
        val retention = ReplicatedStateRetention(requestEntries = 3, workClaimEntries = 100)
        SqliteChangesetStateStore(database, "cache", generation, retention = retention).use { store ->
            (1L..5L).forEach { index ->
                applyClaim(store, index, "owner", 100 + index, 200 + index)
            }

            assertEquals(3, scalarInt(database, "SELECT count(*) FROM _selekt_cluster_requests"))
            assertContentEquals(ByteArray(0), store.query(UUID(0, 1).toBytes()))
            assertTrue(store.query(UUID(0, 5).toBytes()).isNotEmpty())
        }
    }

    @Test
    fun `terminal and expired work claims are retained for a bounded index window`() {
        val database = temporaryDirectory.resolve("claim-retention.db")
        val retention = ReplicatedStateRetention(requestEntries = 100, workClaimEntries = 1)
        SqliteChangesetStateStore(database, "cache", generation, retention = retention).use { store ->
            applyClaim(store, 1, "owner", 100, 200, key = "released")
            applyRelease(store, 2, "owner", 1, 101, key = "released")
            applyClaim(store, 3, "owner", 102, 103, key = "expired")
            applyClaim(store, 4, "owner", 104, 1_000, key = "active")

            assertEquals(1, scalarInt(database, "SELECT count(*) FROM _selekt_cluster_work_claims"))
            assertEquals(
                1,
                scalarInt(
                    database,
                    "SELECT count(*) FROM _selekt_cluster_work_claims WHERE work_key=X'${"active".toByteArray().hex()}'"
                )
            )
        }
    }

    @Test
    fun `pruned work claims never reissue a fencing token`() {
        val database = temporaryDirectory.resolve("claim-fencing-floor.db")
        val retention = ReplicatedStateRetention(requestEntries = 100, workClaimEntries = 1)
        SqliteChangesetStateStore(database, "cache", generation, retention = retention).use { store ->
            assertEquals(1, applyClaim(store, 1, "owner-a", 100, 200).fencingToken)
            assertEquals(2, applyClaim(store, 2, "owner-b", 201, 300).fencingToken)
            assertEquals(WorkClaimStatus.RELEASED, applyRelease(store, 3, "owner-b", 2, 202).status)
            applyClaim(store, 4, "owner-c", 203, 1_000, key = "other")
            assertEquals(
                0,
                scalarInt(
                    database,
                    "SELECT count(*) FROM _selekt_cluster_work_claims WHERE work_key=X'${"artifact".toByteArray().hex()}'"
                )
            )

            val reclaimed = applyClaim(store, 5, "owner-a", 204, 400)
            assertEquals(WorkClaimStatus.CLAIMED, reclaimed.status)
            assertEquals(3, reclaimed.fencingToken)
        }
    }

    @Test
    fun `startup migrates durable leader timestamp metadata`() {
        val database = temporaryDirectory.resolve("leader-time-migration.db")
        val db = open(database)
        try {
            checkCode(
                sqlite.exec(
                    db,
                    "CREATE TABLE _selekt_cluster_metadata(" +
                        "singleton INTEGER PRIMARY KEY, cluster_id TEXT NOT NULL, " +
                        "database_generation_id BLOB NOT NULL, last_applied_term INTEGER NOT NULL, " +
                        "last_applied_index INTEGER NOT NULL, schema_version INTEGER NOT NULL, " +
                        "replication_format_version INTEGER NOT NULL);" +
                        "INSERT INTO _selekt_cluster_metadata VALUES(" +
                        "1, 'cache', X'${generation.toBytes().hex()}', 0, 0, 0, $REPLICATION_FORMAT_VERSION)"
                )
            )
        } finally {
            checkCode(sqlite.closeV2(db))
        }

        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            assertEquals(0, store.lastLeaderTimestampEpochMillis)
        }
        assertEquals(
            1,
            scalarInt(
                database,
                "SELECT count(*) FROM pragma_table_info('_selekt_cluster_metadata') " +
                    "WHERE name='last_leader_timestamp_epoch_millis'"
            )
        )
    }

    @Test
    fun `startup migrates work claim retention metadata`() {
        val database = temporaryDirectory.resolve("claim-retention-migration.db")
        val db = open(database)
        try {
            checkCode(
                sqlite.exec(
                    db,
                    "CREATE TABLE _selekt_cluster_metadata(" +
                        "singleton INTEGER PRIMARY KEY, cluster_id TEXT NOT NULL, " +
                        "database_generation_id BLOB NOT NULL, last_applied_term INTEGER NOT NULL, " +
                        "last_applied_index INTEGER NOT NULL, schema_version INTEGER NOT NULL, " +
                        "replication_format_version INTEGER NOT NULL);" +
                        "INSERT INTO _selekt_cluster_metadata VALUES(" +
                        "1, 'cache', X'${generation.toBytes().hex()}', 2, 7, 0, $REPLICATION_FORMAT_VERSION);" +
                        "CREATE TABLE _selekt_cluster_work_claims(" +
                        "work_key BLOB PRIMARY KEY, owner BLOB NOT NULL, fencing_token INTEGER NOT NULL, " +
                        "expires_at_epoch_millis INTEGER NOT NULL, completed_value BLOB);" +
                        "INSERT INTO _selekt_cluster_work_claims VALUES(X'6b6579', X'6f776e6572', 1, 100, NULL)"
                )
            )
        } finally {
            checkCode(sqlite.closeV2(db))
        }

        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            assertEquals(AppliedPosition(2, 7), store.lastApplied)
        }
        assertEquals(
            7,
            scalarInt(database, "SELECT last_updated_index FROM _selekt_cluster_work_claims")
        )
    }

    @Test
    fun `schema command rejects nullable primary key and rolls back`() {
        val database = temporaryDirectory.resolve("unsafe-schema.db")
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            val unsafe = operation(
                UUID.randomUUID(),
                SchemaCommand.newBuilder()
                    .setExpectedSchemaVersion(0)
                    .setTargetSchemaVersion(1)
                    .setSql("CREATE TABLE unsafe(id TEXT PRIMARY KEY, value TEXT)")
                    .build()
            )
            val rejection = store.apply(unsafe, AppliedPosition(1, 1))
            assertTrue(rejection.deterministicError.contains("primary-key column"))
            assertEquals(AppliedPosition(1, 1), store.lastApplied)
        }
        assertEquals(0, scalarInt(database, "SELECT count(*) FROM sqlite_schema WHERE name='unsafe'"))
        SqliteChangesetStateStore(database, "cache", generation).use { reopened ->
            assertEquals(AppliedPosition(1, 1), reopened.lastApplied)
        }
    }

    @Test
    fun `schema command permits rowid table without declared primary key`() {
        val database = temporaryDirectory.resolve("rowid-schema.db")
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            val schema = operation(
                UUID.randomUUID(),
                SchemaCommand.newBuilder()
                    .setExpectedSchemaVersion(0)
                    .setTargetSchemaVersion(1)
                    .setSql("CREATE TABLE cache_entries(value TEXT NOT NULL)")
                    .build()
            )
            assertContentEquals(
                ByteArray(0),
                store.apply(schema, AppliedPosition(1, 1)).deterministicResult
            )
        }
        assertEquals(1, scalarInt(database, "SELECT count(*) FROM sqlite_schema WHERE name='cache_entries'"))
    }

    @Test
    fun `startup rejects pre-existing nullable primary key schema`() {
        val database = temporaryDirectory.resolve("pre-existing-unsafe.db")
        val db = open(database)
        try {
            checkCode(sqlite.exec(db, "CREATE TABLE unsafe(id TEXT PRIMARY KEY, value TEXT)"))
        } finally {
            checkCode(sqlite.closeV2(db))
        }

        val failure = assertFailsWith<IllegalStateException> {
            SqliteChangesetStateStore(database, "cache", generation)
        }
        assertTrue(failure.message.orEmpty().contains("primary-key column"))
    }

    @Test
    fun `startup migrates request records to persist deterministic errors`() {
        val database = temporaryDirectory.resolve("request-migration.db")
        val db = open(database)
        try {
            checkCode(
                sqlite.exec(
                    db,
                    "CREATE TABLE _selekt_cluster_requests(" +
                        "request_id BLOB PRIMARY KEY, deterministic_result BLOB NOT NULL, " +
                        "applied_term INTEGER NOT NULL, applied_index INTEGER NOT NULL)"
                )
            )
        } finally {
            checkCode(sqlite.closeV2(db))
        }

        SqliteChangesetStateStore(database, "cache", generation).close()

        assertEquals(
            1,
            scalarInt(
                database,
                "SELECT count(*) FROM pragma_table_info('_selekt_cluster_requests') " +
                    "WHERE name='deterministic_error'"
            )
        )
    }

    @Test
    @Suppress("ThrowsCount")
    fun `busy retry policy handles extended busy and locked codes and stops at its bound`() {
        val delays = mutableListOf<Long>()
        var attempts = 0
        val policy = SQLiteBusyRetryPolicy(listOf(10, 20, 40)) { delays += it }

        val result = policy.execute {
            attempts += 1
            when (attempts) {
                1 -> throw SQLiteStoreException(SQL_BUSY, "busy")
                2 -> throw SQLiteStoreException(SQL_LOCKED or (1 shl 8), "locked")
                else -> "applied"
            }
        }

        assertEquals("applied", result)
        assertEquals(3, attempts)
        assertEquals(listOf(10L, 20L), delays)

        attempts = 0
        delays.clear()
        val exhausted = SQLiteBusyRetryPolicy(listOf(10, 20)) { delays += it }
        val failure = assertFailsWith<SQLiteStoreException> {
            exhausted.execute {
                attempts += 1
                throw SQLiteStoreException(SQL_BUSY, "still busy")
            }
        }
        assertEquals(SQL_BUSY, failure.code)
        assertEquals(3, attempts)
        assertEquals(listOf(10L, 20L), delays)

        attempts = 0
        assertFailsWith<SQLiteStoreException> {
            policy.execute {
                attempts += 1
                throw SQLiteStoreException(SQL_ERROR, "not retryable")
            }
        }
        assertEquals(1, attempts)
        assertFailsWith<IllegalArgumentException> { SQLiteBusyRetryPolicy(listOf(0)) }
    }

    @Test
    fun `apply and record rejection retry a busy write transaction`() {
        val database = temporaryDirectory.resolve("busy-retry.db")
        var blocker = 0L
        val delays = mutableListOf<Long>()
        val retryPolicy = SQLiteBusyRetryPolicy {
            delays += it
            checkCode(sqlite.exec(blocker, "ROLLBACK"))
        }
        val store = SqliteChangesetStateStore(
            database,
            "cache",
            generation,
            busyTimeoutMillis = 1,
            busyRetryPolicy = retryPolicy
        )
        blocker = open(database)
        try {
            val operation = workOperation(
                1,
                100,
                WorkClaimCommand.newBuilder()
                    .setAction(WorkClaimAction.GET_OR_CLAIM)
                    .setKey("artifact")
                    .setOwner("owner")
                    .setLeaseDurationMillis(100)
                    .build()
            )

            checkCode(sqlite.exec(blocker, "BEGIN IMMEDIATE"))
            val applied = store.apply(operation, AppliedPosition(1, 1))
            assertTrue(applied.deterministicError.isEmpty())
            assertEquals(AppliedPosition(1, 1), store.lastApplied)

            checkCode(sqlite.exec(blocker, "BEGIN IMMEDIATE"))
            val rejected = store.recordRejection(
                workOperation(2, 101, WorkClaimCommand.newBuilder().build()),
                AppliedPosition(1, 2),
                "invalid"
            )
            assertEquals("invalid", rejected.deterministicError)
            assertEquals(AppliedPosition(1, 2), store.lastApplied)
            assertEquals(listOf(10L, 10L), delays)
        } finally {
            runCatching { sqlite.exec(blocker, "ROLLBACK") }
            checkCode(sqlite.closeV2(blocker))
            store.close()
        }
    }

    @Test
    fun `busy failure after bounded retries does not advance durable applied position`() {
        val database = temporaryDirectory.resolve("busy.db")
        val store = SqliteChangesetStateStore(
            database,
            "cache",
            generation,
            busyTimeoutMillis = 1,
            busyRetryPolicy = SQLiteBusyRetryPolicy(listOf(1, 2)) {}
        )
        val blocker = open(database)
        try {
            checkCode(sqlite.exec(blocker, "BEGIN IMMEDIATE"))
            val operation = workOperation(
                1,
                100,
                WorkClaimCommand.newBuilder()
                    .setAction(WorkClaimAction.GET_OR_CLAIM)
                    .setKey("artifact")
                    .setOwner("owner")
                    .setLeaseDurationMillis(100)
                    .build()
            )
            val failure = assertFailsWith<SQLiteStoreException> {
                store.apply(operation, AppliedPosition(1, 1))
            }
            assertEquals(SQL_BUSY, failure.code and 0xff)
            assertEquals(AppliedPosition(0, 0), store.lastApplied)

            checkCode(sqlite.exec(blocker, "ROLLBACK"))
            val applied = store.apply(operation, AppliedPosition(1, 1))
            assertTrue(applied.deterministicError.isEmpty())
            assertEquals(AppliedPosition(1, 1), store.lastApplied)
        } finally {
            runCatching { sqlite.exec(blocker, "ROLLBACK") }
            checkCode(sqlite.closeV2(blocker))
            store.close()
        }
    }

    @Test
    fun `changeset conflict is durably rejected and does not stop later operations`() {
        val database = temporaryDirectory.resolve("conflict.db")
        val store = SqliteChangesetStateStore(database, "cache", generation)
        val schema = operation(
            UUID.randomUUID(),
            SchemaCommand.newBuilder()
                .setExpectedSchemaVersion(0)
                .setTargetSchemaVersion(1)
                .setSql("CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
                .build()
        )
        store.apply(schema, AppliedPosition(1, 1))
        val changeset = captureInsertChangeset(temporaryDirectory.resolve("conflict-source.db"))
        fun mutation(requestId: UUID, baseAppliedIndex: Long) = operation(
            requestId,
            TransactionChangeset.newBuilder()
                .setChangeset(ByteString.copyFrom(changeset))
                .setExpectedSchemaVersion(1)
                .setBaseAppliedTerm(1)
                .setBaseAppliedIndex(baseAppliedIndex)
                .build()
        )
        store.apply(mutation(UUID.randomUUID(), 1), AppliedPosition(1, 2))

        val rejectedRequest = UUID.randomUUID()
        val rejectedMutation = mutation(rejectedRequest, 2)
        val rejection = store.apply(rejectedMutation, AppliedPosition(1, 3))
        assertTrue(rejection.deterministicError.contains("conflicts"))
        assertEquals(AppliedPosition(1, 3), store.lastApplied)
        val repeated = store.apply(rejectedMutation, AppliedPosition(1, 4))
        assertEquals(rejection.deterministicError, repeated.deterministicError)
        store.close()

        SqliteChangesetStateStore(database, "cache", generation).use { reopened ->
            assertEquals(AppliedPosition(1, 4), reopened.lastApplied)
            assertEquals("replicated", readValue(database))
        }
    }

    @Test
    fun `changeset based on an older applied position is durably rejected`() {
        val database = temporaryDirectory.resolve("stale-base-target.db")
        val changeset = captureInsertChangeset(temporaryDirectory.resolve("stale-base-source.db"))
        val requestId = UUID.randomUUID()
        val mutation = operation(
            requestId,
            TransactionChangeset.newBuilder()
                .setChangeset(ByteString.copyFrom(changeset))
                .setExpectedSchemaVersion(1)
                .setBaseAppliedTerm(1)
                .setBaseAppliedIndex(1)
                .build()
        )
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            val schema = operation(
                UUID.randomUUID(),
                SchemaCommand.newBuilder()
                    .setExpectedSchemaVersion(0)
                    .setTargetSchemaVersion(1)
                    .setSql("CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
                    .build()
            )
            store.apply(schema, AppliedPosition(1, 1))
            applyClaim(store, 2, "owner", 100, 200)

            val rejection = store.apply(mutation, AppliedPosition(1, 3))

            assertTrue(rejection.deterministicError.contains("base position"))
            assertEquals(AppliedPosition(1, 3), store.lastApplied)
            assertEquals(0, scalarInt(database, "SELECT count(*) FROM cache_entries"))
        }
        SqliteChangesetStateStore(database, "cache", generation).use { reopened ->
            assertEquals(AppliedPosition(1, 3), reopened.lastApplied)
            val repeated = reopened.apply(mutation, AppliedPosition(1, 4))
            assertTrue(repeated.deterministicError.contains("base position"))
        }
    }

    @Test
    fun `changeset captured under another schema version is durably rejected`() {
        val database = temporaryDirectory.resolve("schema-version-target.db")
        val changeset = captureInsertChangeset(temporaryDirectory.resolve("schema-version-source.db"))
        val requestId = UUID.randomUUID()
        val mutation = operation(
            requestId,
            TransactionChangeset.newBuilder()
                .setChangeset(ByteString.copyFrom(changeset))
                .setExpectedSchemaVersion(0)
                .setBaseAppliedTerm(1)
                .setBaseAppliedIndex(1)
                .build()
        )
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            val schema = operation(
                UUID.randomUUID(),
                SchemaCommand.newBuilder()
                    .setExpectedSchemaVersion(0)
                    .setTargetSchemaVersion(1)
                    .setSql("CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
                    .build()
            )
            store.apply(schema, AppliedPosition(1, 1))

            val rejection = store.apply(mutation, AppliedPosition(1, 2))

            assertTrue(rejection.deterministicError.contains("schema version"))
            assertEquals(AppliedPosition(1, 2), store.lastApplied)
            assertEquals(0, scalarInt(database, "SELECT count(*) FROM cache_entries"))
        }
        SqliteChangesetStateStore(database, "cache", generation).use { reopened ->
            assertEquals(AppliedPosition(1, 2), reopened.lastApplied)
            assertEquals(1L, reopened.schemaVersion)
            val repeated = reopened.apply(mutation, AppliedPosition(1, 3))
            assertTrue(repeated.deterministicError.contains("schema version"))
        }
    }

    @Test
    fun `malformed changeset is durably rejected rather than halting the replica`() {
        val database = temporaryDirectory.resolve("malformed-changeset.db")
        val requestId = UUID.randomUUID()
        val mutation = operation(
            requestId,
            TransactionChangeset.newBuilder()
                .setChangeset(ByteString.copyFrom(byteArrayOf(0x54, 0x7f, 0x01, 0x02)))
                .setExpectedSchemaVersion(0)
                .setBaseAppliedTerm(0)
                .setBaseAppliedIndex(0)
                .build()
        )
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            assertFailsWith<InvalidOperationException> { store.validateProposal(mutation) }

            val rejection = store.apply(mutation, AppliedPosition(1, 1))

            assertTrue(rejection.deterministicError.contains("malformed"))
            assertEquals(AppliedPosition(1, 1), store.lastApplied)
        }
        SqliteChangesetStateStore(database, "cache", generation).use { reopened ->
            assertEquals(AppliedPosition(1, 1), reopened.lastApplied)
            assertTrue(reopened.apply(mutation, AppliedPosition(1, 2)).deterministicError.contains("malformed"))
        }
    }

    @Test
    fun `wrongly typed changeset value is durably rejected rather than halting the replica`() {
        val database = temporaryDirectory.resolve("wrongly-typed-changeset.db")
        val requestId = UUID.randomUUID()
        val mutation = operation(
            requestId,
            TransactionChangeset.newBuilder()
                .setChangeset(ByteString.copyFrom(WRONGLY_TYPED_CHANGESET))
                .setExpectedSchemaVersion(1)
                .setBaseAppliedTerm(1)
                .setBaseAppliedIndex(1)
                .build()
        )
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            store.apply(
                operation(
                    UUID.randomUUID(),
                    SchemaCommand.newBuilder()
                        .setExpectedSchemaVersion(0)
                        .setTargetSchemaVersion(1)
                        .setSql("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
                        .build()
                ),
                AppliedPosition(1, 1)
            )
            store.validateProposal(mutation)

            val rejection = store.apply(mutation, AppliedPosition(1, 2))

            assertContains(rejection.deterministicError, "SQLite code 20")
            assertEquals(AppliedPosition(1, 2), store.lastApplied)
            assertEquals(0, scalarInt(database, "SELECT count(*) FROM t"))
        }
        SqliteChangesetStateStore(database, "cache", generation).use { reopened ->
            val repeated = reopened.apply(mutation, AppliedPosition(1, 3))
            assertContains(repeated.deterministicError, "SQLite code 20")
            assertEquals(WorkClaimStatus.CLAIMED, applyClaim(reopened, 4, "owner", 100, 200).status)
        }
    }

    @Test
    fun `well-formed changeset proposal passes structural validation`() {
        val changeset = captureInsertChangeset(temporaryDirectory.resolve("well-formed-source.db"))
        SqliteChangesetStateStore(temporaryDirectory.resolve("well-formed.db"), "cache", generation).use { store ->
            store.validateProposal(
                operation(
                    UUID.randomUUID(),
                    TransactionChangeset.newBuilder().setChangeset(ByteString.copyFrom(changeset)).build()
                )
            )
        }
    }

    @Test
    fun `recorded rejection advances the applied position without effects`() {
        val database = temporaryDirectory.resolve("recorded-rejection.db")
        val requestId = UUID.randomUUID()
        val schema = operation(
            requestId,
            SchemaCommand.newBuilder()
                .setExpectedSchemaVersion(0)
                .setTargetSchemaVersion(1)
                .setSql("CREATE TABLE never_created(id INTEGER PRIMARY KEY)")
                .build()
        )
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            val rejection = store.recordRejection(schema, AppliedPosition(2, 5), "invalid")

            assertEquals("invalid", rejection.deterministicError)
            assertEquals(AppliedPosition(2, 5), store.lastApplied)
            assertEquals(0L, store.schemaVersion)
            assertEquals(0, scalarInt(database, "SELECT count(*) FROM sqlite_schema WHERE name='never_created'"))
            assertEquals("invalid", store.apply(schema, AppliedPosition(2, 6)).deterministicError)

            val withoutRequestId = schema.toBuilder().setRequestId(ByteString.copyFrom(byteArrayOf(1))).build()
            assertEquals("invalid", store.recordRejection(withoutRequestId, AppliedPosition(2, 7), "invalid").deterministicError)
            assertEquals(AppliedPosition(2, 7), store.lastApplied)
        }
    }

    @Test
    fun `schema commands are confined to single application DDL statements`() {
        val database = temporaryDirectory.resolve("schema-policy.db")
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            fun schema(index: Long, expected: Long, sql: String) = store.apply(
                operation(
                    UUID.randomUUID(),
                    SchemaCommand.newBuilder()
                        .setExpectedSchemaVersion(expected)
                        .setTargetSchemaVersion(expected + 1)
                        .setSql(sql)
                        .build()
                ),
                AppliedPosition(1, index)
            )

            assertTrue(schema(1, 0, "CREATE TABLE notes(id INTEGER PRIMARY KEY, body TEXT DEFAULT ';')").deterministicError.isEmpty())
            listOf(
                "DROP TABLE _selekt_cluster_work_claims" to "not permitted",
                "CREATE TABLE _SeLeKt_ClUsTeR_ShAdOw(id INTEGER PRIMARY KEY)" to "not permitted",
                "CREATE INDEX _selekt_cluster_index ON notes(body)" to "not permitted",
                "CREATE VIEW _selekt_cluster_view AS SELECT body FROM notes" to "not permitted",
                "CREATE UNIQUE INDEX brick ON _SELEKT_CLUSTER_REQUESTS(applied_term)" to "not permitted",
                "CREATE VIEW leak AS SELECT * FROM _selekt_cluster_metadata" to "not permitted",
                "CREATE TRIGGER audit AFTER INSERT ON notes BEGIN SELECT 1; END" to "not permitted",
                "CREATE TABLE copy AS SELECT * FROM notes" to "not permitted",
                "CREATE TABLE a(id INTEGER PRIMARY KEY); CREATE TABLE b(id INTEGER PRIMARY KEY)" to "exactly one",
                "CREATE TABLE notes(id INTEGER PRIMARY KEY)" to "SQLite code 1"
            ).forEachIndexed { offset, (sql, reason) ->
                val rejection = schema(2L + offset, 1, sql)
                assertTrue(rejection.deterministicError.contains(reason), "$sql: ${rejection.deterministicError}")
            }

            assertEquals(1L, store.schemaVersion)
            assertEquals(1, scalarInt(database, "SELECT count(*) FROM sqlite_schema WHERE name='_selekt_cluster_work_claims'"))
            assertEquals(
                0,
                scalarInt(
                    database,
                    "SELECT count(*) FROM sqlite_schema WHERE name IN " +
                        "('brick', 'leak', 'audit', 'copy', 'a', '_SeLeKt_ClUsTeR_ShAdOw', " +
                        "'_selekt_cluster_index', '_selekt_cluster_view')"
                )
            )
        }
    }

    @Test
    fun `schema rename cannot create a reserved-prefix object and rejection is durable`() {
        val database = temporaryDirectory.resolve("reserved-schema-rename.db")
        val reservedRename = schemaOperation(
            "ALTER TABLE notes RENAME TO _selekt_cluster_shadow", expected = 1, target = 2
        )
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            val create = schemaOperation(
                "CREATE TABLE notes(id INTEGER PRIMARY KEY, body TEXT NOT NULL)", expected = 0, target = 1
            )
            assertTrue(store.apply(create, AppliedPosition(1, 1)).deterministicError.isEmpty())

            val rejection = store.apply(reservedRename, AppliedPosition(1, 2))
            assertContains(rejection.deterministicError, "reserved-prefix")
            assertEquals(1L, store.schemaVersion)
            assertEquals(1, scalarInt(database, "SELECT count(*) FROM sqlite_schema WHERE name='notes'"))
            assertEquals(0, scalarInt(database, "SELECT count(*) FROM sqlite_schema WHERE name='_selekt_cluster_shadow'"))
            assertReservedSchemaIsIntact(database)
        }

        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            val repeated = store.apply(reservedRename, AppliedPosition(1, 3))
            assertContains(repeated.deterministicError, "reserved-prefix")

            val mixedCase = schemaOperation(
                "ALTER TABLE notes RENAME TO _SeLeKt_ClUsTeR_ShAdOw", expected = 1, target = 2
            )
            assertContains(store.apply(mixedCase, AppliedPosition(1, 4)).deterministicError, "reserved-prefix")
            assertEquals(1L, store.schemaVersion)
            assertEquals(1, scalarInt(database, "SELECT count(*) FROM sqlite_schema WHERE name='notes'"))
            assertReservedSchemaIsIntact(database)

            val ordinaryRename = schemaOperation(
                "ALTER TABLE notes RENAME TO archived_notes", expected = 1, target = 2
            )
            assertTrue(store.apply(ordinaryRename, AppliedPosition(1, 5)).deterministicError.isEmpty())
            assertEquals(2L, store.schemaVersion)
            assertEquals(0, scalarInt(database, "SELECT count(*) FROM sqlite_schema WHERE name='notes'"))
            assertEquals(1, scalarInt(database, "SELECT count(*) FROM sqlite_schema WHERE name='archived_notes'"))
        }
    }

    @Test
    fun `a request ID reused for a different operation is rejected while a true retry is deduplicated`() {
        val database = temporaryDirectory.resolve("request-identity.db")
        val requestId = UUID.randomUUID()
        fun schema(sql: String) = operation(
            requestId,
            SchemaCommand.newBuilder().setExpectedSchemaVersion(0).setTargetSchemaVersion(1).setSql(sql).build()
        )
        val original = schema("CREATE TABLE notes(id INTEGER PRIMARY KEY)")
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            assertTrue(store.apply(original, AppliedPosition(1, 1)).deterministicError.isEmpty())

            val retry = original.toBuilder().setRequestRetentionEntries(5).build()
            assertTrue(store.apply(retry, AppliedPosition(1, 2)).deterministicError.isEmpty())

            val reused = store.apply(schema("CREATE TABLE other(id INTEGER PRIMARY KEY)"), AppliedPosition(1, 3))
            assertTrue(reused.deterministicError.contains("already used for a different operation"))
            assertEquals(AppliedPosition(1, 3), store.lastApplied)
            assertEquals(0, scalarInt(database, "SELECT count(*) FROM sqlite_schema WHERE name='other'"))
        }
    }

    @Test
    fun `snapshots from another cluster or damaged files never replace the live database`() {
        val database = temporaryDirectory.resolve("snapshot-target.db")
        val foreignSnapshot = temporaryDirectory.resolve("foreign.snapshot")
        SqliteChangesetStateStore(temporaryDirectory.resolve("foreign.db"), "other-cluster", generation).use {
            applyClaim(it, 1, "owner", 100, 200)
            it.writeSnapshot(foreignSnapshot, AppliedPosition(1, 1))
        }
        val damagedSnapshot = temporaryDirectory.resolve("damaged.snapshot").also {
            java.nio.file.Files.write(it, ByteArray(4096) { index -> index.toByte() })
        }
        val forbiddenSnapshot = temporaryDirectory.resolve("forbidden.snapshot")
        SqliteChangesetStateStore(temporaryDirectory.resolve("forbidden.db"), "cache", generation).use { source ->
            val schema = schemaOperation("CREATE TABLE entries(id INTEGER PRIMARY KEY)", expected = 0, target = 1)
            source.apply(schema, AppliedPosition(1, 1))
            source.writeSnapshot(forbiddenSnapshot, AppliedPosition(1, 1))
        }
        val snapshotDatabase = open(forbiddenSnapshot)
        try {
            checkCode(
                sqlite.exec(
                    snapshotDatabase,
                    "CREATE TRIGGER unsafe AFTER INSERT ON entries BEGIN SELECT 1; END"
                )
            )
        } finally {
            checkCode(sqlite.closeV2(snapshotDatabase))
        }
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            applyClaim(store, 1, "owner", 100, 200)
            applyClaim(store, 2, "owner", 101, 201, key = "second")

            listOf(foreignSnapshot, damagedSnapshot, forbiddenSnapshot).forEach { snapshot ->
                assertFailsWith<IllegalStateException> { store.restoreSnapshot(snapshot) }
            }
            assertEquals(AppliedPosition(1, 2), store.lastApplied)
            assertEquals(2, scalarInt(database, "SELECT count(*) FROM _selekt_cluster_work_claims"))
        }
    }

    @Test
    fun `replica database is created readable only by its owner`() {
        val database = temporaryDirectory.resolve("private/replica.db")
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            applyClaim(store, 1, "owner", 100, 200)
        }
        if (database.fileSystem.supportedFileAttributeViews().contains("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(database)))
            assertEquals(
                "rwx------",
                PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(database.parent))
            )
        }
    }

    @Test
    fun `changeset with an incompatible table layout is durably rejected`() {
        val database = temporaryDirectory.resolve("incompatible-layout-target.db")
        val changeset = captureInsertChangeset(temporaryDirectory.resolve("incompatible-layout-source.db"))
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            val schema = operation(
                UUID.randomUUID(),
                SchemaCommand.newBuilder()
                    .setExpectedSchemaVersion(0)
                    .setTargetSchemaVersion(1)
                    .setSql("CREATE TABLE cache_entries(id INTEGER PRIMARY KEY)")
                    .build()
            )
            store.apply(schema, AppliedPosition(1, 1))
            val mutation = operation(
                UUID.randomUUID(),
                TransactionChangeset.newBuilder()
                    .setChangeset(ByteString.copyFrom(changeset))
                    .setExpectedSchemaVersion(1)
                    .setBaseAppliedTerm(1)
                    .setBaseAppliedIndex(1)
                    .build()
            )

            val rejection = store.apply(mutation, AppliedPosition(1, 2))

            assertTrue(rejection.deterministicError.contains("incompatible"))
            assertEquals(AppliedPosition(1, 2), store.lastApplied)
            assertEquals(0, scalarInt(database, "SELECT count(*) FROM cache_entries"))
        }
    }

    @Test
    fun `reserved table changeset is durably rejected without applying forged metadata`() {
        val database = temporaryDirectory.resolve("reserved-target.db")
        val forgedRequestId = ByteArray(16) { 0x42 }
        val changeset = captureReservedTableChangeset(
            temporaryDirectory.resolve("reserved-source.db"),
            forgedRequestId
        )
        val operation = operation(
            UUID.randomUUID(),
            TransactionChangeset.newBuilder().setChangeset(ByteString.copyFrom(changeset)).build()
        )
        SqliteChangesetStateStore(database, "cache", generation).use { store ->
            val rejection = store.apply(operation, AppliedPosition(1, 1))

            assertTrue(rejection.deterministicError.contains("reserved"))
            assertEquals(AppliedPosition(1, 1), store.lastApplied)
            assertEquals(
                0,
                scalarInt(
                    database,
                    "SELECT count(*) FROM _selekt_cluster_requests " +
                        "WHERE request_id=X'${forgedRequestId.hex()}'"
                )
            )
        }
        SqliteChangesetStateStore(database, "cache", generation).use { reopened ->
            assertEquals(AppliedPosition(1, 1), reopened.lastApplied)
            val claim = applyClaim(reopened, 2, "owner", 100, 200)
            assertEquals(WorkClaimStatus.CLAIMED, claim.status)
        }
    }

    private fun captureInsertChangeset(database: Path): ByteArray {
        val db = open(database)
        var session = 0L
        try {
            checkCode(sqlite.exec(db, "CREATE TABLE cache_entries(id INTEGER PRIMARY KEY, value TEXT NOT NULL)"))
            val sessionHolder = LongArray(1)
            checkCode(sqlite.sessionCreate(db, "main", sessionHolder))
            session = sessionHolder[0]
            checkCode(sqlite.sessionAttach(session, "cache_entries"))
            checkCode(sqlite.exec(db, "BEGIN IMMEDIATE"))
            checkCode(sqlite.exec(db, "INSERT INTO cache_entries VALUES(7, 'replicated')"))
            checkCode(sqlite.exec(db, "COMMIT"))
            val holder = arrayOfNulls<ByteArray>(1)
            checkCode(sqlite.sessionChangeset(session, holder))
            return assertNotNull(holder[0])
        } finally {
            if (session != 0L) {
                sqlite.sessionDelete(session)
            }
            checkCode(sqlite.closeV2(db))
        }
    }

    private fun captureReservedTableChangeset(database: Path, forgedRequestId: ByteArray): ByteArray {
        val db = open(database)
        var session = 0L
        try {
            checkCode(
                sqlite.exec(
                    db,
                    "CREATE TABLE _SeLeKt_ClUsTeR_Requests(" +
                        "request_id BLOB PRIMARY KEY, deterministic_result BLOB NOT NULL, " +
                        "deterministic_error TEXT NOT NULL, applied_term INTEGER NOT NULL, " +
                        "applied_index INTEGER NOT NULL)"
                )
            )
            val sessionHolder = LongArray(1)
            checkCode(sqlite.sessionCreate(db, "main", sessionHolder))
            session = sessionHolder[0]
            checkCode(sqlite.sessionAttach(session, "_SeLeKt_ClUsTeR_Requests"))
            checkCode(
                sqlite.exec(
                    db,
                    "INSERT INTO _SeLeKt_ClUsTeR_Requests VALUES(" +
                        "X'${forgedRequestId.hex()}', X'666f72676564', '', 1, 100)"
                )
            )
            val holder = arrayOfNulls<ByteArray>(1)
            checkCode(sqlite.sessionChangeset(session, holder))
            return assertNotNull(holder[0])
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

    private fun scalarInt(database: Path, sql: String): Int {
        val db = open(database)
        try {
            return scalarInt(db, sql)
        } finally {
            checkCode(sqlite.closeV2(db))
        }
    }

    private fun scalarInt(db: Long, sql: String): Int {
        val statement = LongArray(1)
        checkCode(sqlite.prepareV2(db, sql, sql.length, statement))
        try {
            assertEquals(SQL_ROW, sqlite.step(statement[0]))
            return sqlite.columnInt(statement[0], 0)
        } finally {
            checkCode(sqlite.finalize(statement[0]))
        }
    }

    private fun open(path: Path): Long {
        val holder = LongArray(1)
        checkCode(sqlite.openV2(path.toString(), OPEN_READWRITE_OR_CREATE, holder))
        return holder[0]
    }

    private fun operation(requestId: UUID, schema: SchemaCommand) = ReplicatedOperation.newBuilder()
        .setRequestId(ByteString.copyFrom(requestId.toBytes()))
        .setSchemaCommand(schema)
        .build()

    private fun schemaOperation(sql: String, expected: Long, target: Long) = operation(
        UUID.randomUUID(),
        SchemaCommand.newBuilder()
            .setExpectedSchemaVersion(expected)
            .setTargetSchemaVersion(target)
            .setSql(sql)
            .build()
    )

    private fun assertReservedSchemaIsIntact(database: Path) = assertEquals(
        5,
        scalarInt(
            database,
            "SELECT count(*) FROM sqlite_schema WHERE substr(lower(name), 1, 16) = '_selekt_cluster_'"
        )
    )

    private fun operation(requestId: UUID, changeset: TransactionChangeset) = ReplicatedOperation.newBuilder()
        .setRequestId(ByteString.copyFrom(requestId.toBytes()))
        .setTransactionChangeset(changeset)
        .build()

    @Suppress("LongParameterList")
    private fun applyClaim(
        store: SqliteChangesetStateStore,
        index: Long,
        owner: String,
        submittedAt: Long,
        expiresAt: Long,
        key: String = "artifact"
    ): WorkClaimResult {
        val command = WorkClaimCommand.newBuilder()
            .setAction(WorkClaimAction.GET_OR_CLAIM)
            .setKey(key)
            .setOwner(owner)
            .setLeaseDurationMillis(expiresAt - submittedAt)
            .build()
        return WorkClaimResult.parseFrom(
            store.apply(workOperation(index, submittedAt, command), AppliedPosition(1, index)).deterministicResult
        )
    }

    @Suppress("LongParameterList")
    private fun applyRelease(
        store: SqliteChangesetStateStore,
        index: Long,
        owner: String,
        token: Long,
        submittedAt: Long,
        key: String = "artifact"
    ): WorkClaimResult {
        val command = WorkClaimCommand.newBuilder()
            .setAction(WorkClaimAction.RELEASE)
            .setKey(key)
            .setOwner(owner)
            .setFencingToken(token)
            .build()
        return WorkClaimResult.parseFrom(
            store.apply(workOperation(index, submittedAt, command), AppliedPosition(1, index)).deterministicResult
        )
    }

    private fun applyCompletion(
        store: SqliteChangesetStateStore,
        index: Long,
        owner: String,
        token: Long,
        submittedAt: Long
    ): WorkClaimResult {
        val command = WorkClaimCommand.newBuilder()
            .setAction(WorkClaimAction.COMPLETE)
            .setKey("artifact")
            .setOwner(owner)
            .setFencingToken(token)
            .setCompletedValue(ByteString.copyFromUtf8("value"))
            .build()
        return WorkClaimResult.parseFrom(
            store.apply(workOperation(index, submittedAt, command), AppliedPosition(1, index)).deterministicResult
        )
    }

    private fun workOperation(index: Long, submittedAt: Long, command: WorkClaimCommand) =
        ReplicatedOperation.newBuilder()
            .setRequestId(ByteString.copyFrom(UUID(0, index).toBytes()))
            .setLeaderTimestampEpochMillis(submittedAt)
            .setWorkClaim(command)
            .build()

    private fun checkCode(code: Int) = assertEquals(SQL_OK, code)

    private fun ByteArray.hex(): String = joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        val WRONGLY_TYPED_CHANGESET = byteArrayOf(
            0x54, 0x02, 0x01, 0x00, 0x74, 0x00,
            0x12, 0x00,
            0x03, 0x03, 0x61, 0x62, 0x63,
            0x03, 0x01, 0x78
        )

        const val OPEN_READWRITE_OR_CREATE = 6
    }
}
