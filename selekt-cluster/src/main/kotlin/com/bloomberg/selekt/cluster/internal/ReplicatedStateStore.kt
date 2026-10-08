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

import com.bloomberg.selekt.cluster.internal.protocol.ReplicatedOperation
import java.io.Closeable
import java.nio.file.Path

internal data class AppliedPosition(val term: Long, val index: Long)

internal data class AppliedOperationResult(
    val deterministicResult: ByteArray = ByteArray(0),
    val deterministicError: String = ""
)

internal interface ReplicatedStateStore : Closeable {
    val lastApplied: AppliedPosition
    val schemaVersion: Long
    val lastLeaderTimestampEpochMillis: Long

    /** Applies the operation and persists [position] atomically with its effects and durable retry result. */
    fun apply(operation: ReplicatedOperation, position: AppliedPosition): AppliedOperationResult

    /**
     * Durably records a committed entry as deterministically rejected without applying its effects, persisting
     * [position] atomically with the rejection.
     */
    fun recordRejection(operation: ReplicatedOperation, position: AppliedPosition, error: String): AppliedOperationResult

    /** Rejects a proposal whose content cannot be applied, before the leader appends it to the Raft log. */
    fun validateProposal(operation: ReplicatedOperation) = Unit

    fun query(request: ByteArray): ByteArray

    fun writeSnapshot(destination: Path, position: AppliedPosition)

    fun restoreSnapshot(source: Path): AppliedPosition
}

internal const val LEADER_TIMESTAMP_BACKWARDS = "Leader timestamp must not move backwards."
