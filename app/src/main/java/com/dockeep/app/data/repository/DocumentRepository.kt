package com.dockeep.app.data.repository

import com.dockeep.app.data.local.AppDatabase
import com.dockeep.app.data.local.CategoryEntity
import com.dockeep.app.data.local.DocumentEntity
import com.dockeep.app.data.storage.ImportedFile
import com.dockeep.app.data.storage.LocalFileStorage
import com.dockeep.app.domain.Category
import com.dockeep.app.domain.CustomFolders
import com.dockeep.app.domain.DocumentGroup
import com.dockeep.app.domain.DefaultCategory
import com.dockeep.app.domain.DocumentItem
import com.dockeep.app.domain.ExpiryStatus
import com.dockeep.app.domain.FileType
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class DocumentRepository(
    private val database: AppDatabase,
    private val storage: LocalFileStorage
) {
    private val categoryDao = database.categoryDao()
    private val documentDao = database.documentDao()
    private val seedMutex = Mutex()

    @Volatile
    private var seeded = false

    /**
     * Makes sure the default categories exist. Safe to call from anywhere; runs the real work
     * once per process, and saving a document waits for it so a fast first save can't fail
     * the categoryId foreign key while the app is still starting.
     */
    suspend fun seedIfNeeded() {
        if (seeded) return
        seedMutex.withLock {
            if (seeded) return
            storage.ensureCategoryFolders()
            categoryDao.insertMissing(AppDatabase.defaultCategories())
            migrateLegacyCategories()
            seeded = true
        }
    }

    private suspend fun migrateLegacyCategories() {
        val legacy = mapOf(
            "car" to DefaultCategory.REGISTRATION.id,
            "bike" to DefaultCategory.REGISTRATION.id,
            "id" to DefaultCategory.NATIONAL_ID.id,
            "national_id" to DefaultCategory.NATIONAL_ID.id,
            "medical" to DefaultCategory.MEDICAL_DOCUMENT.id,
            "insurance" to DefaultCategory.VEHICLE_INSURANCE.id,
            "personal" to DefaultCategory.UTILITY.id
        )
        legacy.forEach { (fromId, toId) ->
            documentDao.getByCategory(fromId).forEach { document ->
                val path = storage.moveToCategory(document.relativePath, document.id, toId)
                documentDao.update(
                    document.copy(
                        categoryId = toId,
                        relativePath = path,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
            categoryDao.deleteById(fromId)
        }
        listOf("Car", "Bike", "ID", "Medical", "Insurance", "Personal", "National ID")
            .forEach(storage::removeCategoryFolder)
    }

    val categories: Flow<List<Category>> = categoryDao.observeWithCounts().map { rows ->
        rows.map {
            val known = DefaultCategory.entries.firstOrNull { category -> category.id == it.category.id }
            val custom = CustomFolders.isCustom(it.category.id)
            Category(
                id = it.category.id,
                name = known?.displayName ?: it.category.name,
                emoji = known?.emoji ?: it.category.emoji,
                folderName = known?.folderName ?: it.category.folderName,
                sortOrder = it.category.sortOrder,
                documentCount = it.documentCount,
                groupId = known?.group?.id ?: if (custom) it.category.id else "",
                groupName = known?.group?.displayName ?: if (custom) it.category.name else ""
            )
        }
    }

    val documents: Flow<List<DocumentItem>> = combine(
        documentDao.observeAll(),
        categoryDao.observeAll()
    ) { docs, cats -> docs.map { it.toItem(cats) } }

    fun observeDocument(id: String): Flow<DocumentItem?> = combine(
        documentDao.observeById(id),
        categoryDao.observeAll()
    ) { doc, cats -> doc?.toItem(cats) }

    val recentDocuments: Flow<List<DocumentItem>> = combine(
        documentDao.observeRecent(8),
        categoryDao.observeAll()
    ) { docs, cats -> docs.map { it.toItem(cats) } }

    val expiringSoon: Flow<List<DocumentItem>> = combine(
        documentDao.observeWithExpiry(),
        categoryDao.observeAll()
    ) { docs, cats ->
        docs.map { it.toItem(cats) }
            .filter { it.expiryStatus == ExpiryStatus.EXPIRING_SOON || it.expiryStatus == ExpiryStatus.EXPIRED }
            .sortedBy { it.expiryDate }
    }

    val totalCount: Flow<Int> = documentDao.observeCount()

    suspend fun getAllDocuments(): List<DocumentItem> {
        val cats = categoryDao.getAll()
        return documentDao.getAll().map { it.toItem(cats) }
    }

    suspend fun saveNew(
        id: String,
        name: String,
        categoryId: String,
        documentNumber: String?,
        issueDate: Long?,
        expiryDate: Long?,
        notes: String?,
        imported: ImportedFile
    ) {
        seedIfNeeded()
        val now = System.currentTimeMillis()
        documentDao.insert(
            DocumentEntity(
                id = id,
                name = name.trim(),
                categoryId = categoryId,
                documentNumber = documentNumber?.trim()?.ifBlank { null },
                issueDate = issueDate,
                expiryDate = expiryDate,
                notes = notes?.trim()?.ifBlank { null },
                relativePath = imported.relativePath,
                mimeType = imported.mimeType,
                fileType = imported.fileType.name,
                createdAt = now,
                updatedAt = now
            )
        )
    }

    suspend fun updateMetadata(
        id: String,
        name: String,
        categoryId: String,
        documentNumber: String?,
        issueDate: Long?,
        expiryDate: Long?,
        notes: String?
    ) {
        seedIfNeeded()
        val current = documentDao.getById(id) ?: return
        val path = if (current.categoryId != categoryId) {
            storage.moveToCategory(current.relativePath, id, categoryId)
        } else {
            current.relativePath
        }
        documentDao.update(
            current.copy(
                name = name.trim(),
                categoryId = categoryId,
                documentNumber = documentNumber?.trim()?.ifBlank { null },
                issueDate = issueDate,
                expiryDate = expiryDate,
                notes = notes?.trim()?.ifBlank { null },
                relativePath = path,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun replaceFile(id: String, imported: ImportedFile) {
        val current = documentDao.getById(id) ?: return
        if (current.relativePath != imported.relativePath) {
            storage.delete(current.relativePath)
        }
        documentDao.update(
            current.copy(
                relativePath = imported.relativePath,
                mimeType = imported.mimeType,
                fileType = imported.fileType.name,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun delete(id: String) {
        val current = documentDao.getById(id) ?: return
        storage.delete(current.relativePath)
        documentDao.deleteById(id)
    }

    suspend fun deleteAll() {
        storage.deleteAllDocuments()
        documentDao.deleteAll()
    }

    suspend fun restore(
        categories: List<CategoryEntity>,
        documents: List<DocumentEntity>
    ) {
        // One transaction, so a bad backup can't leave the library half-wiped.
        seedMutex.withLock {
            database.withTransaction {
                categoryDao.insertAll(categories)
                documentDao.deleteAll()
                documentDao.insertAll(documents)
            }
            seeded = false
        }
        seedIfNeeded()
    }

    /** Creates a top-level folder such as "Education". Returns the new folder's id. */
    suspend fun createFolder(name: String, emoji: String): String {
        seedIfNeeded()
        val cleanName = validateFolderName(name, exceptId = null)
        val id = CustomFolders.newId()
        categoryDao.insert(
            CategoryEntity(
                id = id,
                name = cleanName,
                emoji = emoji.ifBlank { CustomFolders.emojiChoices.first() },
                folderName = CustomFolders.folderName(id),
                // Built-in types use group * 100 + n (max a few hundred); keep custom ones after them.
                sortOrder = maxOf(categoryDao.maxSortOrder() + 1, 10_000)
            )
        )
        storage.categoryDir(id)
        return id
    }

    suspend fun renameFolder(id: String, name: String, emoji: String) {
        require(CustomFolders.isCustom(id)) { "Built-in folders can’t be renamed." }
        val cleanName = validateFolderName(name, exceptId = id)
        categoryDao.rename(id, cleanName, emoji.ifBlank { CustomFolders.emojiChoices.first() })
    }

    /**
     * Deletes an empty custom folder. Folders that still hold documents are refused, because the
     * database would otherwise cascade-delete those documents.
     */
    suspend fun deleteFolder(id: String) {
        require(CustomFolders.isCustom(id)) { "Built-in folders can’t be deleted." }
        val count = documentDao.countInCategory(id)
        check(count == 0) {
            if (count == 1) "Move or delete the 1 document in this folder first."
            else "Move or delete the $count documents in this folder first."
        }
        categoryDao.deleteById(id)
        storage.removeCategoryFolder(CustomFolders.folderName(id))
    }

    private suspend fun validateFolderName(name: String, exceptId: String?): String {
        val clean = name.trim().replace(Regex("\\s+"), " ")
        require(clean.isNotEmpty()) { "Give the folder a name." }
        require(clean.length <= CustomFolders.MAX_NAME_LENGTH) {
            "Keep the name under ${CustomFolders.MAX_NAME_LENGTH} characters."
        }
        val taken = DocumentGroup.entries.map { it.displayName } +
            categoryDao.getAll().filter { CustomFolders.isCustom(it.id) && it.id != exceptId }.map { it.name }
        require(taken.none { it.equals(clean, ignoreCase = true) }) { "A folder called “$clean” already exists." }
        return clean
    }

    fun storageBytes(): Long = storage.totalBytes()

    fun storedFileCount(): Int = storage.fileCount()

    private fun DocumentEntity.toItem(categories: List<CategoryEntity>): DocumentItem {
        val known = DefaultCategory.entries.firstOrNull { it.id == categoryId }
        val category = categories.firstOrNull { it.id == categoryId }
        return DocumentItem(
            id = id,
            name = name,
            categoryId = categoryId,
            categoryName = known?.displayName ?: category?.name ?: categoryId,
            categoryEmoji = known?.emoji ?: category?.emoji ?: "📄",
            groupId = known?.group?.id ?: if (CustomFolders.isCustom(categoryId)) categoryId else "",
            groupName = known?.group?.displayName.orEmpty(),
            documentNumber = documentNumber,
            issueDate = issueDate,
            expiryDate = expiryDate,
            notes = notes,
            relativePath = relativePath,
            mimeType = mimeType,
            fileType = runCatching { FileType.valueOf(fileType) }.getOrDefault(FileType.IMAGE),
            createdAt = createdAt,
            updatedAt = updatedAt
        )
    }
}
