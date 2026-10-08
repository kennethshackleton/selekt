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

import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.min

internal const val CLUSTER_FUZZ_TEST_TIMEOUT_MINUTES = 5L

internal class ClusterFuzzCursor(private val input: ByteArray) {
    private var offset = 0

    val hasRemaining: Boolean
        get() = offset < input.size

    fun nextByte(): Int = if (hasRemaining) input[offset++].toInt() and 0xff else 0

    fun nextInt(bound: Int): Int {
        require(bound > 0)
        return nextByte() % bound
    }

    fun nextBytes(maximum: Int): ByteArray {
        val size = min(nextByte() % (maximum + 1), input.size - offset)
        return input.copyOfRange(offset, offset + size).also { offset += size }
    }
}

internal fun deleteFuzzDirectory(directory: Path) {
    if (!Files.exists(directory)) return
    Files.walk(directory).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
    }
}
