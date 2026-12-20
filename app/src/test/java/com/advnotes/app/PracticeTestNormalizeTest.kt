package com.advnotes.app

import com.advnotes.app.data.AppJson
import com.advnotes.app.tools.PracticeTestTool
import com.advnotes.app.tools.PracticeTestTool.Q
import com.advnotes.app.tools.PracticeTestTool.Result
import com.advnotes.app.tools.PracticeTestTool.Test as PracticeTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** AI-generated tests and marks are normalised before they are shown or scored. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PracticeTestNormalizeTest {

    @Test fun questionsAreClampedDedupedAndNeedAnswers() {
        val qs = PracticeTestTool.normalizeQuestions(
            listOf(
                Q("What is 2+2?", "4", points = 99, kind = "problem"),
                Q("what is 2+2?", "4", points = 1, kind = "short"), // duplicate
                Q("No answer key", "", points = 1, kind = "short"),
                Q("", "orphan", points = 1, kind = "short"),
                Q("Pick one", "b", points = 0, kind = "multiple-choice"),
            ),
        )
        assertEquals(2, qs.size)
        assertEquals(5, qs[0].points)
        assertEquals("problem", qs[0].kind)
        assertEquals(1, qs[1].points)
        assertEquals("short", qs[1].kind)
    }

    @Test fun resultsAreRebuiltAgainstTheQuestions() {
        val questions = listOf(Q("a", "1", 2), Q("b", "2", 3), Q("c", "3", 5))
        val res = PracticeTestTool.normalizeResults(
            questions,
            listOf(
                Result(1, points = 99.0, max = 99.0, feedback = "great"), // over-awarded, wrong max
                Result(1, points = 0.0, max = 2.0, feedback = "duplicate"),
                Result(9, points = 5.0, max = 5.0, feedback = "out of range"),
                Result(2, points = -4.0, max = 3.0, feedback = "nope"),
                // question 3 missing entirely
            ),
        )
        assertEquals(3, res.size)
        assertEquals(2.0, res[0].points, 0.0)
        assertEquals(2.0, res[0].max, 0.0)
        assertEquals("great", res[0].feedback)
        assertEquals(0.0, res[1].points, 0.0)
        assertEquals(3.0, res[1].max, 0.0)
        assertEquals(0.0, res[2].points, 0.0)
        assertEquals(5.0, res[2].max, 0.0)
        // The denominator is always the whole test, so the score cannot be inflated.
        assertEquals(10.0, res.sumOf { it.max }, 0.0)
    }

    @Test fun missedQuestionsAreTheOnesWithoutFullMarks() {
        val questions = listOf(Q("a", "1", 2), Q("b", "2", 3), Q("c", "3", 5))
        val unmarked = PracticeTest("t", questions = questions)
        assertTrue(PracticeTestTool.missedQuestions(unmarked).isEmpty())

        val marked = unmarked.copy(
            results = listOf(
                Result(1, 2.0, 2.0),
                Result(2, 1.0, 3.0),
                // 3 missing counts as missed
            ),
        )
        assertEquals(listOf("b", "c"), PracticeTestTool.missedQuestions(marked).map { it.q })
    }

    @Test fun historyIsCappedAndRemarkingReplaces() {
        val base = PracticeTest("t", questions = listOf(Q("a", "1", 1)), createdAt = 100)
        var history = PracticeTestTool.addToHistory(emptyList(), base)
        history = PracticeTestTool.addToHistory(history, base.copy(summary = "marked"))
        assertEquals(1, history.size)
        assertEquals("marked", history.single().summary)

        repeat(30) { i ->
            history = PracticeTestTool.addToHistory(history, base.copy(createdAt = 200L + i, title = "t$i"))
        }
        assertEquals(20, history.size)
        assertEquals("t29", history.first().title)
    }

    @Test fun oldSavedTestsStillDecode() {
        val old = """{"title":"Old","subject":"Maths","questions":[{"q":"1+1?","answer":"2","points":1,"kind":"short"}]}"""
        val t = AppJson.decodeFromString(PracticeTest.serializer(), old)
        assertEquals("Old", t.title)
        assertEquals(0L, t.createdAt)
        assertEquals("", t.notebookTitle)
    }
}
