package com.wangzan101.mika.plugin

import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest

/**
 * Compatibility pin for the reviewed LF release in plugins/mika.translate.
 * A manifest version alone must not re-enable old network scripts, setup
 * pages or skill text. This grants no privilege and is not plugin isolation.
 */
private val offlineFiles = mapOf(
    "docs/translate-languages.md" to "45f40372a2e61ff636060d3cd622485a22e668ece65bf212c4a9a05d982761bf",
    "docs/translate-setup.md" to "ac5d540fbc2527423c50ef096c48d4689d8d59da3bb05d9bf4e81ad526dbf105",
    "manifest.json" to "74ce507b06c34c4b4882ce2444b0d5868b726f6bb5a45ba80a03e360db0e087c",
    "scripts/translate.sh" to "836058653fb039ce656e481c4c78fd8dc011d353b5787da9ed919dd97331eb94",
    "scripts/translate_languages.sh" to "8c46d984aed9c145d580628bd2acfa8e3e9d733cb95d555114ce4562102fd04e",
    "scripts/translate_setup.sh" to "ed7a6f7fd6802cbc9f2de0d5feb8947b2ba5045b5dacf9225510cb585c9de4fa",
    "skills/page-translate/SKILL.md" to "1b0d75246ce9e25e99b42262571f44a3f6f76314a74d4f842b846021019c31fb",
)

internal fun offlineTranslationBundle(dir: File): Boolean = runCatching {
    val root = dir.canonicalFile
    check(root == dir.absoluteFile)
    offlineFiles.all { (name, sha) ->
        val file = File(root, name)
        val size = file.length()
        if (!file.isFile || file.canonicalFile != file || size !in 1L..65_536L) return@all false
        val bytes = ByteArray(size.toInt())
        DataInputStream(file.inputStream()).use {
            it.readFully(bytes)
            check(it.read() == -1)
        }
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } == sha
    }
}.getOrDefault(false)

internal fun offlineTranslationScript(script: File): Boolean {
    val scripts = script.parentFile ?: return false
    val root = scripts.parentFile ?: return false
    return root.name == TRANSLATE_PLUGIN && scripts.name == "scripts" &&
        "scripts/${script.name}" in offlineFiles && offlineTranslationBundle(root)
}
