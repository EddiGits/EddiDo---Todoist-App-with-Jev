package com.eddigits.eddido.cloud

import com.eddigits.eddido.model.Recurrence
import com.eddigits.eddido.model.ReminderKind
import com.eddigits.eddido.model.RepeatUnit
import com.eddigits.eddido.model.Task
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class SharedListTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val six = LocalDateTime.of(2030, 1, 31, 18, 0)
    private fun ms(t: LocalDateTime) = t.atZone(zone).toInstant().toEpochMilli()

    private val rent = Task(
        id = 7, title = "Pay rent", description = "By transfer\nto Anna", due = six, hasTime = true, priority = 1, project = "Home", labels = listOf("bank"),
        recurrence = Recurrence(RepeatUnit.WEEK, 1, Recurrence.WEEKEND), reminder = ReminderKind.ALARM, createdAt = 1, sourceText = "pay rent", sid = "rent",
    )

    private fun item(json: String) = JSONObject(json.replace('\'', '"'))
    private fun merge(
        tasks: List<Task>, items: List<JSONObject>, sent: List<JSONObject> = emptyList(), since: List<JSONObject> = emptyList(),
        gone: Set<String> = emptySet(), refused: Set<String> = emptySet(),
    ) = SharedList.merge(tasks, sent, since, items, gone, refused, zone, now = 5)

    /** What the list keeps of a step "add". */
    private fun kept(add: JSONObject) = JSONObject(add.toString()).apply {
        remove("do")
        keys().asSequence().toList().filter { isNull(it) || opt(it) == "" || optJSONArray(it)?.length() == 0 }.forEach { remove(it) }
        if (optInt("priority") == 4) remove("priority")
        if (optString("ring") == "popup") remove("ring")
    }

    @Test fun everythingComesBackAsItWas() {
        for (t in listOf(
            rent, Task(1, "Buy milk", sid = "milk", createdAt = 1), rent.copy(hasTime = false, due = six.toLocalDate().atStartOfDay(), reminder = ReminderKind.NONE),
            rent.copy(reminder = ReminderKind.NONE), rent.copy(reminder = ReminderKind.NOTIFY, recurrence = Recurrence(RepeatUnit.HOUR, 2)), rent.copy(completed = true, completedAt = 9, recurrence = null),
        )) {
            assertEquals(listOf(t), merge(listOf(t), listOf(kept(SharedList.add(t, zone)))).tasks)
            // And on a phone that never saw it.
            val new = merge(emptyList(), listOf(kept(SharedList.add(t, zone)))).tasks.single()
            assertEquals(t.copy(id = new.id, createdAt = 5, sourceText = ""), new)
        }
    }

    @Test fun aLongTextIsNotCutHereWhenTheListCutsIt() {
        val long = Task(1, "\u0b85".repeat(300), description = "x".repeat(5000), sid = "long", createdAt = 1)
        val sent = SharedList.add(long, zone)
        assertEquals(200, sent.getString("title").length)
        assertEquals(listOf(long), merge(listOf(long), listOf(kept(sent))).tasks)
    }

    @Test fun onlyWhatWasChangedIsSent() {
        val (_, none) = SharedList.change(rent, rent.copy(aiPending = true), zone)
        assertTrue(none.isEmpty())
        val (_, one) = SharedList.change(rent, rent.copy(priority = 2), zone)
        assertEquals("{'do':'edit','id':'rent','priority':2}".replace('\'', '"').let(::JSONObject).toString(), one.single().toString())
        // The time and the repeat go together, or the list would drop the repeat.
        val (_, moved) = SharedList.change(rent, rent.copy(due = six.plusDays(1)), zone)
        assertEquals(setOf("do", "id", "at", "day", "repeat"), moved.single().keySet())
        val (_, ticked) = SharedList.change(rent, rent.copy(completed = true, completedAt = 9, title = "Rent"), zone)
        assertEquals(listOf("edit", "tick"), ticked.map { it.getString("do") })
        assertEquals("untick", SharedList.change(rent.copy(completed = true, completedAt = 9), rent, zone).second.single().getString("do"))
    }

    @Test fun aNewTaskGetsItsPlaceAndAHabitLeavesIt() {
        val (task, add) = SharedList.change(null, rent.copy(sid = ""), zone)
        assertTrue(Regex("[\\w-]{4,40}").matches(task.sid))
        assertEquals(task.sid, add.single().getString("id"))
        val (habit, gone) = SharedList.change(rent, rent.copy(habit = true), zone)
        assertEquals("" to "remove", habit.sid to gone.single().getString("do"))
        assertTrue(SharedList.change(habit, habit.copy(perDay = 3), zone).second.isEmpty())
    }

    @Test fun bothSidesOfATaskKeepTheirChange() {
        // Here the priority was changed and still waits; there Claude changed the title and the time.
        val mine = rent.copy(priority = 3)
        val since = SharedList.change(rent, mine, zone).second
        val there = kept(SharedList.add(rent, zone)).put("title", "Pay the rent").put("at", ms(six.plusHours(1)))
        assertEquals(mine.copy(title = "Pay the rent", due = six.plusHours(1)), merge(listOf(mine), listOf(there), since = since).tasks.single())
    }

    @Test fun aTickHereIsNotTakenBackByAnOlderList() {
        val done = rent.copy(recurrence = null, completed = true, completedAt = 9)
        val old = kept(SharedList.add(rent.copy(recurrence = null), zone))
        assertEquals(listOf(done), merge(listOf(done), listOf(old), since = listOf(SharedList.tick("rent", 9))).tasks)
        assertFalse(merge(listOf(done), listOf(old)).tasks.single().completed)
    }

    @Test fun whatIsTakenOffElsewhereGoesHereToo() {
        val m = merge(listOf(rent, rent.copy(id = 8, sid = "other")), listOf(kept(SharedList.add(rent.copy(sid = "other"), zone))), gone = setOf("rent"))
        assertEquals(listOf(8L), m.tasks.map { it.id })
        assertEquals(listOf(rent), m.removed)
    }

    @Test fun aChangeWinsOverARemovalElsewhere() {
        val mine = rent.copy(title = "Pay the new rent")
        for (asSent in listOf(true, false)) {
            val steps = SharedList.change(rent, mine, zone).second
            val m = merge(listOf(mine), emptyList(), sent = steps.takeIf { asSent }.orEmpty(), since = steps.takeUnless { asSent }.orEmpty(), gone = setOf("rent"))
            val back = m.tasks.single()
            assertEquals(mine.copy(sid = back.sid), back)
            assertNotEquals("rent", back.sid)
            assertEquals(listOf("add" to back.sid), m.waiting.map { it.getString("do") to it.getString("id") })
        }
    }

    @Test fun nothingOpenIsLostWhenTheListIsFullOrStartsAfresh() {
        val add = SharedList.add(rent, zone)
        val full = merge(listOf(rent), emptyList(), sent = listOf(add), refused = setOf("rent"))
        assertTrue(full.full)
        val fresh = merge(listOf(rent), emptyList())
        assertFalse(fresh.full)
        for (m in listOf(full, fresh)) {
            assertEquals(listOf(rent), m.tasks)
            assertEquals("add", m.waiting.single().getString("do"))
        }
        // Not sent yet: it just waits, and isn't sent twice.
        val waits = merge(listOf(rent), emptyList(), since = listOf(add))
        assertEquals(listOf(rent) to 1, waits.tasks to waits.waiting.size)
    }

    @Test fun whatWasDoneLongAgoStaysHere() {
        val done = rent.copy(completed = true, completedAt = 9)
        val m = merge(listOf(done), emptyList())
        assertEquals(listOf(done.copy(sid = "")), m.tasks)
        assertTrue(m.waiting.isEmpty())
    }

    @Test fun removedHereDoesNotComeBack() {
        val m = merge(emptyList(), listOf(kept(SharedList.add(rent, zone))), since = listOf(SharedList.remove("rent")))
        assertTrue(m.tasks.isEmpty())
        assertEquals(1, m.waiting.size)
    }

    @Test fun whatOnlyThisPhoneHasIsLeftAlone() {
        val habit = Task(3, "Drink water", habit = true, perDay = 8, habitLog = mapOf("2030-01-01" to 4), createdAt = 1)
        assertEquals(listOf(habit), merge(listOf(habit), emptyList()).tasks)
    }

    @Test fun anItemOfEddiStationOrClaudeBecomesATask() {
        val m = merge(emptyList(), listOf(item("{'id':'call','title':'Call Anna','at':${ms(six)}}"), item("{'id':'milk','title':'Milk'}"), item("{'id':'done','title':'Old','done':77}")))
        val (call, milk, done) = m.tasks
        assertEquals(Triple(six, true, ReminderKind.NOTIFY), Triple(call.due, call.hasTime, call.reminder))
        assertNull(milk.due)
        assertEquals(true to 77L, done.completed to done.completedAt)
        assertEquals(3, m.tasks.map { it.id }.toSet().size)
        assertTrue(m.tasks.all { it.id > 0 })
        // The same one has the same number after each start, for its alarm.
        assertEquals(call.id, merge(emptyList(), listOf(item("{'id':'call','title':'Call Anna'}"))).tasks.single().id)
    }

    @Test fun aTimeTakenOffElsewhereTakesTheReminderAlong() {
        val m = merge(listOf(rent), listOf(item("{'id':'rent','title':'Pay rent','ring':'alarm','priority':1,'project':'Home','labels':['bank'],'note':'By transfer\\nto Anna'}")))
        assertEquals(rent.copy(due = null, hasTime = false, recurrence = null, reminder = ReminderKind.NONE), m.tasks.single())
    }

    @Test fun oddItemsDoNoHarm() {
        val t = merge(emptyList(), listOf(item("{'id':'odd','title':'Odd','day':'2030-02-31','repeat':{'unit':'moon'},'priority':9,'ring':'loud','at':0}"))).tasks.single()
        assertEquals(Task(t.id, "Odd", sid = "odd", createdAt = 5), t)
    }

    @Test fun connectingBringsEverythingAlong() {
        val new = Task(1, "New", createdAt = 1)
        val done = Task(2, "Done before", completed = true, completedAt = 3, createdAt = 1)
        val habit = Task(3, "Water", habit = true, createdAt = 1)
        val (all, steps) = SharedList.connect(listOf(new, done, habit, rent), zone)
        assertEquals(listOf(true, false, false, true), all.map { it.sid.isNotEmpty() })
        // One that was on the list before is brought up to how it is here.
        assertEquals(listOf("add", "add", "edit"), steps.map { it.getString("do") })
    }

    @Test fun aTickOfARepeatingOneSaysWhichOneItMeant() {
        assertEquals(ms(six), SharedList.tick("rent", 9, SharedList.of(rent, zone)).getLong("was"))
        assertEquals("2030-01-31", SharedList.tick("rent", 9, SharedList.of(rent.copy(hasTime = false), zone)).getString("was"))
    }
}
