package com.eddigits.eddido.alarm

import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
import com.eddigits.eddido.data.TaskRepository
import com.eddigits.eddido.model.ReminderKind
import com.eddigits.eddido.model.Task
import com.eddigits.eddido.model.toEpochMillis

/** Brings up what is due: an alarm that rings, or a pop-up over whatever is open. */
object Alerts {
    private const val ALIVE = "alive_at"
    private const val RUNG = "rung"
    private const val DAY = 24 * 60 * 60_000L

    private fun prefs(context: Context) = context.getSharedPreferences("alerts", Context.MODE_PRIVATE)

    fun ring(context: Context, task: Task, snoozed: Boolean = false) {
        if (task.completed) return
        if (!snoozed) markRung(context, task)
        val popUp = task.reminder != ReminderKind.ALARM && Settings.canDrawOverlays(context)
        Notifications.show(context, task, quiet = popUp)
        if (popUp) runCatching { context.startActivity(PopActivity.intent(context, task)) }
        // A repeating task rolls to its next occurrence as soon as it rings, so tomorrow's
        // alarm is armed even if this one is never tapped. A snooze is a replay, not a new occurrence.
        if (task.recurrence != null && !snoozed) TaskRepository.get(context).complete(task.id)
    }

    /** False when a reminder could neither pop up nor show as a notification. */
    fun canShow(context: Context): Boolean =
        Settings.canDrawOverlays(context) || context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    /** Until when everything that was due has come up; from now on for a new app. */
    fun aliveAt(context: Context): Long {
        val p = prefs(context)
        if (!p.contains(ALIVE)) markAlive(context, System.currentTimeMillis())
        return p.getLong(ALIVE, 0L)
    }

    fun markAlive(context: Context, at: Long) = prefs(context).edit().putLong(ALIVE, at).apply()

    fun hasRung(context: Context, task: Task, at: Long): Boolean = "${task.id} $at" in prefs(context).getStringSet(RUNG, null).orEmpty()

    @Synchronized
    private fun markRung(context: Context, task: Task) {
        val at = task.due?.toEpochMillis() ?: return
        val old = System.currentTimeMillis() - 2 * DAY
        val all = prefs(context).getStringSet(RUNG, null).orEmpty().filter { (it.substringAfter(' ').toLongOrNull() ?: 0L) > old }
        prefs(context).edit().putStringSet(RUNG, (all + "${task.id} $at").toSet()).apply()
    }
}
