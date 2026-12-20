package com.advnotes.app.render

import com.advnotes.app.data.NotebookRepository
import com.advnotes.app.data.isValidAssetName
import com.advnotes.app.data.isValidNotebookId
import com.advnotes.app.model.ImageBox
import com.advnotes.app.model.Notebook
import com.advnotes.app.model.Page
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** A damaged notebook file recovers from the previous generation instead of vanishing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotebookRecoveryTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private fun dir() = File(ctx.filesDir, "notebooks")
    private fun fileOf(id: String) = File(dir(), "$id.json")
    private fun backupOf(id: String) = File(dir(), "$id.json.bak")

    @Test fun corruptMainFileRecoversPreviousGeneration() = runBlocking {
        val repo = NotebookRepository(ctx)
        var nb = repo.save(Notebook(title = "first", pages = listOf(Page())))
        nb = repo.save(nb.copy(title = "second"))
        assertTrue(backupOf(nb.id).exists())

        fileOf(nb.id).writeText("{ not json")
        val back = repo.load(nb.id)!!
        assertEquals("first", back.title)
        // The damaged file is quarantined, and the main file holds the good copy again.
        assertTrue(dir().listFiles().orEmpty().any { it.name.startsWith("${nb.id}.json.corrupt-") })
        assertEquals("first", NotebookRepository(ctx).load(nb.id)!!.title)
        repo.refresh()
        assertEquals("first", repo.summaries.value.single { it.id == nb.id }.title)
    }

    @Test fun corruptMainAndBackupQuarantinesAndKeepsOthers() = runBlocking {
        val repo = NotebookRepository(ctx)
        var bad = repo.save(Notebook(title = "bad", pages = listOf(Page())))
        bad = repo.save(bad.copy(title = "bad2"))
        val good = repo.save(Notebook(title = "good", pages = listOf(Page())))

        fileOf(bad.id).writeText("garbage")
        backupOf(bad.id).writeText("garbage")
        assertNull(repo.load(bad.id))
        assertTrue(dir().listFiles().orEmpty().any { it.name.startsWith("${bad.id}.json.corrupt-") })

        repo.refresh()
        assertTrue(repo.summaries.value.none { it.id == bad.id })
        assertEquals("good", repo.summaries.value.single { it.id == good.id }.title)
    }

    @Test fun deleteRemovesBackupAndQuarantine() = runBlocking {
        val repo = NotebookRepository(ctx)
        var nb = repo.save(Notebook(title = "gone", pages = listOf(Page())))
        nb = repo.save(nb.copy(title = "gone2"))
        fileOf(nb.id).writeText("garbage")
        repo.load(nb.id) // quarantines the damaged file, restores the backup
        repo.delete(nb.id)
        assertFalse(fileOf(nb.id).exists())
        assertFalse(backupOf(nb.id).exists())
        assertTrue(dir().listFiles().orEmpty().none { it.name.startsWith("${nb.id}.json") })
    }

    @Test fun traversalIdsAndAssetNamesAreRejected() = runBlocking {
        assertTrue(isValidNotebookId("123e4567-e89b-12d3-a456-426614174000"))
        assertFalse(isValidNotebookId("../shared_prefs/secrets"))
        assertFalse(isValidNotebookId("a/b"))
        assertFalse(isValidNotebookId(""))
        assertTrue(isValidAssetName("rec-123e4567-e89b-12d3-a456-426614174000.m4a"))
        assertTrue(isValidAssetName("a.png"))
        assertFalse(isValidAssetName("../../shared_prefs/secrets.xml"))
        assertFalse(isValidAssetName(".."))
        assertFalse(isValidAssetName("sub/dir.png"))

        val repo = NotebookRepository(ctx)
        assertNull(repo.load("../../etc/passwd"))
        try {
            repo.save(Notebook(id = "../evil", title = "x", pages = listOf(Page())))
            fail("save with a traversal id should be rejected")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        try {
            repo.save(
                Notebook(
                    title = "x",
                    pages = listOf(Page(images = listOf(ImageBox(asset = "../evil.png", x = 0f, y = 0f, w = 1f, h = 1f)))),
                ),
            )
            fail("save with a traversal asset name should be rejected")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        try {
            repo.assetFile("some-id", "../../evil")
            fail("assetFile with a traversal name should be rejected")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }
}
