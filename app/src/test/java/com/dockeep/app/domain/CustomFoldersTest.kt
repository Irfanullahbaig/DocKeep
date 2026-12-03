package com.dockeep.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomFoldersTest {
    @Test
    fun newIdsAreRecognisedAsCustom() {
        val id = CustomFolders.newId()
        assertTrue(CustomFolders.isCustom(id))
        assertEquals("Custom/$id", CustomFolders.folderName(id))
    }

    @Test
    fun builtInAndMalformedIdsAreNotCustom() {
        assertFalse(CustomFolders.isCustom(DefaultCategory.NATIONAL_ID.id))
        assertFalse(CustomFolders.isCustom(null))
        assertFalse(CustomFolders.isCustom("custom_"))
        assertFalse(CustomFolders.isCustom("custom_../../etc"))
        assertFalse(CustomFolders.isCustom("custom_ABC"))
    }

    @Test
    fun customFoldersUseGenericFields() {
        val fields = fieldsFor(CustomFolders.newId())
        assertSame(CustomFolderFields, fields)
        assertFalse(fields.showsFatherName)
        assertTrue(fields.showsExpiry)
        assertSame(DefaultCategory.PASSPORT, fieldsFor(DefaultCategory.PASSPORT.id))
    }

    @Test
    fun customFolderIsItsOwnGroup() {
        val id = CustomFolders.newId()
        assertEquals(id, groupIdFor(id))
        assertEquals(DocumentGroup.IDENTITY.id, groupIdFor(DefaultCategory.NATIONAL_ID.id))
    }

    @Test
    fun asGroupsAppendsCustomFoldersAfterBuiltInGroups() {
        val education = Category(
            id = CustomFolders.newId(), name = "Education", emoji = "🎓",
            folderName = "", sortOrder = 10_000, documentCount = 2
        ).let { it.copy(groupId = it.id, groupName = it.name) }
        val groups = listOf(education).asGroups()
        assertEquals(DocumentGroup.entries.size + 1, groups.size)
        assertEquals("Education", groups.last().name)
        assertEquals(2, groups.last().documentCount)
    }
}
