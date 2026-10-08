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

import java.net.InetSocketAddress
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.apache.ratis.client.retry.ClientRetryEvent
import org.apache.ratis.grpc.GrpcConfigKeys
import org.apache.ratis.protocol.ClientId
import org.apache.ratis.protocol.Message
import org.apache.ratis.protocol.RaftClientRequest
import org.apache.ratis.protocol.RaftGroupId
import org.apache.ratis.protocol.RaftPeerId
import org.apache.ratis.server.RaftServerConfigKeys
import org.apache.ratis.util.Timestamp

internal class SelektClusterConfigurationTest {
    @Test
    fun `three voters and a listener are accepted`() {
        val configuration = configuration(
            members = members() + SelektClusterMember(
                "node-4",
                InetSocketAddress("127.0.0.1", 7004),
                SelektClusterMemberRole.LISTENER
            )
        )

        assertEquals(4, configuration.members.size)
        assertEquals(3, configuration.members.count { it.role == SelektClusterMemberRole.VOTER })
    }

    @Test
    fun `an even voter topology is accepted for dynamic membership transitions`() {
        val configuration = configuration(
            members = members() + SelektClusterMember("node-4", InetSocketAddress("127.0.0.1", 7004))
        )

        assertEquals(4, configuration.members.count { it.role == SelektClusterMemberRole.VOTER })
    }

    @Test
    fun `fewer than three voters are rejected`() {
        assertFailsWith<IllegalArgumentException> { configuration(members = members().take(2)) }
    }

    @Test
    fun `transport security must be explicitly configured`() {
        assertFailsWith<IllegalArgumentException> {
            configuration(allowInsecureTransport = false)
        }
    }

    @Test
    fun `insecure transport is restricted to loopback`() {
        assertFailsWith<IllegalArgumentException> {
            configuration(bindAddress = InetSocketAddress("0.0.0.0", 7001))
        }
    }

    @Test
    fun `insecure transport binds the validated numeric loopback address`() {
        val configuration = configuration(bindAddress = InetSocketAddress("localhost", 7001))

        assertEquals(
            checkNotNull(configuration.bindAddress.address).hostAddress,
            GrpcConfigKeys.Server.host(configuration.toRaftProperties())
        )
    }

    @Test
    fun `state store busy timeout must fit SQLite integer milliseconds`() {
        assertFailsWith<IllegalArgumentException> {
            configuration(stateStoreBusyTimeout = Duration.ZERO)
        }
        assertFailsWith<IllegalArgumentException> {
            configuration(stateStoreBusyTimeout = Duration.ofMillis(Int.MAX_VALUE.toLong() + 1))
        }
        assertEquals(
            Duration.ofMillis(25),
            configuration(stateStoreBusyTimeout = Duration.ofMillis(25)).stateStoreBusyTimeout
        )
    }

    @Test
    fun `maximum work claim lease must fit epoch milliseconds`() {
        assertFailsWith<IllegalArgumentException> {
            configuration(maximumWorkClaimLease = Duration.ofSeconds(Long.MAX_VALUE))
        }
        assertEquals(
            Duration.ofMinutes(5),
            configuration(maximumWorkClaimLease = Duration.ofMinutes(5)).maximumWorkClaimLease
        )
    }

    @Test
    fun `operation deadline and transaction lease are bounded`() {
        assertFailsWith<IllegalArgumentException> { configuration().copy(operationDeadline = Duration.ofSeconds(9)) }
        assertFailsWith<IllegalArgumentException> { configuration().copy(transactionLease = Duration.ZERO) }
        assertEquals(Duration.ofSeconds(30), configuration().operationDeadline)
        assertEquals(Duration.ofSeconds(30), configuration().transactionLease)
    }

    @Test
    fun `Raft client retries stop at the operation deadline`() {
        val policy = configuration().copy(operationDeadline = Duration.ofSeconds(15)).boundedRetryPolicy()
        val request = RaftClientRequest.newBuilder()
            .setClientId(ClientId.randomId())
            .setServerId(RaftPeerId.valueOf("node-1"))
            .setGroupId(RaftGroupId.randomId())
            .setCallId(1)
            .setMessage(Message.EMPTY)
        listOf(RaftClientRequest.writeRequestType(), RaftClientRequest.readRequestType()).forEach { type ->
            val typed = request.setType(type).build()
            val fresh = ClientRetryEvent(1, typed, 1, null, Timestamp.currentTime())
            val expired = ClientRetryEvent(9, typed, 9, null, Timestamp.currentTime().addTimeMs(-15_001))

            assertTrue(policy.handleAttemptFailure(fresh).shouldRetry())
            assertTrue(policy.handleAttemptFailure(fresh).sleepTime.toLong(TimeUnit.MILLISECONDS) > 0)
            assertFalse(policy.handleAttemptFailure(expired).shouldRetry())
        }
    }

    @Test
    fun `retention and snapshot bounds must be positive`() {
        assertFailsWith<IllegalArgumentException> { configuration(requestRetentionEntries = 0) }
        assertFailsWith<IllegalArgumentException> { configuration(workClaimRetentionEntries = 0) }
        assertFailsWith<IllegalArgumentException> { configuration(snapshotThresholdEntries = 0) }
        assertFailsWith<IllegalArgumentException> { configuration(snapshotRetentionFileCount = 0) }
    }

    @Test
    fun `Raft snapshots and log purge are bounded`() {
        val properties = configuration(
            snapshotThresholdEntries = 77,
            snapshotRetentionFileCount = 3
        ).toRaftProperties()

        assertTrue(RaftServerConfigKeys.Snapshot.autoTriggerEnabled(properties))
        assertEquals(77, RaftServerConfigKeys.Snapshot.autoTriggerThreshold(properties))
        assertEquals(77, RaftServerConfigKeys.Snapshot.creationGap(properties))
        assertEquals(3, RaftServerConfigKeys.Snapshot.retentionFileNum(properties))
        assertTrue(RaftServerConfigKeys.Log.purgeUptoSnapshotIndex(properties))
    }

    @Suppress("LongParameterList")
    private fun configuration(
        members: List<SelektClusterMember> = members(),
        allowInsecureTransport: Boolean = true,
        bindAddress: InetSocketAddress = InetSocketAddress("127.0.0.1", 7001),
        stateStoreBusyTimeout: Duration = Duration.ofSeconds(5),
        maximumWorkClaimLease: Duration = Duration.ofHours(1),
        requestRetentionEntries: Long = 100_000,
        workClaimRetentionEntries: Long = 100_000,
        snapshotThresholdEntries: Long = 10_000,
        snapshotRetentionFileCount: Int = 2
    ) = SelektClusterConfiguration(
        clusterId = "configuration-test",
        databaseGenerationId = UUID.fromString("607d0f28-3d9d-4dcb-935f-c638eb1d13d3"),
        nodeId = "node-1",
        databasePath = Path.of("/tmp/selekt-configuration-test.db"),
        raftDirectory = Path.of("/tmp/selekt-configuration-test-raft"),
        bindAddress = bindAddress,
        members = members,
        allowInsecureTransport = allowInsecureTransport,
        stateStoreBusyTimeout = stateStoreBusyTimeout,
        maximumWorkClaimLease = maximumWorkClaimLease,
        requestDeduplicationRetentionEntries = requestRetentionEntries,
        workClaimRetentionEntries = workClaimRetentionEntries,
        snapshotThresholdEntries = snapshotThresholdEntries,
        snapshotRetentionFileCount = snapshotRetentionFileCount
    )

    private fun members() = (1..3).map {
        SelektClusterMember("node-$it", InetSocketAddress("127.0.0.1", 7000 + it))
    }
}
