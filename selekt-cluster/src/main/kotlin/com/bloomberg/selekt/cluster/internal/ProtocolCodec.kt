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

import com.bloomberg.selekt.cluster.ClusterCommitException
import com.bloomberg.selekt.cluster.ClusterCommitResult
import com.bloomberg.selekt.cluster.ClusterWorkClaimResult
import com.bloomberg.selekt.cluster.ClusterWorkClaimStatus
import com.bloomberg.selekt.cluster.internal.protocol.OperationResult
import com.bloomberg.selekt.cluster.internal.protocol.ReplicatedOperation
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimAction
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimResult
import com.google.protobuf.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

internal const val PROTOCOL_VERSION = 4
internal const val REPLICATION_FORMAT_VERSION = 1
internal const val MAXIMUM_REPLICATED_TRANSACTION_BYTES = 64 * 1024 * 1024

internal data class ReplicatedOperationLimits(
    val maximumTransactionBytes: Int,
    val maximumWorkClaimLeaseMillis: Long
)

internal fun UUID.toBytes(): ByteArray = ByteBuffer.allocate(Long.SIZE_BYTES * 2)
    .putLong(mostSignificantBits)
    .putLong(leastSignificantBits)
    .array()

internal fun ByteArray.toUuid(): UUID {
    require(size == Long.SIZE_BYTES * 2) { "UUID encoding must contain 16 bytes." }
    return ByteBuffer.wrap(this).let { UUID(it.long, it.long) }
}

internal fun ReplicatedOperation.validate(
    expectedClusterId: String,
    expectedDatabaseGenerationId: UUID,
    limits: ReplicatedOperationLimits,
    leaderStamped: Boolean = true
) {
    // Identity mismatches indicate misconfiguration or version skew rather than a bad entry, so they still fail-stop.
    require(protocolVersion == PROTOCOL_VERSION) { "Unsupported protocol version: $protocolVersion" }
    require(clusterId == expectedClusterId) { "Operation belongs to a different cluster." }
    require(databaseGenerationId.toByteArray().contentEquals(expectedDatabaseGenerationId.toBytes())) {
        "Operation belongs to a different database generation."
    }
    requireValid(requestId.size() == 16) { "Request ID must contain 16 bytes." }
    requireValid(payloadCase != ReplicatedOperation.PayloadCase.PAYLOAD_NOT_SET) { "Operation payload is required." }
    val effectiveLimits = validateLeaderPolicy(leaderStamped, limits)
    requireValid(leaderTimestampEpochMillis == 0L || hasWorkClaim()) {
        "Only work-claim operations may carry a leader timestamp."
    }
    validateVariablePayloads(effectiveLimits.maximumTransactionBytes)
    if (hasWorkClaim()) {
        validateWorkClaim(effectiveLimits, leaderStamped)
    }
}

private fun ReplicatedOperation.validateVariablePayloads(maximumBytes: Int) {
    if (hasTransactionChangeset()) {
        requireValid(!transactionChangeset.changeset.isEmpty) { "Empty changesets must not be proposed." }
        requireValid(transactionChangeset.changeset.size() <= maximumBytes) {
            "Changeset exceeds the configured transaction limit."
        }
        requireValid(transactionChangeset.deterministicResult.size() <= maximumBytes) {
            "Deterministic result exceeds the configured transaction limit."
        }
        requireValid(
            transactionChangeset.changeset.size() <= maximumBytes - transactionChangeset.deterministicResult.size()
        ) {
            "Combined changeset and deterministic result exceed the configured transaction limit."
        }
    }
    if (hasSchemaCommand()) {
        requireValid(schemaCommand.sql.toByteArray().size <= maximumBytes) {
            "Schema command exceeds the configured transaction limit."
        }
    }
}

private fun ReplicatedOperation.validateWorkClaim(
    limits: ReplicatedOperationLimits,
    leaderStamped: Boolean
) {
    val claim = workClaim
    if (leaderStamped) {
        requireValid(leaderTimestampEpochMillis > 0L) { "A work claim requires a leader timestamp." }
    } else {
        requireValid(leaderTimestampEpochMillis == 0L) { "Clients must not set the leader timestamp." }
    }
    requireValid(claim.key.isNotBlank() && claim.key.toByteArray().size <= MAXIMUM_WORK_KEY_BYTES) {
        "Work-claim keys must contain between 1 and $MAXIMUM_WORK_KEY_BYTES UTF-8 bytes."
    }
    requireValid(claim.owner.isNotBlank() && claim.owner.toByteArray().size <= MAXIMUM_WORK_OWNER_BYTES) {
        "Work-claim owners must contain between 1 and $MAXIMUM_WORK_OWNER_BYTES UTF-8 bytes."
    }
    // This applies even when completed_value is irrelevant to the selected action. Otherwise a handcrafted
    // GET_OR_CLAIM or RELEASE can carry an ignored, unbounded blob in every replica's Raft log.
    requireValid(claim.completedValue.size() <= limits.maximumTransactionBytes) {
        "Completed work value exceeds the configured transaction limit."
    }
    when (claim.action) {
        WorkClaimAction.GET_OR_CLAIM -> {
            requireValid(claim.leaseDurationMillis in 1..limits.maximumWorkClaimLeaseMillis) {
                "Work-claim lease must be positive and no greater than ${limits.maximumWorkClaimLeaseMillis}ms."
            }
            if (leaderStamped) {
                requireValid(leaderTimestampEpochMillis <= Long.MAX_VALUE - claim.leaseDurationMillis) {
                    "Work-claim expiry exceeds the supported timestamp range."
                }
            }
        }
        WorkClaimAction.COMPLETE ->
            requireValid(claim.fencingToken > 0) { "Completing work requires a fencing token." }
        WorkClaimAction.RELEASE -> requireValid(claim.fencingToken > 0) {
            "Releasing work requires a fencing token."
        }
        WorkClaimAction.UNRECOGNIZED -> requireValid(false) { "Unrecognized work-claim action." }
    }
}

private fun ReplicatedOperation.validateLeaderPolicy(
    leaderStamped: Boolean,
    localLimits: ReplicatedOperationLimits
): ReplicatedOperationLimits {
    val stampsLimits = maximumTransactionBytes != 0L || maximumWorkClaimLeaseMillis != 0L
    if (!leaderStamped) {
        requireValid(requestRetentionEntries == 0L && workClaimRetentionEntries == 0L && !stampsLimits) {
            "Clients must not set replicated policy."
        }
    } else {
        requireValid(requestRetentionEntries > 0) { "Request retention must be positive." }
        requireValid(workClaimRetentionEntries > 0) { "Work-claim retention must be positive." }
    }
    // Committed entries are checked against the leader's stamped limits, so replicas configured differently reach
    // the same verdict. Entries written before limits were stamped fall back to the local configuration.
    if (!leaderStamped || !stampsLimits) {
        return localLimits
    }
    requireValid(maximumTransactionBytes in 1..MAXIMUM_REPLICATED_TRANSACTION_BYTES) {
        "Stamped transaction limit must be between 1 and $MAXIMUM_REPLICATED_TRANSACTION_BYTES bytes."
    }
    requireValid(maximumWorkClaimLeaseMillis > 0) { "Stamped work-claim lease limit must be positive." }
    return ReplicatedOperationLimits(maximumTransactionBytes.toInt(), maximumWorkClaimLeaseMillis)
}

/**
 * The content of an operation is invalid. The verdict depends only on the operation's bytes and the leader's stamped
 * policy, so a committed entry failing this way is rejected identically on every replica instead of halting it.
 */
internal class InvalidOperationException(message: String) : IllegalArgumentException(message)

private inline fun requireValid(value: Boolean, message: () -> String) {
    if (!value) {
        throw InvalidOperationException(message())
    }
}

/**
 * Returns a SHA-256 digest identifying what this operation asks for, ignoring the fields that legitimately differ
 * between retries of the same request: the leader-stamped time, retention and limits, and a changeset's capture-time
 * base position and schema version, which advance once the first attempt commits.
 */
internal fun ReplicatedOperation.identityDigest(): ByteArray {
    val canonical = toBuilder()
        .clearLeaderTimestampEpochMillis()
        .clearRequestRetentionEntries()
        .clearWorkClaimRetentionEntries()
        .clearMaximumTransactionBytes()
        .clearMaximumWorkClaimLeaseMillis()
    if (hasTransactionChangeset()) {
        canonical.transactionChangeset = transactionChangeset.toBuilder()
            .clearBaseAppliedTerm()
            .clearBaseAppliedIndex()
            .clearExpectedSchemaVersion()
            .build()
    }
    return MessageDigest.getInstance("SHA-256").digest(canonical.build().toByteArray())
}

internal fun OperationResult.toPublicResult(): ClusterCommitResult {
    check(error.isEmpty()) { error }
    return ClusterCommitResult(
        requestId = requestId.toByteArray().toUuid(),
        appliedTerm = appliedTerm,
        appliedIndex = appliedIndex,
        deterministicResult = deterministicResult.toByteArray()
    )
}

internal fun ClusterCommitResult.toWorkClaimResult(): ClusterWorkClaimResult = try {
    val result = WorkClaimResult.parseFrom(deterministicResult)
    ClusterWorkClaimResult(
        requestId = requestId,
        status = ClusterWorkClaimStatus.valueOf(result.status.name),
        key = result.key,
        owner = result.owner,
        fencingToken = result.fencingToken,
        expiresAtEpochMillis = result.expiresAtEpochMillis,
        completedValue = result.completedValue.toByteArray(),
        appliedTerm = appliedTerm,
        appliedIndex = appliedIndex
    )
} catch (failure: InvalidProtocolBufferException) {
    throw ClusterCommitException("Work claim committed but its result is invalid; the outcome is unknown.", failure)
} catch (failure: IllegalArgumentException) {
    throw ClusterCommitException("Work claim committed but its result is invalid; the outcome is unknown.", failure)
}

internal fun resultMessage(
    requestId: ByteString,
    term: Long,
    index: Long,
    result: AppliedOperationResult
): OperationResult = OperationResult.newBuilder()
    .setProtocolVersion(PROTOCOL_VERSION)
    .setRequestId(requestId)
    .setAppliedTerm(term)
    .setAppliedIndex(index)
    .setDeterministicResult(ByteString.copyFrom(result.deterministicResult))
    .setError(result.deterministicError)
    .build()

private const val MAXIMUM_WORK_KEY_BYTES = 4096
private const val MAXIMUM_WORK_OWNER_BYTES = 256
