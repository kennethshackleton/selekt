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
import com.bloomberg.selekt.cluster.internal.protocol.ReplicatedOperation
import com.code_intelligence.jazzer.junit.FuzzTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.provider.MethodSource

@Timeout(value = CLUSTER_FUZZ_TEST_TIMEOUT_MINUTES, unit = TimeUnit.MINUTES)
internal class SnapshotMutationFuzzTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @MethodSource("inputs")
    @FuzzTest
    fun fuzzSnapshotMutation(input: ByteArray) {
        if (input.size > MAX_INPUT_SIZE) return
        val directory = Files.createTempDirectory(temporaryDirectory, "snapshot-")
        try {
            val source = directory.resolve("source.db")
            val validSnapshot = directory.resolve("valid.snapshot")
            SqliteChangesetStateStore(source, CLUSTER_ID, GENERATION).use { store ->
                store.apply(schema(UUID(0, 1), "source_marker"), AppliedPosition(1, 1))
                store.writeSnapshot(validSnapshot, AppliedPosition(1, 1))
            }
            val candidate = directory.resolve("candidate.snapshot")
            prepareCandidate(validSnapshot, candidate, input)

            val target = directory.resolve("target.db")
            SqliteChangesetStateStore(target, CLUSTER_ID, GENERATION).use { store ->
                store.apply(schema(UUID(0, 2), "live_marker"), AppliedPosition(1, 1))
                try {
                    assertEquals(AppliedPosition(1, 1), store.restoreSnapshot(candidate))
                    assertTrue(tableExists(target, "source_marker"))
                    assertFalse(tableExists(target, "live_marker"))
                } catch (_: Exception) {
                    assertEquals(AppliedPosition(1, 1), store.lastApplied)
                    assertTrue(tableExists(target, "live_marker"))
                    assertFalse(tableExists(target, "source_marker"))
                }
            }
        } finally {
            deleteFuzzDirectory(directory)
        }
    }

    private fun prepareCandidate(valid: Path, candidate: Path, input: ByteArray) {
        val mode = input.firstOrNull()?.toInt()?.and(0xff)?.rem(MODES) ?: 0
        when (mode) {
            0 -> Files.write(candidate, input.drop(1).toByteArray())
            1 -> Files.copy(valid, candidate)
            2 -> {
                val bytes = Files.readAllBytes(valid)
                input.drop(1).forEachIndexed { index, byte ->
                    if (bytes.isNotEmpty()) {
                        bytes[(byte.toInt() and 0xff) % bytes.size] =
                            (bytes[(byte.toInt() and 0xff) % bytes.size].toInt() xor index).toByte()
                    }
                }
                Files.write(candidate, bytes)
            }
            3 -> {
                val bytes = Files.readAllBytes(valid)
                val requested = input.getOrNull(1)?.toInt()?.and(0xff) ?: 0
                Files.write(candidate, bytes.copyOf(requested * bytes.size / 255))
            }
            else -> {
                Files.copy(valid, candidate)
                val sqlite = com.bloomberg.selekt.externalSQLiteSingleton()
                val holder = LongArray(1)
                assertEquals(SQL_OK, sqlite.openV2(candidate.toString(), OPEN_READWRITE, holder))
                try {
                    assertEquals(
                        SQL_OK,
                        sqlite.exec(
                            holder[0],
                            "CREATE TRIGGER unsafe AFTER INSERT ON source_marker BEGIN SELECT 1; END"
                        )
                    )
                } finally {
                    assertEquals(SQL_OK, sqlite.closeV2(holder[0]))
                }
            }
        }
    }

    private fun schema(requestId: UUID, table: String): ReplicatedOperation = fuzzSchemaOperation(
        requestId,
        "CREATE TABLE $table(id INTEGER PRIMARY KEY)",
        expected = 0,
        target = 1
    )

    private fun tableExists(database: Path, table: String): Boolean {
        val sqlite = com.bloomberg.selekt.externalSQLiteSingleton()
        val holder = LongArray(1)
        assertEquals(SQL_OK, sqlite.openV2(database.toString(), OPEN_READWRITE, holder))
        try {
            val statement = LongArray(1)
            val sql = "SELECT count(*) FROM sqlite_schema WHERE name='$table'"
            assertEquals(SQL_OK, sqlite.prepareV2(holder[0], sql, sql.length, statement))
            try {
                assertEquals(com.bloomberg.selekt.SQL_ROW, sqlite.step(statement[0]))
                return sqlite.columnInt(statement[0], 0) == 1
            } finally {
                assertEquals(SQL_OK, sqlite.finalize(statement[0]))
            }
        } finally {
            assertEquals(SQL_OK, sqlite.closeV2(holder[0]))
        }
    }

    companion object {
        private const val MODES = 5
        private const val MAX_INPUT_SIZE = 1_024
        private const val OPEN_READWRITE = 2
        private const val CLUSTER_ID = "snapshot-fuzz"
        private val GENERATION = UUID.fromString("4595c8df-daf8-451e-b97e-bffd7a82cf71")

        @JvmStatic
        fun inputs(): Stream<ByteArray> = Stream.of(
            byteArrayOf(),
            byteArrayOf(1),
            byteArrayOf(2, 0, 1, 2, 3),
            byteArrayOf(3, 1),
            byteArrayOf(4)
        )
    }
}
