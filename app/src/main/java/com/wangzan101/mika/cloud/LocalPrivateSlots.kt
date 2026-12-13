package com.wangzan101.mika.cloud

/** v4.4 C04-2: local-only private slot placeholders. The cloud only ever sees
 * {{slot:name}}; plaintext is injected on-device immediately before ACTION_SET_TEXT
 * and never written to logs, timelines or any Relay upload payload. */
internal object LocalPrivateSlots {
    private val TOKEN = Regex("\\{\\{slot:([a-z0-9_]{1,32})\\}\\}")

    fun resolve(template: String, lookup: (String) -> String?): String? {
        var missing = false
        val out = TOKEN.replace(template) { m ->
            val v = lookup(m.groupValues[1])
            if (v == null) { missing = true; "" } else v
        }
        return if (missing) null else out
    }

    fun redactForCloud(text: String, knownSecrets: Collection<String>): String {
        var out = text
        for (s in knownSecrets) {
            if (s.length >= 4) out = out.replace(s, "[REDACTED_SLOT]")
        }
        return out
    }
}