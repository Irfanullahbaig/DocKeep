package com.dockeep.app.data.backup

import android.content.Context
import android.net.Uri
import com.dockeep.app.data.local.AppDatabase
import com.dockeep.app.data.local.CategoryEntity
import com.dockeep.app.data.local.DocumentEntity
import com.dockeep.app.data.repository.DocumentRepository
import com.dockeep.app.data.storage.LocalFileStorage
import com.dockeep.app.data.storage.isInside
import com.dockeep.app.domain.DefaultCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BackupManager(
    private val context: Context,
    private val repository: DocumentRepository,
    private val storage: LocalFileStorage,
    private val database: AppDatabase
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun exportTo(uri: Uri) = withContext(Dispatchers.IO) {
        context.contentResolver.openOutputStream(uri)?.use { raw -> writeBackup(raw) }
            ?: error("Could not write the backup file.")
    }

    /** Writes a backup zip to [file] (used for cloud backups). Returns how many documents it holds. */
    suspend fun exportToFile(file: File): Int = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        file.outputStream().use { raw -> writeBackup(raw) }
    }

    suspend fun restoreFrom(uri: Uri) = withContext(Dispatchers.IO) {
        restore { context.contentResolver.openInputStream(uri) }
    }

    suspend fun restoreFromFile(file: File) = withContext(Dispatchers.IO) {
        restore { file.inputStream() }
    }

    private suspend fun writeBackup(raw: OutputStream): Int {
        val payload = BackupPayload(
            version = 1,
            exportedAt = System.currentTimeMillis(),
            categories = database.categoryDao().getAll().map { it.toBackup() },
            documents = database.documentDao().getAll().map { it.toBackup() }
        )
        ZipOutputStream(BufferedOutputStream(raw)).use { zip ->
            zip.putNextEntry(ZipEntry("dockeep-backup.json"))
            zip.write(json.encodeToString(BackupPayload.serializer(), payload).toByteArray())
            zip.closeEntry()
            payload.documents.forEach { document ->
                val file = storage.fileFor(document.relativePath)
                if (!file.exists()) return@forEach
                zip.putNextEntry(ZipEntry("files/${document.relativePath}"))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return payload.documents.size
    }

    private suspend fun restore(open: () -> InputStream?) {
        // Unpack to a staging folder first (streamed, so large backups don't run out of memory)
        // and only replace the current library once the backup has been read successfully.
        val staging = File(context.cacheDir, "restore").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            var payload: BackupPayload? = null
            open()?.use { raw ->
                ZipInputStream(BufferedInputStream(raw)).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            when {
                                entry.name.endsWith("dockeep-backup.json") -> {
                                    payload = json.decodeFromString(
                                        BackupPayload.serializer(),
                                        zip.readBytes().decodeToString()
                                    )
                                }
                                entry.name.startsWith("files/") -> {
                                    val dest = File(staging, entry.name.removePrefix("files/"))
                                    if (isInside(staging, dest)) {
                                        dest.parentFile?.mkdirs()
                                        dest.outputStream().use { zip.copyTo(it) }
                                    }
                                }
                            }
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            } ?: error("Could not read the backup file.")

            val backup = payload ?: error("This file is not a valid DocKeep backup.")
            val categories = (backup.categories.map { it.toEntity() } + AppDatabase.defaultCategories())
                .distinctBy { it.id }
            val categoryIds = categories.map { it.id }.toSet()
            val documents = backup.documents
                .filter { storage.isSafeRelativePath(it.relativePath) }
                .map { document ->
                    val entity = document.toEntity()
                    if (entity.categoryId in categoryIds) entity else entity.copy(categoryId = DefaultCategory.default.id)
                }

            // Assemble the new library next to the staging area, then swap it in. The current
            // library is kept as a rollback copy until the database has been updated too, so a
            // failure at any point leaves the user's existing documents untouched.
            val newRoot = File(context.cacheDir, "restore-root").apply {
                deleteRecursively()
                mkdirs()
            }
            documents.forEach { document ->
                val source = File(staging, document.relativePath)
                if (!isInside(staging, source) || !source.exists()) return@forEach
                val dest = File(newRoot, document.relativePath)
                dest.parentFile?.mkdirs()
                if (!source.renameTo(dest)) source.copyTo(dest, overwrite = true)
            }
            storage.replaceDocumentTree(newRoot)
            try {
                repository.restore(categories = categories, documents = documents)
                storage.discardDocumentRollback()
            } catch (error: Exception) {
                storage.rollbackDocuments()
                throw error
            }
            storage.ensureCategoryFolders()
        } finally {
            staging.deleteRecursively()
            File(context.cacheDir, "restore-root").deleteRecursively()
        }
    }
}

@Serializable
data class BackupPayload(
    val version: Int,
    val exportedAt: Long,
    val categories: List<CategoryBackup>,
    val documents: List<DocumentBackup>
)

@Serializable
data class CategoryBackup(
    val id: String,
    val name: String,
    val emoji: String,
    val folderName: String,
    val sortOrder: Int
)

@Serializable
data class DocumentBackup(
    val id: String,
    val name: String,
    val categoryId: String,
    val documentNumber: String? = null,
    val issueDate: Long? = null,
    val expiryDate: Long? = null,
    val notes: String? = null,
    val relativePath: String,
    val mimeType: String,
    val fileType: String,
    val createdAt: Long,
    val updatedAt: Long
)

private fun CategoryEntity.toBackup() = CategoryBackup(id, name, emoji, folderName, sortOrder)
private fun DocumentEntity.toBackup() = DocumentBackup(
    id, name, categoryId, documentNumber, issueDate, expiryDate, notes, relativePath, mimeType, fileType, createdAt, updatedAt
)
private fun CategoryBackup.toEntity() = CategoryEntity(id, name, emoji, folderName, sortOrder)
private fun DocumentBackup.toEntity() = DocumentEntity(
    id, name, categoryId, documentNumber, issueDate, expiryDate, notes, relativePath, mimeType, fileType, createdAt, updatedAt
)
