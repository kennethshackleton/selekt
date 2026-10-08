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

import com.bloomberg.selekt.IExternalSQLite
import com.bloomberg.selekt.SQL_DONE
import com.bloomberg.selekt.SQL_OK
import com.bloomberg.selekt.SQL_ROW

/** Brings an older replica database's cluster metadata tables up to the current layout, idempotently. */
internal fun IExternalSQLite.migrateReplicaSchema(db: Long) {
    ensureRequestColumns(db)
    ensureLeaderTimestampColumn(db)
    ensureRetentionSchema(db)
}

private fun IExternalSQLite.ensureRequestColumns(db: Long) {
    if (!hasColumn(db, "_selekt_cluster_requests", "deterministic_error")) {
        execute(
            db,
            "ALTER TABLE _selekt_cluster_requests " +
                "ADD COLUMN deterministic_error TEXT NOT NULL DEFAULT ''"
        )
    }
    if (!hasColumn(db, "_selekt_cluster_requests", "operation_digest")) {
        execute(db, "ALTER TABLE _selekt_cluster_requests ADD COLUMN operation_digest BLOB")
    }
}

private fun IExternalSQLite.ensureLeaderTimestampColumn(db: Long) {
    if (!hasColumn(db, "_selekt_cluster_metadata", "last_leader_timestamp_epoch_millis")) {
        execute(
            db,
            "ALTER TABLE _selekt_cluster_metadata ADD COLUMN " +
                "last_leader_timestamp_epoch_millis INTEGER NOT NULL DEFAULT 0"
        )
    }
}

private fun IExternalSQLite.ensureRetentionSchema(db: Long) {
    if (!hasColumn(db, "_selekt_cluster_work_claims", "last_updated_index")) {
        execute(
            db,
            "ALTER TABLE _selekt_cluster_work_claims ADD COLUMN " +
                "last_updated_index INTEGER NOT NULL DEFAULT 0"
        )
        execute(
            db,
            "UPDATE _selekt_cluster_work_claims SET last_updated_index=(" +
                "SELECT last_applied_index FROM _selekt_cluster_metadata WHERE singleton=1)"
        )
    }
    if (!hasColumn(db, "_selekt_cluster_metadata", "work_claim_fencing_floor")) {
        execute(
            db,
            "ALTER TABLE _selekt_cluster_metadata ADD COLUMN " +
                "work_claim_fencing_floor INTEGER NOT NULL DEFAULT 0"
        )
    }
    execute(
            db,
        "CREATE INDEX IF NOT EXISTS _selekt_cluster_requests_by_index " +
            "ON _selekt_cluster_requests(applied_index)"
    )
    execute(
            db,
        "CREATE INDEX IF NOT EXISTS _selekt_cluster_work_claims_by_index " +
            "ON _selekt_cluster_work_claims(last_updated_index)"
    )
}

private fun IExternalSQLite.hasColumn(db: Long, table: String, column: String): Boolean {
    val statement = prepare(db, "PRAGMA table_xinfo('$table')")
    try {
        var result = step(statement)
        while (result == SQL_ROW && columnText(statement, 1) != column) {
            result = step(statement)
        }
        if (result != SQL_ROW && result != SQL_DONE) {
            check(db, result)
        }
        return result == SQL_ROW
    } finally {
        check(db, finalize(statement))
    }
}

private fun IExternalSQLite.execute(db: Long, sql: String) = check(db, exec(db, sql))

private fun IExternalSQLite.prepare(db: Long, sql: String): Long {
    val holder = LongArray(1)
    check(db, prepareV2(db, sql, sql.length, holder))
    return holder[0]
}

private fun IExternalSQLite.check(db: Long, code: Int) {
    if (code != SQL_OK) {
        throw SQLiteStoreException(code, errorMessage(db))
    }
}
