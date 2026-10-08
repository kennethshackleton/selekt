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

package com.bloomberg.selekt.cluster

import com.bloomberg.selekt.cluster.internal.PROTOCOL_VERSION
import com.bloomberg.selekt.cluster.internal.ClusterRpcAuthorizer
import com.bloomberg.selekt.cluster.internal.ClusterRpcMembership
import com.bloomberg.selekt.cluster.internal.InsecureClusterRpcPolicy
import com.bloomberg.selekt.cluster.internal.ReplicatedOperationLimits
import com.bloomberg.selekt.cluster.internal.ReplicatedStateRetention
import com.bloomberg.selekt.cluster.internal.SelektRatisStateMachine
import com.bloomberg.selekt.cluster.internal.SelektStateMachineSettings
import com.bloomberg.selekt.cluster.internal.SqliteChangesetStateStore
import com.bloomberg.selekt.cluster.internal.restrictDirectoryToOwner
import com.bloomberg.selekt.cluster.internal.identifiesClusterNode
import com.bloomberg.selekt.cluster.internal.protocol.OperationResult
import com.bloomberg.selekt.cluster.internal.protocol.ReplicatedOperation
import com.bloomberg.selekt.cluster.internal.protocol.SchemaCommand
import com.bloomberg.selekt.cluster.internal.protocol.TransactionChangeset
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimAction
import com.bloomberg.selekt.cluster.internal.protocol.WorkClaimCommand
import com.bloomberg.selekt.cluster.internal.toBytes
import com.bloomberg.selekt.cluster.internal.toPublicResult
import com.bloomberg.selekt.cluster.internal.toWorkClaimResult
import com.google.protobuf.ByteString
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.apache.ratis.RaftConfigKeys
import org.apache.ratis.client.RaftClient
import org.apache.ratis.client.RaftClientConfigKeys
import org.apache.ratis.client.retry.RequestTypeDependentRetryPolicy
import org.apache.ratis.conf.Parameters
import org.apache.ratis.conf.RaftProperties
import org.apache.ratis.grpc.GrpcConfigKeys
import org.apache.ratis.grpc.GrpcTlsConfig
import org.apache.ratis.grpc.server.GrpcServices
import org.apache.ratis.proto.RaftProtos
import org.apache.ratis.protocol.Message
import org.apache.ratis.protocol.RaftGroup
import org.apache.ratis.protocol.RaftGroupId
import org.apache.ratis.protocol.RaftPeer
import org.apache.ratis.protocol.RaftPeerId
import org.apache.ratis.protocol.SetConfigurationRequest
import org.apache.ratis.retry.RetryPolicies
import org.apache.ratis.retry.RetryPolicy
import org.apache.ratis.rpc.SupportedRpcType
import org.apache.ratis.security.TlsConf
import org.apache.ratis.server.DivisionInfo
import org.apache.ratis.server.RaftServer
import org.apache.ratis.server.RaftServerConfigKeys
import org.apache.ratis.server.storage.RaftStorage
import org.apache.ratis.util.SizeInBytes
import org.apache.ratis.util.TimeDuration
import org.slf4j.LoggerFactory

data class SelektClusterStatus(
    val nodeId: String,
    val role: String,
    val leaderId: String?,
    val term: Long,
    val appliedIndex: Long,
    val leaderReady: Boolean,
    val alive: Boolean
)

/**
 * Experimental embedded Raft participant. The initial API accepts already-captured SQLite changesets;
 * JDBC transaction capture will be layered on top only after the Phase 0 commit-boundary spike succeeds.
 */
@Suppress("TooManyFunctions")
class SelektClusterNode private constructor(
    private val configuration: SelektClusterConfiguration,
    applyCoordinator: StateMachineApplyCoordinator
) : Closeable {
    private val started = AtomicBoolean(false)
    private val used = AtomicBoolean(false)
    private val groupId = clusterGroupId(configuration.clusterId)
    private val localPeerId = RaftPeerId.valueOf(configuration.nodeId)
    private val group = RaftGroup.valueOf(groupId, configuration.members.map(SelektClusterMember::toRaftPeer))
    private val properties = configuration.toRaftProperties()
    private val rpcAuthorizer = ClusterRpcAuthorizer(
        configuration.clusterId,
        ClusterRpcMembership(
            voters = configuration.members.filter { it.role == SelektClusterMemberRole.VOTER }
                .mapTo(mutableSetOf(), SelektClusterMember::nodeId),
            listeners = configuration.members.filter { it.role == SelektClusterMemberRole.LISTENER }
                .mapTo(mutableSetOf(), SelektClusterMember::nodeId)
        )
    )
    private val rpcPolicy: GrpcServices.Customizer =
        if (configuration.tls == null) InsecureClusterRpcPolicy() else rpcAuthorizer
    private val attestationExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "selekt-cluster-voter-attestation").apply { isDaemon = true }
    }
    private val pendingAttestations = ConcurrentHashMap.newKeySet<String>()
    private val attestationAttempts = AttestationAttemptLimiter(
        retryIntervalNanos = ATTESTATION_RETRY_INTERVAL_NANOS,
        maximumEntries = MAXIMUM_ATTESTATION_ATTEMPTS
    )
    private val parameters = configuration.toRaftParameters(rpcPolicy)
    private val retention = ReplicatedStateRetention(
        requestEntries = configuration.requestDeduplicationRetentionEntries,
        workClaimEntries = configuration.workClaimRetentionEntries
    )
    init {
        restrictDirectoryToOwner(configuration.raftDirectory)
    }

    private val stateMachine = SelektRatisStateMachine(
        clusterId = configuration.clusterId,
        databaseGenerationId = configuration.databaseGenerationId,
        settings = SelektStateMachineSettings(
            operationLimits = ReplicatedOperationLimits(
                maximumTransactionBytes = configuration.maximumTransactionBytes,
                maximumWorkClaimLeaseMillis = configuration.maximumWorkClaimLease.toMillis()
            ),
            retention = retention,
            snapshotRetentionFileCount = configuration.snapshotRetentionFileCount
        ),
        store = SqliteChangesetStateStore(
            databasePath = configuration.databasePath,
            clusterId = configuration.clusterId,
            databaseGenerationId = configuration.databaseGenerationId,
            busyTimeoutMillis = configuration.stateStoreBusyTimeout.toMillis().toInt(),
            retention = retention
        ),
        applyCoordinator = applyCoordinator
    )
    private val server = try {
        RaftServer.newBuilder()
            .setServerId(RaftPeerId.valueOf(configuration.nodeId))
            .setGroup(group)
            .setOption(RaftStorage.StartupOption.RECOVER)
            .setProperties(properties)
            .setParameters(parameters)
            .setStateMachine(stateMachine)
            .build()
    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
        runCatching(stateMachine::close).exceptionOrNull()?.let(failure::addSuppressed)
        attestationExecutor.shutdownNow()
        throw failure
    }
    private lateinit var client: RaftClient

    /** Starts the node. A node can be started at most once; after a failed start or a close, open a new node. */
    fun start() {
        check(used.compareAndSet(false, true)) { "Cluster node has already been started or closed." }
        started.set(true)
        try {
            if (configuration.tls == null) {
                LOGGER.warn(
                    "SECURITY WARNING: Selekt cluster node {} is using unauthenticated loopback transport; " +
                        "this mode is only for isolated tests.",
                    configuration.nodeId
                )
            }
            server.start()
            rpcAuthorizer.useMembership { server.getDivision(groupId).rpcMembership() }
            rpcAuthorizer.onVoterAttestationNeeded(::requestVoterAttestation)
            client = RaftClient.newBuilder()
                .setRaftGroup(server.getDivision(groupId).group)
                .setProperties(properties)
                .setParameters(parameters)
                .setRetryPolicy(configuration.boundedRetryPolicy())
                .build()
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            started.set(false)
            attestationExecutor.shutdownNow()
            if (::client.isInitialized) {
                runCatching(client::close).exceptionOrNull()?.let(failure::addSuppressed)
            }
            runCatching(server::close).exceptionOrNull()?.let(failure::addSuppressed)
            runCatching(stateMachine::close).exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    /**
     * Submits a changeset without its capture-time database position.
     *
     * This overload cannot provide snapshot-isolation fencing: it reads the position at submission time, after the
     * changeset was captured. Capture [databaseState] with the transaction and use the corresponding overload.
     */
    @Deprecated("Capture ClusterDatabaseState with the transaction and pass it to submitChangeset.")
    fun submitChangeset(
        requestId: UUID,
        changeset: ByteArray,
        deterministicResult: ByteArray = ByteArray(0)
    ): ClusterCommitResult {
        val databaseState = databaseState()
        return submitChangeset(
            requestId = requestId,
            changeset = changeset,
            databaseState = databaseState,
            deterministicResult = deterministicResult
        )
    }

    /**
     * Submits a changeset with schema fencing but without its capture-time Raft position.
     *
     * This overload cannot provide snapshot-isolation fencing. Capture [databaseState] with the transaction and use
     * the corresponding overload.
     */
    @Deprecated("Capture ClusterDatabaseState with the transaction and pass it to submitChangeset.")
    fun submitChangeset(
        requestId: UUID,
        changeset: ByteArray,
        expectedSchemaVersion: Long,
        deterministicResult: ByteArray = ByteArray(0)
    ): ClusterCommitResult {
        val databaseState = databaseState()
        return submitChangeset(
            requestId = requestId,
            changeset = changeset,
            databaseState = databaseState.copy(schemaVersion = expectedSchemaVersion),
            deterministicResult = deterministicResult
        )
    }

    /** Submits a changeset captured against the specified durable database state. */
    fun submitChangeset(
        requestId: UUID,
        changeset: ByteArray,
        databaseState: ClusterDatabaseState,
        deterministicResult: ByteArray = ByteArray(0)
    ): ClusterCommitResult {
        require(changeset.isNotEmpty()) { "Empty changesets must not be submitted to Raft." }
        require(changeset.size <= configuration.maximumTransactionBytes) {
            "Changeset exceeds the configured transaction limit."
        }
        require(deterministicResult.size <= configuration.maximumTransactionBytes) {
            "Deterministic result exceeds the configured transaction limit."
        }
        require(changeset.size <= configuration.maximumTransactionBytes - deterministicResult.size) {
            "Combined changeset and deterministic result exceed the configured transaction limit."
        }
        val payload = TransactionChangeset.newBuilder()
            .setChangeset(ByteString.copyFrom(changeset))
            .setDeterministicResult(ByteString.copyFrom(deterministicResult))
            .setExpectedSchemaVersion(databaseState.schemaVersion)
            .setBaseAppliedTerm(databaseState.appliedTerm)
            .setBaseAppliedIndex(databaseState.appliedIndex)
            .build()
        return submit(baseOperation(requestId).setTransactionChangeset(payload).build())
    }

    /** Returns the durable state against which local database transactions execute. */
    fun databaseState(): ClusterDatabaseState {
        check(started.get()) { CLUSTER_NOT_STARTED }
        return stateMachine.databaseState()
    }

    /** Returns the schema version of this node's applied database state. */
    fun databaseSchemaVersion(): Long = databaseState().schemaVersion

    fun submitSchemaCommand(
        requestId: UUID,
        expectedVersion: Long,
        targetVersion: Long,
        sql: String
    ): ClusterCommitResult {
        require(sql.toByteArray().size <= configuration.maximumTransactionBytes) {
            "Schema command exceeds the configured transaction limit."
        }
        val payload = SchemaCommand.newBuilder()
            .setExpectedSchemaVersion(expectedVersion)
            .setTargetSchemaVersion(targetVersion)
            .setSql(sql)
            .build()
        return submit(baseOperation(requestId).setSchemaCommand(payload).build())
    }

    /**
     * Atomically returns a completed value, an existing holder, or a fenced lease owned by [owner].
     *
     * [owner] is a bearer credential, not an authenticated principal. Use a fresh value from [newWorkClaimOwner]
     * for each worker incarnation, keep it secret and always combine it with the returned fencing token.
     */
    fun getOrClaimWork(
        requestId: UUID,
        key: String,
        owner: String,
        lease: java.time.Duration
    ): ClusterWorkClaimResult {
        require(!lease.isZero && !lease.isNegative && lease <= configuration.maximumWorkClaimLease) {
            "Work-claim lease must be positive and no greater than ${configuration.maximumWorkClaimLease}."
        }
        val command = WorkClaimCommand.newBuilder()
            .setAction(WorkClaimAction.GET_OR_CLAIM)
            .setKey(key)
            .setOwner(owner)
            .setLeaseDurationMillis(lease.toMillis())
            .build()
        return submit(baseOperation(requestId).setWorkClaim(command).build()).toWorkClaimResult()
    }

    /**
     * Publishes [value] only if the bearer [owner] and [fencingToken] still identify the current lease.
     */
    fun completeClaimedWork(
        requestId: UUID,
        key: String,
        owner: String,
        fencingToken: Long,
        value: ByteArray
    ): ClusterWorkClaimResult {
        require(value.size <= configuration.maximumTransactionBytes) {
            "Completed work value exceeds the configured transaction limit."
        }
        val command = WorkClaimCommand.newBuilder()
            .setAction(WorkClaimAction.COMPLETE)
            .setKey(key)
            .setOwner(owner)
            .setFencingToken(fencingToken)
            .setCompletedValue(ByteString.copyFrom(value))
            .build()
        return submit(baseOperation(requestId).setWorkClaim(command).build()).toWorkClaimResult()
    }

    /** Relinquishes an incomplete lease if its bearer owner and fencing token still match. */
    fun releaseClaimedWork(
        requestId: UUID,
        key: String,
        owner: String,
        fencingToken: Long
    ): ClusterWorkClaimResult {
        val command = WorkClaimCommand.newBuilder()
            .setAction(WorkClaimAction.RELEASE)
            .setKey(key)
            .setOwner(owner)
            .setFencingToken(fencingToken)
            .build()
        return submit(baseOperation(requestId).setWorkClaim(command).build()).toWorkClaimResult()
    }

    fun status(): SelektClusterStatus {
        val info = server.getDivision(groupId).info
        return info.toPublicStatus(configuration.nodeId)
    }

    /** Returns the current committed voters and non-voting listeners. */
    fun members(): SelektClusterMembership {
        check(started.get()) { CLUSTER_NOT_STARTED }
        return server.getDivision(groupId).membership()
    }

    /**
     * Admits an already-running candidate as a non-voting listener.
     *
     * The candidate must have started the same Raft group with its own startup role set to
     * [SelektClusterMemberRole.LISTENER]. Discovery alone never grants membership.
     */
    fun joinAsListener(
        member: SelektClusterMember,
        expectedConfigurationIndex: Long
    ): SelektClusterMembership = changeMembership(expectedConfigurationIndex) { current ->
        val listener = member.copy(role = SelektClusterMemberRole.LISTENER)
        val existing = current.firstOrNull { it.nodeId == listener.nodeId }
        when {
            existing?.role == listener.role &&
                existing.address.toRaftAddress() == listener.address.toRaftAddress() -> current
            existing != null -> throw ClusterMembershipException(
                "Node ${listener.nodeId} is already a cluster member with different attributes."
            )
            current.any { it.address.toRaftAddress() == listener.address.toRaftAddress() } ->
                throw ClusterMembershipException("Address ${listener.address} is already in use by a cluster member.")
            else -> current + listener
        }
    }

    /** Promotes a caught-up listener to a voting member. */
    fun promoteToVoter(
        nodeId: String,
        expectedConfigurationIndex: Long
    ): SelektClusterMembership {
        val division = requireReadyLeader()
        val current = division.membership()
        requireConfigurationIndex(current, expectedConfigurationIndex)
        val member = current.members.member(nodeId)
        if (member.role == SelektClusterMemberRole.VOTER) {
            return current
        }
        requireCaughtUpListener(nodeId)
        return changeMembership(expectedConfigurationIndex) { members ->
            members.map { if (it.nodeId == nodeId) it.copy(role = SelektClusterMemberRole.VOTER) else it }
        }
    }

    /** Demotes a voter to a listener without removing its replicated state. */
    fun demoteToListener(
        nodeId: String,
        expectedConfigurationIndex: Long
    ): SelektClusterMembership = changeMembership(expectedConfigurationIndex) { current ->
        val member = current.member(nodeId)
        if (member.role == SelektClusterMemberRole.LISTENER) {
            current
        } else {
            current.map { if (it.nodeId == nodeId) it.copy(role = SelektClusterMemberRole.LISTENER) else it }
        }
    }

    /** Removes a member. Transfer leadership before removing or demoting the local leader. */
    fun removeMember(
        nodeId: String,
        expectedConfigurationIndex: Long
    ): SelektClusterMembership = if (nodeId in requireReadyLeader().membership().unrecognizedMemberIds) {
        changeMembership(expectedConfigurationIndex, removedUnrecognizedId = nodeId) { it }
    } else {
        changeMembership(expectedConfigurationIndex) { current ->
            current.member(nodeId)
            current.filterNot { it.nodeId == nodeId }
        }
    }

    /**
     * Atomically installs an explicitly supplied membership.
     *
     * New node IDs may only enter as listeners. Promote them in a subsequent operation after they
     * have caught up. At least three voters are retained, although odd voter counts are preferable.
     */
    fun reconfigure(
        expectedConfigurationIndex: Long,
        desiredMembers: List<SelektClusterMember>
    ): SelektClusterMembership = changeMembership(expectedConfigurationIndex) { current ->
        val currentById = current.associateBy(SelektClusterMember::nodeId)
        desiredMembers.forEach { desired ->
            val existing = currentById[desired.nodeId]
            when {
                existing == null && desired.role != SelektClusterMemberRole.LISTENER ->
                    throw ClusterMembershipException("New node ${desired.nodeId} must join as a listener first.")
                existing != null && existing.address.toRaftAddress() != desired.address.toRaftAddress() ->
                    throw ClusterMembershipException(
                        "Node ${desired.nodeId} cannot change its advertised address in place."
                    )
                existing?.role == SelektClusterMemberRole.LISTENER &&
                    desired.role == SelektClusterMemberRole.VOTER -> requireCaughtUpListener(desired.nodeId)
            }
        }
        desiredMembers
    }

    /** Transfers leadership to an existing voter, normally before planned maintenance. */
    @JvmOverloads
    @Suppress("ThrowsCount")
    fun transferLeadership(
        nodeId: String,
        timeout: Duration = configuration.requestTimeout
    ) {
        require(!timeout.isZero && !timeout.isNegative) { "Leadership-transfer timeout must be positive." }
        val current = requireReadyLeader().membership()
        val target = current.members.singleOrNull { it.nodeId == nodeId }
            ?: throw ClusterMembershipException("Node $nodeId is not a cluster member.")
        if (target.role != SelektClusterMemberRole.VOTER) {
            throw ClusterMembershipException("Leadership can only be transferred to a voter: $nodeId.")
        }
        if (nodeId == configuration.nodeId) {
            return
        }
        val reply = try {
            client.admin().transferLeadership(RaftPeerId.valueOf(nodeId), timeout.toMillis())
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            throw ClusterMembershipException("Raft leadership transfer to $nodeId failed.", failure)
        }
        if (!reply.isSuccess) {
            throw ClusterMembershipException(
                "Raft leadership transfer to $nodeId was rejected: ${reply.exception}",
                reply.exception
            )
        }
    }

    /**
     * Confirms that this node is still the leader and waits for its state machine to apply the
     * quorum-confirmed commit index. A local database read started after this returns is linearizable.
     */
    @Suppress("TooGenericExceptionCaught")
    fun linearizableReadBarrier() {
        check(started.get()) { CLUSTER_NOT_STARTED }
        val reply = try {
            client.io().sendReadOnly(Message.EMPTY, localPeerId)
        } catch (failure: Exception) {
            throw ClusterReadException("Raft read-index request failed.", failure)
        }
        if (!reply.isSuccess) {
            throw ClusterReadException("Raft read-index request was rejected: ${reply.exception}", reply.exception)
        }
    }

    /** Creates a Ratis snapshot at this replica's current durable SQLite applied position. */
    fun takeSnapshot(): Long {
        check(started.get()) { CLUSTER_NOT_STARTED }
        return stateMachine.takeSnapshot()
    }

    override fun close() {
        used.set(true)
        attestationExecutor.shutdownNow()
        if (started.getAndSet(false)) {
            try {
                if (::client.isInitialized) {
                    client.close()
                }
            } finally {
                server.close()
            }
        } else {
            if (::client.isInitialized) {
                runCatching(client::close)
            }
            runCatching(server::close)
            // A server that never started may never have initialized, and so never closed, its state machine.
            runCatching(stateMachine::close)
        }
    }

    @Suppress("ThrowsCount", "TooGenericExceptionCaught")
    private fun submit(operation: ReplicatedOperation): ClusterCommitResult {
        check(started.get()) { CLUSTER_NOT_STARTED }
        val reply = try {
            client.io().send(Message.valueOf(ByteBuffer.wrap(operation.toByteArray())))
        } catch (failure: Exception) {
            throw ClusterCommitException("Raft proposal failed.", failure)
        }
        if (!reply.isSuccess) {
            throw ClusterCommitException("Raft proposal was not committed: ${reply.exception}", reply.exception)
        }
        // The operation committed; any failure from here on leaves its outcome unknown to the caller.
        val message = reply.message
            ?: throw ClusterCommitException("Successful Raft reply contains no state-machine result.")
        val result = try {
            OperationResult.parseFrom(message.content.toByteArray())
        } catch (failure: Exception) {
            throw ClusterCommitException("Invalid state-machine result.", failure)
        }
        if (result.error.isNotEmpty()) {
            throw ClusterOperationRejectedException("Cluster operation was rejected: ${result.error}")
        }
        return try {
            result.toPublicResult()
        } catch (failure: Exception) {
            throw ClusterCommitException("Invalid state-machine result.", failure)
        }
    }

    private fun baseOperation(requestId: UUID): ReplicatedOperation.Builder = ReplicatedOperation.newBuilder()
        .setProtocolVersion(PROTOCOL_VERSION)
        .setClusterId(configuration.clusterId)
        .setDatabaseGenerationId(ByteString.copyFrom(configuration.databaseGenerationId.toBytes()))
        .setRequestId(ByteString.copyFrom(requestId.toBytes()))

    @Suppress("ThrowsCount")
    private fun changeMembership(
        expectedConfigurationIndex: Long,
        removedUnrecognizedId: String? = null,
        transform: (List<SelektClusterMember>) -> List<SelektClusterMember>
    ): SelektClusterMembership {
        val division = requireReadyLeader()
        val current = division.membership()
        requireConfigurationIndex(current, expectedConfigurationIndex)
        val currentConfiguration = division.raftConf
        // Peers this API cannot represent are carried through unchanged unless explicitly removed.
        val retainedUnrecognized = { role: RaftProtos.RaftPeerRole ->
            currentConfiguration.getCurrentPeers(role).filter {
                it.id.toString() in current.unrecognizedMemberIds && it.id.toString() != removedUnrecognizedId
            }
        }
        val retainedVoters = retainedUnrecognized(RaftProtos.RaftPeerRole.FOLLOWER)
        val retainedListeners = retainedUnrecognized(RaftProtos.RaftPeerRole.LISTENER)
        val desired = transform(current.members).validatedMembership(additionalVoters = retainedVoters.size)
        val localMember = desired.singleOrNull { it.nodeId == configuration.nodeId }
        if (localMember?.role != SelektClusterMemberRole.VOTER) {
            throw ClusterMembershipException(
                "Transfer leadership before removing or demoting leader ${configuration.nodeId}."
            )
        }
        if (desired == current.members && removedUnrecognizedId == null) {
            return current
        }
        val currentVoters = currentConfiguration.getCurrentPeers(RaftProtos.RaftPeerRole.FOLLOWER).toList()
        val currentListeners = currentConfiguration.getCurrentPeers(RaftProtos.RaftPeerRole.LISTENER).toList()
        val desiredVoters = desired.filter { it.role == SelektClusterMemberRole.VOTER }
            .map(SelektClusterMember::toRaftPeer) + retainedVoters
        val desiredListeners = desired.filter { it.role == SelektClusterMemberRole.LISTENER }
            .map(SelektClusterMember::toRaftPeer) + retainedListeners
        val arguments = SetConfigurationRequest.Arguments.newBuilder()
            .setMode(SetConfigurationRequest.Mode.COMPARE_AND_SET)
            .setServersInCurrentConf(currentVoters)
            .setListenersInCurrentConf(currentListeners)
            .setServersInNewConf(desiredVoters)
            .setListenersInNewConf(desiredListeners)
            .build()
        client.clientRpc.addRaftPeers(desiredVoters + desiredListeners)
        val reply = try {
            client.admin().setConfiguration(arguments)
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            throw ClusterMembershipException("Raft membership change failed.", failure)
        }
        if (!reply.isSuccess) {
            throw ClusterMembershipException(
                "Raft membership change was rejected: ${reply.exception}",
                reply.exception
            )
        }
        return division.membership()
    }

    private fun requestVoterAttestation(nodeId: String) {
        if (!started.get() || !pendingAttestations.add(nodeId)) {
            return
        }
        if (!attestationAttempts.tryAcquire(nodeId, System.nanoTime())) {
            pendingAttestations.remove(nodeId)
            return
        }
        runCatching {
            attestationExecutor.execute {
                try {
                    attestVoter(nodeId)
                } finally {
                    pendingAttestations.remove(nodeId)
                }
            }
        }.onFailure { pendingAttestations.remove(nodeId) }
    }

    private fun attestVoter(nodeId: String) {
        // A majority of the voters this replica knows must report nodeId as a voter. A replica that missed a
        // membership change can then follow a leader admitted meanwhile; a lone certificate holder cannot promote
        // itself.
        val voters = server.getDivision(groupId).rpcMembership().voters
        val confirmations = (voters - configuration.nodeId).count { peer -> reportsVoter(peer, nodeId) }
        if (confirmations > voters.size / 2) {
            rpcAuthorizer.attestVoter(nodeId)
        }
    }

    private fun reportsVoter(peer: String, nodeId: String): Boolean = runCatching {
        refreshClientPeers()
        val reply = client.getGroupManagementApi(RaftPeerId.valueOf(peer)).info(groupId)
        reply.isSuccess && reply.conf.map { conf ->
            (conf.peersList + conf.oldPeersList).any {
                it.id.toStringUtf8() == nodeId && it.startupRole != RaftProtos.RaftPeerRole.LISTENER
            }
        }.orElse(false)
    }.getOrDefault(false)

    private fun refreshClientPeers() {
        // A leader elected after a join may never have learned the new peer's address.
        val configuration = server.getDivision(groupId).raftConf
        client.clientRpc.addRaftPeers(
            configuration.getAllPeers(RaftProtos.RaftPeerRole.FOLLOWER) +
                configuration.getAllPeers(RaftProtos.RaftPeerRole.LISTENER)
        )
    }

    private fun listenerAppliedIndex(nodeId: String): Long {
        refreshClientPeers()
        val reply = try {
            client.getGroupManagementApi(RaftPeerId.valueOf(nodeId)).info(groupId)
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            throw ClusterMembershipException("Could not query listener $nodeId catch-up state.", failure)
        }
        if (!reply.isSuccess) {
            throw ClusterMembershipException(
                "Listener $nodeId rejected its catch-up-state query: ${reply.exception}",
                reply.exception
            )
        }
        return reply.logInfoProto.applied.index
    }

    private fun requireCaughtUpListener(nodeId: String) {
        val leaderAppliedIndex = requireReadyLeader().info.lastAppliedIndex
        val listenerAppliedIndex = listenerAppliedIndex(nodeId)
        if (listenerAppliedIndex < leaderAppliedIndex) {
            throw ClusterMembershipException(
                "Listener $nodeId has not caught up " +
                    "(listener=$listenerAppliedIndex, leader=$leaderAppliedIndex)."
            )
        }
    }

    private fun requireReadyLeader(): RaftServer.Division {
        check(started.get()) { CLUSTER_NOT_STARTED }
        val division = server.getDivision(groupId)
        val info = division.info
        if (!info.isLeaderReady) {
            throw ClusterMembershipException(
                "Cluster administration is leader-only; local node ${configuration.nodeId} is not the ready leader " +
                    "(leader=${info.leaderId ?: "unknown"})."
            )
        }
        return division
    }

    companion object {
        private val LOGGER = LoggerFactory.getLogger(SelektClusterNode::class.java)

        /** Returns a cryptographically random bearer owner for one work-claim worker incarnation. */
        @JvmStatic
        fun newWorkClaimOwner(): String = UUID.randomUUID().toString()

        fun open(configuration: SelektClusterConfiguration): SelektClusterNode =
            SelektClusterNode(configuration, DIRECT_STATE_MACHINE_APPLY)

        fun open(
            configuration: SelektClusterConfiguration,
            applyCoordinator: StateMachineApplyCoordinator
        ): SelektClusterNode = SelektClusterNode(configuration, applyCoordinator)
    }
}

internal class AttestationAttemptLimiter(
    private val retryIntervalNanos: Long,
    private val maximumEntries: Int
) {
    private val attempts = mutableMapOf<String, Long>()

    init {
        require(retryIntervalNanos > 0) { "Attestation retry interval must be positive." }
        require(maximumEntries > 0) { "Attestation attempt capacity must be positive." }
    }

    @Synchronized
    fun tryAcquire(nodeId: String, now: Long): Boolean {
        attempts.entries.removeIf { now - it.value >= retryIntervalNanos }
        if (nodeId in attempts || attempts.size >= maximumEntries) {
            return false
        }
        attempts[nodeId] = now
        return true
    }
}

private fun requireConfigurationIndex(
    current: SelektClusterMembership,
    expectedConfigurationIndex: Long
) {
    if (current.configurationIndex != expectedConfigurationIndex) {
        throw ClusterMembershipException(
            "Stale cluster configuration: expected $expectedConfigurationIndex, " +
                "current ${current.configurationIndex}."
        )
    }
}

private fun List<SelektClusterMember>.member(nodeId: String): SelektClusterMember =
    singleOrNull { it.nodeId == nodeId }
        ?: throw ClusterMembershipException("Node $nodeId is not a cluster member.")

private fun RaftServer.Division.rpcMembership(): ClusterRpcMembership {
    val configuration = raftConf
    fun ids(role: RaftProtos.RaftPeerRole) = (configuration.getCurrentPeers(role) + configuration.getPreviousPeers(role))
        .mapTo(mutableSetOf()) { it.id.toString() }
    return ClusterRpcMembership(ids(RaftProtos.RaftPeerRole.FOLLOWER), ids(RaftProtos.RaftPeerRole.LISTENER))
}

internal fun RaftServer.Division.membership(): SelektClusterMembership {
    val configuration = raftConf
    val members = mutableListOf<SelektClusterMember>()
    val unrecognized = mutableListOf<String>()
    listOf(
        RaftProtos.RaftPeerRole.FOLLOWER to SelektClusterMemberRole.VOTER,
        RaftProtos.RaftPeerRole.LISTENER to SelektClusterMemberRole.LISTENER
    ).forEach { (raftRole, role) ->
        configuration.getCurrentPeers(raftRole).forEach { peer ->
            runCatching { peer.toClusterMember(role) }
                .onSuccess(members::add)
                .onFailure { unrecognized += peer.id.toString() }
        }
    }
    return SelektClusterMembership(
        configurationIndex = configuration.logEntryIndex,
        members = members.sortedBy(SelektClusterMember::nodeId),
        unrecognizedMemberIds = unrecognized.sorted()
    )
}

private fun RaftPeer.toClusterMember(role: SelektClusterMemberRole): SelektClusterMember {
    val addressText = checkNotNull(address) { "Raft peer $id has no advertised address." }
    val separator = addressText.lastIndexOf(':')
    check(separator > 0 && separator < addressText.lastIndex) { "Invalid Raft peer address: $addressText" }
    val host = addressText.substring(0, separator).removeSurrounding("[", "]")
    val port = addressText.substring(separator + 1).toInt()
    return SelektClusterMember(id.toString(), java.net.InetSocketAddress.createUnresolved(host, port), role)
}

@Suppress("ThrowsCount")
private fun List<SelektClusterMember>.validatedMembership(additionalVoters: Int = 0): List<SelektClusterMember> {
    if (isEmpty()) {
        throw ClusterMembershipException("Cluster membership must not be empty.")
    }
    if (map(SelektClusterMember::nodeId).distinct().size != size) {
        throw ClusterMembershipException("Cluster node IDs must be unique.")
    }
    if (map { it.address.toRaftAddress() }.distinct().size != size) {
        throw ClusterMembershipException("Cluster advertised addresses must be unique.")
    }
    if (count { it.role == SelektClusterMemberRole.VOTER } + additionalVoters < MINIMUM_VOTERS) {
        throw ClusterMembershipException("A reconfiguration must retain at least three voters.")
    }
    return sortedBy(SelektClusterMember::nodeId)
}

private fun java.net.InetSocketAddress.toRaftAddress(): String = RaftPeer.newBuilder()
    .setId("address-normalizer")
    .setAddress(this)
    .build()
    .address

private fun SelektClusterMember.toRaftPeer(): RaftPeer = RaftPeer.newBuilder()
    .setId(nodeId)
    .setAddress(address)
    .setStartupRole(
        when (role) {
            SelektClusterMemberRole.VOTER -> RaftProtos.RaftPeerRole.FOLLOWER
            SelektClusterMemberRole.LISTENER -> RaftProtos.RaftPeerRole.LISTENER
        }
    )
    .build()

/**
 * Retries a Raft request across leader changes until [SelektClusterConfiguration.operationDeadline] has elapsed since
 * it was created. Ratis's default policy retries forever, so a lost quorum would otherwise block callers indefinitely.
 */
internal fun SelektClusterConfiguration.boundedRetryPolicy(): RetryPolicy {
    val deadline = TimeDuration.valueOf(operationDeadline.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
    val retry = RetryPolicies.retryForeverWithSleep(
        TimeDuration.valueOf(RETRY_SLEEP_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)
    )
    return RequestTypeDependentRetryPolicy.newBuilder().apply {
        RaftProtos.RaftClientRequestProto.TypeCase.values()
            .filter { it != RaftProtos.RaftClientRequestProto.TypeCase.TYPE_NOT_SET }
            .forEach {
                setRetryPolicy(it, retry)
                setTimeout(it, deadline)
            }
    }.build()
}

internal fun SelektClusterConfiguration.toRaftProperties() = RaftProperties().also { properties ->
    RaftConfigKeys.Rpc.setType(properties, SupportedRpcType.GRPC)
    RaftServerConfigKeys.setStorageDir(properties, listOf(raftDirectory.toFile()))
    RaftServerConfigKeys.Read.setOption(properties, RaftServerConfigKeys.Read.Option.LINEARIZABLE)
    RaftServerConfigKeys.Read.ReadIndex.setType(
        properties,
        RaftServerConfigKeys.Read.ReadIndex.Type.COMMIT_INDEX
    )
    RaftServerConfigKeys.Read.setLeaderLeaseEnabled(properties, false)
    RaftServerConfigKeys.Read.setTimeout(
        properties,
        TimeDuration.valueOf(requestTimeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
    )
    RaftServerConfigKeys.Snapshot.setAutoTriggerEnabled(properties, true)
    RaftServerConfigKeys.Snapshot.setAutoTriggerThreshold(properties, snapshotThresholdEntries)
    RaftServerConfigKeys.Snapshot.setCreationGap(properties, snapshotThresholdEntries)
    RaftServerConfigKeys.Snapshot.setRetentionFileNum(properties, snapshotRetentionFileCount)
    RaftServerConfigKeys.Log.setPurgeUptoSnapshotIndex(properties, true)
    val serverHost = if (tls == null) checkNotNull(bindAddress.address).hostAddress else bindAddress.hostString
    GrpcConfigKeys.Server.setHost(properties, serverHost)
    GrpcConfigKeys.Server.setPort(properties, bindAddress.port)
    val appenderBufferBytes = maximumTransactionBytes.toLong() + MESSAGE_OVERHEAD
    val pendingByteLimit = appenderBufferBytes * PENDING_ENTRY_CAPACITY
    RaftServerConfigKeys.Log.Appender.setBufferByteLimit(properties, SizeInBytes.valueOf(appenderBufferBytes))
    RaftServerConfigKeys.Write.setByteLimit(
        properties,
        SizeInBytes.valueOf(maxOf(RaftServerConfigKeys.Write.BYTE_LIMIT_DEFAULT.size, pendingByteLimit))
    )
    RaftServerConfigKeys.Log.setQueueByteLimit(
        properties,
        SizeInBytes.valueOf(maxOf(RaftServerConfigKeys.Log.QUEUE_BYTE_LIMIT_DEFAULT.size, pendingByteLimit))
    )
    RaftServerConfigKeys.Log.setSegmentSizeMax(
        properties,
        SizeInBytes.valueOf(maxOf(RaftServerConfigKeys.Log.SEGMENT_SIZE_MAX_DEFAULT.size, pendingByteLimit))
    )
    GrpcConfigKeys.setMessageSizeMax(
        properties,
        SizeInBytes.valueOf(appenderBufferBytes + RATIS_GRPC_BUFFER_MARGIN)
    )
    RaftClientConfigKeys.Rpc.setRequestTimeout(
        properties,
        TimeDuration.valueOf(requestTimeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
    )
}

private fun SelektClusterConfiguration.toRaftParameters(
    rpcPolicy: GrpcServices.Customizer
) = Parameters().also { parameters ->
    tls?.let {
        val leafCertificate = it.certificateChain.readCertificates().firstOrNull()
            ?: throw IllegalArgumentException("The TLS certificate chain is empty.")
        require(leafCertificate.identifiesClusterNode(clusterId, nodeId)) {
            "The TLS leaf certificate must contain URI SAN selekt-cluster://$clusterId/$nodeId."
        }
        val tlsConfiguration = GrpcTlsConfig.newBuilder()
            .setPrivateKey(TlsConf.PrivateKeyConf(it.privateKey.toFile()))
            .setKeyCertificates(TlsConf.CertificatesConf(it.certificateChain.toFile()))
            .setTrustCertificates(TlsConf.CertificatesConf(it.trustStore.toFile()))
            .setMutualTls(true)
            .build()
        GrpcConfigKeys.TLS.setConf(parameters, tlsConfiguration)
        GrpcConfigKeys.Server.setTlsConf(parameters, tlsConfiguration)
        GrpcConfigKeys.Client.setTlsConf(parameters, tlsConfiguration)
        GrpcConfigKeys.Admin.setTlsConf(parameters, tlsConfiguration)
    }
    GrpcConfigKeys.Server.setServicesCustomizer(parameters, rpcPolicy)
}

private fun Path.readCertificates(): List<X509Certificate> = Files.newInputStream(this).use { input ->
    CertificateFactory.getInstance("X.509").generateCertificates(input).map { it as X509Certificate }
}

private fun DivisionInfo.toPublicStatus(nodeId: String) = SelektClusterStatus(
    nodeId = nodeId,
    role = currentRole.name,
    leaderId = leaderId?.toString(),
    term = currentTerm,
    appliedIndex = lastAppliedIndex,
    leaderReady = isLeaderReady,
    alive = isAlive
)

private fun clusterGroupId(clusterId: String): RaftGroupId {
    val digest = MessageDigest.getInstance("SHA-256").digest(clusterId.toByteArray(Charsets.UTF_8))
    val buffer = ByteBuffer.wrap(digest)
    return RaftGroupId.valueOf(UUID(buffer.long, buffer.long))
}

private const val MESSAGE_OVERHEAD = 64 * 1024L
private const val RATIS_GRPC_BUFFER_MARGIN = 1024 * 1024L
private const val PENDING_ENTRY_CAPACITY = 2
private const val MINIMUM_VOTERS = 3
private const val RETRY_SLEEP_MILLIS = 100L
private val ATTESTATION_RETRY_INTERVAL_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(1)
private const val MAXIMUM_ATTESTATION_ATTEMPTS = 1024
private const val CLUSTER_NOT_STARTED = "Cluster node is not started."
