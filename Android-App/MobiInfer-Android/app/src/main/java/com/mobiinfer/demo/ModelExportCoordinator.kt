package com.mobiinfer.demo

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext

/**
 * Copies the app-private models directory to a user-authorized SAF folder.
 * The source is never modified; incomplete downloads are deliberately skipped.
 */
object ModelExportCoordinator {
    private const val TAG = "ModelExport"

    data class Progress(val currentFile: String, val copiedBytes: Long, val totalBytes: Long)

    suspend fun export(
        context: Context,
        treeUri: Uri,
        onProgress: (Progress) -> Unit,
    ): Int = withContext(Dispatchers.IO) {
        val sourceRoot = File(ModelStorage.modelDir(context))
        if (!sourceRoot.isDirectory) throw IOException("模型目录不存在")
        val rootCanonical = sourceRoot.canonicalFile
        val files = sourceRoot.walkTopDown()
            .filter { file ->
                val canonical = file.canonicalFile
                canonical.path == rootCanonical.path || canonical.path.startsWith(rootCanonical.path + File.separator)
            }
            .filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".tmp") }
            .toList()
        if (files.isEmpty()) throw IOException("模型目录中没有可导出的完整文件")

        val total = files.sumOf { it.length() }
        var copied = 0L
        val resolver = context.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val treeRoot = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        val exportRootName = "MobiInfer-models-${System.currentTimeMillis()}"
        val exportRoot = DocumentsContract.createDocument(
            resolver, treeRoot, DocumentsContract.Document.MIME_TYPE_DIR, exportRootName
        ) ?: throw IOException("无法在所选位置创建导出文件夹")

        val directoryUris = HashMap<String, Uri>()
        directoryUris[""] = exportRoot
        var exportedFiles = 0
        try {
            for (file in files) {
                coroutineContext.ensureActive()
                val relative = file.relativeTo(sourceRoot).invariantSeparatorsPath
                val segments = relative.split('/')
                var parentUri = exportRoot
                var relativeDir = ""
                for (segment in segments.dropLast(1)) {
                    val nextDir = if (relativeDir.isEmpty()) segment else "$relativeDir/$segment"
                    parentUri = directoryUris[nextDir] ?: run {
                        val created = DocumentsContract.createDocument(
                            resolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, segment
                        ) ?: throw IOException("无法创建目录：$segment")
                        directoryUris[nextDir] = created
                        created
                    }
                    relativeDir = nextDir
                }

                val target = DocumentsContract.createDocument(
                    resolver, parentUri, "application/octet-stream", segments.last()
                ) ?: throw IOException("无法创建文件：${segments.last()}")

                try {
                    file.inputStream().buffered(1024 * 1024).use { input ->
                        (resolver.openOutputStream(target, "w")
                            ?: throw IOException("无法写入文件：${segments.last()}"))
                            .buffered(1024 * 1024).use { output ->
                                val buffer = ByteArray(1024 * 1024)
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                    copied += count
                                    onProgress(Progress(relative, copied, total))
                                }
                                output.flush()
                            }
                    }
                    exportedFiles++
                } catch (error: Throwable) {
                    runCatching { DocumentsContract.deleteDocument(resolver, target) }
                    throw error
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "Model export stopped; source files were left untouched", error)
            throw error
        }
        exportedFiles
    }
}
