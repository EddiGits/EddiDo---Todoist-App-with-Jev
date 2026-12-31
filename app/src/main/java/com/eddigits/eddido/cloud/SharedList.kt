package com.eddigits.eddido.cloud

import com.eddigits.eddido.model.Recurrence
import com.eddigits.eddido.model.ReminderKind
import com.eddigits.eddido.model.RepeatUnit
import com.eddigits.eddido.model.Task
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** What a task looks like on the shared list, which Eddi Station and Claude see too. */
data class SharedItem(
    val title: String,
    /** The moment it comes up, or else only its [day], as "2030-01-31". */
    val at: Long? = null,
    val day: String? = null,
    val repeat: Recurrence? = null,
    val priority: Int = 4,
    val project: String = "",
    val labels: List<String> = emptyList(),
    val note: String = "",
    /** popup, alarm or none; only of use with a time. */
    val ring: String = POPUP,
    val done: Long? = null,
) {
    companion object {
        const val POPUP = "popup"
        const val ALARM = "alarm"
        const val NONE = "none"
    }
}

/**
 * The rules by which the tasks here and the shared list become one again, without anything of Android.
 *
 * Every change here is written down as a small step ("edit: priority 1") and waits until the list has
 * it. The list takes the steps of everybody one after the other, so two sides that change different
 * things of a task both get their way. What a task holds beyond the list stays on this phone.
 */
object SharedList {
    const val MAX_TITLE = 200
    const val MAX_NOTE = 2000
    private const val MAX_PROJECT = 60
    private const val MAX_LABEL = 40
    private const val MAX_LABELS = 20

    fun newSid(): String = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** Habits have a count and a history that the list doesn't know, so they stay on this phone. */
    fun belongs(task: Task): Boolean = !task.habit

    // A task as the list has it, and back.

    fun of(task: Task, zone: ZoneId = ZoneId.systemDefault()): SharedItem {
        val at = task.due?.takeIf { task.hasTime }?.atZone(zone)?.toInstant()?.toEpochMilli()
        return SharedItem(
            title = line(task.title, MAX_TITLE).ifEmpty { "Task" },
            at = at,
            day = task.due?.takeIf { !task.hasTime }?.toLocalDate()?.toString(),
            repeat = task.recurrence?.takeIf { task.due != null }?.let { r ->
                Recurrence(r.unit, r.interval.coerceIn(1, 1000), if (r.unit == RepeatUnit.WEEK) r.days else emptySet())
            },
            priority = task.priority.takeIf { it in 1..3 } ?: 4,
            project = if (task.project == Task.INBOX) "" else line(task.project, MAX_PROJECT),
            labels = task.labels.map { line(it, MAX_LABEL) }.filter { it.isNotEmpty() }.distinct().take(MAX_LABELS),
            note = lines(task.description, MAX_NOTE),
            ring = when {
                at == null || task.reminder == ReminderKind.NOTIFY -> SharedItem.POPUP
                task.reminder == ReminderKind.ALARM -> SharedItem.ALARM
                else -> SharedItem.NONE
            },
            done = if (task.completed) task.completedAt ?: task.createdAt else null,
        )
    }

    fun read(o: JSONObject): SharedItem = SharedItem(
        title = o.getString("title"),
        at = o.optLong("at").takeIf { it > 0 },
        day = o.optString("day").takeIf { d -> d.isNotEmpty() && runCatching { LocalDate.parse(d) }.isSuccess },
        repeat = o.optJSONObject("repeat")?.let(::repeatOf),
        priority = o.optInt("priority", 4).takeIf { it in 1..3 } ?: 4,
        project = o.optString("project"),
        labels = o.optJSONArray("labels")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
        note = o.optString("note"),
        ring = o.optString("ring").ifEmpty { SharedItem.POPUP },
        done = o.optLong("done").takeIf { it > 0 },
    )

    private fun repeatOf(o: JSONObject): Recurrence? = runCatching {
        val days = o.optJSONArray("days")?.let { a -> (0 until a.length()).map { dayOf(a.getString(it)) }.toSet() }
        Recurrence(RepeatUnit.valueOf(o.getString("unit").uppercase()), o.optInt("every", 1).coerceAtLeast(1), days.orEmpty())
    }.getOrNull()

    private fun repeatJson(r: Recurrence): JSONObject = JSONObject().put("unit", r.unit.name.lowercase()).put("every", r.interval).also { o ->
        if (r.days.isNotEmpty()) o.put("days", JSONArray(r.days.sorted().map { it.name.take(3).lowercase() }))
    }

    private fun dayOf(short: String): DayOfWeek = DayOfWeek.entries.first { it.name.startsWith(short.uppercase()) }

    /** The parts of an item that are changed one by one. The time, the day and the repeat go together. */
    private val PARTS: Map<String, (SharedItem) -> Any?> = mapOf(
        "title" to { it.title }, "when" to { Triple(it.at, it.day, it.repeat) }, "priority" to { it.priority },
        "project" to { it.project }, "labels" to { it.labels }, "note" to { it.note }, "ring" to { it.ring },
    )

    private fun put(o: JSONObject, i: SharedItem, parts: Set<String>): JSONObject {
        if ("title" in parts) o.put("title", i.title)
        if ("when" in parts) {
            o.put("at", i.at ?: JSONObject.NULL).put("day", i.day ?: JSONObject.NULL)
            o.put("repeat", i.repeat?.let(::repeatJson) ?: JSONObject.NULL)
        }
        if ("priority" in parts) o.put("priority", i.priority)
        if ("project" in parts) o.put("project", i.project)
        if ("labels" in parts) o.put("labels", JSONArray(i.labels))
        if ("note" in parts) o.put("note", i.note)
        if ("ring" in parts) o.put("ring", i.ring)
        return o
    }

    /** Which parts a waiting step is about; a tick also moves one that repeats. */
    private fun partsOf(step: JSONObject): Set<String> = when (step.optString("do")) {
        "edit" -> PARTS.keys.filter { if (it == "when") step.has("at") else step.has(it) }.toSet()
        "tick", "untick" -> setOf("done", "when")
        else -> emptySet()
    }

    // Steps.

    fun add(task: Task, zone: ZoneId = ZoneId.systemDefault()): JSONObject {
        val i = of(task, zone)
        return put(JSONObject().put("do", "add").put("id", task.sid), i, PARTS.keys).also { o -> i.done?.let { o.put("done", it) } }
    }

    fun remove(sid: String): JSONObject = JSONObject().put("do", "remove").put("id", sid)

    /** For one that repeats, [was] is what was ticked, so that two apps never move it on twice. */
    fun tick(sid: String, done: Long, was: SharedItem? = null): JSONObject =
        JSONObject().put("do", "tick").put("id", sid).put("done", done).also { o -> was?.let { o.put("was", it.at ?: it.day) } }

    /** The steps from [old] to [new], and [new] as it is kept here. Nothing to send for what isn't on the list. */
    fun change(old: Task?, new: Task, zone: ZoneId = ZoneId.systemDefault()): Pair<Task, List<JSONObject>> {
        if (!belongs(new)) {
            val left = new.sid.ifEmpty { old?.sid.orEmpty() }
            return new.copy(sid = "") to if (left.isEmpty()) emptyList() else listOf(remove(left))
        }
        if (old == null || old.sid.isEmpty()) {
            val task = new.copy(sid = newSid())
            return task to listOf(add(task, zone))
        }
        val task = new.copy(sid = old.sid)
        val a = of(old, zone)
        val b = of(task, zone)
        val steps = mutableListOf<JSONObject>()
        val parts = PARTS.filterValues { it(a) != it(b) }.keys
        if (parts.isNotEmpty()) steps += put(JSONObject().put("do", "edit").put("id", task.sid), b, parts)
        if (a.done == null && b.done != null) steps += tick(task.sid, b.done)
        if (a.done != null && b.done == null) steps += JSONObject().put("do", "untick").put("id", task.sid)
        return task to steps
    }

    /** What puts everything here on a list that was just connected. What was there before is brought up to how it is here. */
    fun connect(tasks: List<Task>, zone: ZoneId = ZoneId.systemDefault()): Pair<List<Task>, List<JSONObject>> {
        val steps = mutableListOf<JSONObject>()
        val all = tasks.map { t ->
            if (!belongs(t) || t.completed && t.sid.isEmpty()) return@map t
            val task = if (t.sid.isEmpty()) t.copy(sid = newSid()) else t
            steps += add(task, zone)
            if (t.sid.isNotEmpty()) {
                steps += put(JSONObject().put("do", "edit").put("id", task.sid), of(task, zone), PARTS.keys)
                if (task.completed) steps += tick(task.sid, of(task, zone).done!!)
            }
            task
        }
        return all to steps
    }

    // The way back.

    data class Merged(
        val tasks: List<Task>,
        val waiting: List<JSONObject>,
        /** What someone else took off the list. */
        val removed: List<Task>,
        /** The list had no room for everything; it stays here and is tried again. */
        val full: Boolean,
    )

    /**
     * [items], [gone] and [refused] are the list's answer to [sent]; [since] was changed here meanwhile.
     * Nothing that is open here is ever dropped, unless someone else took it off the list.
     */
    fun merge(
        tasks: List<Task>, sent: List<JSONObject>, since: List<JSONObject>,
        items: List<JSONObject>, gone: Set<String>, refused: Set<String>, zone: ZoneId = ZoneId.systemDefault(), now: Long = System.currentTimeMillis(),
    ): Merged {
        val waiting = since.toMutableList()
        val here = tasks.filter { it.sid.isNotEmpty() }.associateBy { it.sid }
        val steps = since.groupBy { it.optString("id") }
        fun has(sid: String, vararg what: String) = steps[sid].orEmpty().any { it.optString("do") in what }
        val ids = tasks.map { it.id }.toMutableSet()
        val merged = mutableMapOf<String, Task>()
        val new = mutableListOf<Task>()

        for (o in items) {
            val sid = o.getString("id")
            if (has(sid, "remove")) continue
            val item = read(o)
            val task = here[sid]
            if (task == null) new += toTask(item, sid, idFor(sid, ids), now, zone)
            else merged[sid] = overlay(task, item, steps[sid].orEmpty().flatMap(::partsOf).toSet(), zone)
        }

        val removed = mutableListOf<Task>()
        val kept = tasks.mapNotNull { task ->
            val sid = task.sid
            when {
                sid.isEmpty() -> task
                sid in merged -> merged[sid]
                has(sid, "add") -> task
                sid in gone ->
                    // Taken off elsewhere while it was changed here: the change wins, as a new item.
                    if (!task.completed && (sent + since).any { it.optString("id") == sid && it.optString("do") == "edit" }) {
                        waiting.removeAll { it.optString("id") == sid }
                        task.copy(sid = newSid()).also { waiting += add(it, zone) }
                    } else null.also { removed += task }
                // The list drops what was done long ago; here it stays.
                task.completed -> task.copy(sid = "")
                // The list was full, or was started afresh.
                else -> task.also { waiting += add(it, zone) }
            }
        }
        return Merged(kept + new, waiting, removed, full = refused.any { it in here })
    }

    private fun toTask(i: SharedItem, sid: String, id: Long, now: Long, zone: ZoneId): Task =
        overlay(Task(id = id, title = i.title, createdAt = now, sid = sid), i, emptySet(), zone)

    /** [task] with what the list says differently, but for the [mine] parts that still wait to go there. */
    private fun overlay(task: Task, item: SharedItem, mine: Set<String>, zone: ZoneId): Task {
        val own = of(task, zone)
        var t = task
        fun differs(part: String) = part !in mine && PARTS.getValue(part).let { it(own) != it(item) }
        if (differs("title")) t = t.copy(title = item.title)
        if (differs("note")) t = t.copy(description = item.note)
        if (differs("priority")) t = t.copy(priority = item.priority)
        if (differs("project")) t = t.copy(project = item.project.ifEmpty { Task.INBOX })
        if (differs("labels")) t = t.copy(labels = item.labels)
        if (differs("when")) t = t.copy(due = dueOf(item, zone), hasTime = item.at != null, recurrence = item.repeat)
        if ((differs("when") || differs("ring")) && item.at != null) t = t.copy(
            reminder = when (item.ring) {
                SharedItem.ALARM -> ReminderKind.ALARM
                SharedItem.NONE -> ReminderKind.NONE
                else -> ReminderKind.NOTIFY
            },
        )
        if (differs("when") && item.at == null) t = t.copy(reminder = ReminderKind.NONE)
        if ("done" !in mine && (own.done == null) != (item.done == null)) t = t.copy(completed = item.done != null, completedAt = item.done)
        return t
    }

    private fun dueOf(i: SharedItem, zone: ZoneId): LocalDateTime? =
        i.at?.let { LocalDateTime.ofInstant(Instant.ofEpochMilli(it), zone) } ?: i.day?.let { LocalDate.parse(it).atStartOfDay() }

    /** The same number on each start, which alarms and notifications are kept by. */
    private fun idFor(sid: String, taken: MutableSet<Long>): Long {
        var id = MessageDigest.getInstance("SHA-256").digest(sid.toByteArray()).take(6).fold(0L) { n, b -> n shl 8 or (b.toLong() and 0xff) } or (1L shl 48)
        while (!taken.add(id)) id++
        return id
    }

    // As the list itself tidies what it gets; otherwise a text would seem changed on its way back.

    private fun line(text: String, max: Int): String = cut(text.replace(Regex("[\\p{Cc}\\s]+"), " ").trim(), max)

    private fun lines(text: String, max: Int): String =
        cut(text.replace(Regex("\r\n?"), "\n").replace(Regex("[\\p{Cc}&&[^\n]]"), " ").trim(), max)

    private fun cut(text: String, max: Int): String =
        if (text.codePointCount(0, text.length) <= max) text else text.substring(0, text.offsetByCodePoints(0, max - 1)).trimEnd() + "…"
}
