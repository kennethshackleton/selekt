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

/**
 * The committed Raft membership at [configurationIndex].
 *
 * [unrecognizedMemberIds] lists Raft peers whose ID or address is not a valid [SelektClusterMember], for example
 * peers added outside this API. Membership changes preserve them unchanged; remove one with its ID.
 */
data class SelektClusterMembership(
    val configurationIndex: Long,
    val members: List<SelektClusterMember>,
    val unrecognizedMemberIds: List<String> = emptyList()
)

/** A membership or leadership-administration request could not be completed safely. */
class ClusterMembershipException(message: String, cause: Throwable? = null) : Exception(message, cause)
