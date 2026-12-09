package com.wangzan101.mika.core.safety.guard

import com.wangzan101.mika.core.screen.StateDiff

internal enum class BranchStop { Cycle, NoChange, BranchBudget, GlobalBudget, CheckpointLost }

/** A verified starting page with a bounded attempt history. Null signatures never establish an edge. */
internal class Branch internal constructor(
    val checkpoint: Long,
    internal var remainingSteps: Int,
) {
    internal val seenSignatures = ArrayDeque<Long>().apply { add(checkpoint) }
    internal var rollbackSafe = true
}

/**
 * Shared action budget for one task, including each child action and rollback action.
 * [startAlternative] changes only the branch-local budget; it never refills the global budget.
 */
internal class BranchExplorer(
    private val globalLimit: Int,
    private val maxBranchSteps: Int = 6,
    private val maxBackSteps: Int = 3,
) {
    init {
        require(globalLimit >= 0 && maxBranchSteps > 0 && maxBackSteps in 0..3)
    }

    private val fuse = PhoneUiFuse()
    private var usedSteps = 0
    private var usedBackSteps = 0
    private var inFlight = false
    private var rollingBack = false
    var branch: Branch? = null
        private set
    var stop: BranchStop? = null
        private set
    val remainingSteps: Int get() = globalLimit - usedSteps

    /** Reserve before dispatch; failed or unverified attempts do not refund the action budget. */
    fun reserve(): Boolean {
        if (inFlight || stop != null || rollingBack) return false
        if (remainingSteps == 0) { stop = BranchStop.GlobalBudget; return false }
        if (branch?.remainingSteps == 0) { stop = BranchStop.BranchBudget; return false }
        usedSteps++
        branch?.let { it.remainingSteps-- }
        inFlight = true
        return true
    }

    fun complete(diff: StateDiff?, reversible: Boolean = true): BranchStop? {
        if (!inFlight) return stop
        inFlight = false
        if (diff == null) {
            branch = null
            fuse.action(null)
            return null
        }

        val active = branch?.takeIf { it.seenSignatures.lastOrNull() == diff.beforeSig }
            ?: Branch(diff.beforeSig, maxBranchSteps - 1).also { branch = it }
        active.rollbackSafe = active.rollbackSafe && reversible
        val path = active.seenSignatures
        val changed = diff.stateChanged || diff.beforeSig != diff.afterSig
        val tripped = fuse.action(if (changed) null else diff.beforeSig to diff.afterSig)
        if (changed && path.lastOrNull() != diff.afterSig) {
            val cycle = path.size >= 2 && path[path.lastIndex - 1] == diff.afterSig
            if (cycle) {
                path.removeLast() // the last two transitions cancel; the current page is the earlier one
                stop = BranchStop.Cycle
            } else path.addLast(diff.afterSig)
        }
        if (tripped) stop = BranchStop.NoChange
        return stop
    }

    /** No checkpoint may span a write that was not part of the observed phone path. */
    fun invalidatePath() {
        branch = null
        fuse.reset()
    }

    val currentSignature: Long? get() = branch?.seenSignatures?.lastOrNull()
    val atCheckpoint: Boolean get() = branch?.let { it.seenSignatures.last() == it.checkpoint } == true
    val canReturn: Boolean get() = branch?.let {
        val distance = it.seenSignatures.size - 1
        it.rollbackSafe && distance <= remainingSteps && distance <= maxBackSteps - usedBackSteps
    } == true

    /** Start a fresh alternative from the current UI; the previous action is never replayed. */
    fun startAlternative() {
        check(!inFlight && !rollingBack)
        branch = null
        fuse.reset()
        stop = if (remainingSteps == 0) BranchStop.GlobalBudget else null
    }

    /**
     * Request exactly one Back only on a proved, reversible navigation path. Callers must
     * dispatch through normal safety gates, not retry using this API after unknown results.
     * No dispatch when already at checkpoint. The applied Back must be reported to [finishBack].
     */
    fun reserveBack(currentSig: Long?, reversible: Boolean): Boolean {
        val active = branch ?: return false
        if (inFlight || rollingBack || currentSig == active.checkpoint ||
            stop == BranchStop.CheckpointLost || stop == BranchStop.GlobalBudget) return false
        if (!reversible || currentSig == null || active.seenSignatures.lastOrNull() != currentSig ||
            active.seenSignatures.size < 2 || !active.rollbackSafe || usedBackSteps >= maxBackSteps) {
            stop = BranchStop.CheckpointLost
            return false
        }
        if (remainingSteps == 0) { stop = BranchStop.GlobalBudget; return false }
        usedSteps++
        usedBackSteps++
        rollingBack = true
        return true
    }

    fun finishBack(diff: StateDiff?): Boolean {
        if (!rollingBack) return false
        rollingBack = false
        val active = checkNotNull(branch)
        val path = active.seenSignatures
        if (diff == null || !diff.stateChanged || diff.beforeSig != path.last() ||
            diff.afterSig != path[path.lastIndex - 1]) {
            stop = BranchStop.CheckpointLost
            return false
        }
        path.removeLast()
        if (path.last() == active.checkpoint) {
            startAlternative()
            return true
        }
        if (usedBackSteps >= maxBackSteps) stop = BranchStop.CheckpointLost
        return false
    }
}
