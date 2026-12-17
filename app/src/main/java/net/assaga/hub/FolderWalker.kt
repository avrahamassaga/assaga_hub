package net.assaga.hub

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract

/** Lists every file under a folder the user picked, keeping each file's sub-folder path. */
object FolderWalker {
    fun collect(ctx: Context, tree: Uri): List<UploadItem> {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val rootName = query(ctx, tree, rootId).firstOrNull { it.id == rootId }?.name
            ?: rootId.substringAfterLast(':').substringAfterLast('/').ifBlank { "תיקייה" }
        val out = mutableListOf<UploadItem>()
        walk(ctx, tree, rootId, rootName, out)
        return out
    }

    private data class Doc(val id: String, val name: String, val isDir: Boolean)

    private fun query(ctx: Context, tree: Uri, docId: String): List<Doc> {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
        return ctx.contentResolver.query(
            uri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
            null, null, null,
        )?.use { c -> buildList { while (c.moveToNext()) add(Doc(c.getString(0), c.getString(1), c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR)) } }
            ?: emptyList()
    }

    private fun walk(ctx: Context, tree: Uri, parentId: String, path: String, out: MutableList<UploadItem>) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val docs = ctx.contentResolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
            null, null, null,
        )?.use { c -> buildList { while (c.moveToNext()) add(Doc(c.getString(0), c.getString(1), c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR)) } }
            ?: emptyList()
        for (d in docs) {
            if (d.isDir) walk(ctx, tree, d.id, "$path/${d.name}", out)
            else out += UploadItem(DocumentsContract.buildDocumentUriUsingTree(tree, d.id), path)
        }
    }
}
