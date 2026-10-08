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
import com.bloomberg.selekt.SQL_ABORT
import com.bloomberg.selekt.SQL_AUTH
import com.bloomberg.selekt.SQL_BUSY
import com.bloomberg.selekt.SQL_CANT_OPEN
import com.bloomberg.selekt.SQL_CONSTRAINT
import com.bloomberg.selekt.SQL_CORRUPT
import com.bloomberg.selekt.SQL_DONE
import com.bloomberg.selekt.SQL_FULL
import com.bloomberg.selekt.SQL_INTERRUPT
import com.bloomberg.selekt.SQL_IO_ERROR
import com.bloomberg.selekt.SQL_LOCKED
import com.bloomberg.selekt.SQL_MISUSE
import com.bloomberg.selekt.SQL_NOMEM
import com.bloomberg.selekt.SQL_NOT_A_DATABASE
import com.bloomberg.selekt.SQL_OK
import com.bloomberg.selekt.SQL_PERM
import com.bloomberg.selekt.SQL_PROTOCOL
import com.bloomberg.selekt.SQL_READONLY
import com.bloomberg.selekt.SQL_ROW
import com.bloomberg.selekt.SQL_SCHEMA
import com.bloomberg.selekt.SQLiteDbConfig
import com.bloomberg.selekt.cluster.internal.protocol.ReplicatedOperation
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimAction
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimCommand
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimResult
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimStatus
import com.bloomberg.selekt.externalSQLiteSingleton
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.channels.FileChannel
import java.util.UUID

private const val SQLITE_OPEN_READWRITE_OR_CREATE = 6
private const val READ_SCHEMA_VERSION_SQL =
    "SELECT schema_version FROM _selekt_cluster_metadata WHERE singleton=1"
private const val READ_FENCING_FLOOR_SQL =
    "SELECT work_claim_fencing_floor FROM _selekt_cluster_metadata WHERE singleton=1"
private val ENVIRONMENTAL_SQLITE_ERROR_CODES = setOf(
    SQL_PERM,
    SQL_BUSY,
    SQL_LOCKED,
    SQL_NOMEM,
    SQL_READONLY,
    SQL_INTERRUPT,
    SQL_IO_ERROR,
    SQL_CORRUPT,
    SQL_FULL,
    SQL_CANT_OPEN,
    SQL_PROTOCOL,
    SQL_NOT_A_DATABASE
)

internal fun isEnvironmentalSQLiteFailure(result: Int): Boolean =
    result and 0xff in ENVIRONMENTAL_SQLITE_ERROR_CODES

private data class SchemaObject(val type: String, val name: String)

internal data class ReplicatedStateRetention(
    val requestEntries: Long = 100_000,
    val workClaimEntries: Long = 100_000
) {
    init {
        require(requestEntries > 0) { "Request retention must be positive." }
        require(workClaimEntries > 0) { "Work-claim retention must be positive." }
    }
}

@Suppress("LongParameterList")
internal class SqliteChangesetStateStore(
    private val databasePath: Path,
    private val clusterId: String,
    private val databaseGenerationId: UUID,
    private val busyTimeoutMillis: Int = DEFAULT_BUSY_TIMEOUT_MILLIS,
    private val retention: ReplicatedStateRetention = ReplicatedStateRetention(),
    private val sqlite: IExternalSQLite = externalSQLiteSingleton(),
    private val busyRetryPolicy: SQLiteBusyRetryPolicy = SQLiteBusyRetryPolicy()
) : ReplicatedStateStore {
    private var database = openDatabase()

    override var lastApplied: AppliedPosition = AppliedPosition(0, 0)
        private set

    override var schemaVersion: Long = 0
        private set

    override var lastLeaderTimestampEpochMillis: Long = 0
        private set

    init {
        try {
            execute(
                """
            PRAGMA journal_mode=WAL;
            PRAGMA synchronous=FULL;
            CREATE TABLE IF NOT EXISTS _selekt_cluster_metadata(
                singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
                cluster_id TEXT NOT NULL,
                database_generation_id BLOB NOT NULL,
                last_applied_term INTEGER NOT NULL,
                last_applied_index INTEGER NOT NULL,
                schema_version INTEGER NOT NULL,
                replication_format_version INTEGER NOT NULL,
                last_leader_timestamp_epoch_millis INTEGER NOT NULL DEFAULT 0,
                work_claim_fencing_floor INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE IF NOT EXISTS _selekt_cluster_requests(
                request_id BLOB PRIMARY KEY,
                deterministic_result BLOB NOT NULL,
                deterministic_error TEXT NOT NULL,
                applied_term INTEGER NOT NULL,
                applied_index INTEGER NOT NULL,
                operation_digest BLOB
            );
            CREATE TABLE IF NOT EXISTS _selekt_cluster_work_claims(
                work_key BLOB PRIMARY KEY,
                owner BLOB NOT NULL,
                fencing_token INTEGER NOT NULL,
                expires_at_epoch_millis INTEGER NOT NULL,
                completed_value BLOB,
                last_updated_index INTEGER NOT NULL DEFAULT 0
            );
            INSERT OR IGNORE INTO _selekt_cluster_metadata(
                singleton, cluster_id, database_generation_id, last_applied_term,
                last_applied_index, schema_version, replication_format_version
            ) VALUES(
                1,
                '$clusterId',
                X'${databaseGenerationId.toBytes().hex()}',
                0,
                0,
                0,
                $REPLICATION_FORMAT_VERSION
            );
                """.trimIndent()
            )
            sqlite.migrateReplicaSchema(database)
            validateReplicationSchema()
            lastApplied = readAndValidateMetadata()
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            runCatching { checkCode(sqlite.closeV2(database)) }
            database = 0
            throw failure
        }
    }

    override fun apply(
        operation: ReplicatedOperation,
        position: AppliedPosition
    ): AppliedOperationResult = synchronized(this) {
        require(position.index > lastApplied.index) { "Raft apply index must advance." }
        if (operation.hasWorkClaim() && operation.leaderTimestampEpochMillis < lastLeaderTimestampEpochMillis) {
            return recordRejection(operation, position, LEADER_TIMESTAMP_BACKWARDS)
        }
        val leaderTimestamp = if (operation.hasWorkClaim()) {
            operation.leaderTimestampEpochMillis
        } else {
            lastLeaderTimestampEpochMillis
        }
        val requestId = operation.requestId.toByteArray()
        val applied = writeTransaction {
            val previous = resultFor(requestId)
            val digest = operation.identityDigest()
            val result = when {
                previous == null -> applyNewOperation(operation, position.index).also { result ->
                    insertRequestResult(requestId, result, position, digest)
                }
                // Rows recorded before digests were stored carry none and keep the original lenient behaviour.
                requestDigest(requestId)?.contentEquals(digest) == false ->
                    AppliedOperationResult(deterministicError = REQUEST_ID_REUSED)
                else -> {
                    execute(
                        "UPDATE _selekt_cluster_requests SET applied_term=${position.term}, " +
                            "applied_index=${position.index} WHERE request_id=X'${requestId.hex()}'"
                    )
                    previous
                }
            }
            pruneRetainedState(operation, position.index, leaderTimestamp)
            persistAppliedPosition(position, leaderTimestamp)
            val committedSchemaVersion = if (operation.hasSchemaCommand()) {
                scalarLong(READ_SCHEMA_VERSION_SQL)
            } else {
                schemaVersion
            }
            AppliedTransaction(result, committedSchemaVersion)
        }
        lastApplied = position
        schemaVersion = applied.schemaVersion
        lastLeaderTimestampEpochMillis = leaderTimestamp
        applied.result
    }

    override fun recordRejection(
        operation: ReplicatedOperation,
        position: AppliedPosition,
        error: String
    ): AppliedOperationResult = synchronized(this) {
        require(position.index > lastApplied.index) { "Raft apply index must advance." }
        val rejected = AppliedOperationResult(deterministicError = error)
        val requestId = operation.requestId.toByteArray()
        writeTransaction {
            // An invalid entry has no effects and does not prune, because its policy fields cannot be trusted.
            if (requestId.size == REQUEST_ID_BYTES && resultFor(requestId) == null) {
                insertRequestResult(requestId, rejected, position, operation.identityDigest())
            }
            persistAppliedPosition(position, lastLeaderTimestampEpochMillis)
        }
        lastApplied = position
        rejected
    }

    private fun <T> writeTransaction(operation: () -> T): T = busyRetryPolicy.execute {
        execute("BEGIN IMMEDIATE")
        try {
            operation().also { execute("COMMIT") }
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            runCatching { execute("ROLLBACK") }
            throw failure
        }
    }

    override fun validateProposal(operation: ReplicatedOperation) {
        if (operation.hasTransactionChangeset()) {
            val result = sqlite.changesetValidate(operation.transactionChangeset.changeset.toByteArray())
            if (result == SQL_NOMEM) {
                throw SQLiteStoreException(result, "Out of memory while validating a changeset.")
            }
            if (result != SQL_OK) {
                throw InvalidOperationException(malformedChangeset(result))
            }
        }
    }

    private fun insertRequestResult(
        requestId: ByteArray,
        result: AppliedOperationResult,
        position: AppliedPosition,
        digest: ByteArray
    ) {
        execute(
            "INSERT INTO _selekt_cluster_requests(" +
                "request_id, deterministic_result, deterministic_error, applied_term, applied_index, operation_digest" +
                ") VALUES(X'${requestId.hex()}', X'${result.deterministicResult.hex()}', " +
                "${result.deterministicError.sqlLiteral()}, ${position.term}, ${position.index}, X'${digest.hex()}')"
        )
    }

    private fun requestDigest(requestId: ByteArray): ByteArray? {
        val statement = prepare(
            "SELECT operation_digest FROM _selekt_cluster_requests WHERE request_id=X'${requestId.hex()}'"
        )
        try {
            check(sqlite.step(statement) == SQL_ROW) { "Request row disappeared within its transaction." }
            return sqlite.columnBlob(statement, 0)
        } finally {
            checkCode(sqlite.finalize(statement))
        }
    }

    private fun persistAppliedPosition(position: AppliedPosition, leaderTimestamp: Long) {
        execute(
            "UPDATE _selekt_cluster_metadata SET " +
                "last_applied_term=${position.term}, last_applied_index=${position.index}, " +
                "last_leader_timestamp_epoch_millis=$leaderTimestamp WHERE singleton=1"
        )
    }

    override fun query(request: ByteArray): ByteArray = synchronized(this) {
        resultFor(request)?.deterministicResult ?: ByteArray(0)
    }

    private fun applyNewOperation(operation: ReplicatedOperation, appliedIndex: Long): AppliedOperationResult {
        execute("SAVEPOINT apply_operation")
        return try {
            val deterministicResult = when (operation.payloadCase) {
                ReplicatedOperation.PayloadCase.TRANSACTION_CHANGESET -> applyChangeset(operation)
                ReplicatedOperation.PayloadCase.SCHEMA_COMMAND -> applySchema(operation)
                ReplicatedOperation.PayloadCase.WORK_CLAIM -> applyWorkClaim(operation, appliedIndex)
                else -> error("Unsupported replicated operation: ${operation.payloadCase}")
            }
            execute("RELEASE apply_operation")
            AppliedOperationResult(deterministicResult = deterministicResult)
        } catch (rejection: DeterministicOperationException) {
            execute("ROLLBACK TO apply_operation")
            execute("RELEASE apply_operation")
            AppliedOperationResult(deterministicError = checkNotNull(rejection.message))
        }
    }

    private fun applyChangeset(operation: ReplicatedOperation): ByteArray {
        val changeset = operation.transactionChangeset
        val basePosition = AppliedPosition(changeset.baseAppliedTerm, changeset.baseAppliedIndex)
        if (basePosition != lastApplied) {
            reject(
                "Changeset base position is $basePosition, current applied position is $lastApplied."
            )
        }
        val currentSchemaVersion = scalarLong(READ_SCHEMA_VERSION_SQL)
        if (changeset.expectedSchemaVersion != currentSchemaVersion) {
            reject(
                "Changeset schema version is ${changeset.expectedSchemaVersion}, " +
                    "current schema version is $currentSchemaVersion."
            )
        }
        val bytes = changeset.changeset.toByteArray()
        // Malformed bytes are rejected identically everywhere; only after they parse does an apply-time
        // SQLITE_CORRUPT indicate a damaged database, which must still fail-stop.
        val structure = sqlite.changesetValidate(bytes)
        if (structure != SQL_OK && structure != SQL_NOMEM) {
            reject(malformedChangeset(structure))
        }
        checkCode(structure)
        val result = sqlite.changesetApplyStrict(database, bytes)
        if (result != SQL_OK) {
            handleChangesetApplyFailure(result)
        }
        return changeset.deterministicResult.toByteArray()
    }

    private fun handleChangesetApplyFailure(result: Int) {
        val primaryCode = result and 0xff
        if (isEnvironmentalSQLiteFailure(result)) {
            checkCode(result)
        }
        reject(
            when (primaryCode) {
                SQL_ABORT -> "Changeset conflicts with the current replicated state."
                SQL_AUTH -> "Changeset targets a non-application table (reserved, SQLite-internal, or unknown)."
                SQL_SCHEMA -> "Changeset is incompatible with the current table schema."
                else -> "Changeset apply was rejected (SQLite code $primaryCode)."
            }
        )
    }

    override fun writeSnapshot(destination: Path, position: AppliedPosition) = synchronized(this) {
        require(position == lastApplied) { "Snapshot position must equal the durable applied position." }
        Files.createDirectories(checkNotNull(destination.parent))
        Files.deleteIfExists(destination)
        execute("VACUUM INTO '${destination.toString().replace("'", "''")}'")
        FileChannel.open(destination, StandardOpenOption.WRITE).use { it.force(true) }
    }

    override fun restoreSnapshot(source: Path): AppliedPosition = synchronized(this) {
        // Validate before restoring, so a damaged or foreign snapshot never replaces the live database.
        sqlite.validateSnapshotFile(source, clusterId, databaseGenerationId)
        try {
            checkCode(sqlite.restoreDatabaseFrom(database, source.toString()))
            sqlite.migrateReplicaSchema(database)
            validateReplicationSchema()
            readAndValidateMetadata().also { lastApplied = it }
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            runCatching { readAndValidateMetadata() }
                .onSuccess { lastApplied = it }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            throw failure
        }
    }

    override fun close() = synchronized(this) {
        if (database != 0L) {
            checkCode(sqlite.closeV2(database))
            database = 0
        }
    }

    private fun applySchema(operation: ReplicatedOperation): ByteArray {
        val command = operation.schemaCommand
        val currentVersion = scalarLong(READ_SCHEMA_VERSION_SQL)
        if (currentVersion != command.expectedSchemaVersion) {
            reject("Schema version is $currentVersion, expected ${command.expectedSchemaVersion}.")
        }
        if (command.targetSchemaVersion <= currentVersion) {
            reject("Schema version must increase.")
        }
        // SQLITE_ALTER_TABLE authorization exposes the old table name, not a RENAME TO target. Comparing the
        // catalog inside apply_operation closes that gap without parsing SQL or rejecting ordinary renames.
        val reservedObjectsBefore = reservedSchemaObjects()
        executeSchema(command.sql)
        val newReservedObjects = reservedSchemaObjects() - reservedObjectsBefore
        if (newReservedObjects.isNotEmpty()) {
            reject("Schema command is not permitted to create reserved-prefix schema objects.")
        }
        validateReplicationSchema(rejectUnsupported = true)
        execute(
            "UPDATE _selekt_cluster_metadata SET schema_version=${command.targetSchemaVersion} WHERE singleton=1"
        )
        return ByteArray(0)
    }

    private fun applyWorkClaim(operation: ReplicatedOperation, appliedIndex: Long): ByteArray {
        val command = operation.workClaim
        val key = command.key.toByteArray()
        val owner = command.owner.toByteArray()
        val existing = workClaimFor(key)
        val context = WorkClaimApplyContext(
            command,
            key,
            owner,
            existing,
            operation.leaderTimestampEpochMillis,
            appliedIndex
        )
        return when (command.action) {
            WorkClaimAction.GET_OR_CLAIM -> getOrClaim(context)
            WorkClaimAction.COMPLETE -> completeClaim(context)
            WorkClaimAction.RELEASE -> releaseClaim(context)
            WorkClaimAction.UNRECOGNIZED -> error("Unrecognized work-claim action.")
        }.toByteArray()
    }

    private fun getOrClaim(context: WorkClaimApplyContext): WorkClaimResult {
        val expiresAtEpochMillis = Math.addExact(
            context.leaderTimestampEpochMillis,
            context.command.leaseDurationMillis
        )
        return when {
            context.existing?.completedValue != null -> {
                touchClaim(context.key, context.appliedIndex)
                context.existing.toResult(context.command.key, WorkClaimStatus.COMPLETED)
            }
            context.existing != null && context.existing.isHeldAt(context.leaderTimestampEpochMillis) &&
                context.existing.owner.contentEquals(context.owner) -> {
                val renewedExpiry = maxOf(context.existing.expiresAtEpochMillis, expiresAtEpochMillis)
                updateClaim(
                    "expires_at_epoch_millis=$renewedExpiry, ${updatedIndexAssignment(context.appliedIndex)}",
                    context.key
                )
                context.existing.copy(expiresAtEpochMillis = renewedExpiry)
                    .toResult(context.command.key, WorkClaimStatus.CLAIMED)
            }
            context.existing != null && context.existing.isHeldAt(context.leaderTimestampEpochMillis) -> {
                touchClaim(context.key, context.appliedIndex)
                context.existing.toResult(context.command.key, WorkClaimStatus.HELD)
            }
            else -> acquireClaim(context, expiresAtEpochMillis)
        }
    }

    private fun acquireClaim(context: WorkClaimApplyContext, expiresAtEpochMillis: Long): WorkClaimResult {
        // Pruned claims leave no row behind, so a re-claimed key continues above every pruned token.
        val previousToken = context.existing?.fencingToken ?: scalarLong(READ_FENCING_FLOOR_SQL)
        if (previousToken == Long.MAX_VALUE) {
            reject("Work-claim fencing token is exhausted.")
        }
        val nextToken = previousToken + 1L
        execute(
            "INSERT INTO _selekt_cluster_work_claims(" +
                "work_key, owner, fencing_token, expires_at_epoch_millis, completed_value, last_updated_index" +
                ") VALUES(" +
                "X'${context.key.hex()}', X'${context.owner.hex()}', $nextToken, $expiresAtEpochMillis, " +
                "NULL, ${context.appliedIndex}) " +
                "ON CONFLICT(work_key) DO UPDATE SET owner=excluded.owner, " +
                "fencing_token=excluded.fencing_token, " +
                "expires_at_epoch_millis=excluded.expires_at_epoch_millis, completed_value=NULL, " +
                "last_updated_index=excluded.last_updated_index"
        )
        return StoredWorkClaim(context.owner, nextToken, expiresAtEpochMillis, null)
            .toResult(context.command.key, WorkClaimStatus.CLAIMED)
    }

    private fun completeClaim(context: WorkClaimApplyContext): WorkClaimResult = when {
        context.existing?.completedValue != null -> {
            touchClaim(context.key, context.appliedIndex)
            context.existing.toResult(context.command.key, WorkClaimStatus.COMPLETED)
        }
        context.existing != null && context.existing.matches(context.owner, context.command.fencingToken) &&
            context.existing.isValidAt(context.leaderTimestampEpochMillis) -> {
            val completedValue = context.command.completedValue.toByteArray()
            updateClaim(
                "completed_value=X'${completedValue.hex()}', expires_at_epoch_millis=0, " +
                    updatedIndexAssignment(context.appliedIndex),
                context.key
            )
            context.existing.copy(expiresAtEpochMillis = 0, completedValue = completedValue)
                .toResult(context.command.key, WorkClaimStatus.COMPLETED)
        }
        else -> rejectedClaim(context.command.key, context.existing)
    }

    private fun releaseClaim(context: WorkClaimApplyContext): WorkClaimResult {
        if (context.existing == null || !context.existing.matches(context.owner, context.command.fencingToken)) {
            return rejectedClaim(context.command.key, context.existing)
        }
        updateClaim(
            "owner=X'', expires_at_epoch_millis=0, ${updatedIndexAssignment(context.appliedIndex)}",
            context.key
        )
        return context.existing.copy(owner = ByteArray(0), expiresAtEpochMillis = 0)
            .toResult(context.command.key, WorkClaimStatus.RELEASED, context.command.owner)
    }

    private fun rejectedClaim(key: String, existing: StoredWorkClaim?): WorkClaimResult =
        (existing ?: StoredWorkClaim(ByteArray(0), 0, 0, null)).toResult(key, WorkClaimStatus.REJECTED)

    private fun touchClaim(key: ByteArray, appliedIndex: Long) {
        updateClaim(updatedIndexAssignment(appliedIndex), key)
    }

    private fun updateClaim(assignments: String, key: ByteArray) =
        execute("UPDATE _selekt_cluster_work_claims SET $assignments WHERE ${workKeyPredicate(key)}")

    private fun updatedIndexAssignment(appliedIndex: Long) = "last_updated_index=$appliedIndex"

    private fun workKeyPredicate(key: ByteArray) = "work_key=X'${key.hex()}'"

    private fun StoredWorkClaim.isHeldAt(epochMillis: Long) = expiresAtEpochMillis > epochMillis

    private fun StoredWorkClaim.isValidAt(epochMillis: Long) = expiresAtEpochMillis >= epochMillis

    private fun StoredWorkClaim.matches(expectedOwner: ByteArray, expectedToken: Long) =
        completedValue == null && owner.contentEquals(expectedOwner) && fencingToken == expectedToken

    private fun workClaimFor(key: ByteArray): StoredWorkClaim? {
        val statement = prepare(
            "SELECT owner, fencing_token, expires_at_epoch_millis, completed_value " +
                "FROM _selekt_cluster_work_claims WHERE ${workKeyPredicate(key)}"
        )
        try {
            return when (val result = sqlite.step(statement)) {
                SQL_ROW -> StoredWorkClaim(
                    owner = checkNotNull(sqlite.columnBlob(statement, 0)),
                    fencingToken = sqlite.columnInt64(statement, 1),
                    expiresAtEpochMillis = sqlite.columnInt64(statement, 2),
                    completedValue = sqlite.columnBlob(statement, 3)
                )
                SQL_DONE -> null
                else -> sqliteQueryFailed(result)
            }
        } finally {
            checkCode(sqlite.finalize(statement))
        }
    }

    private fun StoredWorkClaim.toResult(
        key: String,
        status: WorkClaimStatus,
        resultOwner: String = owner.toString(Charsets.UTF_8)
    ): WorkClaimResult = WorkClaimResult.newBuilder()
        .setStatus(status)
        .setKey(key)
        .setOwner(resultOwner)
        .setFencingToken(fencingToken)
        .setExpiresAtEpochMillis(expiresAtEpochMillis)
        .setCompletedValue(com.google.protobuf.ByteString.copyFrom(completedValue ?: ByteArray(0)))
        .build()

    private fun readAndValidateMetadata(): AppliedPosition {
        val statement = prepare(
            "SELECT cluster_id, database_generation_id, last_applied_term, last_applied_index, " +
                "schema_version, replication_format_version, last_leader_timestamp_epoch_millis " +
                "FROM _selekt_cluster_metadata WHERE singleton=1"
        )
        try {
            check(sqlite.step(statement) == SQL_ROW) { "Cluster metadata is missing." }
            check(sqlite.columnText(statement, 0) == clusterId) { "Database belongs to a different cluster." }
            check(sqlite.columnBlob(statement, 1)?.contentEquals(databaseGenerationId.toBytes()) == true) {
                "Database belongs to a different generation."
            }
            check(sqlite.columnInt(statement, 5) == REPLICATION_FORMAT_VERSION) {
                "Unsupported replication format."
            }
            schemaVersion = sqlite.columnInt64(statement, 4)
            lastLeaderTimestampEpochMillis = sqlite.columnInt64(statement, 6)
            return AppliedPosition(sqlite.columnInt64(statement, 2), sqlite.columnInt64(statement, 3))
        } finally {
            checkCode(sqlite.finalize(statement))
        }
    }

    private fun resultFor(requestId: ByteArray): AppliedOperationResult? {
        val statement = prepare(
            "SELECT deterministic_result, deterministic_error FROM _selekt_cluster_requests " +
                "WHERE request_id=X'${requestId.hex()}'"
        )
        try {
            return when (val result = sqlite.step(statement)) {
                SQL_ROW -> AppliedOperationResult(
                    deterministicResult = checkNotNull(sqlite.columnBlob(statement, 0)),
                    deterministicError = checkNotNull(sqlite.columnText(statement, 1))
                )
                SQL_DONE -> null
                else -> sqliteQueryFailed(result)
            }
        } finally {
            checkCode(sqlite.finalize(statement))
        }
    }

    private fun pruneRetainedState(
        operation: ReplicatedOperation,
        appliedIndex: Long,
        leaderTimestampEpochMillis: Long
    ) {
        val requestEntries = operation.requestRetentionEntries.takeIf { it > 0 } ?: retention.requestEntries
        val workClaimEntries = operation.workClaimRetentionEntries.takeIf { it > 0 } ?: retention.workClaimEntries
        if (appliedIndex > requestEntries) {
            val cutoff = appliedIndex - requestEntries
            execute("DELETE FROM _selekt_cluster_requests WHERE applied_index <= $cutoff")
        }
        if (appliedIndex > workClaimEntries) {
            val cutoff = appliedIndex - workClaimEntries
            val prunable = "FROM _selekt_cluster_work_claims WHERE last_updated_index <= $cutoff AND (" +
                "completed_value IS NOT NULL OR expires_at_epoch_millis=0 OR " +
                "expires_at_epoch_millis < $leaderTimestampEpochMillis)"
            execute(
                "UPDATE _selekt_cluster_metadata SET work_claim_fencing_floor=max(work_claim_fencing_floor, " +
                    "coalesce((SELECT max(fencing_token) $prunable), 0)) WHERE singleton=1"
            )
            execute("DELETE $prunable")
        }
    }

    private fun scalarLong(sql: String): Long {
        val statement = prepare(sql)
        try {
            check(sqlite.step(statement) == SQL_ROW) { "Expected one SQLite row." }
            return sqlite.columnInt64(statement, 0)
        } finally {
            checkCode(sqlite.finalize(statement))
        }
    }

    private fun reservedSchemaObjects(): Set<SchemaObject> {
        val statement = prepare(
            "SELECT type, lower(name) FROM sqlite_schema " +
                "WHERE name IS NOT NULL AND substr(name, 1, 16) = '_selekt_cluster_' COLLATE NOCASE"
        )
        try {
            return buildSet {
                while (true) {
                    when (val result = sqlite.step(statement)) {
                        SQL_ROW -> add(
                            SchemaObject(
                                type = checkNotNull(sqlite.columnText(statement, 0)),
                                name = checkNotNull(sqlite.columnText(statement, 1))
                            )
                        )
                        SQL_DONE -> return@buildSet
                        else -> sqliteQueryFailed(result)
                    }
                }
            }
        } finally {
            checkCode(sqlite.finalize(statement))
        }
    }

    private fun prepare(sql: String): Long {
        val holder = LongArray(1)
        checkCode(sqlite.prepareV2(database, sql, sql.length, holder))
        return holder[0]
    }

    private fun sqliteQueryFailed(result: Int): Nothing =
        error("SQLite query failed with code $result: ${sqlite.errorMessage(database)}")

    private fun execute(sql: String) = checkCode(sqlite.exec(database, sql))

    private fun executeSchema(sql: String) {
        val result = sqlite.clusterSchemaExec(database, sql)
        val primaryCode = result and 0xff
        when {
            result == SQL_OK -> Unit
            primaryCode == SQL_AUTH -> reject(
                "Schema command is not permitted: only a single CREATE, ALTER, DROP or REINDEX of application " +
                    "tables, indexes or views is allowed."
            )
            primaryCode == SQL_MISUSE -> reject("Schema commands must contain exactly one SQL statement.")
            isEnvironmentalSQLiteFailure(result) -> checkCode(result)
            else -> reject("Schema command failed (SQLite code $primaryCode).")
        }
    }

    private fun validateReplicationSchema(rejectUnsupported: Boolean = false) {
        val result = sqlite.validateClusterReplicationSchema(database)
        if (result == SQL_CONSTRAINT) {
            val message = "Cluster replication requires every explicit primary-key column to be NOT NULL; " +
                "virtual tables are not supported."
            if (rejectUnsupported) {
                reject(message)
            }
            error(message)
        }
        checkCode(result)
    }

    private fun checkCode(code: Int) {
        if (code != SQL_OK) {
            throw SQLiteStoreException(code, sqlite.errorMessage(database))
        }
    }

    private fun openDatabase(): Long {
        createOwnerOnlyDirectories(checkNotNull(databasePath.parent))
        restrictFileToOwner(databasePath)
        val holder = LongArray(1)
        val result = sqlite.openV2(databasePath.toString(), SQLITE_OPEN_READWRITE_OR_CREATE, holder)
        check(result == SQL_OK) { "Unable to open cluster database: SQLite code $result" }
        val opened = holder[0]
        val timeoutResult = sqlite.busyTimeout(opened, busyTimeoutMillis)
        if (timeoutResult != SQL_OK) {
            val detail = sqlite.errorMessage(opened)
            runCatching { sqlite.closeV2(opened) }
            throw SQLiteStoreException(timeoutResult, detail)
        }
        // Defensive mode stops SQL from corrupting the database file, for example through writable_schema.
        val defensiveResult = sqlite.databaseConfig(opened, SQLiteDbConfig.DEFENSIVE.code, 1)
        if (defensiveResult != SQL_OK) {
            val detail = sqlite.errorMessage(opened)
            runCatching { sqlite.closeV2(opened) }
            throw SQLiteStoreException(defensiveResult, detail)
        }
        return opened
    }


    private fun ByteArray.hex(): String = joinToString(separator = "") { byte ->
        "%02x".format(byte.toInt() and 0xff)
    }

    private fun String.sqlLiteral(): String = "'${replace("'", "''")}'"

    private data class StoredWorkClaim(
        val owner: ByteArray,
        val fencingToken: Long,
        val expiresAtEpochMillis: Long,
        val completedValue: ByteArray?
    )

    private data class WorkClaimApplyContext(
        val command: WorkClaimCommand,
        val key: ByteArray,
        val owner: ByteArray,
        val existing: StoredWorkClaim?,
        val leaderTimestampEpochMillis: Long,
        val appliedIndex: Long
    )

    private data class AppliedTransaction(
        val result: AppliedOperationResult,
        val schemaVersion: Long
    )
}

internal class SQLiteStoreException(val code: Int, detail: String) :
    IllegalStateException("SQLite operation failed with code $code: $detail")

internal class SQLiteBusyRetryPolicy(
    private val backoffMillis: List<Long> = listOf(10L, 20L, 40L),
    private val sleeper: (Long) -> Unit = Thread::sleep
) {
    init {
        require(backoffMillis.all { it > 0 }) { "SQLite busy-retry backoffs must be positive." }
    }

    fun <T> execute(operation: () -> T): T {
        var retries = 0
        while (true) {
            try {
                return operation()
            } catch (failure: SQLiteStoreException) {
                val primaryCode = failure.code and 0xff
                val retryable = primaryCode == SQL_BUSY || primaryCode == SQL_LOCKED
                if (!retryable || retries == backoffMillis.size) {
                    throw failure
                }
                sleeper(backoffMillis[retries++])
            }
        }
    }
}

private class DeterministicOperationException(message: String) : IllegalArgumentException(message)

private fun reject(message: String): Nothing = throw DeterministicOperationException(message)

private const val REQUEST_ID_REUSED =
    "The request ID was already used for a different operation; the operation was not applied."

private fun malformedChangeset(code: Int) = "Changeset is malformed (SQLite code $code)."

private const val REQUEST_ID_BYTES = 16

private const val DEFAULT_BUSY_TIMEOUT_MILLIS = 5_000
