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

import java.net.URI
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLPeerUnverifiedException
import org.apache.ratis.grpc.server.GrpcServices
import org.apache.ratis.proto.RaftProtos.AppendEntriesRequestProto
import org.apache.ratis.proto.RaftProtos.GroupInfoRequestProto
import org.apache.ratis.proto.RaftProtos.GroupListRequestProto
import org.apache.ratis.proto.RaftProtos.InstallSnapshotRequestProto
import org.apache.ratis.proto.RaftProtos.RaftClientRequestProto
import org.apache.ratis.proto.RaftProtos.RaftRpcRequestProto
import org.apache.ratis.proto.RaftProtos.ReadIndexRequestProto
import org.apache.ratis.proto.RaftProtos.RequestVoteRequestProto
import org.apache.ratis.proto.RaftProtos.SetConfigurationRequestProto
import org.apache.ratis.proto.RaftProtos.StartLeaderElectionRequestProto
import org.apache.ratis.proto.RaftProtos.TransferLeadershipRequestProto
import org.apache.ratis.thirdparty.io.grpc.Grpc
import org.apache.ratis.thirdparty.io.grpc.Metadata
import org.apache.ratis.thirdparty.io.grpc.ServerCall
import org.apache.ratis.thirdparty.io.grpc.ServerCallHandler
import org.apache.ratis.thirdparty.io.grpc.ServerInterceptor
import org.apache.ratis.thirdparty.io.grpc.Status
import org.apache.ratis.thirdparty.io.grpc.netty.NettyServerBuilder

/** The voters and non-voting listeners of the current (and, during a change, previous) Raft configuration. */
internal data class ClusterRpcMembership(val voters: Set<String>, val listeners: Set<String>)

/** In test-only plaintext mode, permits normal Raft traffic but still rejects unused administration surfaces. */
internal class InsecureClusterRpcPolicy : GrpcServices.Customizer,
    ServerInterceptor {
    override fun customize(
        builder: NettyServerBuilder,
        types: java.util.EnumSet<GrpcServices.Type>
    ): NettyServerBuilder = builder.intercept(this)

    override fun <RequestT : Any, ResponseT : Any> interceptCall(
        call: ServerCall<RequestT, ResponseT>,
        headers: Metadata,
        next: ServerCallHandler<RequestT, ResponseT>
    ): ServerCall.Listener<RequestT> = authorizeMessages(call, headers, next, ::denial)

    @Suppress("CyclomaticComplexMethod")
    internal fun denial(message: Any): String? = when (message) {
        is AppendEntriesRequestProto,
        is InstallSnapshotRequestProto,
        is RequestVoteRequestProto,
        is StartLeaderElectionRequestProto,
        is ReadIndexRequestProto,
        is GroupInfoRequestProto,
        is GroupListRequestProto,
        is SetConfigurationRequestProto,
        is TransferLeadershipRequestProto -> null
        is RaftClientRequestProto -> when (message.typeCase) {
            RaftClientRequestProto.TypeCase.WRITE,
            RaftClientRequestProto.TypeCase.FORWARD,
            RaftClientRequestProto.TypeCase.MESSAGESTREAM,
            RaftClientRequestProto.TypeCase.DATASTREAM,
            RaftClientRequestProto.TypeCase.READ,
            RaftClientRequestProto.TypeCase.STALEREAD,
            RaftClientRequestProto.TypeCase.WATCH -> null
            RaftClientRequestProto.TypeCase.TYPE_NOT_SET -> CLIENT_REQUEST_TYPE_NOT_PERMITTED
            else -> CLIENT_REQUEST_TYPE_NOT_PERMITTED
        }
        else -> message.notPermitted()
    }
}

/**
 * Authorizes every Ratis gRPC message by the node identity in the caller's certificate.
 *
 * - Peer RPCs must claim the certificate's own identity as their requestor, so no node can speak for another.
 * - Leader and election RPCs (append entries, install snapshot, request vote, start election) require a voter.
 *   Ratis followers recognise any leader with a current term, so this check is what stops a listener from posing as
 *   leader.
 * - Configuration changes, leadership transfer, mutating client requests and non-empty state-machine queries require
 *   a voter. Empty read barriers, read-index, watch and group queries require a member. Group add/remove, snapshot
 *   management and election pause/resume are never used by the cluster and are refused, as is any unrecognised
 *   message or client request type.
 *
 * A replica that was offline through a configuration change may not yet know a newer voter. When a voter-only RPC
 * arrives from such an identity, it is refused and [onVoterAttestationNeeded] is asked to verify it out of band;
 * an identity confirmed with [attestVoter] is then treated as a voter for [attestationLifetimeNanos].
 */
internal class ClusterRpcAuthorizer(
    private val clusterId: String,
    initialMembership: ClusterRpcMembership,
    private val attestationLifetimeNanos: Long = TimeUnit.MINUTES.toNanos(DEFAULT_ATTESTATION_LIFETIME_MINUTES),
    private val nanoTime: () -> Long = System::nanoTime
) : GrpcServices.Customizer,
    ServerInterceptor {
    @Volatile
    private var membership: () -> ClusterRpcMembership = { initialMembership }

    @Volatile
    private var voterAttestationHandler: (String) -> Unit = {}

    private val attestedVoters = ConcurrentHashMap<String, Long>()

    fun useMembership(provider: () -> ClusterRpcMembership) {
        membership = provider
    }

    fun onVoterAttestationNeeded(handler: (String) -> Unit) {
        voterAttestationHandler = handler
    }

    /** Records that a majority of known voters confirmed [nodeId] as a voter of the current configuration. */
    fun attestVoter(nodeId: String) {
        attestedVoters[nodeId] = nanoTime() + attestationLifetimeNanos
    }

    override fun customize(
        builder: NettyServerBuilder,
        types: java.util.EnumSet<GrpcServices.Type>
    ): NettyServerBuilder = builder.intercept(this)

    override fun <RequestT : Any, ResponseT : Any> interceptCall(
        call: ServerCall<RequestT, ResponseT>,
        headers: Metadata,
        next: ServerCallHandler<RequestT, ResponseT>
    ): ServerCall.Listener<RequestT> {
        val certificate = call.attributes.get(Grpc.TRANSPORT_ATTR_SSL_SESSION)?.let { session ->
            try {
                session.peerCertificates.firstOrNull() as? X509Certificate
            } catch (_: SSLPeerUnverifiedException) {
                null
            }
        } ?: return call.reject(Status.UNAUTHENTICATED.withDescription("A client certificate is required."))
        // Membership is judged per message: an identity unknown here may be a newer voter awaiting attestation.
        val identities = certificate.clusterNodeIdentities(clusterId)
        return authorizeMessages(call, headers, next) { denial(identities, it) }
    }

    internal fun isAuthorized(certificate: X509Certificate): Boolean =
        isMember(certificate.clusterNodeIdentities(clusterId), membership())

    /** Returns why [message] from a caller with [identities] is refused, or `null` if it is permitted. */
    @Suppress("CyclomaticComplexMethod")
    internal fun denial(identities: Set<String>, message: Any): String? {
        val current = membership()
        return when (message) {
            is AppendEntriesRequestProto -> authorizePeer(identities, message.serverRequest, current, voterOnly = true)
            is InstallSnapshotRequestProto ->
                authorizePeer(identities, message.serverRequest, current, voterOnly = true)
            is RequestVoteRequestProto -> authorizePeer(identities, message.serverRequest, current, voterOnly = true)
            is StartLeaderElectionRequestProto ->
                authorizePeer(identities, message.serverRequest, current, voterOnly = true)
            is ReadIndexRequestProto -> authorizePeer(identities, message.serverRequest, current, voterOnly = false)
            is RaftClientRequestProto -> authorizeClientRequest(identities, message, current)
            is GroupInfoRequestProto, is GroupListRequestProto ->
                NOT_A_MEMBER.takeUnless { isMember(identities, current) }
            is SetConfigurationRequestProto, is TransferLeadershipRequestProto ->
                NOT_A_VOTER.takeUnless { identities.any { isVoter(it, current) } }
            else -> message.notPermitted()
        }
    }

    private fun authorizeClientRequest(
        identities: Set<String>,
        request: RaftClientRequestProto,
        current: ClusterRpcMembership
    ): String? = when (request.typeCase) {
        RaftClientRequestProto.TypeCase.WRITE,
        RaftClientRequestProto.TypeCase.FORWARD,
        RaftClientRequestProto.TypeCase.MESSAGESTREAM,
        RaftClientRequestProto.TypeCase.DATASTREAM ->
            NOT_A_VOTER.takeUnless { identities.any { isVoter(it, current) } }

        RaftClientRequestProto.TypeCase.READ,
        RaftClientRequestProto.TypeCase.STALEREAD -> if (request.message.content.isEmpty) {
            NOT_A_MEMBER.takeUnless { isMember(identities, current) }
        } else {
            NOT_A_VOTER.takeUnless { identities.any { isVoter(it, current) } }
        }

        RaftClientRequestProto.TypeCase.WATCH -> NOT_A_MEMBER.takeUnless { isMember(identities, current) }

        RaftClientRequestProto.TypeCase.TYPE_NOT_SET -> CLIENT_REQUEST_TYPE_NOT_PERMITTED
        else -> CLIENT_REQUEST_TYPE_NOT_PERMITTED
    }

    private fun authorizePeer(
        identities: Set<String>,
        request: RaftRpcRequestProto,
        current: ClusterRpcMembership,
        voterOnly: Boolean
    ): String? {
        val requestor = request.requestorId.toStringUtf8()
        return when {
            requestor !in identities -> "The RPC requestor identity does not match the client certificate."
            !voterOnly -> NOT_A_MEMBER.takeUnless { isMember(identities, current) }
            isVoter(requestor, current) -> null
            else -> {
                voterAttestationHandler(requestor)
                NOT_A_VOTER
            }
        }
    }

    private fun isMember(identities: Set<String>, current: ClusterRpcMembership) = identities.any {
        it in current.voters || it in current.listeners || isAttested(it)
    }

    private fun isVoter(nodeId: String, current: ClusterRpcMembership) = nodeId in current.voters || isAttested(nodeId)

    private fun isAttested(nodeId: String): Boolean {
        val expiry = attestedVoters[nodeId] ?: return false
        val current = nanoTime() - expiry < 0
        if (!current) {
            attestedVoters.remove(nodeId, expiry)
        }
        return current
    }

    private companion object {
        const val DEFAULT_ATTESTATION_LIFETIME_MINUTES = 10L
        const val NOT_A_MEMBER = "The certificate does not name a cluster member."
        const val NOT_A_VOTER = "The RPC requires a voting cluster member."
    }
}

private fun <RequestT : Any, ResponseT : Any> authorizeMessages(
    call: ServerCall<RequestT, ResponseT>,
    headers: Metadata,
    next: ServerCallHandler<RequestT, ResponseT>,
    denial: (RequestT) -> String?
): ServerCall.Listener<RequestT> {
    val listener = object : ServerCall.Listener<RequestT>() {
        private var delegate: ServerCall.Listener<RequestT>? = null
        private var denied = false
        private var readyBeforeStart = false

        override fun onMessage(message: RequestT) {
            if (denied) {
                return
            }
            val reason = denial(message)
            if (reason != null) {
                denied = true
                call.close(Status.PERMISSION_DENIED.withDescription(reason), Metadata())
                delegate?.onCancel()
                return
            }
            val listener = delegate ?: next.startCall(call, headers).also {
                delegate = it
                if (readyBeforeStart) {
                    it.onReady()
                }
            }
            listener.onMessage(message)
        }

        override fun onHalfClose() {
            if (denied) {
                return
            }
            delegate?.onHalfClose() ?: run {
                denied = true
                call.close(
                    Status.INVALID_ARGUMENT.withDescription("The RPC stream did not contain a request message."),
                    Metadata()
                )
            }
        }

        override fun onCancel() = forwardUnlessDenied(ServerCall.Listener<RequestT>::onCancel)

        override fun onComplete() = forwardUnlessDenied(ServerCall.Listener<RequestT>::onComplete)

        override fun onReady() {
            if (denied) {
                return
            }
            delegate?.onReady() ?: run { readyBeforeStart = true }
        }

        private fun forwardUnlessDenied(action: ServerCall.Listener<RequestT>.() -> Unit) {
            if (!denied) {
                delegate?.action()
            }
        }
    }
    // Ratis normally requests the first message from startCall. Request exactly one ourselves so that authorization
    // can happen before Ratis allocates its handler; an accepted handler resumes its own inbound flow control.
    call.request(1)
    return listener
}

private fun Any.notPermitted() = "${javaClass.simpleName} is not permitted in a Selekt cluster."

private fun <RequestT : Any, ResponseT : Any> ServerCall<RequestT, ResponseT>.reject(
    status: Status
): ServerCall.Listener<RequestT> {
    close(status, Metadata())
    return object : ServerCall.Listener<RequestT>() {}
}

internal fun X509Certificate.identifiesClusterNode(clusterId: String, nodeId: String): Boolean =
    clusterNodeIdentity(clusterId) == nodeId

private fun X509Certificate.clusterNodeIdentities(clusterId: String): Set<String> =
    clusterNodeIdentity(clusterId)?.let(::setOf).orEmpty()

internal fun X509Certificate.clusterNodeIdentity(clusterId: String): String? = runCatching {
    subjectAlternativeNames.orEmpty()
        .asSequence()
        .filter { it.size >= 2 && it[0] == URI_SUBJECT_ALTERNATIVE_NAME }
        .mapNotNull { it[1] as? String }
        .mapNotNull { it.clusterNodeIdentity(clusterId) }
        .distinct()
        .singleOrNull()
}.getOrNull()

private fun String.clusterNodeIdentity(clusterId: String): String? = runCatching {
    val uri = URI(this)
    val correctNamespace = uri.scheme.equals(CLUSTER_IDENTITY_SCHEME, ignoreCase = true) &&
        uri.rawAuthority == clusterId
    val unqualified = uri.rawQuery == null && uri.rawFragment == null
    if (!correctNamespace || !unqualified) {
        return@runCatching null
    }
    uri.rawPath
        ?.takeIf { it.length > 1 && it[0] == '/' && '/' !in it.substring(1) }
        ?.substring(1)
}.getOrNull()

private const val URI_SUBJECT_ALTERNATIVE_NAME = 6
private const val CLUSTER_IDENTITY_SCHEME = "selekt-cluster"
private const val CLIENT_REQUEST_TYPE_NOT_PERMITTED = "The client request type is not permitted."
