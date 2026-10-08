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

package com.bloomberg.selekt.cluster

import java.util.UUID

/** The durable database state against which a speculative transaction is evaluated. */
data class ClusterDatabaseState(
    val schemaVersion: Long,
    val appliedTerm: Long,
    val appliedIndex: Long
)

data class ClusterCommitResult(
    val requestId: UUID,
    val appliedTerm: Long,
    val appliedIndex: Long,
    val deterministicResult: ByteArray
) {
    override fun equals(other: Any?): Boolean = other is ClusterCommitResult &&
        requestId == other.requestId &&
        appliedTerm == other.appliedTerm &&
        appliedIndex == other.appliedIndex &&
        deterministicResult.contentEquals(other.deterministicResult)

    override fun hashCode(): Int {
        var result = requestId.hashCode()
        result = 31 * result + appliedTerm.hashCode()
        result = 31 * result + appliedIndex.hashCode()
        result = 31 * result + deterministicResult.contentHashCode()
        return result
    }
}

open class ClusterCommitException(message: String, cause: Throwable? = null) : Exception(message, cause)

class ClusterOperationRejectedException(message: String) : ClusterCommitException(message)

class ClusterReadException(message: String, cause: Throwable? = null) : Exception(message, cause)

enum class ClusterWorkClaimStatus {
    CLAIMED,
    HELD,
    COMPLETED,
    RELEASED,
    REJECTED
}

data class ClusterWorkClaimResult(
    val requestId: UUID,
    val status: ClusterWorkClaimStatus,
    val key: String,
    val owner: String,
    val fencingToken: Long,
    val expiresAtEpochMillis: Long,
    val completedValue: ByteArray,
    val appliedTerm: Long,
    val appliedIndex: Long
) {
    override fun equals(other: Any?): Boolean = other is ClusterWorkClaimResult &&
        requestId == other.requestId &&
        status == other.status &&
        key == other.key &&
        owner == other.owner &&
        fencingToken == other.fencingToken &&
        expiresAtEpochMillis == other.expiresAtEpochMillis &&
        completedValue.contentEquals(other.completedValue) &&
        appliedTerm == other.appliedTerm &&
        appliedIndex == other.appliedIndex

    override fun hashCode(): Int {
        var result = requestId.hashCode()
        result = 31 * result + status.hashCode()
        result = 31 * result + key.hashCode()
        result = 31 * result + owner.hashCode()
        result = 31 * result + fencingToken.hashCode()
        result = 31 * result + expiresAtEpochMillis.hashCode()
        result = 31 * result + completedValue.contentHashCode()
        result = 31 * result + appliedTerm.hashCode()
        result = 31 * result + appliedIndex.hashCode()
        return result
    }
}
