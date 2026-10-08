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

import com.bloomberg.selekt.SQL_MISUSE
import com.bloomberg.selekt.SQL_OK
import com.bloomberg.selekt.cluster.SelektClusterNode
import com.bloomberg.selekt.cluster.SelektClusterStatus
import com.bloomberg.selekt.externalSQLiteSingleton
import com.code_intelligence.jazzer.junit.FuzzTest
import java.sql.SQLFeatureNotSupportedException
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import kotlin.test.assertEquals
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.provider.MethodSource
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

@Timeout(value = CLUSTER_JDBC_FUZZ_TEST_TIMEOUT_MINUTES, unit = TimeUnit.MINUTES)
internal class ClusterStatementBoundaryFuzzTest {
    @MethodSource("inputs")
    @FuzzTest
    fun fuzzStatementBoundary(input: ByteArray) {
        if (input.size > MAX_INPUT_SIZE) return
        val mode = input.firstOrNull()?.toInt()?.and(0xff)?.rem(MODES) ?: 0
        val payload = input.drop(1).toByteArray().toString(Charsets.UTF_8)
            .replace("\u0000", "�")
            .replace("'", "''")
        val prefixComment = payload.replace("*/", "* /")
        val statement = "/*$prefixComment*/ CREATE TABLE fuzz_items(id INTEGER PRIMARY KEY, v TEXT DEFAULT '$payload')"
        val sql = when (mode) {
            0 -> statement
            1 -> "$statement;"
            2 -> "$statement; -- trailing ; comment"
            3 -> "$statement; CREATE TABLE injected(id INTEGER)"
            4 -> "$statement\u0000CREATE TABLE injected(id INTEGER)"
            else -> ";$statement"
        }

        val node = mock<SelektClusterNode> {
            on { status() } doReturn SelektClusterStatus("node-1", "LEADER", "node-1", 1, 0, true, true)
        }
        val replicator = ClusterTransactionReplicator(node, ClusterReadConsistency.LOCAL)
        val parserRejected = try {
            replicator.beforePrepare(sql)
            false
        } catch (failure: SQLFeatureNotSupportedException) {
            assertEquals("0A000", failure.sqlState)
            true
        }
        assertEquals(mode >= 3, parserRejected)

        // NUL and a leading delimiter are intentionally rejected more strictly than SQLite's C-string entry point.
        if (mode != 4 && mode != 5) {
            val sqlite = externalSQLiteSingleton()
            val holder = LongArray(1)
            assertEquals(SQL_OK, sqlite.openV2(":memory:", OPEN_READWRITE_OR_CREATE, holder))
            try {
                assertEquals(sqlite.clusterSchemaExec(holder[0], sql) == SQL_MISUSE, parserRejected)
            } finally {
                assertEquals(SQL_OK, sqlite.closeV2(holder[0]))
            }
        }
    }

    companion object {
        private const val MAX_INPUT_SIZE = 4_096
        private const val MODES = 6
        private const val OPEN_READWRITE_OR_CREATE = 6

        @JvmStatic
        fun inputs(): Stream<ByteArray> = Stream.of(
            byteArrayOf(),
            byteArrayOf(1, ';'.code.toByte()),
            byteArrayOf(2, '*'.code.toByte(), '/'.code.toByte()),
            byteArrayOf(3),
            byteArrayOf(4),
            byteArrayOf(5),
            "\u0000'; -- /* */".toByteArray()
        )
    }
}
