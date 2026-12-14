package com.wangzan101.mika.cloud

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc

/** A transient tree result from the system picker. Do not persist or reconstruct this grant.
 * Arbitrary SAF (including cloud providers) doesn't promise stable direct-child identifiers
 * or create-new semantics. Only admit the platform's own primary storage implementation. */
internal class SafFolderTree(
    private val app: Context,
    private val tree: Uri,
    private val granted: Int,
    val ownerSession: Any,
) : SelectedTree {
    private val resolver get() = app.contentResolver
    private val modes = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    override val identity: String get() = Docs.getTreeDocumentId(tree)
    private fun document(id: String) = Docs.buildDocumentUriUsingTree(tree, id)

    @Suppress("DEPRECATION")
    override fun checkGrant() {
        check(granted and modes == modes && tree.scheme == "content" &&
            tree.authority == "com.android.externalstorage.documents" && Docs.isTreeUri(tree))
        val pm = app.packageManager
        val provider = checkNotNull(pm.resolveContentProvider(checkNotNull(tree.authority), 0))
        check(provider.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0 &&
            pm.checkSignatures("android", provider.packageName) == PackageManager.SIGNATURE_MATCH)
        check(app.checkUriPermission(tree, Process.myPid(), Process.myUid(), modes) == PackageManager.PERMISSION_GRANTED)
        val root = identity
        val parts = root.removePrefix("primary:").split('/')
        check(root.startsWith("primary:") && !parts.first().equals("Android", true) &&
            parts.none { it.isBlank() || it == "." || it == ".." || '\\' in it || '\u0000' in it })
        query(document(root), Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_MIME_TYPE, Doc.COLUMN_FLAGS) { c ->
            check(c.moveToFirst() && c.getString(0) == root && c.getString(1) == Doc.MIME_TYPE_DIR &&
                c.getInt(2) and Doc.FLAG_DIR_SUPPORTS_CREATE != 0 && !c.moveToNext())
        }
    }

    private fun <T> query(uri: Uri, vararg projection: String, read: (android.database.Cursor) -> T): T =
        checkNotNull(resolver.query(uri, projection, null, null, null)).use { c ->
            check(!c.extras.getBoolean(Docs.EXTRA_LOADING) && !c.extras.containsKey(Docs.EXTRA_ERROR))
            read(c)
        }

    override fun listChildren(): List<LocalDirectoryEntry> {
        val parent = identity
        return query(Docs.buildChildDocumentsUriUsingTree(tree, parent),
            Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME, Doc.COLUMN_MIME_TYPE) { c ->
            val entries = mutableListOf<LocalDirectoryEntry>()
            while (c.moveToNext()) {
                val id = checkNotNull(c.getString(0))
                val name = checkNotNull(c.getString(1))
                check(entries.size < 512 && name.isNotBlank() && '/' !in name && id == "$parent/$name")
                entries += LocalDirectoryEntry(id, name, c.getString(2) == Doc.MIME_TYPE_DIR)
            }
            entries
        }
    }

    override fun createNew(name: String): String {
        require(name.matches(Regex("Mika-[0-9a-f]{16}-[1-8]")))
        val parent = identity
        val result = checkNotNull(Docs.createDocument(resolver, document(parent), Doc.MIME_TYPE_DIR, name))
        check(result.authority == tree.authority && result.scheme == tree.scheme)
        return Docs.getDocumentId(result).also { check(it == "$parent/$name") }
    }

    override fun empty(id: String): Boolean {
        check(id.substringBeforeLast('/') == identity)
        return query(Docs.buildChildDocumentsUriUsingTree(tree, id), Doc.COLUMN_DOCUMENT_ID) { !it.moveToFirst() }
    }
}
