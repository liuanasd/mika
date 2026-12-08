package com.wangzan101.mika.core.workspace

import java.io.File

/** File-only view of a workspace shared with a companion; no command execution. */
interface WorkspaceTransferPort {
    /** Whether this device supports the local workspace (not its current install status). */
    fun supportsWorkspaceTransfer(): Boolean

    val tree: SandboxTree
    val files: WorkspaceFileGate

    /** Resolve within a confined workspace or a read-only bundled skills directory. */
    fun hostRoot(workspace: String, normalized: String, forWrite: Boolean): Pair<File, String>?
    fun freeBytes(): Long
    fun workspaceBytes(workspace: String): Long
}
