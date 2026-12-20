package com.advnotes.app.editor

import androidx.compose.ui.input.key.Key
import com.advnotes.app.ink.Tool

/** What a hardware-keyboard shortcut asks the editor to do. */
internal sealed interface EditorShortcut {
    data object Undo : EditorShortcut
    data object Redo : EditorShortcut
    data object PreviousPage : EditorShortcut
    data object NextPage : EditorShortcut
    data object DeleteSelection : EditorShortcut
    data object ClearSelection : EditorShortcut
    data object FitPage : EditorShortcut
    data object AddPage : EditorShortcut
    data class UseTool(val tool: Tool) : EditorShortcut
}

/**
 * Maps a key press to an editor action, or null when the key is not ours (the caller
 * must then leave the event unconsumed so text fields and dialogs keep working).
 *
 * Single-letter tool keys only apply when [allowToolKeys] — the caller turns that off
 * while a tools panel with text fields is open, so typing in AI chat cannot switch tools.
 * Delete/Backspace only apply with a selection, for the same reason.
 */
internal fun editorShortcut(
    key: Key,
    ctrlOrMeta: Boolean,
    shift: Boolean,
    hasSelection: Boolean,
    allowToolKeys: Boolean,
): EditorShortcut? {
    if (ctrlOrMeta) {
        return when (key) {
            Key.Z -> if (shift) EditorShortcut.Redo else EditorShortcut.Undo
            Key.Y -> EditorShortcut.Redo
            Key.DirectionLeft -> EditorShortcut.PreviousPage
            Key.DirectionRight -> EditorShortcut.NextPage
            Key.Zero, Key.NumPad0 -> EditorShortcut.FitPage
            Key.N -> EditorShortcut.AddPage
            else -> null
        }
    }
    return when (key) {
        Key.PageUp -> EditorShortcut.PreviousPage
        Key.PageDown -> EditorShortcut.NextPage
        Key.Escape -> if (hasSelection) EditorShortcut.ClearSelection else null
        Key.Delete, Key.Backspace -> if (hasSelection) EditorShortcut.DeleteSelection else null
        else -> {
            if (!allowToolKeys || shift) return null
            when (key) {
                Key.P -> EditorShortcut.UseTool(Tool.PEN)
                Key.H -> EditorShortcut.UseTool(Tool.HIGHLIGHTER)
                Key.E -> EditorShortcut.UseTool(Tool.ERASER)
                Key.L -> EditorShortcut.UseTool(Tool.LASSO)
                Key.T -> EditorShortcut.UseTool(Tool.TEXT)
                Key.S -> EditorShortcut.UseTool(Tool.SHAPE)
                else -> null
            }
        }
    }
}
