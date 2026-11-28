package com.lsddh.imagecompressor

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract

/**
 * SAF 文档树操作封装。
 *
 * 相比 DocumentFile，直接用 DocumentsContract 查询子文档，速度更快、开销更小。
 */
object DocumentTree {

    data class Node(
        val uri: Uri,
        val docId: String,
        val name: String,
        val isDir: Boolean,
        val size: Long
    )

    private val PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE
    )

    /** 取目录树根的 documentId */
    fun rootDocId(treeUri: Uri): String = DocumentsContract.getTreeDocumentId(treeUri)

    /** 由 documentId 构造可读写的 document uri（挂在树权限下） */
    fun docUriOf(treeUri: Uri, docId: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

    /** 列出某个目录的全部直接子项 */
    fun children(resolver: ContentResolver, treeUri: Uri, docId: String): List<Node> {
        val result = ArrayList<Node>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        try {
            resolver.query(childrenUri, PROJECTION, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    val size = if (c.isNull(3)) 0L else c.getLong(3)
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    result.add(
                        Node(
                            uri = docUriOf(treeUri, id),
                            docId = id,
                            name = name,
                            isDir = isDir,
                            size = size
                        )
                    )
                }
            }
        } catch (e: Exception) {
            // 个别 Provider 可能不支持查询，返回已拿到的部分
        }
        return result
    }

    /** 查询单个文档的名字 */
    fun nameOf(resolver: ContentResolver, uri: Uri): String {
        try {
            resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) return c.getString(0) ?: "" }
        } catch (_: Exception) {
        }
        return "root"
    }

    /** 在指定目录下创建子目录，返回其 documentId；若同名目录已存在则直接复用 */
    fun createDir(resolver: ContentResolver, treeUri: Uri, parentDocId: String, name: String): String? {
        // 先查重，避免重复创建 "xxx (1)"
        children(resolver, treeUri, parentDocId).firstOrNull { it.isDir && it.name == name }?.let {
            return it.docId
        }
        return try {
            val parentUri = docUriOf(treeUri, parentDocId)
            val created = DocumentsContract.createDocument(
                resolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, name
            ) ?: return null
            DocumentsContract.getDocumentId(created)
        } catch (e: Exception) {
            null
        }
    }

    /** 在指定目录下创建文件，返回文件 uri；若同名文件已存在则直接复用 */
    fun createFile(
        resolver: ContentResolver,
        treeUri: Uri,
        parentDocId: String,
        name: String,
        mime: String
    ): Uri? {
        children(resolver, treeUri, parentDocId).firstOrNull { !it.isDir && it.name == name }?.let {
            return it.uri
        }
        return try {
            val parentUri = docUriOf(treeUri, parentDocId)
            DocumentsContract.createDocument(resolver, parentUri, mime, name)
        } catch (e: Exception) {
            null
        }
    }

    /** 输出文件已存在且非空则视为已完成（断点续传） */
    fun existsNonEmpty(resolver: ContentResolver, treeUri: Uri, parentDocId: String, name: String): Boolean =
        children(resolver, treeUri, parentDocId).any { !it.isDir && it.name == name && it.size > 0 }
}
