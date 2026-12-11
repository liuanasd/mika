package com.wangzan101.mika.core.controlcontract

/** B03.3b staging gate: deliberately has no permit or actuator API. */
internal object ClosedExecutionGate {
    enum class Candidate { REJECTED, MATCH_ONLY }
    enum class Block { MISSING_FACTS, POLICY_REJECTED, NOT_WIRED }
    fun check(candidate: Candidate?): Block = when (candidate) {
        null -> Block.MISSING_FACTS
        Candidate.REJECTED -> Block.POLICY_REJECTED
        Candidate.MATCH_ONLY -> Block.NOT_WIRED
    }
}
