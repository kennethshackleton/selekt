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
import com.bloomberg.selekt.cluster.internal.protocol.ReplicatedOperation
import com.bloomberg.selekt.cluster.internal.protocol.SchemaCommand
import com.bloomberg.selekt.cluster.internal.protocol.TransactionChangeset
import com.bloomberg.selekt.externalSQLiteSingleton
import com.code_intelligence.jazzer.junit.FuzzTest
import com.google.protobuf.ByteString
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.provider.MethodSource

@Timeout(value = CLUSTER_FUZZ_TEST_TIMEOUT_MINUTES, unit = TimeUnit.MINUTES)
internal class SqliteChangesetStateStoreFuzzTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    private val sqlite = externalSQLiteSingleton()

    @MethodSource("inputs")
    @FuzzTest
    fun fuzzChangesetStateStore(input: ByteArray) {
        if (input.size > MAX_INPUT_SIZE) return
        val directory = Files.createTempDirectory(temporaryDirectory, "changeset-")
        try {
            val first = exercise(directory.resolve("first.db"), input)
            val second = exercise(directory.resolve("second.db"), input)

            assertEquals(first.result.deterministicError, second.result.deterministicError)
            assertContentEquals(first.result.deterministicResult, second.result.deterministicResult)
            assertEquals(first.fingerprint, second.fingerprint)
            if (first.result.deterministicError.isNotEmpty()) {
                assertEquals("0:", first.fingerprint)
            }
        } finally {
            deleteFuzzDirectory(directory)
        }
    }

    private fun exercise(database: Path, changeset: ByteArray): Outcome {
        SqliteChangesetStateStore(database, CLUSTER_ID, GENERATION).use { store ->
            val schema = fuzzSchemaOperation(
                UUID(0, 1),
                "CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)",
                expected = 0,
                target = 1
            )
            assertTrue(store.apply(schema, AppliedPosition(1, 1)).deterministicError.isEmpty())
            val mutation = ReplicatedOperation.newBuilder()
                .setRequestId(ByteString.copyFrom(UUID(0, 2).toBytes()))
                .setTransactionChangeset(
                    TransactionChangeset.newBuilder()
                        .setChangeset(ByteString.copyFrom(changeset))
                        .setExpectedSchemaVersion(1)
                        .setBaseAppliedTerm(1)
                        .setBaseAppliedIndex(1)
                )
                .build()
            val result = try {
                store.validateProposal(mutation)
                store.apply(mutation, AppliedPosition(1, 2))
            } catch (invalid: InvalidOperationException) {
                store.recordRejection(mutation, AppliedPosition(1, 2), checkNotNull(invalid.message))
            }
            assertEquals(AppliedPosition(1, 2), store.lastApplied)
            val fingerprint = fingerprint(database)

            val health = fuzzSchemaOperation(
                UUID(0, 3),
                "CREATE TABLE health(id INTEGER PRIMARY KEY)",
                expected = 1,
                target = 2
            )
            assertTrue(store.apply(health, AppliedPosition(1, 3)).deterministicError.isEmpty())
            assertEquals(2, store.schemaVersion)
            return Outcome(result, fingerprint)
        }
    }

    private fun fingerprint(database: Path): String {
        val holder = LongArray(1)
        assertEquals(SQL_OK, sqlite.openV2(database.toString(), OPEN_READWRITE, holder))
        try {
            val sql = "SELECT count(*) || ':' || coalesce(group_concat(id || '=' || hex(v), ','), '') FROM t"
            val statement = LongArray(1)
            assertEquals(SQL_OK, sqlite.prepareV2(holder[0], sql, sql.length, statement))
            try {
                assertEquals(SQL_ROW, sqlite.step(statement[0]))
                return checkNotNull(sqlite.columnText(statement[0], 0))
            } finally {
                assertEquals(SQL_OK, sqlite.finalize(statement[0]))
            }
        } finally {
            assertEquals(SQL_OK, sqlite.closeV2(holder[0]))
        }
    }

    private data class Outcome(val result: AppliedOperationResult, val fingerprint: String)

    companion object {
        private const val MAX_INPUT_SIZE = 4_096
        private const val OPEN_READWRITE = 2
        private const val CLUSTER_ID = "fuzz-cluster"
        private val GENERATION = UUID.fromString("e44ef4da-a8f4-4cf4-b976-d9b193714135")
        private val VALID_INSERT = byteArrayOf(
            0x54, 0x02, 0x01, 0x00, 0x74, 0x00, 0x12, 0x00,
            0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01,
            0x03, 0x01, 0x78
        )
        private val WRONGLY_TYPED_INSERT = byteArrayOf(
            0x54, 0x02, 0x01, 0x00, 0x74, 0x00, 0x12, 0x00,
            0x03, 0x03, 0x61, 0x62, 0x63, 0x03, 0x01, 0x78
        )

        @JvmStatic
        fun inputs(): Stream<ByteArray> = Stream.of(
            byteArrayOf(),
            byteArrayOf(0x54, 0x7f, 0x01, 0x02),
            VALID_INSERT,
            WRONGLY_TYPED_INSERT
        )
    }
}

internal fun fuzzSchemaOperation(
    requestId: UUID,
    sql: String,
    expected: Long,
    target: Long
): ReplicatedOperation = ReplicatedOperation.newBuilder()
    .setRequestId(ByteString.copyFrom(requestId.toBytes()))
    .setSchemaCommand(
        SchemaCommand.newBuilder()
            .setExpectedSchemaVersion(expected)
            .setTargetSchemaVersion(target)
            .setSql(sql)
    )
    .build()
