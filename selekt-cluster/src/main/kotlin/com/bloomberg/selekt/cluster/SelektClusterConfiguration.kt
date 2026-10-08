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

import com.bloomberg.selekt.cluster.internal.MAXIMUM_REPLICATED_TRANSACTION_BYTES
import java.net.InetSocketAddress
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

enum class SelektClusterMemberRole {
    VOTER,
    LISTENER
}

data class SelektClusterMember(
    val nodeId: String,
    val address: InetSocketAddress,
    val role: SelektClusterMemberRole = SelektClusterMemberRole.VOTER
) {
    init {
        require(NODE_ID.matches(nodeId)) { "Invalid cluster node ID: $nodeId" }
        require(address.port in 1..65535) { "Cluster member port must be between 1 and 65535." }
    }

    private companion object {
        val NODE_ID = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
    }
}

/** Mutual-TLS material. The leaf requires URI SAN `selekt-cluster://<clusterId>/<nodeId>` and a dedicated CA. */
data class SelektClusterTlsConfiguration(
    val privateKey: Path,
    val certificateChain: Path,
    val trustStore: Path
) {
    init {
        listOf(privateKey, certificateChain, trustStore).forEach {
            require(it.isAbsolute) { "TLS paths must be absolute: $it" }
        }
    }
}

data class SelektClusterConfiguration(
    val clusterId: String,
    val databaseGenerationId: UUID,
    val nodeId: String,
    val databasePath: Path,
    val raftDirectory: Path,
    val bindAddress: InetSocketAddress,
    val members: List<SelektClusterMember>,
    val tls: SelektClusterTlsConfiguration? = null,
    val allowInsecureTransport: Boolean = false,
    val requestTimeout: Duration = Duration.ofSeconds(10),
    val stateStoreBusyTimeout: Duration = Duration.ofSeconds(5),
    val maximumWorkClaimLease: Duration = Duration.ofHours(1),
    val maximumTransactionBytes: Int = 4 * 1024 * 1024,
    val requestDeduplicationRetentionEntries: Long = 100_000,
    val workClaimRetentionEntries: Long = 100_000,
    val snapshotThresholdEntries: Long = 10_000,
    val snapshotRetentionFileCount: Int = 2,
    val operationDeadline: Duration = Duration.ofSeconds(30),
    val transactionLease: Duration = Duration.ofSeconds(30)
) {
    init {
        require(CLUSTER_ID.matches(clusterId)) { "Invalid cluster ID: $clusterId" }
        require(databasePath.isAbsolute) { "Database path must be absolute." }
        require(raftDirectory.isAbsolute) { "Raft directory must be absolute." }
        require(databasePath.normalize() != raftDirectory.normalize()) {
            "Database and Raft storage paths must be distinct."
        }
        require(bindAddress.port in 1..65535) { "Bind port must be between 1 and 65535." }
        require(members.map(SelektClusterMember::nodeId).distinct().size == members.size) {
            "Cluster node IDs must be unique."
        }
        require(members.map(SelektClusterMember::address).distinct().size == members.size) {
            "Cluster advertised addresses must be unique."
        }
        require(members.any { it.nodeId == nodeId }) { "Local node must be present in members." }
        val voterCount = members.count { it.role == SelektClusterMemberRole.VOTER }
        require(voterCount >= 3) {
            "The cluster requires at least three voters."
        }
        require(!requestTimeout.isZero && !requestTimeout.isNegative) { "Request timeout must be positive." }
        require(stateStoreBusyTimeout.toMillis() in 1..Int.MAX_VALUE.toLong()) {
            "State-store busy timeout must be between 1ms and ${Int.MAX_VALUE}ms."
        }
        require(!maximumWorkClaimLease.isZero && !maximumWorkClaimLease.isNegative) {
            "Maximum work-claim lease must be positive."
        }
        require(maximumWorkClaimLease <= Duration.ofMillis(Long.MAX_VALUE)) {
            "Maximum work-claim lease must fit in signed epoch milliseconds."
        }
        require(maximumTransactionBytes in 1..MAXIMUM_TRANSACTION_BYTES_LIMIT) {
            "Maximum transaction size must be between 1 byte and $MAXIMUM_TRANSACTION_BYTES_LIMIT bytes."
        }
        require(requestDeduplicationRetentionEntries > 0) {
            "Request deduplication retention must be positive."
        }
        require(workClaimRetentionEntries > 0) { "Work-claim retention must be positive." }
        require(snapshotThresholdEntries > 0) { "Snapshot threshold must be positive." }
        require(snapshotRetentionFileCount > 0) { "Snapshot retention file count must be positive." }
        require(operationDeadline >= requestTimeout) {
            "Operation deadline must be at least the request timeout."
        }
        require(!transactionLease.isZero && !transactionLease.isNegative) { "Transaction lease must be positive." }
        require(tls != null || allowInsecureTransport) {
            "Mutual TLS is required unless insecure transport is explicitly enabled."
        }
        require(tls != null || bindAddress.address?.isLoopbackAddress == true) {
            "Insecure transport may bind only to a loopback address."
        }
    }

    private companion object {
        val CLUSTER_ID = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
        const val MAXIMUM_TRANSACTION_BYTES_LIMIT = MAXIMUM_REPLICATED_TRANSACTION_BYTES
    }
}
