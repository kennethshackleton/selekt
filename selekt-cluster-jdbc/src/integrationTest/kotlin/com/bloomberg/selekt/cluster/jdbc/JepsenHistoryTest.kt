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

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Counterexamples protect the checker itself from quietly blessing lost writes or mishandling timeouts. */
internal class JepsenHistoryTest {
    @Test
    fun overlappingReadMayPrecedeAWriteThatReturnsFirst() {
        assertTrue(check(write(1, 1, 3), read(0, 2, 4)))
    }

    @Test
    fun completedWriteMustBeVisibleToLaterRead() {
        assertFalse(check(write(1, 1, 2), read(0, 3, 4)))
        assertTrue(check(write(1, 1, 2), read(1, 3, 4)))
    }

    @Test
    fun readCannotInventAValue() {
        assertFalse(check(write(1, 1, 4), read(2, 2, 3)))
    }

    @Test
    fun timedOutWriteMayTakeEffectAfterItsTimeout() {
        assertTrue(check(write(1, 1, 2, JepsenOutcome.INFO), write(2, 3, 4), read(1, 5, 6)))
    }

    @Test
    fun timedOutWriteMayNeverTakeEffect() {
        assertTrue(check(write(1, 1, 2, JepsenOutcome.INFO), read(0, 3, 4)))
    }

    @Test
    fun timedOutWriteCannotTakeEffectBeforeInvocation() {
        assertFalse(check(read(1, 1, 2), write(1, 3, 4, JepsenOutcome.INFO)))
    }

    @Test
    fun definiteRejectionCannotChangeTheRegister() {
        assertFalse(check(write(1, 1, 2, JepsenOutcome.FAIL), read(1, 3, 4)))
    }

    @Test
    fun concurrentCompareAndSetCannotHaveTwoWinners() {
        val first = operation(JepsenCommand(JepsenFunction.CAS, value = 1), 1, 4, listOf(1))
        val second = operation(JepsenCommand(JepsenFunction.CAS, value = 2), 2, 3, listOf(1))
        assertFalse(check(first, second))
        assertTrue(check(first, second.copy(result = listOf(0))))
    }

    @Test
    fun bankReadCannotObserveHalfATransfer() {
        val transfer = operation(JepsenCommand(JepsenFunction.TRANSFER, value = 10, id = 1), 1, 4, listOf(1))
        val balances = operation(JepsenCommand(JepsenFunction.BALANCES), 2, 3, listOf(90, 100))
        assertFalse(check(transfer, balances))
        assertTrue(check(transfer, balances.copy(result = listOf(90, 110))))
    }

    @Test
    fun balancedButUnexplainedChangesAreRejected() {
        assertFalse(check(operation(JepsenCommand(JepsenFunction.BALANCES), 1, 2, listOf(80, 120))))
    }

    @Test
    fun acknowledgedAppendCannotDisappearAndPhantomAppendCannotAppear() {
        val append = operation(JepsenCommand(JepsenFunction.APPEND, id = 7), 1, 2, listOf(1))
        val contents = operation(JepsenCommand(JepsenFunction.CONTENTS), 3, 4, listOf(7))
        assertTrue(check(append, contents))
        assertFalse(check(append, contents.copy(result = emptyList())))
        assertFalse(check(append, contents.copy(result = listOf(7, 9))))
        assertFalse(check(append, contents.copy(result = listOf(7, 7))))
    }

    @Test
    fun rolledBackWritesCannotLeak() {
        assertFalse(check(operation(JepsenCommand(JepsenFunction.ROLLBACK, id = 7), 1, 2), read(-7, 3, 4)))
    }

    @Test
    fun searchBudgetExhaustionIsNotAValidHistory() {
        assertFailsWith<IllegalStateException> {
            JepsenLinearizability.check(listOf(read(0, 1, 2)), maximumStates = 0)
        }
        assertFailsWith<IllegalStateException> {
            JepsenLinearizability.check(listOf(read(0, 1, 2)), timeout = Duration.ZERO)
        }
    }

    private fun write(value: Int, start: Long, end: Long, outcome: JepsenOutcome = JepsenOutcome.OK) =
        operation(JepsenCommand(JepsenFunction.WRITE, value), start, end).copy(outcome = outcome)

    private fun read(value: Int, start: Long, end: Long) =
        operation(JepsenCommand(JepsenFunction.READ), start, end, listOf(value))

    private fun operation(command: JepsenCommand, start: Long, end: Long, result: List<Int> = emptyList()) =
        JepsenOperation(0, command, start, end, JepsenOutcome.OK, result)

    private fun check(vararg operations: JepsenOperation) = JepsenLinearizability.check(operations.toList())
}
