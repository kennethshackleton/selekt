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

package com.bloomberg.selekt

/**
 * Coordinates a speculative local SQLite transaction with an external replicated log.
 *
 * Selekt captures the transaction as a SQLite Session changeset, rolls the speculative
 * transaction back locally, and calls [replicate]. A successful return from [replicate]
 * means the external state machine has durably committed and applied the changeset.
 *
 * Implementations must serialize [beforeTransaction], [replicate], and [afterTransaction]
 * for the lifetime of a transaction. This is an experimental integration point intended
 * for `selekt-cluster-jdbc`; ordinary Selekt applications should not implement it.
 */
interface SQLTransactionReplicator {
    /**
     * Whether every physical SQLite connection used by this replicator must install Selekt's
     * compiled-statement policy.
     */
    val requiresStatementAuthorizer: Boolean
        get() = false

    /** Called before Selekt starts the speculative local transaction. */
    fun beforeTransaction()

    /**
     * Supplies a targeted interrupt for the physical SQLite connection after it has been acquired for this
     * transaction. Implementations may retain it only until [afterTransaction] returns.
     */
    fun transactionConnectionAcquired(interrupt: () -> Unit) = Unit

    /**
     * Supplies controls for the physical SQLite connection after its native transaction has begun.
     * [forceRollback] may be called from another thread: Selekt opens replicated connections in SQLite's serialized
     * mode and rolls back the native transaction before it returns. Implementations may retain either callback only
     * until [afterTransaction] returns.
     *
     * The default implementation preserves compatibility with implementations of the original one-argument hook.
     */
    fun transactionConnectionAcquired(interrupt: () -> Unit, forceRollback: () -> Unit) {
        transactionConnectionAcquired(interrupt)
    }

    /** Commits [changeset] through the external replicated state machine. */
    fun replicate(changeset: ByteArray)

    /** Called exactly once after a successful [beforeTransaction], including after failures. */
    fun afterTransaction()

    /** Validates statement framing before SQLite compiles it. */
    fun beforePrepare(sql: String) = Unit

    /**
     * Validates an SQL statement before execution. Implementations may reject unsupported
     * statement classes or enforce leader-only access.
     */
    fun beforeStatement(sql: String, readOnly: Boolean) = Unit
}
