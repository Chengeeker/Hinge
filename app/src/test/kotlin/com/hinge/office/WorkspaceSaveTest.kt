package com.hinge.office

import org.junit.Assert.*
import org.junit.Test

class WorkspaceSaveTest {
    @Test fun retriedCreateCannotReplaceAnExistingNoteOrCopy() {
        val draft = mapOf("id" to "n", "content" to "first", "updatedAt" to 9_000L, "expectMissing" to true)
        val created = checkNotNull(prepareWorkspaceSave("notes", null, draft, now = 200L))
        assertEquals(200L, created["updatedAt"])
        assertFalse(created.containsKey("expectMissing"))
        val edit = draft - "expectMissing" + mapOf("content" to "new", "expectedUpdatedAt" to 200L)
        val saved = checkNotNull(prepareWorkspaceSave("notes", created, edit, now = 200L))
        assertEquals(201L, saved["updatedAt"])
        assertFalse(saved.containsKey("expectedUpdatedAt"))
        assertNull(prepareWorkspaceSave("notes", saved, draft))
        assertNull(prepareWorkspaceSave("notes", saved, edit))
        assertNull(prepareWorkspaceSave("notes", null, edit))
    }

    @Test fun slowerDesktopCannotMoveRevisionBackOrDropLegacyTaskFields() {
        val old = mapOf("id" to "t", "steps" to "- [x] step", "important" to true, "updatedAt" to 100L)
        val incoming = mapOf("id" to "t", "title" to "changed", "updatedAt" to 40L)
        val current = checkNotNull(prepareWorkspaceSave("tasks", old, incoming, now = 75L))
        assertEquals(101L, current["updatedAt"])
        assertEquals(true, current["important"])
        assertEquals("- [x] step", current["steps"])
        assertFalse(workspaceVersionMatches(current, 100L))
    }
}
