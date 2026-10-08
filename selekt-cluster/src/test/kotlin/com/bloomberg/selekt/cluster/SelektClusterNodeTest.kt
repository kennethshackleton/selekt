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
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.apache.ratis.proto.RaftProtos.RaftPeerRole
import org.apache.ratis.protocol.RaftPeer
import org.apache.ratis.server.RaftConfiguration
import org.apache.ratis.server.RaftServer
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

internal class SelektClusterNodeTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    private val generation = UUID.randomUUID()

    @Test
    fun `a node is single use and releases its store when closed without starting`() {
        val node = SelektClusterNode.open(configuration())
        node.close()

        val failure = assertFailsWith<IllegalStateException> { node.start() }
        assertEquals("Cluster node has already been started or closed.", failure.message)
        // The replica database and Raft storage can be reopened by a new node.
        SelektClusterNode.open(configuration()).close()
    }

    @Test
    fun `Raft storage directory is restricted to its owner`() {
        val raftDirectory = temporaryDirectory.resolve("raft")
        Files.createDirectories(raftDirectory)
        if (raftDirectory.fileSystem.supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(raftDirectory, PosixFilePermissions.fromString("rwxr-xr-x"))
            SelektClusterNode.open(configuration()).close()
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(raftDirectory)))
        }
    }

    @Test
    fun `peers this API cannot represent are reported rather than failing membership`() {
        val peers = listOf("node-1", "node-2", "node-3", "not a node id!").mapIndexed { index, id ->
            RaftPeer.newBuilder().setId(id).setAddress("127.0.0.1:${9001 + index}").build()
        }
        val raftConfiguration = mock<RaftConfiguration> {
            on { getCurrentPeers(RaftPeerRole.FOLLOWER) } doReturn peers
            on { getCurrentPeers(RaftPeerRole.LISTENER) } doReturn emptyList()
            on { logEntryIndex } doReturn 5L
        }
        val division = mock<RaftServer.Division> {
            on { raftConf } doReturn raftConfiguration
        }

        val membership = division.membership()

        assertEquals(5L, membership.configurationIndex)
        assertEquals(listOf("node-1", "node-2", "node-3"), membership.members.map(SelektClusterMember::nodeId))
        assertEquals(listOf("not a node id!"), membership.unrecognizedMemberIds)
    }

    @Test
    fun `public submission methods reject oversized auxiliary payloads before proposing`() {
        SelektClusterNode.open(configuration(maximumTransactionBytes = 4)).use { node ->
            val resultFailure = assertFailsWith<IllegalArgumentException> {
                node.submitChangeset(
                    UUID.randomUUID(),
                    byteArrayOf(1),
                    ClusterDatabaseState(schemaVersion = 0, appliedTerm = 0, appliedIndex = 0),
                    deterministicResult = ByteArray(5)
                )
            }
            assertContains(checkNotNull(resultFailure.message), "Deterministic result")

            val combinedFailure = assertFailsWith<IllegalArgumentException> {
                node.submitChangeset(
                    UUID.randomUUID(),
                    ByteArray(3) { 1 },
                    ClusterDatabaseState(schemaVersion = 0, appliedTerm = 0, appliedIndex = 0),
                    deterministicResult = ByteArray(2)
                )
            }
            assertContains(checkNotNull(combinedFailure.message), "Combined")

            val schemaFailure = assertFailsWith<IllegalArgumentException> {
                node.submitSchemaCommand(UUID.randomUUID(), 0, 1, "£££")
            }
            assertContains(checkNotNull(schemaFailure.message), "Schema command")
        }
    }

    @Test
    fun `attestation attempts are rate limited expired and capacity bounded`() {
        val limiter = AttestationAttemptLimiter(retryIntervalNanos = 10, maximumEntries = 2)

        assertTrue(limiter.tryAcquire("node-a", 0))
        assertTrue(limiter.tryAcquire("node-b", 1))
        assertFalse(limiter.tryAcquire("node-c", 2))
        assertFalse(limiter.tryAcquire("node-a", 9))
        assertTrue(limiter.tryAcquire("node-c", 10))
        assertTrue(limiter.tryAcquire("node-a", 11))
        assertFailsWith<IllegalArgumentException> { AttestationAttemptLimiter(0, 1) }
        assertFailsWith<IllegalArgumentException> { AttestationAttemptLimiter(1, 0) }
    }

    @Test
    fun `generated work claim owners are unique opaque bearer credentials`() {
        val owners = List(100) { SelektClusterNode.newWorkClaimOwner() }

        assertEquals(owners.size, owners.toSet().size)
        owners.forEach { assertTrue(runCatching { UUID.fromString(it) }.isSuccess) }
    }

    private fun configuration(maximumTransactionBytes: Int = 4 * 1024 * 1024): SelektClusterConfiguration {
        val members = List(3) { index ->
            SelektClusterMember("node-${index + 1}", InetSocketAddress("127.0.0.1", 19_001 + index))
        }
        return SelektClusterConfiguration(
            clusterId = "node-unit-test",
            databaseGenerationId = generation,
            nodeId = "node-1",
            databasePath = temporaryDirectory.resolve("node.db"),
            raftDirectory = temporaryDirectory.resolve("raft"),
            bindAddress = members.first().address,
            members = members,
            maximumTransactionBytes = maximumTransactionBytes,
            allowInsecureTransport = true
        )
    }
}
