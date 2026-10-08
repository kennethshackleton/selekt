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

package com.bloomberg.selekt.cluster.internal

import com.bloomberg.selekt.cluster.internal.protocol.ReplicatedOperation
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Test and protocol-spike store. It is deliberately not exposed as a production backend. */
internal class InMemoryStateStore : ReplicatedStateStore {
    private val results = ConcurrentHashMap<String, ByteArray>()

    @Volatile
    override var lastApplied = AppliedPosition(0, 0)
        private set

    override val schemaVersion: Long = 0

    @Volatile
    override var lastLeaderTimestampEpochMillis: Long = 0
        private set

    override fun recordRejection(
        operation: ReplicatedOperation,
        position: AppliedPosition,
        error: String
    ): AppliedOperationResult {
        require(position.index > lastApplied.index) { "Raft apply index must advance." }
        lastApplied = position
        return AppliedOperationResult(deterministicError = error)
    }

    override fun apply(operation: ReplicatedOperation, position: AppliedPosition): AppliedOperationResult {
        require(position.index > lastApplied.index) { "Raft apply index must advance." }
        if (operation.hasWorkClaim()) {
            if (operation.leaderTimestampEpochMillis < lastLeaderTimestampEpochMillis) {
                return recordRejection(operation, position, LEADER_TIMESTAMP_BACKWARDS)
            }
            lastLeaderTimestampEpochMillis = operation.leaderTimestampEpochMillis
        }
        val key = operation.requestId.toByteArray().joinToString("") {
            "%02x".format(it.toInt() and 0xff)
        }
        val result = results.computeIfAbsent(key) {
            if (operation.hasTransactionChangeset()) {
                operation.transactionChangeset.deterministicResult.toByteArray()
            } else {
                ByteArray(0)
            }
        }
        lastApplied = position
        return AppliedOperationResult(result.copyOf())
    }

    override fun query(request: ByteArray): ByteArray = results[request.toString(Charsets.UTF_8)]?.copyOf() ?: ByteArray(0)

    override fun writeSnapshot(destination: Path, position: AppliedPosition) {
        require(position == lastApplied) { "Snapshot position must be the durable applied position." }
        DataOutputStream(Files.newOutputStream(destination)).use { output ->
            output.writeLong(position.term)
            output.writeLong(position.index)
            output.writeLong(lastLeaderTimestampEpochMillis)
            output.writeInt(results.size)
            results.toSortedMap().forEach { (key, value) ->
                output.writeUTF(key)
                output.writeInt(value.size)
                output.write(value)
            }
        }
    }

    override fun restoreSnapshot(source: Path): AppliedPosition =
        DataInputStream(Files.newInputStream(source)).use { input ->
            val restored = AppliedPosition(input.readLong(), input.readLong())
            lastLeaderTimestampEpochMillis = input.readLong()
            results.clear()
            repeat(input.readInt()) {
                val key = input.readUTF()
                val value = ByteArray(input.readInt())
                input.readFully(value)
                results[key] = value
            }
            lastApplied = restored
            restored
        }

    override fun close() = Unit
}
