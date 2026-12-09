package com.wangzan101.mika.core.learn.memory

import com.wangzan101.mika.core.agent.LearnGate
import com.wangzan101.mika.core.agent.RunOutcome
import com.wangzan101.mika.core.agent.TaskState

/** The model's declared completion alone must not seed the task's app map. */
object VerifiedTaskEvidence {
    fun mayLearn(end: TaskState, outcome: RunOutcome?): Boolean =
        outcome != null && end is TaskState.Succeeded && end.reviewed && end.verified && LearnGate.done(end, outcome)
}
