package dev.kestrel.linux.saf

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

/**
 * Android Storage Access Framework (SAF) DocumentsProvider exposing Kestrel's persistent
 * `/home` volume and Linux instance files directly inside the Android Files app.
 */
class KestrelDocumentsProvider : DocumentsProvider() {
    companion object {
        const val ROOT_ID_HOME = "kestrel-home"

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_FLAGS,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_AVAILABLE_BYTES,
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE,
        )
    }

    private fun baseHomeDir(): File {
        val ctx = requireNotNull(context)
        return File(ctx.filesDir, "instances/default/home").apply { mkdirs() }
    }

    private fun resolveFile(documentId: String): File {
        val base = baseHomeDir().canonicalFile
        val rel = documentId.removePrefix(ROOT_ID_HOME).trimStart('/')
        val target = if (rel.isEmpty()) base else File(base, rel).canonicalFile
        if (!target.path.startsWith(base.path)) {
            throw FileNotFoundException("Path escapes Kestrel /home sandbox: $documentId")
        }
        return target
    }

    private fun toDocId(file: File): String {
        val base = baseHomeDir().canonicalFile
        val rel = file.canonicalFile.path.removePrefix(base.path).trimStart('/')
        return if (rel.isEmpty()) ROOT_ID_HOME else "$ROOT_ID_HOME/$rel"
    }

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        val home = baseHomeDir()
        result.newRow().apply {
            add(Root.COLUMN_ROOT_ID, ROOT_ID_HOME)
            add(
                Root.COLUMN_FLAGS,
                Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_LOCAL_ONLY,
            )
            add(Root.COLUMN_TITLE, "Kestrel Linux (/home)")
            add(Root.COLUMN_SUMMARY, "Debian 13 Persistent Volume")
            add(Root.COLUMN_DOCUMENT_ID, ROOT_ID_HOME)
            add(Root.COLUMN_AVAILABLE_BYTES, home.usableSpace)
        }
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        includeFile(result, resolveFile(documentId))
        return result
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val parent = resolveFile(parentDocumentId)
        parent.listFiles()?.sortedBy { it.name }?.forEach { includeFile(result, it) }
        return result
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        val file = resolveFile(documentId)
        val accessMode = ParcelFileDescriptor.parseMode(mode)
        return ParcelFileDescriptor.open(file, accessMode)
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val parent = resolveFile(parentDocumentId)
        val child = File(parent, displayName)
        if (mimeType == Document.MIME_TYPE_DIR) {
            child.mkdirs()
        } else {
            child.createNewFile()
        }
        return toDocId(child)
    }

    override fun deleteDocument(documentId: String) {
        val target = resolveFile(documentId)
        target.deleteRecursively()
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        return documentId.startsWith(parentDocumentId)
    }

    private fun includeFile(cursor: MatrixCursor, file: File) {
        val isDir = file.isDirectory
        val mime = if (isDir) {
            Document.MIME_TYPE_DIR
        } else {
            val ext = file.extension.lowercase()
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
        var flags = Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        flags = if (isDir) {
            flags or Document.FLAG_DIR_SUPPORTS_CREATE
        } else {
            flags or Document.FLAG_SUPPORTS_WRITE
        }
        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, toDocId(file))
            add(Document.COLUMN_DISPLAY_NAME, if (file == baseHomeDir()) "home" else file.name)
            add(Document.COLUMN_SIZE, file.length())
            add(Document.COLUMN_MIME_TYPE, mime)
            add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            add(Document.COLUMN_FLAGS, flags)
        }
    }
}
