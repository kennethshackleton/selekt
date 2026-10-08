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

@file:Suppress("MagicNumber")

package com.bloomberg.selekt.cluster.internal

import com.bloomberg.selekt.IExternalSQLite
import com.bloomberg.selekt.SQL_CONSTRAINT
import com.bloomberg.selekt.SQL_OK
import com.bloomberg.selekt.SQL_ROW
import java.nio.file.Path
import java.util.UUID

private const val SQLITE_OPEN_READONLY = 1

/**
 * Checks a snapshot file on its own read-only connection before it may replace a live replica: it must open, pass
 * `PRAGMA quick_check`, contain only supported replicated schema objects, and belong to [clusterId],
 * [databaseGenerationId] and the current replication format.
 */
internal fun IExternalSQLite.validateSnapshotFile(source: Path, clusterId: String, databaseGenerationId: UUID) {
    val holder = LongArray(1)
    val opened = openV2(source.toString(), SQLITE_OPEN_READONLY, holder)
    val snapshot = holder[0]
    try {
        if (opened != SQL_OK) {
            throw SQLiteStoreException(opened, "Unable to open snapshot $source.")
        }
        check(snapshotText(snapshot, "PRAGMA quick_check") == "ok") { "Snapshot $source failed its integrity check." }
        val schemaResult = validateClusterReplicationSchema(snapshot)
        check(schemaResult != SQL_CONSTRAINT) { "Snapshot $source contains unsupported schema objects." }
        if (schemaResult != SQL_OK) {
            throw SQLiteStoreException(schemaResult, "Unable to validate the schema in snapshot $source.")
        }
        check(
            snapshotText(
                snapshot,
                "SELECT cluster_id='$clusterId' AND database_generation_id=X'${databaseGenerationId.toBytes().toHex()}' " +
                    "AND replication_format_version=$REPLICATION_FORMAT_VERSION " +
                    "FROM _selekt_cluster_metadata WHERE singleton=1"
            ) == "1"
        ) {
            "Snapshot $source belongs to a different cluster, generation or replication format."
        }
    } finally {
        if (snapshot != 0L) {
            closeV2(snapshot)
        }
    }
}

private fun IExternalSQLite.snapshotText(snapshot: Long, sql: String): String? {
    val holder = LongArray(1)
    val prepared = prepareV2(snapshot, sql, sql.length, holder)
    check(prepared == SQL_OK) { "Snapshot query failed with code $prepared: ${errorMessage(snapshot)}" }
    try {
        return if (step(holder[0]) == SQL_ROW) columnText(holder[0], 0) else null
    } finally {
        finalize(holder[0])
    }
}

private fun ByteArray.toHex(): String = joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
