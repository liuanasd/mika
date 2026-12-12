package com.wangzan101.mika.core.tool

/** B03.3a: closed argument grammar for the Settings candidate profile, not a permission grant. */
internal object NativeToolArguments {
    enum class Kind(val wireName: String) {
        OBSERVE("phone_observe"), LIST_ELEMENTS("phone_list_elements"),
        LAUNCH_APP("phone_launch_app"), TAP("phone_tap"), SCROLL("phone_scroll"), BACK("phone_back")
    }

    private val whitespace = " \t\r\n"
    private val field = Regex("""[ \t\r\n]*"([A-Za-z][A-Za-z0-9]*)"[ \t\r\n]*:[ \t\r\n]*("[A-Za-z0-9_.@-]{1,80}"|3)[ \t\r\n]*""")
    private val ref = Regex("@e[1-9][0-9]{0,3}")
    private val snapshot = Regex("p[1-9][0-9]{0,6}")

    /** Canonical must come from the compiled native group, never a registry populated by plugins. */
    fun bound(kind: Kind, canonical: Any?, actual: Any?, raw: String): Boolean =
        canonical != null && actual === canonical && valid(kind, raw)

    /** Deliberately rejects escaped strings, duplicate keys, null, nested values and legacy coercions. */
    private fun fields(raw: String): Map<String, String>? {
        if (raw.length !in 2..512) return null
        val json = raw.trim { it in whitespace }
        if (!json.startsWith('{') || !json.endsWith('}')) return null
        val body = json.substring(1, json.length - 1)
        val args = linkedMapOf<String, String>()
        if (body.any { it !in whitespace }) {
            for (part in body.split(',')) {
                val match = field.matchEntire(part) ?: return null
                val (key, value) = match.destructured
                if (args.put(key, value) != null) return null
            }
        }
        return args
    }

    // v1-only. Do not add arbitrary links to the reviewed native candidate vocabulary.
    fun pinnedSettingsLink(raw: String): Boolean {
        val args = fields(raw) ?: return false
        return args.keys == setOf("package", "action") && args["package"] == "\"com.android.settings\"" &&
            args.getValue("action").removeSurrounding("\"") in com.wangzan101.mika.core.cloud.GeneralExploreBoundary.readActions
    }

    fun valid(kind: Kind, raw: String): Boolean {
        val args = fields(raw) ?: return false
        fun string(key: String): String? = args[key]?.takeIf { it.startsWith('"') }?.let { it.substring(1, it.length - 1) }
        return when (kind) {
            Kind.OBSERVE, Kind.LIST_ELEMENTS, Kind.BACK -> args.isEmpty()
            Kind.LAUNCH_APP -> args.keys == setOf("package") && string("package") == "com.android.settings"
            Kind.TAP -> args.keys == setOf("ref", "snapshotId") &&
                string("ref")?.let(ref::matches) == true && string("snapshotId")?.let(snapshot::matches) == true
            Kind.SCROLL -> args.keys.all { it == "direction" || it == "amount" } &&
                string("direction") in setOf("up", "down") && ("amount" !in args || args["amount"] == "3")
        }
    }
}
