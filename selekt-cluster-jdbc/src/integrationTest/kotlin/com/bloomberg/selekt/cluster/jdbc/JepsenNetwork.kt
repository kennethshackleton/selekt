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

package com.bloomberg.selekt.cluster.jdbc

import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import org.apache.ratis.proto.RaftProtos.ReadIndexRequestProto
import org.apache.ratis.util.CodeInjectionForTesting

/**
 * Runs only in a forked test replica. These Ratis 3.3.1 hooks execute before handling vote, append and snapshot
 * requests. Throwing IOException models loss without blocking transport threads indefinitely. The outgoing
 * read-index hook covers follower-to-leader read requests too. No production RPC policy is replaced.
 */
internal class JepsenNetwork : AutoCloseable {
    private data class Policy(val blocked: Set<String>, val delayMillis: Long, val dropEvery: Long)

    @Volatile
    private var policy = Policy(emptySet(), 0, 0)
    private val requests = AtomicLong()
    val dropped = AtomicLong()

    init {
        INBOUND.forEach { hook ->
            CodeInjectionForTesting.put(hook) { local, remote, _ ->
                intercept(remote.toString(), local.toString())
                false
            }
        }
        CodeInjectionForTesting.put(OUTBOUND) { _, _, arguments ->
            val request = arguments.firstOrNull() as? ReadIndexRequestProto
            if (request != null) {
                intercept(
                    request.serverRequest.requestorId.toStringUtf8(),
                    request.serverRequest.replyId.toStringUtf8()
                )
            }
            false
        }
    }

    fun configure(text: String) {
        val fields = text.split(";")
        policy = Policy(fields[0].split(",").filter(String::isNotEmpty).toSet(), fields[1].toLong(), fields[2].toLong())
    }

    private fun intercept(from: String, to: String) {
        val current = policy
        val number = requests.incrementAndGet()
        if (from + ">" + to in current.blocked || current.dropEvery > 0 && number % current.dropEvery == 0L) {
            dropped.incrementAndGet()
            throw IOException("Jepsen dropped RPC " + from + " -> " + to)
        }
        if (current.delayMillis > 0) Thread.sleep(current.delayMillis)
    }

    override fun close() {
        (INBOUND + OUTBOUND).forEach(CodeInjectionForTesting::remove)
    }

    private companion object {
        val INBOUND = listOf(
            "RaftServerImpl.requestVote", "RaftServerImpl.appendEntries",
            "RaftServerImpl.installSnapshot", "RaftServerImpl.startLeaderElection"
        )
        const val OUTBOUND = "GrpcServicesImpl.sendRequest"
    }
}
