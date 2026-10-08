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

internal class SelektClusterDynamicMembershipIntegrationTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    @Suppress("LongMethod")
    fun `listener can join catch up become leader and replace a voter`() {
        val generation = UUID.randomUUID()
        val voters = List(3) { index -> member("node-${index + 1}", SelektClusterMemberRole.VOTER) }
        val listener = member("node-4", SelektClusterMemberRole.LISTENER)
        val initialNodes = voters.map { openNode(it, voters, generation) }
        val joiningNode = openNode(listener, voters + listener, generation)
        val allNodes = initialNodes + joiningNode
        var restartedNode: SelektClusterNode? = null

        try {
            initialNodes.forEach(SelektClusterNode::start)
            val initialLeader = awaitLeader(initialNodes)
            val initialMembership = initialLeader.members()
            val initialLeaderId = initialLeader.status().nodeId
            val demotionTarget = voters.first { it.nodeId != initialLeaderId }
            val demotionNode = initialNodes.single { it.status().nodeId == demotionTarget.nodeId }
            val restartTarget = voters.first { it.nodeId != demotionTarget.nodeId }
            val restartNode = initialNodes.single { it.status().nodeId == restartTarget.nodeId }
            assertEquals(voters.map(SelektClusterMember::nodeId), initialMembership.members.map { it.nodeId })
            assertFailsWith<ClusterMembershipException> {
                initialLeader.demoteToListener(initialLeader.status().nodeId, initialMembership.configurationIndex)
            }
            assertFailsWith<ClusterMembershipException> {
                initialNodes.first { it !== initialLeader }
                    .joinAsListener(listener, initialMembership.configurationIndex)
            }
            assertFailsWith<ClusterMembershipException> {
                initialLeader.reconfigure(
                    initialMembership.configurationIndex,
                    voters + listener.copy(role = SelektClusterMemberRole.VOTER)
                )
            }
            assertFailsWith<ClusterMembershipException> {
                initialLeader.removeMember(demotionTarget.nodeId, initialMembership.configurationIndex)
            }

            joiningNode.start()
            val joined = initialLeader.joinAsListener(listener, initialMembership.configurationIndex)
            assertEquals(SelektClusterMemberRole.LISTENER, joined.roleOf(listener.nodeId))
            awaitMembership(allNodes, joined.configurationIndex, listener.nodeId, SelektClusterMemberRole.LISTENER)
            assertEquals(joined.configurationIndex, initialLeader.joinAsListener(listener, joined.configurationIndex).configurationIndex)
            assertFailsWith<ClusterMembershipException> { initialLeader.transferLeadership(listener.nodeId) }

            assertFailsWith<ClusterMembershipException> {
                initialLeader.removeMember(demotionTarget.nodeId, initialMembership.configurationIndex)
            }

            await("listener catch-up") {
                true.takeIf { joiningNode.status().appliedIndex >= initialLeader.status().appliedIndex }
            }
            val promoted = initialLeader.promoteToVoter(listener.nodeId, joined.configurationIndex)
            assertEquals(4, promoted.members.count { it.role == SelektClusterMemberRole.VOTER })
            awaitMembership(allNodes, promoted.configurationIndex, listener.nodeId, SelektClusterMemberRole.VOTER)

            val demoted = initialLeader.demoteToListener(demotionTarget.nodeId, promoted.configurationIndex)
            assertEquals(SelektClusterMemberRole.LISTENER, demoted.roleOf(demotionTarget.nodeId))
            awaitMembership(allNodes, demoted.configurationIndex, demotionTarget.nodeId, SelektClusterMemberRole.LISTENER)

            initialLeader.transferLeadership(listener.nodeId)
            val replacementLeader = awaitLeader(allNodes)
            assertEquals(listener.nodeId, replacementLeader.status().nodeId)

            val postTransferMembership = replacementLeader.members()
            val removed = replacementLeader.removeMember(demotionTarget.nodeId, postTransferMembership.configurationIndex)
            assertTrue(removed.members.none { it.nodeId == demotionTarget.nodeId })
            assertEquals(3, removed.members.count { it.role == SelektClusterMemberRole.VOTER })
            awaitMembership(
                allNodes.filterNot { it === demotionNode },
                removed.configurationIndex,
                listener.nodeId,
                SelektClusterMemberRole.VOTER
            )

            restartNode.close()
            val recoveredNode = openNode(restartTarget, voters, generation).also(SelektClusterNode::start)
            restartedNode = recoveredNode
            awaitMembership(
                listOf(recoveredNode),
                removed.configurationIndex,
                listener.nodeId,
                SelektClusterMemberRole.VOTER
            )
            assertTrue(recoveredNode.members().members.none { it.nodeId == demotionTarget.nodeId })
        } finally {
            restartedNode?.let { runCatching(it::close) }
            allNodes.asReversed().forEach { runCatching(it::close) }
        }
    }

    private fun member(nodeId: String, role: SelektClusterMemberRole) = SelektClusterMember(
        nodeId,
        InetSocketAddress("127.0.0.1", availablePort()),
        role
    )

    private fun openNode(
        local: SelektClusterMember,
        bootstrapMembers: List<SelektClusterMember>,
        generation: UUID
    ) = SelektClusterNode.open(
        SelektClusterConfiguration(
            clusterId = "dynamic-membership-test",
            databaseGenerationId = generation,
            nodeId = local.nodeId,
            databasePath = temporaryDirectory.resolve("${local.nodeId}.db"),
            raftDirectory = temporaryDirectory.resolve("${local.nodeId}-raft"),
            bindAddress = local.address,
            members = bootstrapMembers,
            allowInsecureTransport = true,
            requestTimeout = Duration.ofSeconds(10)
        )
    )

    private fun awaitLeader(nodes: List<SelektClusterNode>): SelektClusterNode = await("a ready leader") {
        nodes.singleOrNull { runCatching { it.status().leaderReady }.getOrDefault(false) }
    }

    private fun awaitMembership(
        nodes: List<SelektClusterNode>,
        minimumConfigurationIndex: Long,
        nodeId: String,
        role: SelektClusterMemberRole
    ) {
        await("membership $minimumConfigurationIndex on all nodes") {
            true.takeIf {
                nodes.all { node ->
                    runCatching {
                        val membership = node.members()
                        membership.configurationIndex >= minimumConfigurationIndex && membership.roleOf(nodeId) == role
                    }.getOrDefault(false)
                }
            }
        }
    }

    private fun SelektClusterMembership.roleOf(nodeId: String): SelektClusterMemberRole? =
        members.singleOrNull { it.nodeId == nodeId }?.role

    private fun <T : Any> await(description: String, action: () -> T?): T {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (System.nanoTime() < deadline) {
            action()?.let { return it }
            Thread.sleep(50)
        }
        error("Timed out waiting for $description.")
    }

    private fun availablePort(): Int = ServerSocket(0).use {
        it.reuseAddress = true
        assertTrue(it.localPort > 0)
        it.localPort
    }
}
