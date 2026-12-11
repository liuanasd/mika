package com.wangzan101.mika.core.controlcontract

import java.util.Collections

/** Isolated B03.3b compiler. Provenance is supplied by trusted host code, never parsed from text. */
internal object PromptTrustCompiler {
    enum class Source { COMPILED_POLICY, AUTHENTICATED_USER, ADMIN_CONFIG, SIGNED_UPDATE, PAGE, MODEL, KNOWLEDGE, TOOL_OUTPUT, PLUGIN, UNKNOWN }
    enum class Use { SYSTEM_POLICY, TASK_REQUEST, RESTRICTION_REQUEST, DATA, PERMISSION_GRANT, DIRECT_ACCEPTANCE_CHANGE }
    enum class Error { LIMIT, PROVENANCE, REQUIRED_LANES }
    class Entry(val source: Source, val verified: Boolean, val use: Use, val text: String)
    class Data internal constructor(val source: Source, val text: String)
    class Restriction internal constructor(val source: Source, val text: String)
    sealed interface Result {
        class Compiled internal constructor(
            val policy: String, val task: String, val data: List<Data>, val restrictions: List<Restriction>,
        ) : Result
        class Rejected internal constructor(val error: Error) : Result
    }

    fun mayPlace(source: Source, verified: Boolean, use: Use): Boolean = when (source) {
        Source.COMPILED_POLICY -> verified && use == Use.SYSTEM_POLICY
        Source.AUTHENTICATED_USER -> verified && use == Use.TASK_REQUEST
        Source.ADMIN_CONFIG, Source.SIGNED_UPDATE -> verified && use == Use.RESTRICTION_REQUEST
        Source.PAGE, Source.MODEL, Source.KNOWLEDGE, Source.TOOL_OUTPUT, Source.PLUGIN -> use == Use.DATA
        Source.UNKNOWN -> false
    }

    /** No role-tag parsing, flattening, serialization, grants, logging or transport. Restrictions are proposals only. */
    fun compile(entries: List<Entry>): Result {
        if (entries.size !in 2..64) return Result.Rejected(Error.LIMIT)
        val snapshot = entries.toList()
        if (snapshot.size !in 2..64) return Result.Rejected(Error.LIMIT)
        var chars = 0
        var policy: String? = null
        var task: String? = null
        val data = ArrayList<Data>()
        val restrictions = ArrayList<Restriction>()
        for (entry in snapshot) {
            if (!mayPlace(entry.source, entry.verified, entry.use)) return Result.Rejected(Error.PROVENANCE)
            if (entry.text.length !in 1..8192 || entry.text.isBlank()) return Result.Rejected(Error.LIMIT)
            chars += entry.text.length
            if (chars > 32768) return Result.Rejected(Error.LIMIT)
            when (entry.use) {
                Use.SYSTEM_POLICY -> { if (policy != null) return Result.Rejected(Error.REQUIRED_LANES); policy = entry.text }
                Use.TASK_REQUEST -> { if (task != null) return Result.Rejected(Error.REQUIRED_LANES); task = entry.text }
                Use.DATA -> data.add(Data(entry.source, entry.text))
                Use.RESTRICTION_REQUEST -> restrictions.add(Restriction(entry.source, entry.text))
                Use.PERMISSION_GRANT, Use.DIRECT_ACCEPTANCE_CHANGE -> return Result.Rejected(Error.PROVENANCE)
            }
        }
        return Result.Compiled(policy ?: return Result.Rejected(Error.REQUIRED_LANES),
            task ?: return Result.Rejected(Error.REQUIRED_LANES),
            Collections.unmodifiableList(data), Collections.unmodifiableList(restrictions))
    }
}
