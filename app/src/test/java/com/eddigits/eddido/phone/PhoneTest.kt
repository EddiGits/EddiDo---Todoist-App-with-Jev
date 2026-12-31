package com.eddigits.eddido.phone

import android.app.Activity
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.eddigits.eddido.MainActivity
import com.eddigits.eddido.alarm.ActionReceiver
import com.eddigits.eddido.alarm.Alerts
import com.eddigits.eddido.alarm.PopActivity
import com.eddigits.eddido.cloud.Cloud
import com.eddigits.eddido.cloud.Secrets
import com.eddigits.eddido.data.AppStore
import com.eddigits.eddido.data.TaskRepository
import com.eddigits.eddido.model.Recurrence
import com.eddigits.eddido.model.ReminderKind
import com.eddigits.eddido.model.RepeatUnit
import com.eddigits.eddido.model.Task
import com.eddigits.eddido.ui.SettingsContent
import com.eddigits.eddido.ui.theme.EddiDoTheme
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSettings
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The app as it runs on a phone, with made-up tasks. Its pictures go to app/build/preview. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h720dp-night-xhdpi")
class PhoneTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val repo: TaskRepository get() = TaskRepository.get(app)
    private val screens = mutableListOf<ActivityController<out Activity>>()
    private val soon: LocalDateTime = LocalDateTime.now().plusHours(2).withSecond(0).withNano(0)

    /** Each test has a phone of its own, so nothing of the last one may stay in memory. */
    @After fun close() {
        screens.forEach { it.pause().stop().destroy() }
        settle()
        listOf(TaskRepository::class.java, AppStore::class.java, Secrets::class.java).forEach { c ->
            c.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        }
    }

    private fun settle(ms: Long = 300) {
        val until = System.nanoTime() + ms * 1_000_000
        do {
            Thread.sleep(10)
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
        } while (System.nanoTime() < until)
    }

    private fun <A : Activity> open(kind: Class<A>, intent: Intent = Intent(app, kind)): A =
        Robolectric.buildActivity(kind, intent).also { screens += it }.setup().get().also { settle() }

    private fun picture(activity: Activity, name: String) {
        val view = activity.findViewById<android.view.View>(android.R.id.content)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File("build/preview").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val first = bitmap.getPixel(0, 0)
        assertTrue("there is something on $name", (0 until bitmap.height step 4).any { y -> (0 until bitmap.width step 4).any { x -> bitmap.getPixel(x, y) != first } })
    }

    private fun screen(name: String, content: @Composable () -> Unit) {
        val activity = open(ComponentActivity::class.java)
        activity.setContent { EddiDoTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, content = content) } }
        settle()
        picture(activity, name)
    }

    private fun task(title: String, reminder: ReminderKind = ReminderKind.NOTIFY, repeats: Boolean = false) = repo.upsert(
        Task(id = 100L + title.length, title = title, due = soon, hasTime = true, reminder = reminder, recurrence = if (repeats) Recurrence(RepeatUnit.DAY) else null),
    )

    @Test fun theAppOpensWithItsTasks() {
        task("Water the plants")
        task("Pay the piano teacher", repeats = true)
        val activity = open(MainActivity::class.java)
        assertFalse(activity.isFinishing)
        picture(activity, "home")
    }

    @Test fun aTaskWithATimeSetsOneAlarm() {
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val t = task("Water the plants")
        assertEquals(1, alarms.scheduledAlarms.size)
        repo.upsert(t.copy(title = "Water them"))
        assertEquals("a change doesn't add one", 1, alarms.scheduledAlarms.size)
        repo.complete(t.id)
        assertEquals(0, alarms.scheduledAlarms.size)
    }

    @Test fun aReminderPopsUpAndIsAnswered() {
        ShadowSettings.setCanDrawOverlays(true)
        val t = task("Water the plants")
        Alerts.ring(app, t)
        val asked = shadowOf(app).nextStartedActivity
        assertEquals(PopActivity::class.java.name, asked.component?.className)
        val pop = open(PopActivity::class.java, asked)
        picture(pop, "pop-up")
        ActionReceiver.handle(app, t.id, ActionReceiver.ACTION_DONE)
        settle()
        assertTrue("the pop-up closes", pop.isFinishing)
        assertTrue(repo.get(t.id)!!.completed)
    }

    @Test fun withoutTheOkayItIsANotification() {
        ShadowSettings.setCanDrawOverlays(false)
        Alerts.ring(app, task("Water the plants"))
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(1, shadowOf(app.getSystemService(NotificationManager::class.java)).size())
    }

    @Test fun aRepeatingOneMovesOnWhenItRings() {
        val t = task("Take the bins out", repeats = true)
        Alerts.ring(app, t)
        assertEquals(soon.plusDays(1), repo.get(t.id)!!.due)
        ActionReceiver.handle(app, t.id, ActionReceiver.ACTION_DONE)
        assertEquals("Done doesn't skip a day", soon.plusDays(1), repo.get(t.id)!!.due)
    }

    @Test fun theSettingsHaveTheirScreens() {
        screen("settings") { settings(null, null) }
        screen("settings-connected") { settings("list.example.dev", null) }
        screen("settings-trouble") { settings("list.example.dev", "No connection just now. Your changes wait on this phone.") }
    }

    @Composable
    private fun settings(connectedTo: String?, problem: String?) = SettingsContent(
        connectedTo, problem, offersCode = false, popsUp = connectedTo != null, hasJev = false, hasOpenRouter = false, version = "3.0.0",
        onConnect = { _, _ -> null }, onSync = {}, onDisconnect = {}, onAllowPopups = {}, onSend = { _, _ -> null }, onJevKey = {}, onOpenRouterKey = {},
    )

    /** From here to the list and back, with a list that is played by this test. */
    @Test fun theListOfOthersComesHereAndMineGoesThere() {
        val asked = mutableListOf<JSONObject>()
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            runCatching {
                while (true) server.accept().use { s ->
                    val input = s.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                    val size = Regex("(?i)content-length: (\\d+)").find(head)!!.groupValues[1].toInt()
                    val body = ByteArray(size).also { var at = 0; while (at < size) at += input.read(it, at, size - at) }
                    val o = JSONObject(String(body)).also { asked += it }
                    // It keeps what was added, and has one that Claude put there.
                    val items = JSONArray().put(JSONObject().put("id", "from-claude").put("title", "Call the dentist").put("at", System.currentTimeMillis() + 3_600_000))
                    asked.flatMap { a -> a.getJSONArray("changes").let { c -> (0 until c.length()).map { c.getJSONObject(it) } } }
                        .filter { it.getString("do") == "add" }.forEach { c -> items.put(JSONObject(c.toString()).apply { remove("do") }) }
                    assertEquals("eddido", o.getString("app"))
                    val answer = JSONObject().put("items", items).put("gone", JSONArray()).put("refused", JSONArray()).toString().toByteArray()
                    s.getOutputStream().run {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${answer.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(answer)
                        flush()
                    }
                }
            }
        }
        // There is no key store here, so the key goes where an opened one is kept.
        @Suppress("UNCHECKED_CAST")
        val opened = Secrets::class.java.getDeclaredField("opened").apply { isAccessible = true }.get(Secrets.get(app)) as MutableMap<String, String>
        opened["list_key"] = "BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc"
        opened["list_address"] = "http://127.0.0.1:${server.localPort}"
        try {
            val mine = task("Water the plants")
            assertTrue(mine.sid.isNotEmpty())
            assertTrue(runBlocking { Cloud.sync(app) })
            assertNull(Cloud.problem.value)
            assertEquals(setOf("Water the plants", "Call the dentist"), repo.tasks.value.map { it.title }.toSet())
            assertEquals("each has its alarm", 2, shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.size)
            assertTrue(repo.waiting(1).isEmpty())
            assertNotNull(repo.tasks.value.single { it.title == "Call the dentist" }.due)
        } finally {
            opened.clear()
            server.close()
        }
    }
}
