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

import com.code_intelligence.jazzer.junit.FuzzTest
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.apache.ratis.proto.RaftProtos.AppendEntriesRequestProto
import org.apache.ratis.proto.RaftProtos.ClientMessageEntryProto
import org.apache.ratis.proto.RaftProtos.GroupInfoRequestProto
import org.apache.ratis.proto.RaftProtos.GroupManagementRequestProto
import org.apache.ratis.proto.RaftProtos.InstallSnapshotRequestProto
import org.apache.ratis.proto.RaftProtos.RaftClientRequestProto
import org.apache.ratis.proto.RaftProtos.RaftRpcRequestProto
import org.apache.ratis.proto.RaftProtos.ReadIndexRequestProto
import org.apache.ratis.proto.RaftProtos.ReadRequestTypeProto
import org.apache.ratis.proto.RaftProtos.RequestVoteRequestProto
import org.apache.ratis.proto.RaftProtos.SetConfigurationRequestProto
import org.apache.ratis.proto.RaftProtos.StartLeaderElectionRequestProto
import org.apache.ratis.proto.RaftProtos.WatchRequestTypeProto
import org.apache.ratis.proto.RaftProtos.WriteRequestTypeProto
import org.apache.ratis.thirdparty.com.google.protobuf.ByteString
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.provider.MethodSource

@Timeout(value = CLUSTER_FUZZ_TEST_TIMEOUT_MINUTES, unit = TimeUnit.MINUTES)
internal class ClusterRpcAuthorizerFuzzTest {
    @MethodSource("inputs")
    @FuzzTest
    fun fuzzRpcAuthorizer(input: ByteArray) {
        if (input.size > MAX_INPUT_SIZE) return
        val selector = input.firstOrNull()?.toInt()?.and(0xff)?.rem(MESSAGE_TYPES) ?: 0
        val content = ByteString.copyFrom(input, minOf(1, input.size), maxOf(0, input.size - 1))
        val authorizer = ClusterRpcAuthorizer(
            CLUSTER_ID,
            ClusterRpcMembership(voters = setOf(VOTER), listeners = setOf(LISTENER))
        )

        val voterMessage = message(selector, VOTER, content)
        if (selector == UNUSED_ADMINISTRATION) {
            assertNotNull(authorizer.denial(setOf(VOTER), voterMessage))
        } else {
            assertNull(authorizer.denial(setOf(VOTER), voterMessage))
        }
        assertNotNull(authorizer.denial(setOf("outsider"), voterMessage))

        val listenerMessage = message(selector, LISTENER, content)
        if (selector in LISTENER_OPERATIONS && !(selector == RESULT_QUERY && !content.isEmpty)) {
            assertNull(authorizer.denial(setOf(LISTENER), listenerMessage))
        } else {
            assertNotNull(authorizer.denial(setOf(LISTENER), listenerMessage))
        }

        val untrusted = input.toString(Charsets.UTF_8)
        val mismatch = authorizer.denial(setOf("$untrusted\u0000"), appendEntries(untrusted))
        assertEquals(CERTIFICATE_MISMATCH, mismatch)
    }

    private fun message(selector: Int, requestor: String, content: ByteString): Any = when (selector) {
        0 -> appendEntries(requestor)
        1 -> InstallSnapshotRequestProto.newBuilder().setServerRequest(serverRequest(requestor)).build()
        2 -> RequestVoteRequestProto.newBuilder().setServerRequest(serverRequest(requestor)).build()
        3 -> StartLeaderElectionRequestProto.newBuilder().setServerRequest(serverRequest(requestor)).build()
        4 -> ReadIndexRequestProto.newBuilder().setServerRequest(serverRequest(requestor)).build()
        5 -> clientRequest(content) { setWrite(WriteRequestTypeProto.getDefaultInstance()) }
        RESULT_QUERY -> clientRequest(content) { setRead(ReadRequestTypeProto.getDefaultInstance()) }
        7 -> clientRequest(content) { setWatch(WatchRequestTypeProto.getDefaultInstance()) }
        8 -> GroupInfoRequestProto.getDefaultInstance()
        9 -> SetConfigurationRequestProto.getDefaultInstance()
        else -> GroupManagementRequestProto.getDefaultInstance()
    }

    private fun clientRequest(
        content: ByteString,
        configure: RaftClientRequestProto.Builder.() -> Unit
    ): RaftClientRequestProto = RaftClientRequestProto.newBuilder()
        .apply(configure)
        .setMessage(ClientMessageEntryProto.newBuilder().setContent(content))
        .build()

    private fun appendEntries(requestor: String): AppendEntriesRequestProto =
        AppendEntriesRequestProto.newBuilder().setServerRequest(serverRequest(requestor)).build()

    private fun serverRequest(requestor: String): RaftRpcRequestProto = RaftRpcRequestProto.newBuilder()
        .setRequestorId(ByteString.copyFromUtf8(requestor))
        .build()

    companion object {
        private const val MAX_INPUT_SIZE = 4_096
        private const val MESSAGE_TYPES = 11
        private const val RESULT_QUERY = 6
        private const val UNUSED_ADMINISTRATION = 10
        private const val CLUSTER_ID = "authorizer-fuzz"
        private const val CERTIFICATE_MISMATCH =
            "The RPC requestor identity does not match the client certificate."
        private const val VOTER = "node-1"
        private const val LISTENER = "node-3"
        private val LISTENER_OPERATIONS = setOf(4, RESULT_QUERY, 7, 8)

        @JvmStatic
        fun inputs(): Stream<ByteArray> = Stream.of(
            byteArrayOf(),
            byteArrayOf(5),
            byteArrayOf(RESULT_QUERY.toByte()),
            byteArrayOf(RESULT_QUERY.toByte(), 1),
            "\nforged-log-entry".toByteArray(),
            byteArrayOf(UNUSED_ADMINISTRATION.toByte())
        )
    }
}
