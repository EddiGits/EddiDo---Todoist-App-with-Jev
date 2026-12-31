package com.eddigits.eddido.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.eddigits.eddido.cloud.Cloud
import com.eddigits.eddido.data.TaskRepository

/** Fired by AlarmManager when a task is due. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(ReminderScheduler.EXTRA_TASK_ID, -1)
        val task = TaskRepository.get(context).get(id) ?: return
        Alerts.ring(context, task, snoozed = intent.getBooleanExtra(ReminderScheduler.EXTRA_SNOOZE, false))
    }
}

/** Done / Snooze buttons on the notification. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(ReminderScheduler.EXTRA_TASK_ID, -1)
        handle(context, id, intent.action)
    }

    companion object {
        const val ACTION_DONE = "com.eddigits.eddido.DONE"
        const val ACTION_SNOOZE = "com.eddigits.eddido.SNOOZE"
        const val ACTION_SNOOZE_HOUR = "com.eddigits.eddido.SNOOZE_HOUR"

        fun handle(context: Context, id: Long, action: String?) {
            val repo = TaskRepository.get(context)
            Notifications.dismiss(context, id)
            PopActivity.answered(id)
            val task = repo.get(id) ?: return
            when (action) {
                // Repeating tasks already moved on when they rang; only one-offs get ticked off.
                ACTION_DONE -> if (task.recurrence == null) repo.complete(id)
                ACTION_SNOOZE -> repo.snooze(id, 10)
                ACTION_SNOOZE_HOUR -> repo.snooze(id, 60)
            }
        }
    }
}

/** Alarms are wiped on reboot, app update and clock changes; put them back. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TaskRepository.get(context).run {
            rescheduleAll()
            catchUp()
        }
        Cloud.soon(context)
        com.eddigits.eddido.data.AppStore.get(context).rearm()
    }
}
