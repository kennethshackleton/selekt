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

internal const val CLUSTER_JDBC_FUZZ_TEST_TIMEOUT_MINUTES = 5L

internal class ClusterJdbcFuzzCursor(private val input: ByteArray) {
    private var offset = 0

    val hasRemaining: Boolean
        get() = offset < input.size

    fun nextByte(): Int = if (hasRemaining) input[offset++].toInt() and 0xff else 0
}
