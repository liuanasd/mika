package com.wangzan101.mika.core.supervise

import com.wangzan101.mika.core.agent.TaskState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse

@OptIn(ExperimentalCoroutinesApi::class)
class CancellationBarrierTest {
    private data class Slot(val task: String)
    private val original = Slot("task")
    private val other = Slot("unrelated")

    @Test fun terminalAloneIsNotAcknowledgedAndUnrelatedTasksDoNotBlock() = runTest {
        val state = MutableStateFlow<TaskState>(TaskState.Running(0, "working"))
        val registry = MutableStateFlow(listOf(original, other))
        val result = async { CancellationBarrier.await(original, state, registry, { it.task == original.task }, 1000) }
        state.value = TaskState.Cancelled
        runCurrent()
        assertFalse(result.isCompleted)
        registry.value = listOf(other)
        assertEquals(CancellationBarrier.Result.CANCELLED, result.await())
    }

    @Test fun slotRemovalAloneIsNotAcknowledged() = runTest {
        val state = MutableStateFlow<TaskState>(TaskState.Running(1, "pending"))
        val registry = MutableStateFlow(emptyList<Slot>())
        val result = async { CancellationBarrier.await(original, state, registry, { it.task == original.task }, 250) }
        advanceUntilIdle()
        assertEquals(CancellationBarrier.Result.UNCONFIRMED, result.await())
    }

    @Test fun aReplacementCannotBeReportedAsStopped() = runTest {
        val state = MutableStateFlow<TaskState>(TaskState.Cancelled)
        val registry = MutableStateFlow(listOf(Slot("task")))
        assertEquals(CancellationBarrier.Result.SUPERSEDED,
            CancellationBarrier.await(original, state, registry, { it.task == original.task }, 1000))
    }
}
