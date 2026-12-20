package com.advnotes.app.tools

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Quiz
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.advnotes.app.ai.ChatMessage
import com.advnotes.app.ai.VisionRequest
import com.advnotes.app.data.AppJson
import com.advnotes.app.editor.jsonIn
import com.advnotes.app.i18n.I18n
import com.advnotes.app.i18n.tr
import com.advnotes.app.ink.PageRender
import com.advnotes.app.timetable.Timetable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Practice tests from your own notes: the AI writes questions from the pages you pick (and the
 * upcoming exam in your Timetable), the test goes on a new page, you answer by hand, and the AI
 * marks the page against its answer key.
 */
object PracticeTestTool : NotebookTool {
    override val id = "practicetest"
    override val requiresAi = true
    override val name get() = tr("Practice test")
    override val description get() = tr("Makes a test from your notes for the next exam, puts it on a page and marks your handwritten answers")
    override val icon = Icons.Default.Quiz

    @Serializable data class Q(val q: String, val answer: String = "", val points: Int = 1, val kind: String = "short")
    @Serializable data class Result(val n: Int, val points: Double, val max: Double, val feedback: String = "")
    @Serializable data class Test(
        val title: String,
        val subject: String = "",
        val questions: List<Q>,
        val results: List<Result>? = null,
        val summary: String = "",
        // Added later; defaults keep tests saved by older versions readable.
        val createdAt: Long = 0,
        val notebookTitle: String = "",
        val topic: String = "",
    )

    /**
     * The AI's JSON is not trusted as-is: questions without an answer key cannot be
     * marked, points are clamped to the promised 1-5, unknown kinds fall back to
     * short-answer, and duplicates are dropped.
     */
    internal fun normalizeQuestions(qs: List<Q>): List<Q> {
        val seen = HashSet<String>()
        return qs.filter { it.q.isNotBlank() && it.answer.isNotBlank() }
            .filter { seen.add(it.q.trim().lowercase()) }
            .map {
                it.copy(
                    points = it.points.coerceIn(1, 5),
                    kind = if (it.kind in setOf("short", "choice", "problem")) it.kind else "short",
                )
            }
    }

    /**
     * Marking results are rebuilt against the questions themselves: the maximum is the
     * question's own points (not whatever the AI claims), awarded points are clamped to
     * 0..max, duplicate/out-of-range entries are dropped, and a question the AI forgot
     * counts as 0 instead of shrinking the denominator and inflating the score.
     */
    internal fun normalizeResults(questions: List<Q>, results: List<Result>): List<Result> {
        val byNumber = HashMap<Int, Result>()
        for (r in results) {
            if (r.n in 1..questions.size && r.n !in byNumber) byNumber[r.n] = r
        }
        return questions.mapIndexed { i, q ->
            val r = byNumber[i + 1]
            val awarded = r?.points?.takeIf { it.isFinite() } ?: 0.0
            Result(
                n = i + 1,
                points = awarded.coerceIn(0.0, q.points.toDouble()),
                max = q.points.toDouble(),
                feedback = r?.feedback.orEmpty(),
            )
        }
    }

    /** Questions that did not get full marks, for a retry test. Empty when unmarked. */
    internal fun missedQuestions(test: Test): List<Q> {
        val results = test.results ?: return emptyList()
        val byNumber = results.associateBy { it.n }
        return test.questions.filterIndexed { i, q ->
            val r = byNumber[i + 1]
            r == null || r.points < q.points
        }
    }

    /** Newest first, capped; re-marking the same test replaces its entry instead of duplicating it. */
    internal fun addToHistory(history: List<Test>, test: Test, cap: Int = 20): List<Test> {
        val rest = if (test.createdAt != 0L) history.filter { it.createdAt != test.createdAt } else history
        return (listOf(test) + rest).take(cap)
    }

    private fun langRule() = "Write in the language of the notes; if that is unclear, in ${I18n.name()}."

    @Composable
    override fun Content(host: ToolHost) {
        val scope = rememberCoroutineScope()
        val ctx = host.context
        val tt = remember { Timetable.data(ctx) }
        val today = LocalDate.now()
        val exams = remember {
            Timetable.events(ctx).filter { !it.done && !it.isHomework && it.localDate?.let { d -> !d.isBefore(today) } == true }
                .sortedBy { it.date }.take(4)
        }
        val subjects = remember { tt?.let { Timetable.subjects(it) }.orEmpty() }
        val guess = remember {
            subjects.firstOrNull { Timetable.fold(host.notebookTitle).contains(Timetable.fold(it)) } ?: exams.firstOrNull()?.sub.orEmpty()
        }
        var subject by remember { mutableStateOf(guess) }
        var topic by remember { mutableStateOf(exams.firstOrNull { Timetable.fold(it.sub) == Timetable.fold(guess) }?.title.orEmpty()) }
        var source by remember { mutableStateOf("recent") }
        var count by remember { mutableStateOf(6f) }
        var level by remember { mutableStateOf("normal") }
        var test by remember { mutableStateOf(runCatching { AppJson.decodeFromString(Test.serializer(), host.storage.get("test")!!) }.getOrNull()) }
        val historySer = kotlinx.serialization.builtins.ListSerializer(Test.serializer())
        var history by remember {
            mutableStateOf(
                runCatching { AppJson.decodeFromString(historySer, host.storage.get("history")!!) }.getOrDefault(emptyList()),
            )
        }
        var busy by remember { mutableStateOf<String?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        var showAnswers by remember { mutableStateOf(false) }
        var job by remember { mutableStateOf<Job?>(null) }
        fun save(t: Test?) {
            test = t
            host.storage.set("test", t?.let { AppJson.encodeToString(Test.serializer(), it) })
            // Marked tests join the history so scores and weak spots survive the next test.
            if (t?.results != null) {
                history = addToHistory(history, t)
                host.storage.set("history", AppJson.encodeToString(historySer, history))
            }
        }
        fun loadPast(t: Test) {
            test = t; showAnswers = false
            host.storage.set("test", AppJson.encodeToString(Test.serializer(), t))
        }

        fun generate() {
            error = null; busy = tr("Writing your test…")
            job = scope.launch {
                try {
                    val nb = host.notebook
                    val images = withContext(Dispatchers.Default) {
                        if (nb == null) emptyList() else {
                            val i = host.pageIndex
                            val pages = when (source) {
                                "page" -> listOfNotNull(nb.pages.getOrNull(i))
                                "recent" -> nb.pages.subList((i - 4).coerceAtLeast(0), (i + 1).coerceAtMost(nb.pages.size))
                                "notebook" -> nb.pages.takeLast(20)
                                else -> emptyList()
                            }
                            pages.filter { it.strokes.isNotEmpty() || it.texts.isNotEmpty() || it.background != null || it.images.isNotEmpty() }
                                .map { PageRender.jpeg(nb, it, 1f) }
                        }
                    }
                    if (images.isEmpty() && topic.isBlank() && subject.isBlank()) throw IllegalStateException(tr("Pick pages with notes, or write a subject or topic."))
                    val exam = exams.firstOrNull { Timetable.fold(it.sub) == Timetable.fold(subject) }
                    val prompt = buildString {
                        append("Write a practice test of ${count.toInt()} questions")
                        if (subject.isNotBlank()) append(" for $subject")
                        if (topic.isNotBlank()) append(" on: $topic")
                        append(". Difficulty: $level. ")
                        if (exam != null) append("It prepares for a ${exam.type} on ${exam.date}${if (exam.title.isNotBlank()) " (" + exam.title + ")" else ""}. ")
                        if (images.isNotEmpty()) append("Base the questions on the student's notes in the attached page images; cover the important ideas, not trivia. ")
                        append("Mix short-answer questions, a few multiple-choice ones (options a) b) c) d) inside the question text) and, for maths and sciences, problems to solve. ")
                        append(langRule())
                        append(" Use Unicode for math (x², √, π), no LaTeX. Reply with only JSON: {\"title\": short test title, \"questions\": [{\"q\": question text, ")
                        append("\"answer\": the correct answer or a worked solution, \"points\": integer 1-5, \"kind\": \"short\"|\"choice\"|\"problem\"}]}.")
                    }
                    val r = jsonIn(host.ai().complete(VisionRequest("You write fair, clear school tests.", listOf(ChatMessage(true, prompt, images)))) {})
                    val qs = normalizeQuestions(r["questions"]!!.jsonArray.map { e ->
                        val o = e.jsonObject
                        Q(o["q"]?.jsonPrimitive?.contentOrNull.orEmpty(), o["answer"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            o["points"]?.jsonPrimitive?.intOrNull ?: 1, o["kind"]?.jsonPrimitive?.contentOrNull ?: "short")
                    })
                    if (qs.isEmpty()) throw IllegalStateException(tr("The AI did not return any questions. Try again."))
                    save(
                        Test(
                            r["title"]?.jsonPrimitive?.contentOrNull ?: tr("Practice test"), subject, qs,
                            createdAt = System.currentTimeMillis(), notebookTitle = host.notebookTitle, topic = topic,
                        ),
                    )
                    showAnswers = false
                } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { error = e.message ?: e.toString() }
                busy = null
            }
        }

        fun putOnPage(t: Test) {
            val boxes = ArrayList<Pair<Float, String>>()
            var y = 60f
            boxes += y to t.title + if (t.subject.isNotBlank()) " · ${t.subject}" else ""
            y += 80f
            t.questions.forEachIndexed { i, q ->
                boxes += y to "${i + 1}. ${q.q}  (${q.points} ${if (q.points == 1) tr("pt") else tr("pts")})"
                val lines = q.q.length / 70 + 1 + q.q.count { it == '\n' }
                y += lines * 30f + when (q.kind) { "problem" -> 260f; "choice" -> 70f; else -> 150f }
            }
            host.addPageWithTexts(boxes)
            host.toast(tr("Answer on the page with your pen, then tap “Mark my answers”."))
        }

        fun mark(t: Test) {
            error = null; busy = tr("Marking your answers…")
            job = scope.launch {
                try {
                    val nb = host.notebook ?: throw IllegalStateException(tr("Open the notebook with your answers."))
                    val page = nb.pages.getOrNull(host.pageIndex) ?: throw IllegalStateException(tr("Open the page with your answers."))
                    val img = withContext(Dispatchers.Default) { PageRender.jpeg(nb, page, 1.2f) }
                    val key = t.questions.mapIndexed { i, q -> "${i + 1}. [${q.points} pts] ${q.q}\n   Answer key: ${q.answer}" }.joinToString("\n")
                    val prompt = "The image is the student's page with this test and their handwritten answers. Mark each question against the " +
                        "answer key, fairly: give partial credit for correct method, accept equivalent answers, and treat an unanswered question as 0. " +
                        "Feedback: one or two short, encouraging sentences per question saying what was right or what to fix. ${langRule()} " +
                        "Reply with only JSON: {\"results\": [{\"n\": question number, \"points\": awarded, \"max\": maximum, \"feedback\": text}], " +
                        "\"summary\": two sentences on what to revise before the exam}.\n\nTest and answer key:\n$key"
                    val r = jsonIn(host.ai().complete(VisionRequest("You are a fair, encouraging teacher marking a test.", prompt, img)) {})
                    val res = normalizeResults(t.questions, r["results"]!!.jsonArray.map { e ->
                        val o = e.jsonObject
                        Result(o["n"]?.jsonPrimitive?.intOrNull ?: 0, o["points"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 0.0,
                            o["max"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 0.0, o["feedback"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    })
                    save(t.copy(results = res, summary = r["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()))
                } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { error = e.message ?: e.toString() }
                busy = null
            }
        }

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (exams.isNotEmpty()) {
                Text(tr("Coming up"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    exams.forEach { e ->
                        val days = ChronoUnit.DAYS.between(today, e.localDate!!)
                        val whenTxt = when (days) { 0L -> tr("today"); 1L -> tr("tomorrow"); else -> tr("in {0} days", days) }
                        FilterChip(Timetable.fold(subject) == Timetable.fold(e.sub) && topic == e.title, { subject = e.sub; topic = e.title },
                            label = { Text("${Timetable.typeInfo(e.type).first} ${e.sub} · $whenTxt") })
                    }
                }
            }
            if (subjects.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                subjects.forEach { s -> FilterChip(Timetable.fold(subject) == Timetable.fold(s), { subject = if (subject == s) "" else s }, label = { Text(s) }) }
            } else OutlinedTextField(subject, { subject = it }, Modifier.fillMaxWidth(), label = { Text(tr("Subject")) }, singleLine = true)
            OutlinedTextField(topic, { topic = it }, Modifier.fillMaxWidth(), label = { Text(tr("Topic (optional)")) }, singleLine = true)
            Text(tr("Questions from"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("page" to tr("This page"), "recent" to tr("Last 5 pages"), "notebook" to tr("This notebook"), "topic" to tr("Just the topic")).forEach { (k, l) ->
                    FilterChip(source == k, { source = k }, label = { Text(l) })
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("{0} questions", count.toInt()), Modifier.padding(end = 8.dp))
                Slider(count, { count = it }, Modifier.weight(1f), valueRange = 3f..15f, steps = 11)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("easy" to tr("Easy"), "normal" to tr("Normal"), "hard" to tr("Hard")).forEach { (k, l) -> FilterChip(level == k, { level = k }, label = { Text(l) }) }
            }
            Button({ generate() }, Modifier.fillMaxWidth(), enabled = busy == null) { Text(if (test == null) tr("Make the test") else tr("Make a new test")) }

            busy?.let { b ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Text(b, Modifier.weight(1f))
                    TextButton({ job?.cancel(); busy = null }) { Text(tr("Cancel")) }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

            test?.let { t ->
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(t.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        t.results?.let { rs ->
                            val got = rs.sumOf { it.points }; val max = rs.sumOf { it.max }.takeIf { it > 0 } ?: t.questions.sumOf { it.points }.toDouble()
                            Text(tr("Score: {0} / {1} ({2}%)", fmt(got), fmt(max), (got / max * 100).toInt()), style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            if (t.summary.isNotBlank()) Text(t.summary, style = MaterialTheme.typography.bodyMedium)
                        }
                        t.questions.forEachIndexed { i, q ->
                            val r = t.results?.firstOrNull { it.n == i + 1 }
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                SelectionContainer { Text("${i + 1}. ${q.q}", style = MaterialTheme.typography.bodyMedium) }
                                if (r != null) Text(
                                    (if (r.points >= r.max && r.max > 0) "✓ " else if (r.points > 0) "◐ " else "✗ ") + "${fmt(r.points)}/${fmt(r.max)} · ${r.feedback}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (r.points >= r.max && r.max > 0) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
                                )
                                if (showAnswers && q.answer.isNotBlank()) SelectionContainer {
                                    Text("→ " + q.answer, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton({ putOnPage(t) }) { Text(tr("Put on a new page")) }
                            FilledTonalButton({ mark(t) }, enabled = busy == null) { Text(tr("Mark my answers")) }
                            TextButton({ showAnswers = !showAnswers }) { Text(if (showAnswers) tr("Hide answers") else tr("Show answers")) }
                        }
                        val missed = missedQuestions(t)
                        if (t.results != null && missed.isNotEmpty()) FilledTonalButton({
                            save(
                                Test(
                                    tr("Retry: {0}", t.title), t.subject, missed,
                                    createdAt = System.currentTimeMillis(),
                                    notebookTitle = t.notebookTitle, topic = t.topic,
                                ),
                            )
                            showAnswers = false
                        }) { Text(tr("Retry missed questions")) }
                        if (t.results != null) TextButton({
                            host.insertText(tr("Score: {0} / {1}", fmt(t.results.sumOf { it.points }), fmt(t.results.sumOf { it.max })) + "\n" +
                                t.results.joinToString("\n") { "${it.n}. ${fmt(it.points)}/${fmt(it.max)} – ${it.feedback}" } +
                                if (t.summary.isNotBlank()) "\n" + t.summary else "")
                        }) { Text(tr("Write the marks on the page")) }
                    }
                }
            }

            if (history.isNotEmpty()) {
                Text(tr("Past tests"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                history.forEach { h ->
                    val got = h.results?.sumOf { it.points } ?: 0.0
                    val max = h.questions.sumOf { it.points }.toDouble()
                    val date = if (h.createdAt > 0) {
                        java.time.Instant.ofEpochMilli(h.createdAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
                    } else ""
                    TextButton({ loadPast(h) }) {
                        Text(
                            listOf(date, h.title, if (max > 0) "${(got / max * 100).toInt()}%" else "")
                                .filter { it.isNotBlank() }.joinToString(" · "),
                        )
                    }
                }
            }
        }
    }

    private fun fmt(d: Double) = if (d == Math.floor(d)) d.toInt().toString() else "%.1f".format(d)
}
