package com.eddigits.eddido.data

import android.content.Context
import com.eddigits.eddido.ai.AiProvider
import com.eddigits.eddido.ai.AiResult
import com.eddigits.eddido.ai.TaskAi
import com.eddigits.eddido.ai.TimingHelper
import com.eddigits.eddido.alarm.Alerts
import com.eddigits.eddido.alarm.Notifications
import com.eddigits.eddido.alarm.ReminderScheduler
import com.eddigits.eddido.cloud.Cloud
import com.eddigits.eddido.cloud.EddiStation
import com.eddigits.eddido.cloud.SharedList
import com.eddigits.eddido.model.Task
import com.eddigits.eddido.model.toEpochMillis
import com.eddigits.eddido.parse.ParsedTask
import com.eddigits.eddido.parse.QuickAddParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap

/**
 * All tasks, kept in memory and saved as one JSON file. Small, dependency-free and
 * plenty fast for a personal to-do list.
 */
class TaskRepository private constructor(
    private val context: Context,
) {
    // Asked each time, as the keys can be typed or taken away in the settings.
    private val jevAi: TaskAi? get() = AiProvider.jev(context)
    private val helperAi: TimingHelper? get() = AiProvider.helper(context)
    private val languageAi: TaskAi? get() = null

    private val file = File(context.filesDir, "tasks.json")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private val _tasks = MutableStateFlow<List<Task>>(emptyList())
    val tasks: StateFlow<List<Task>> = _tasks.asStateFlow()

    /** What the shared list hasn't got yet, oldest first. Saved with the tasks, so that neither goes without the other. */
    private var waiting: List<JSONObject> = emptyList()

    private val _projects = MutableStateFlow(DEFAULT_PROJECTS)
    val projects: StateFlow<List<String>> = _projects.asStateFlow()

    init {
        load()
    }

    fun get(id: Long): Task? = _tasks.value.firstOrNull { it.id == id }

    /**
     * Quick add. The task is saved at once with whatever is known (AI answers the live
     * preview already fetched, else the offline parser), then re-decided by
     * [TaskResolver] as each AI answer arrives.
     *
     * @param fallbackToday adding from the Today view: date the task today when nothing
     *   else gives a date. It is a soft default, so a date the AI reads replaces it.
     */
    fun addFromText(
        text: String,
        description: String = "",
        manual: ManualChoices = ManualChoices(),
        fallbackToday: Boolean = false,
        habitPerDay: Int? = null,
    ): Task {
        val pend = Pending(
            text = text.trim(),
            parsed = QuickAddParser.parse(text),
            manual = manual,
            fallbackToday = fallbackToday,
            jev = jevAi?.let { answered(JEV, text) },
            language = languageAi?.let { answered(LANGUAGE, text) },
            habitPerDay = habitPerDay,
        )
        pend.jevDone = jevAi == null || pend.jev != null
        pend.languageDone = languageAi == null || pend.language != null

        val task = upsert(
            pend.toTask(Task(id = newId(), title = "", description = description, sourceText = pend.text)),
        )
        if (task.aiPending) {
            pend.written = task
            pending[task.id] = pend
            scope.launch {
                coroutineScope {
                    val jevAi = jevAi
                    if (jevAi != null) launch {
                        val r = if (pend.jevDone) pend.jev else cached(JEV, pend.text) { jevAi.analyze(pend.text, _projects.value, LocalDateTime.now()) }.await()
                        val help = r?.meaning?.needsHelp == true && languageAi == null && helperAi != null
                        applyAnswer(task.id) { jev = r; jevDone = true; helpPending = help }
                        // Jev said the date needs more than it can choose: one call to the chat model.
                        if (help) {
                            val h = previewHelp(pend.text, r!!)
                            applyAnswer(task.id) { if (h != null) language = h; helpPending = false }
                        }
                    }
                    if (!pend.languageDone) launch {
                        val r = cached(LANGUAGE, pend.text) { languageAi!!.analyze(pend.text, _projects.value, LocalDateTime.now()) }.await()
                        applyAnswer(task.id) { language = r; languageDone = true }
                    }
                }
                finishAi(task.id)
            }
        }
        return task
    }

    /** Everything needed to re-decide a task while its AI answers arrive. */
    private inner class Pending(
        val text: String,
        val parsed: ParsedTask,
        val manual: ManualChoices,
        val fallbackToday: Boolean,
        var jev: AiResult?,
        var language: AiResult?,
        /** Non-null: create this as a habit done this many times a day. */
        val habitPerDay: Int?,
    ) {
        var jevDone = false
        var languageDone = false
        var helpPending = false
        var written: Task? = null

        fun toTask(base: Task): Task {
            val r = TaskResolver.resolve(
                text, parsed, manual, jev, language,
                offlineProject = AiProvider.offline.projectFor(text),
                fallbackToday = fallbackToday,
                now = LocalDateTime.now(),
            )
            return base.copy(
                title = r.title,
                due = r.due,
                hasTime = r.hasTime,
                recurrence = r.recurrence,
                priority = r.priority,
                project = ensureProject(r.project),
                labels = r.labels,
                reminder = r.reminder,
                aiPending = !(jevDone && languageDone) || helpPending,
            ).let { t ->
                if (habitPerDay == null) t
                else t.copy(
                    habit = true,
                    perDay = habitPerDay,
                    // A habit repeats; daily unless the text says otherwise.
                    recurrence = t.recurrence ?: com.eddigits.eddido.model.Recurrence(com.eddigits.eddido.model.RepeatUnit.DAY),
                    due = t.due ?: java.time.LocalDate.now().atStartOfDay(),
                )
            }
        }
    }

    private val pending = ConcurrentHashMap<Long, Pending>()

    private fun applyAnswer(id: Long, update: Pending.() -> Unit) {
        synchronized(lock) { applyAnswerLocked(id, update) }
    }

    private fun applyAnswerLocked(id: Long, update: Pending.() -> Unit) {
        val p = pending[id] ?: return
        val current = get(id)
        // Deleted, completed or edited by you since: the AI must not overwrite your change.
        if (current == null || current != p.written) {
            pending.remove(id); return
        }
        p.update()
        val next = p.toTask(current)
        p.written = if (next != current) upsert(next) else next
    }

    private fun finishAi(id: Long) {
        synchronized(lock) {
            pending.remove(id)
            get(id)?.takeIf { it.aiPending }?.let { upsert(it.copy(aiPending = false)) }
        }
    }

    // ── AI answers, cached per text so the live preview and the save share one call ──

    private class CacheEntry(val answer: Deferred<AiResult?>, val createdAt: Long)

    private val aiCache = ConcurrentHashMap<String, CacheEntry>()

    private fun key(kind: String, text: String) = "$kind|${text.trim().lowercase()}"

    /** Answers expire after two minutes, so "in 20 minutes" is never read against a stale clock. */
    private fun fresh(e: CacheEntry?) = e != null && System.currentTimeMillis() - e.createdAt < CACHE_MS

    private fun cached(kind: String, text: String, compute: suspend () -> AiResult?): Deferred<AiResult?> {
        val key = key(kind, text)
        if (aiCache.size > 200) aiCache.clear()
        val entry = aiCache.compute(key) { _, old ->
            if (fresh(old)) old else CacheEntry(
                scope.async(start = CoroutineStart.LAZY) {
                    runCatching { compute() }.getOrNull()
                        .also { if (it == null) aiCache.remove(key) } // failed: let the next attempt retry
                },
                System.currentTimeMillis(),
            )
        }!!
        entry.answer.start()
        return entry.answer
    }

    /** An answer that has already arrived, without waiting. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun answered(kind: String, text: String): AiResult? =
        aiCache[key(kind, text)]?.takeIf { fresh(it) && it.answer.isCompleted }?.let { runCatching { it.answer.getCompleted() }.getOrNull() }

    /** Jev's choices for the live chips (~0.4 s); null without a TypeSafe key. */
    suspend fun previewJev(text: String): AiResult? =
        jevAi?.let { ai -> cached(JEV, text) { ai.analyze(text.trim(), _projects.value, LocalDateTime.now()) }.await() }

    /**
     * Only when Jev itself said it needs help: the chat model fills in the title and timing.
     * What you typed explicitly (p1, #project, @label) and Jev's own reading still stand.
     */
    suspend fun previewHelp(text: String, jev: AiResult): AiResult? {
        val helper = helperAi ?: return null
        if (languageAi != null || jev.meaning?.needsHelp != true) return null
        val raw = cached(HELP, text) { helper.fillTiming(text.trim(), jev, LocalDateTime.now()) }.await() ?: return null
        val now = LocalDateTime.now()
        val base = JevReader.read(text.trim(), QuickAddParser.parse(text.trim(), now), jev, now)
        return JevReader.withHelp(raw, base, jev)
    }

    /** The language model's full reading for the live chips (~2–5 s); null without an OpenRouter key. */
    suspend fun previewLanguage(text: String): AiResult? =
        languageAi?.let { ai -> cached(LANGUAGE, text) { ai.analyze(text.trim(), _projects.value, LocalDateTime.now()) }.await() }

    /** Saves a task, new or changed, and returns it as it was saved. */
    fun upsert(task: Task): Task = put(task) { old -> SharedList.change(old, task) }

    /**
     * [steps] gives the task as it is kept, and what the shared list has to be told about it. Without
     * a shared list nothing is told, and connecting one brings it everything.
     */
    private fun put(task: Task, steps: (Task?) -> Pair<Task, List<JSONObject>>): Task {
        val connected = Cloud.isConnected(context)
        var told = false
        val kept = synchronized(lock) {
            val old = get(task.id)
            val (kept, new) = if (connected) steps(old) else task.copy(sid = old?.sid.orEmpty()) to emptyList()
            waiting = waiting + new
            told = new.isNotEmpty()
            _tasks.update { list -> list.filterNot { it.id == task.id } + kept }
            save()
            kept
        }
        ReminderScheduler.schedule(context, kept)
        if (told) Cloud.soon(context)
        return kept
    }

    fun delete(id: Long) {
        val connected = Cloud.isConnected(context)
        synchronized(lock) {
            val sid = get(id)?.sid.orEmpty()
            if (connected && sid.isNotEmpty()) waiting = waiting + SharedList.remove(sid)
            _tasks.update { list -> list.filterNot { it.id == id } }
            save()
        }
        ReminderScheduler.cancel(context, id, includeSnooze = true)
        Cloud.soon(context)
    }

    /** Takes a [delete] back. As a new one, since the shared list never takes back what is gone. */
    fun restore(task: Task): Task = upsert(task.copy(id = newId(), sid = ""))

    /** One for each, also when two are made at the same moment. */
    private fun newId(): Long = synchronized(lock) {
        var id = System.currentTimeMillis()
        while (get(id) != null) id++
        id
    }

    // The shared list.

    /** What is to be sent next, at most [most] steps. */
    fun waiting(most: Int): List<JSONObject> = synchronized(lock) { waiting.take(most) }

    /** Everything open here goes on the list that was just connected, and what is on it comes here. */
    fun onConnected() {
        synchronized(lock) {
            val (all, steps) = SharedList.connect(_tasks.value)
            _tasks.value = all
            waiting = steps
            save()
        }
    }

    /** What is here stays here. */
    fun onDisconnected() {
        synchronized(lock) {
            waiting = emptyList()
            save()
        }
        rescheduleAll()
    }

    /** Takes over the list's answer to [sent]. True when the list had no room for all of it. */
    fun merge(sent: List<JSONObject>, items: List<JSONObject>, gone: Set<String>, refused: Set<String>): Boolean {
        val before: Map<Long, Task>
        val m = synchronized(lock) {
            before = _tasks.value.associateBy { it.id }
            val m = SharedList.merge(_tasks.value, sent, waiting.drop(sent.size), items, gone, refused)
            if (sent.isNotEmpty() || m.waiting.isNotEmpty() || m.tasks != _tasks.value) {
                _tasks.value = m.tasks
                waiting = m.waiting
                _projects.update { known -> known + m.tasks.map { it.project }.distinct().filter { it !in known } }
                save()
            }
            m
        }
        m.removed.forEach {
            ReminderScheduler.cancel(context, it.id, includeSnooze = true)
            Notifications.dismiss(context, it.id)
        }
        m.tasks.forEach { t ->
            val old = before[t.id]
            if (old == t) return@forEach
            ReminderScheduler.schedule(context, t)
            if (t.completed && old?.completed == false) {
                ReminderScheduler.cancel(context, t.id, includeSnooze = true)
                Notifications.dismiss(context, t.id)
            }
        }
        catchUp()
        return m.full
    }

    /**
     * Brings up what should have come up while the phone was off, or before it heard of it: anything
     * between the last sign of life and now, and at most a day old.
     */
    fun catchUp() {
        val now = System.currentTimeMillis()
        val since = maxOf(Alerts.aliveAt(context), now - DAY)
        // One of this very minute is on its way by its own alarm.
        val missed = _tasks.value.filter { t ->
            val at = t.fireAt()?.toEpochMillis() ?: return@filter false
            at > since && at < now - MINUTE && !Alerts.hasRung(context, t, at) && !EddiStation.bringsUp(context, t)
        }
        Alerts.markAlive(context, now - MINUTE)
        missed.forEach { Alerts.ring(context, it) }
    }

    /**
     * Completing a repeating task moves it to its next date, as Todoist does.
     * Returns the updated task.
     */
    /**
     * One check-in for a habit today ("drank a glass of water"). When today's target is
     * met, the habit moves on to its next day, like completing a repeating task.
     */
    fun habitCheckIn(id: Long, delta: Int = 1): Task? {
        val t = get(id) ?: return null
        val today = java.time.LocalDate.now()
        val count = (t.doneOn(today) + delta).coerceIn(0, t.perDay)
        var updated = t.copy(habitLog = t.habitLog + (today.toString() to count))
        val due = updated.due
        val rec = updated.recurrence
        if (count >= t.perDay && due != null && rec != null && !due.toLocalDate().isAfter(today)) {
            var next = rec.next(due)
            while (!next.toLocalDate().isAfter(today)) next = rec.next(next)
            updated = updated.copy(due = next)
        }
        upsert(updated)
        return updated
    }

    fun complete(id: Long, done: Boolean = true): Task? {
        val found = get(id) ?: return null
        // Ticking a habit off in a list counts as meeting today's target.
        val t = if (done && found.habit) found.copy(habitLog = found.habitLog + (java.time.LocalDate.now().toString() to found.perDay)) else found
        val rec = t.recurrence
        val now = System.currentTimeMillis()
        val repeats = done && rec != null && t.due != null
        val updated = if (rec != null && done && t.due != null) {
            var next = rec.next(t.due)
            val now = LocalDateTime.now()
            // Skip occurrences already in the past (e.g. completing a week-old daily task).
            while (if (t.hasTime) !next.isAfter(now) else next.toLocalDate().isBefore(now.toLocalDate())) next = rec.next(next)
            t.copy(due = next)
        } else {
            t.copy(completed = done, completedAt = if (done) now else null)
        }
        // The shared list moves a repeating one on by itself, and only once if Eddi Station ticks it too.
        return if (repeats && !t.habit && found.sid.isNotEmpty()) put(updated) { updated.copy(sid = found.sid) to listOf(SharedList.tick(found.sid, now, SharedList.of(found))) }
        else upsert(updated)
    }

    /** Move an alarm/reminder [minutes] later without changing the task's date. */
    fun snooze(id: Long, minutes: Long) {
        val t = get(id) ?: return
        ReminderScheduler.scheduleAt(context, t, LocalDateTime.now().plusMinutes(minutes), snooze = true)
    }

    fun addProject(name: String) {
        ensureProject(name)
    }

    private fun ensureProject(name: String): String {
        val clean = name.trim().replaceFirstChar { it.uppercase() }
        val existing = _projects.value.firstOrNull { it.equals(clean, ignoreCase = true) }
        if (existing != null) return existing
        synchronized(lock) {
            _projects.update { it + clean }
            save()
        }
        return clean
    }

    fun rescheduleAll() {
        _tasks.value.forEach { ReminderScheduler.schedule(context, it) }
    }

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val o = JSONObject(file.readText())
            val arr = o.optJSONArray("tasks") ?: JSONArray()
            _tasks.value = (0 until arr.length()).mapNotNull { runCatching { Task.fromJson(arr.getJSONObject(it)) }.getOrNull() }
            o.optJSONArray("waiting")?.let { a -> waiting = (0 until a.length()).map { a.getJSONObject(it) } }
            o.optJSONArray("projects")?.let { a ->
                _projects.value = (DEFAULT_PROJECTS + (0 until a.length()).map { a.getString(it) }).distinct()
            }
        }
    }

    private fun save() {
        val o = JSONObject()
            .put("tasks", JSONArray(_tasks.value.map { it.toJson() }))
            .put("projects", JSONArray(_projects.value))
            .put("waiting", JSONArray(waiting))
        val tmp = File(file.parentFile, "tasks.json.tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(file)
    }

    companion object {
        private const val JEV = "jev"
        private const val LANGUAGE = "language"
        private const val HELP = "help"
        private const val CACHE_MS = 2 * 60_000L
        private const val MINUTE = 60_000L
        private const val DAY = 24 * 60 * MINUTE

        val DEFAULT_PROJECTS = listOf(Task.INBOX, "Personal", "Work", "Shopping", "Health", "Finance", "Home", "Study")

        @Volatile private var instance: TaskRepository? = null

        fun get(context: Context): TaskRepository =
            instance ?: synchronized(this) { instance ?: TaskRepository(context.applicationContext).also { instance = it } }
    }
}
