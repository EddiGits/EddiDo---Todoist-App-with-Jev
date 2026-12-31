package com.eddigits.eddido.cloud

import com.eddigits.eddido.alarm.PopActivity
import com.eddigits.eddido.model.ReminderKind
import com.eddigits.eddido.model.Task
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class CloudTest {
    @Test fun theTopicIsTheOneOfEddiStation() {
        // The made-up pair of Eddi Station's own test.
        val key = "BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc"
        assertEquals("popup-dacadfa9801317caec37250285aa4a2431226afb", Cloud.topic(key))
    }

    @Test fun anAddressIsTakenAsPeopleTypeIt() {
        assertEquals("https://list.example.workers.dev", Cloud.homeOf(" List.example.workers.dev/ "))
        assertEquals("https://list.example.workers.dev", Cloud.homeOf("https://list.example.workers.dev/mcp"))
        for (bad in listOf("", "list", "http://list.example.dev", "https://a@b.example", "list.example.dev:80")) assertNull(bad, Cloud.homeOf(bad))
    }

    @Test fun anOlderListIsLeftAlone() {
        assertNull(Cloud.wrong(Cloud.Answer(200, """{"items":[],"gone":[],"refused":[]}""")))
        // It would drop the projects and repeats without a word.
        assertNotNull(Cloud.wrong(Cloud.Answer(200, """{"items":[]}""")))
        assertNotNull(Cloud.wrong(Cloud.Answer(200, "<html>")))
        assertNull(Cloud.wrong(Cloud.Answer(200, """{"ok":true}"""), isList = false))
        assertEquals("Too many pop-ups; try again later", Cloud.wrong(Cloud.Answer(429, """{"error":"Too many pop-ups; try again later"}""")))
        assertEquals("The list answered with error 500", Cloud.wrong(Cloud.Answer(500, "")))
        assertTrue("code" in Cloud.wrong(Cloud.Answer(401, """{"error":"Sign in first"}"""))!!)
    }

    @Test fun onlyNewsOfOthersIsFetched() {
        assertTrue(PushService.isNews(mapOf("list" to "changed", "by" to "claude")))
        assertTrue(PushService.isNews(mapOf("list" to "changed")))
        assertFalse(PushService.isNews(mapOf("list" to "changed", "by" to "eddido")))
        assertFalse(PushService.isNews(mapOf("popup" to "x")))
    }

    @Test fun longNotesGoInSeveralRequests() {
        val long = List(100) { SharedList.add(Task(it + 1L, "Call $it", description = "அ".repeat(3000), sid = "task-$it")) }
        val first = Cloud.fitting(long)
        assertTrue(first.size in 2..99)
        assertTrue(first.sumOf { it.toString().toByteArray().size } <= 100_000)
        assertEquals(long.take(first.size), first)
        assertEquals("short ones all fit", 300, Cloud.fitting(List(300) { SharedList.add(Task(it + 1L, "Call $it", sid = "task-$it")) }).size)
        assertEquals(emptyList<Any>(), Cloud.fitting(emptyList()))
    }

    /** Never both, and never neither: who brings up what, with each version of Eddi Station. */
    @Test fun oneOfTheTwoAppsBringsUpAReminder() {
        val plain = Task(1, "Call", due = LocalDateTime.now(), hasTime = true, reminder = ReminderKind.NOTIFY, sid = "call")
        fun leaves(t: Task = plain, connected: Boolean = true, here: Boolean = true, asks: Boolean = false) = EddiStation.leaves(t, connected, here, asks)
        assertTrue(leaves())
        assertFalse(leaves(asks = true))
        assertFalse(leaves(here = false))
        assertFalse(leaves(connected = false))
        assertFalse("not on the list, so Eddi Station can't know it", leaves(plain.copy(sid = "")))
        assertFalse("only EddiDo rings like an alarm", leaves(plain.copy(reminder = ReminderKind.ALARM)))
    }

    @Test fun aPopUpSaysWhatItIsAbout() {
        val t = Task(4, "Call Anna", description = "About the trip", due = LocalDateTime.of(2030, 1, 31, 18, 5), hasTime = true, project = "Personal")
        val pop = PopActivity.popOf(t)
        assertEquals("6:05 PM" to "Personal\nAbout the trip", pop.time to pop.detail)
        assertEquals("" to "", PopActivity.popOf(Task(5, "Milk")).run { time to detail })
    }
}
