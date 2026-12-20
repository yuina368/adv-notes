package com.advnotes.app

import androidx.compose.ui.input.key.Key
import com.advnotes.app.editor.EditorShortcut
import com.advnotes.app.editor.editorShortcut
import com.advnotes.app.ink.Tool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Hardware-keyboard shortcuts for the editor (tablet keyboard cover, DeX). */
class EditorShortcutsTest {
    private fun shortcut(
        key: Key,
        ctrl: Boolean = false,
        shift: Boolean = false,
        selection: Boolean = false,
        toolKeys: Boolean = true,
    ) = editorShortcut(key, ctrl, shift, selection, toolKeys)

    @Test fun undoRedoAndPages() {
        assertEquals(EditorShortcut.Undo, shortcut(Key.Z, ctrl = true))
        assertEquals(EditorShortcut.Redo, shortcut(Key.Z, ctrl = true, shift = true))
        assertEquals(EditorShortcut.Redo, shortcut(Key.Y, ctrl = true))
        assertEquals(EditorShortcut.PreviousPage, shortcut(Key.DirectionLeft, ctrl = true))
        assertEquals(EditorShortcut.NextPage, shortcut(Key.DirectionRight, ctrl = true))
        assertEquals(EditorShortcut.PreviousPage, shortcut(Key.PageUp))
        assertEquals(EditorShortcut.NextPage, shortcut(Key.PageDown))
        assertEquals(EditorShortcut.FitPage, shortcut(Key.Zero, ctrl = true))
        assertEquals(EditorShortcut.AddPage, shortcut(Key.N, ctrl = true))
    }

    @Test fun toolKeysOnlyWhenAllowed() {
        assertEquals(EditorShortcut.UseTool(Tool.PEN), shortcut(Key.P))
        assertEquals(EditorShortcut.UseTool(Tool.HIGHLIGHTER), shortcut(Key.H))
        assertEquals(EditorShortcut.UseTool(Tool.ERASER), shortcut(Key.E))
        assertEquals(EditorShortcut.UseTool(Tool.LASSO), shortcut(Key.L))
        assertEquals(EditorShortcut.UseTool(Tool.TEXT), shortcut(Key.T))
        // While a panel with text fields is open, letters belong to the text field.
        assertNull(shortcut(Key.P, toolKeys = false))
        // Shifted letters are typing, not shortcuts.
        assertNull(shortcut(Key.P, shift = true))
    }

    @Test fun selectionKeysNeedASelection() {
        assertNull(shortcut(Key.Delete))
        assertNull(shortcut(Key.Backspace))
        assertNull(shortcut(Key.Escape))
        assertEquals(EditorShortcut.DeleteSelection, shortcut(Key.Delete, selection = true))
        assertEquals(EditorShortcut.DeleteSelection, shortcut(Key.Backspace, selection = true))
        assertEquals(EditorShortcut.ClearSelection, shortcut(Key.Escape, selection = true))
    }

    @Test fun unmappedKeysAreNotConsumed() {
        assertNull(shortcut(Key.A))
        assertNull(shortcut(Key.Spacebar))
        assertNull(shortcut(Key.Enter))
        assertNull(shortcut(Key.C, ctrl = true))
        assertNull(shortcut(Key.DirectionLeft)) // plain arrows stay with text fields
    }
}
