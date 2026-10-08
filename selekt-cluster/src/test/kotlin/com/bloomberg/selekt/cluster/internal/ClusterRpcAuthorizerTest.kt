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

import java.security.cert.X509Certificate
import javax.net.ssl.SSLSession
import javax.security.auth.x500.X500Principal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.apache.ratis.proto.RaftProtos.AppendEntriesRequestProto
import org.apache.ratis.proto.RaftProtos.ClientMessageEntryProto
import org.apache.ratis.proto.RaftProtos.DataStreamRequestTypeProto
import org.apache.ratis.proto.RaftProtos.ForwardRequestTypeProto
import org.apache.ratis.proto.RaftProtos.GroupInfoRequestProto
import org.apache.ratis.proto.RaftProtos.GroupListRequestProto
import org.apache.ratis.proto.RaftProtos.GroupManagementRequestProto
import org.apache.ratis.proto.RaftProtos.InstallSnapshotRequestProto
import org.apache.ratis.proto.RaftProtos.LeaderElectionManagementRequestProto
import org.apache.ratis.proto.RaftProtos.MessageStreamRequestTypeProto
import org.apache.ratis.proto.RaftProtos.RaftClientRequestProto
import org.apache.ratis.proto.RaftProtos.RaftRpcRequestProto
import org.apache.ratis.proto.RaftProtos.ReadIndexRequestProto
import org.apache.ratis.proto.RaftProtos.ReadRequestTypeProto
import org.apache.ratis.proto.RaftProtos.RequestVoteRequestProto
import org.apache.ratis.proto.RaftProtos.SetConfigurationRequestProto
import org.apache.ratis.proto.RaftProtos.SnapshotManagementRequestProto
import org.apache.ratis.proto.RaftProtos.StartLeaderElectionRequestProto
import org.apache.ratis.proto.RaftProtos.StaleReadRequestTypeProto
import org.apache.ratis.proto.RaftProtos.TransferLeadershipRequestProto
import org.apache.ratis.proto.RaftProtos.WatchRequestTypeProto
import org.apache.ratis.proto.RaftProtos.WriteRequestTypeProto
import org.apache.ratis.thirdparty.com.google.protobuf.ByteString
import org.apache.ratis.thirdparty.io.grpc.Attributes
import org.apache.ratis.thirdparty.io.grpc.Grpc
import org.apache.ratis.thirdparty.io.grpc.Metadata
import org.apache.ratis.thirdparty.io.grpc.ServerCall
import org.apache.ratis.thirdparty.io.grpc.ServerCallHandler
import org.apache.ratis.thirdparty.io.grpc.Status
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

internal class ClusterRpcAuthorizerTest {
    private val clusterId = "cache"
    private val membership = ClusterRpcMembership(voters = setOf("node-1", "node-2"), listeners = setOf("node-3"))

    @Test
    fun `URI SAN binds one certificate identity to its exact cluster membership`() {
        var current = ClusterRpcMembership(setOf("node-1"), emptySet())
        val authorizer = ClusterRpcAuthorizer(clusterId, current)
        authorizer.useMembership { current }
        val member = certificate("node-1", dnsNames = listOf("node-2", "localhost"))

        assertTrue(authorizer.isAuthorized(member))
        assertFalse(authorizer.isAuthorized(certificateWithoutIdentity("node-1", "node-1")))

        current = ClusterRpcMembership(setOf("node-2"), emptySet())
        assertFalse(authorizer.isAuthorized(member))
        assertTrue(authorizer.isAuthorized(certificate("node-2")))
    }

    @Test
    fun `wrong-cluster and ambiguous URI identities are rejected`() {
        val authorizer = ClusterRpcAuthorizer(clusterId, ClusterRpcMembership(setOf("node-1"), emptySet()))

        assertFalse(authorizer.isAuthorized(certificate("node-1", identityClusterId = "other")))
        assertFalse(authorizer.isAuthorized(certificateWithIdentities("node-1", "node-2")))
        assertFalse(authorizer.isAuthorized(certificateWithUri("selekt-cluster://cache/node-1/extra")))
    }

    @Test
    fun `peer RPCs must claim the certificate's own identity`() {
        val authorizer = ClusterRpcAuthorizer(clusterId, membership)

        assertNull(authorizer.denial(setOf("node-1"), appendEntries("node-1")))
        assertNotNull(authorizer.denial(setOf("node-2"), appendEntries("node-1")))
        assertNotNull(authorizer.denial(setOf("node-3"), readIndex("node-1")))
    }

    @Test
    fun `leader and election RPCs require a voter and request attestation for every non-voter`() {
        val attestationRequests = mutableListOf<String>()
        val authorizer = ClusterRpcAuthorizer(clusterId, membership).apply {
            onVoterAttestationNeeded { attestationRequests += it }
        }
        val voterOnly = listOf(::appendEntries, ::installSnapshot, ::requestVote, ::startLeaderElection)

        voterOnly.forEach { message ->
            assertNull(authorizer.denial(setOf("node-2"), message("node-2")))
            assertNotNull(authorizer.denial(setOf("node-3"), message("node-3")))
        }
        assertEquals(List(voterOnly.size) { "node-3" }, attestationRequests)

        voterOnly.forEach { message ->
            assertNotNull(authorizer.denial(setOf("node-4"), message("node-4")))
        }
        assertEquals(
            List(voterOnly.size) { "node-3" } + List(voterOnly.size) { "node-4" },
            attestationRequests
        )
    }

    @Test
    fun `read-only client requests permit members but reject outsiders`() {
        val authorizer = ClusterRpcAuthorizer(clusterId, membership)
        val readOnlyRequests = listOf(
            clientRequest { setRead(ReadRequestTypeProto.getDefaultInstance()) },
            clientRequest { setStaleRead(StaleReadRequestTypeProto.getDefaultInstance()) },
            clientRequest { setWatch(WatchRequestTypeProto.getDefaultInstance()) }
        )

        readOnlyRequests.forEach { request ->
            assertNull(authorizer.denial(setOf("node-1"), request))
            assertNull(authorizer.denial(setOf("node-3"), request))
            assertNotNull(authorizer.denial(setOf("outsider"), request))
        }
    }

    @Test
    fun `state-machine result queries require a voter while empty read barriers permit listeners`() {
        val authorizer = ClusterRpcAuthorizer(clusterId, membership)
        val content = ClientMessageEntryProto.newBuilder().setContent(ByteString.copyFromUtf8("request-id"))
        val resultQueries = listOf(
            clientRequest {
                setRead(ReadRequestTypeProto.getDefaultInstance())
                setMessage(content)
            },
            clientRequest {
                setStaleRead(StaleReadRequestTypeProto.getDefaultInstance())
                setMessage(content)
            }
        )
        val emptyReads = listOf(
            clientRequest { setRead(ReadRequestTypeProto.getDefaultInstance()) },
            clientRequest { setStaleRead(StaleReadRequestTypeProto.getDefaultInstance()) }
        )

        resultQueries.forEach { query ->
            assertNull(authorizer.denial(setOf("node-1"), query))
            assertNotNull(authorizer.denial(setOf("node-3"), query))
        }
        emptyReads.forEach { query -> assertNull(authorizer.denial(setOf("node-3"), query)) }
    }

    @Test
    fun `certificate mismatch denial does not echo an untrusted requestor`() {
        val authorizer = ClusterRpcAuthorizer(clusterId, membership)
        val requestor = "node-1\nforged-log-entry"

        val denial = authorizer.denial(setOf("node-1"), appendEntries(requestor))

        assertEquals("The RPC requestor identity does not match the client certificate.", denial)
        assertFalse(checkNotNull(denial).contains(requestor))
    }

    @Test
    fun `mutating client requests require a voter`() {
        val authorizer = ClusterRpcAuthorizer(clusterId, membership)
        val mutatingRequests = listOf(
            clientRequest { setWrite(WriteRequestTypeProto.getDefaultInstance()) },
            clientRequest { setForward(ForwardRequestTypeProto.getDefaultInstance()) },
            clientRequest { setMessageStream(MessageStreamRequestTypeProto.getDefaultInstance()) },
            clientRequest { setDataStream(DataStreamRequestTypeProto.getDefaultInstance()) }
        )

        mutatingRequests.forEach { request ->
            assertNull(authorizer.denial(setOf("node-1"), request))
            assertNotNull(authorizer.denial(setOf("node-3"), request))
            assertNotNull(authorizer.denial(setOf("outsider"), request))
        }
    }

    @Test
    fun `unset and unknown wire client request types are refused for every identity`() {
        val authorizer = ClusterRpcAuthorizer(clusterId, membership)
        val requests = listOf(
            RaftClientRequestProto.getDefaultInstance(),
            RaftClientRequestProto.parseFrom(byteArrayOf(0x52, 0x00))
        )

        requests.forEach { request ->
            assertEquals(RaftClientRequestProto.TypeCase.TYPE_NOT_SET, request.typeCase)
            assertNotNull(authorizer.denial(setOf("node-1"), request))
            assertNotNull(authorizer.denial(setOf("node-3"), request))
            assertNotNull(authorizer.denial(setOf("outsider"), request))
        }
    }

    @Test
    fun `read-index and group queries permit members but reject outsiders`() {
        val authorizer = ClusterRpcAuthorizer(clusterId, membership)
        val memberQueries = listOf(GroupInfoRequestProto.getDefaultInstance(), GroupListRequestProto.getDefaultInstance())

        assertNull(authorizer.denial(setOf("node-3"), readIndex("node-3")))
        assertNotNull(authorizer.denial(setOf("outsider"), readIndex("outsider")))
        memberQueries.forEach { message ->
            assertNull(authorizer.denial(setOf("node-3"), message))
            assertNotNull(authorizer.denial(setOf("outsider"), message))
        }
    }

    @Test
    fun `configuration changes require a voter and unused administration is refused`() {
        val authorizer = ClusterRpcAuthorizer(clusterId, membership)
        listOf(SetConfigurationRequestProto.getDefaultInstance(), TransferLeadershipRequestProto.getDefaultInstance())
            .forEach { message ->
                assertNull(authorizer.denial(setOf("node-1"), message))
                assertNotNull(authorizer.denial(setOf("node-3"), message))
            }
        listOf(
            GroupManagementRequestProto.getDefaultInstance(),
            SnapshotManagementRequestProto.getDefaultInstance(),
            LeaderElectionManagementRequestProto.getDefaultInstance(),
            Any()
        ).forEach { message -> assertNotNull(authorizer.denial(setOf("node-1"), message)) }
    }

    @Test
    fun `insecure policy permits operational traffic but refuses administration surfaces`() {
        val policy = InsecureClusterRpcPolicy()
        listOf(
            appendEntries("unverified"),
            installSnapshot("unverified"),
            requestVote("unverified"),
            startLeaderElection("unverified"),
            readIndex("unverified"),
            GroupInfoRequestProto.getDefaultInstance(),
            GroupListRequestProto.getDefaultInstance(),
            SetConfigurationRequestProto.getDefaultInstance(),
            TransferLeadershipRequestProto.getDefaultInstance(),
            clientRequest { setWrite(WriteRequestTypeProto.getDefaultInstance()) },
            clientRequest { setForward(ForwardRequestTypeProto.getDefaultInstance()) },
            clientRequest { setMessageStream(MessageStreamRequestTypeProto.getDefaultInstance()) },
            clientRequest { setDataStream(DataStreamRequestTypeProto.getDefaultInstance()) },
            clientRequest { setRead(ReadRequestTypeProto.getDefaultInstance()) },
            clientRequest { setStaleRead(StaleReadRequestTypeProto.getDefaultInstance()) },
            clientRequest { setWatch(WatchRequestTypeProto.getDefaultInstance()) }
        ).forEach { assertNull(policy.denial(it), it.javaClass.simpleName) }

        listOf(
            GroupManagementRequestProto.getDefaultInstance(),
            SnapshotManagementRequestProto.getDefaultInstance(),
            LeaderElectionManagementRequestProto.getDefaultInstance(),
            RaftClientRequestProto.getDefaultInstance(),
            Any()
        ).forEach { assertNotNull(policy.denial(it), it.javaClass.simpleName) }
    }

    @Test
    fun `insecure interceptor applies policy without treating loopback as an identity`() {
        val policy = InsecureClusterRpcPolicy()
        val call = mock<ServerCall<Any, Any>> { on { attributes } doReturn Attributes.EMPTY }
        val next = mock<ServerCallHandler<Any, Any>>()
        val delegate = mock<ServerCall.Listener<Any>>()
        val headers = Metadata()
        whenever(next.startCall(call, headers)).thenReturn(delegate)
        val listener = policy.interceptCall(call, headers, next)
        val permitted = appendEntries("unverified")

        listener.onMessage(permitted)
        listener.onMessage(GroupManagementRequestProto.getDefaultInstance())

        verify(delegate).onMessage(permitted)
        val status = argumentCaptor<Status>()
        verify(call).close(status.capture(), any())
        assertEquals(Status.Code.PERMISSION_DENIED, status.firstValue.code)
    }

    @Test
    fun `an attested voter is accepted until its attestation expires`() {
        var now = 0L
        val authorizer = ClusterRpcAuthorizer(clusterId, membership, attestationLifetimeNanos = 100) { now }

        assertNotNull(authorizer.denial(setOf("node-4"), appendEntries("node-4")))
        authorizer.attestVoter("node-4")
        assertNull(authorizer.denial(setOf("node-4"), appendEntries("node-4")))
        assertNull(
            authorizer.denial(
                setOf("node-4"),
                clientRequest { setWrite(WriteRequestTypeProto.getDefaultInstance()) }
            )
        )
        assertNull(authorizer.denial(setOf("node-4"), GroupInfoRequestProto.getDefaultInstance()))

        now = 100
        assertNotNull(authorizer.denial(setOf("node-4"), appendEntries("node-4")))
        assertNotNull(
            authorizer.denial(
                setOf("node-4"),
                clientRequest { setWrite(WriteRequestTypeProto.getDefaultInstance()) }
            )
        )
        assertFalse(authorizer.isAuthorized(certificate("node-4")))
    }

    @Test
    fun `RPC stream is rejected when its certificate leaves current membership`() {
        var current = membership
        val authorizer = ClusterRpcAuthorizer(clusterId, current)
        authorizer.useMembership { current }
        val certificate = certificate("node-1")
        val session = mock<SSLSession> {
            on { peerCertificates } doReturn arrayOf(certificate)
        }
        val attributes = Attributes.newBuilder()
            .set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session)
            .build()
        val call = mock<ServerCall<Any, Any>> {
            on { this.attributes } doReturn attributes
        }
        val next = mock<ServerCallHandler<Any, Any>>()
        val delegate = mock<ServerCall.Listener<Any>>()
        val headers = Metadata()
        whenever(next.startCall(call, headers)).thenReturn(delegate)

        val listener = authorizer.interceptCall(call, headers, next)
        val acceptedMessage = appendEntries("node-1")
        listener.onReady()
        verify(next, never()).startCall(any(), any())
        listener.onMessage(acceptedMessage)
        verify(delegate).onMessage(acceptedMessage)
        verify(delegate).onReady()
        verify(call).request(1)

        current = ClusterRpcMembership(setOf("node-2"), emptySet())
        listener.onMessage(appendEntries("node-1"))
        listener.onMessage(appendEntries("node-1"))
        listener.onHalfClose()
        listener.onReady()
        listener.onComplete()

        val status = argumentCaptor<Status>()
        verify(call, times(1)).close(status.capture(), any())
        assertEquals(Status.Code.PERMISSION_DENIED, status.firstValue.code)
        verify(delegate, times(1)).onMessage(any())
        verify(delegate, never()).onHalfClose()
        verify(delegate, times(1)).onReady()
        verify(delegate, never()).onComplete()
        verify(delegate, times(1)).onCancel()
    }

    @Test
    fun `RPC stream without a request message is rejected before handler allocation`() {
        val policy = InsecureClusterRpcPolicy()
        val call = mock<ServerCall<Any, Any>> { on { attributes } doReturn Attributes.EMPTY }
        val next = mock<ServerCallHandler<Any, Any>>()
        val listener = policy.interceptCall(call, Metadata(), next)

        listener.onHalfClose()
        listener.onHalfClose()

        val status = argumentCaptor<Status>()
        verify(call, times(1)).close(status.capture(), any())
        assertEquals(Status.Code.INVALID_ARGUMENT, status.firstValue.code)
        verify(next, never()).startCall(any(), any())
    }

    @Test
    fun `unattested voter is refused before handler allocation and later stream callbacks are dropped`() {
        val attestationRequests = mutableListOf<String>()
        val authorizer = ClusterRpcAuthorizer(clusterId, membership).apply {
            onVoterAttestationNeeded { attestationRequests += it }
        }
        val unattestedCertificate = certificate("node-4")
        val session = mock<SSLSession> { on { peerCertificates } doReturn arrayOf(unattestedCertificate) }
        val call = mock<ServerCall<Any, Any>> {
            on { attributes } doReturn Attributes.newBuilder()
                .set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session)
                .build()
        }
        val next = mock<ServerCallHandler<Any, Any>>()
        val listener = authorizer.interceptCall(call, Metadata(), next)

        listener.onMessage(appendEntries("node-4"))
        listener.onMessage(appendEntries("node-4"))
        listener.onHalfClose()
        listener.onReady()
        listener.onComplete()
        listener.onCancel()

        assertEquals(listOf("node-4"), attestationRequests)
        verify(next, never()).startCall(any(), any())
        verify(call).request(1)
        verify(call, times(1)).close(any(), any())
    }

    @Test
    fun `RPC without a client certificate is rejected before its handler starts`() {
        val authorizer = ClusterRpcAuthorizer(clusterId, membership)
        val call = mock<ServerCall<Any, Any>> {
            on { attributes } doReturn Attributes.EMPTY
        }
        val next = mock<ServerCallHandler<Any, Any>>()

        authorizer.interceptCall(call, Metadata(), next)

        val status = argumentCaptor<Status>()
        verify(call).close(status.capture(), any())
        assertEquals(Status.Code.UNAUTHENTICATED, status.firstValue.code)
        verify(next, never()).startCall(any(), any())
    }

    private fun serverRequest(requestor: String) =
        RaftRpcRequestProto.newBuilder().setRequestorId(ByteString.copyFromUtf8(requestor)).build()

    private fun appendEntries(requestor: String): Any =
        AppendEntriesRequestProto.newBuilder().setServerRequest(serverRequest(requestor)).build()

    private fun installSnapshot(requestor: String): Any =
        InstallSnapshotRequestProto.newBuilder().setServerRequest(serverRequest(requestor)).build()

    private fun requestVote(requestor: String): Any =
        RequestVoteRequestProto.newBuilder().setServerRequest(serverRequest(requestor)).build()

    private fun startLeaderElection(requestor: String): Any =
        StartLeaderElectionRequestProto.newBuilder().setServerRequest(serverRequest(requestor)).build()

    private fun readIndex(requestor: String): Any =
        ReadIndexRequestProto.newBuilder().setServerRequest(serverRequest(requestor)).build()

    private fun clientRequest(configure: RaftClientRequestProto.Builder.() -> Unit): RaftClientRequestProto =
        RaftClientRequestProto.newBuilder().apply(configure).build()

    private fun certificate(
        nodeId: String,
        identityClusterId: String = clusterId,
        dnsNames: List<String> = emptyList()
    ) = certificateWithUri("selekt-cluster://$identityClusterId/$nodeId", dnsNames)

    private fun certificateWithIdentities(vararg nodeIds: String) = certificateWithUris(
        nodeIds.map { "selekt-cluster://$clusterId/$it" }
    )

    private fun certificateWithUri(uri: String, dnsNames: List<String> = emptyList()) =
        certificateWithUris(listOf(uri), dnsNames)

    private fun certificateWithoutIdentity(commonName: String, vararg dnsNames: String) =
        certificateWithUris(emptyList(), dnsNames.toList(), commonName)

    private fun certificateWithUris(
        uris: List<String>,
        dnsNames: List<String> = emptyList(),
        commonName: String = "ignored"
    ) = mock<X509Certificate> {
        on { subjectX500Principal } doReturn X500Principal("CN=$commonName")
        on { subjectAlternativeNames } doReturn (uris.map { mutableListOf<Any>(6, it) } +
            dnsNames.map { mutableListOf<Any>(2, it) }).toMutableList()
    }
}
