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
import java.net.ServerSocket
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** Exercises the certificate-bound RPC authorizer with real mutual-TLS Raft traffic. */
internal class SelektClusterTlsIntegrationTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    private val generation = UUID.randomUUID()

    @Test
    fun `a replica that missed a membership change follows the leader admitted meanwhile`() {
        exerciseLaggingReplica(laggingReplicaKnowsListener = false)
    }

    @Test
    fun `a replica that saw a listener join follows it after missing its promotion`() {
        exerciseLaggingReplica(laggingReplicaKnowsListener = true)
    }

    @Suppress("LongMethod")
    private fun exerciseLaggingReplica(laggingReplicaKnowsListener: Boolean) {
        val authority = TestCertificateAuthority(temporaryDirectory.resolve("pki"), TLS_CLUSTER_ID)
        val voters = List(3) { index -> member("tls-${index + 1}", SelektClusterMemberRole.VOTER) }
        val joiner = member("tls-4", SelektClusterMemberRole.LISTENER)
        val tls = (voters + joiner).associate { it.nodeId to authority.issue(it.nodeId) }
        val nodes = voters.associate { it.nodeId to openNode(it, voters, tls.getValue(it.nodeId)) }.toMutableMap()
        try {
            nodes.values.forEach(SelektClusterNode::start)
            val firstLeader = awaitLeader(nodes.values)
            firstLeader.submitSchemaCommand(UUID.randomUUID(), 0, 1, "CREATE TABLE before_gap(id INTEGER PRIMARY KEY)")

            // One voter either misses the admission or persists tls-4 as a listener before missing its promotion.
            val lagging = voters.first { it.nodeId != firstLeader.status().nodeId }
            if (!laggingReplicaKnowsListener) {
                nodes.getValue(lagging.nodeId).close()
            }

            val joining = openNode(joiner, voters + joiner, tls.getValue(joiner.nodeId)).also(SelektClusterNode::start)
            nodes[joiner.nodeId] = joining
            val joined = firstLeader.joinAsListener(joiner, firstLeader.members().configurationIndex)
            if (laggingReplicaKnowsListener) {
                await("the lagging voter to persist tls-4 as a listener") {
                    val membership = nodes.getValue(lagging.nodeId).members()
                    true.takeIf {
                        membership.configurationIndex >= joined.configurationIndex &&
                            membership.members.any {
                                it.nodeId == joiner.nodeId && it.role == SelektClusterMemberRole.LISTENER
                            }
                    }
                }
                nodes.getValue(lagging.nodeId).close()
            }
            await("tls-4 to catch up") {
                true.takeIf { joining.status().appliedIndex >= firstLeader.status().appliedIndex }
            }

            assertFailsWith<ClusterCommitException> {
                joining.submitSchemaCommand(
                    UUID.randomUUID(),
                    1,
                    2,
                    "CREATE TABLE forbidden_listener_write(id INTEGER PRIMARY KEY)"
                )
            }
            // Starting the voter command at version 1 proves that the listener's command was not committed.
            firstLeader.submitSchemaCommand(
                UUID.randomUUID(),
                1,
                2,
                "CREATE TABLE voter_write(id INTEGER PRIMARY KEY)"
            )

            firstLeader.promoteToVoter(joiner.nodeId, joined.configurationIndex)
            await("tls-4 to see its promotion") {
                true.takeIf {
                    joining.members().members.single { it.nodeId == joiner.nodeId }.role ==
                        SelektClusterMemberRole.VOTER
                }
            }
            firstLeader.transferLeadership(joiner.nodeId)
            await("tls-4 to lead") { true.takeIf { joining.status().leaderReady } }
            val afterGap = joining.submitSchemaCommand(
                UUID.randomUUID(),
                2,
                3,
                "CREATE TABLE after_gap(id INTEGER PRIMARY KEY)"
            )

            // The lagging voter restarts with a stale configuration in which tls-4 is absent or still a listener.
            val recovered = openNode(lagging, voters, tls.getValue(lagging.nodeId)).also(SelektClusterNode::start)
            nodes[lagging.nodeId] = recovered
            await("the lagging voter to follow tls-4") {
                true.takeIf { runCatching { recovered.status().appliedIndex >= afterGap.appliedIndex }.getOrDefault(false) }
            }
            assertEquals(joiner.nodeId, recovered.status().leaderId)
            assertTrue(recovered.members().members.any { it.nodeId == joiner.nodeId && it.role == SelektClusterMemberRole.VOTER })
        } finally {
            nodes.values.forEach { runCatching(it::close) }
        }
    }

    private fun member(nodeId: String, role: SelektClusterMemberRole) =
        SelektClusterMember(nodeId, InetSocketAddress("127.0.0.1", availablePort()), role)

    private fun openNode(
        local: SelektClusterMember,
        members: List<SelektClusterMember>,
        tls: SelektClusterTlsConfiguration
    ) = SelektClusterNode.open(
        SelektClusterConfiguration(
            clusterId = TLS_CLUSTER_ID,
            databaseGenerationId = generation,
            nodeId = local.nodeId,
            databasePath = temporaryDirectory.resolve("${local.nodeId}.db"),
            raftDirectory = temporaryDirectory.resolve("${local.nodeId}-raft"),
            bindAddress = local.address,
            members = members,
            tls = tls,
            requestTimeout = Duration.ofSeconds(10)
        )
    )

    private fun awaitLeader(nodes: Collection<SelektClusterNode>): SelektClusterNode = await("a ready leader") {
        nodes.singleOrNull { runCatching { it.status().leaderReady }.getOrDefault(false) }
    }

    private fun <T : Any> await(description: String, action: () -> T?): T {
        val deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos()
        while (System.nanoTime() < deadline) {
            action()?.let { return it }
            Thread.sleep(50)
        }
        error("Timed out waiting for $description.")
    }

    private fun availablePort(): Int = ServerSocket(0).use {
        it.reuseAddress = true
        it.localPort
    }
}

private const val TLS_CLUSTER_ID = "tls-integration-test"
