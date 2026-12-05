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

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.sql.Connection
import kotlin.test.assertEquals
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class Vec1ReleaseContractTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(strings = ["none", "flat", "pq"])
    fun visibilityCollationLimitAndRebuildComposeAcrossRollbackAndReopen(index: String) {
        val path = directory.resolve("vectors.db").toString()
        withConnection(path) { connection ->
            connection.exec("CREATE VIRTUAL TABLE vectors USING vec1(vector, tag)")
            connection.exec("INSERT INTO vectors VALUES(vec1_from_json('[0,0]'),'unmatched')")
            connection.exec("INSERT INTO vectors VALUES(vec1_from_json('[1,1]'),'alpha')")
            connection.exec("INSERT INTO vectors VALUES(vec1_from_json('[2,2]'),'ALPHA')")
            connection.prepareStatement("INSERT INTO vectors(cmd,arg) VALUES('rebuild',?)").use {
                if (index == "pq") {
                    // Eight one-float codebooks with zero centroids, as in the visibility regression.
                    it.setBytes(1, ByteBuffer.allocate(24 + 8 * 256 * Float.SIZE_BYTES)
                        .order(ByteOrder.BIG_ENDIAN).putInt(4).putInt(1).putInt(2)
                        .putInt(8).putInt(0).putInt(1).array())
                } else {
                    it.setString(1, "{\"index\":\"" + index + "\"}")
                }
                it.executeUpdate()
            }
            connection.autoCommit = false
            connection.exec("INSERT INTO vectors VALUES(vec1_from_json('[0.5,0.5]'),'AlPhA')")
            assertEquals(listOf(2L, 3L, 4L), connection.nearest())
            if (index != "pq") assertEquals(listOf(4L), connection.nearest(1))
            val savepoint = connection.setSavepoint("combined")
            connection.exec("INSERT INTO vectors VALUES(vec1_from_json('[0.25,0.25]'),'alpha')")
            assertEquals(listOf(2L, 3L, 4L, 5L), connection.nearest())
            connection.rollback(savepoint)
            assertEquals(listOf(2L, 3L, 4L), connection.nearest())
            val released = connection.setSavepoint("released")
            connection.releaseSavepoint(released)
            connection.rollback()
            connection.autoCommit = true
            assertEquals(listOf(2L, 3L), connection.nearest())
            connection.exec("INSERT INTO vectors(cmd) VALUES('rebuild')")
            assertEquals(listOf(2L, 3L), connection.nearest())
        }
        withConnection(path) { connection ->
            connection.exec("INSERT INTO vectors(cmd) VALUES('rebuild')")
            assertEquals(listOf(2L, 3L), connection.nearest())
            if (index != "pq") assertEquals(listOf(2L), connection.nearest(1))
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA integrity_check").use {
                    check(it.next())
                    assertEquals("ok", it.getString(1))
                }
            }
        }
    }

    private fun withConnection(path: String, action: (Connection) -> Unit) {
        val source = SelektDataSource().apply { databasePath = path }
        try {
            source.connection.use(action)
        } finally {
            source.close()
        }
    }

    private fun Connection.exec(sql: String) = createStatement().use { it.executeUpdate(sql) }

    private fun Connection.nearest(k: Int? = null): List<Long> = createStatement().use { statement ->
        val constraint = k?.let { " AND arg=" + it }.orEmpty()
        statement.executeQuery("SELECT rowid FROM vectors WHERE cmd=vec1_from_json('[0,0]')" +
            " AND tag='ALPHA' COLLATE NOCASE" + constraint + " LIMIT 4294967296").use { rows ->
            buildList { while (rows.next()) add(rows.getLong(1)) }.sorted()
        }
    }
}
