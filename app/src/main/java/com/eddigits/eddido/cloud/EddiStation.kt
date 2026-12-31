package com.eddigits.eddido.cloud

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.eddigits.eddido.alarm.Alerts
import com.eddigits.eddido.data.TaskRepository
import com.eddigits.eddido.model.ReminderKind
import com.eddigits.eddido.model.Task

/**
 * Eddi Station on the same phone, which has the same list. Only one of the two may bring up an item.
 *
 * It asks [LinkProvider] before it brings up anything from the list. From the first time it does,
 * EddiDo brings them all up. A version that is too old to ask brings up every item with a time by
 * itself, so until then EddiDo leaves it the plain ones and only rings the alarms.
 */
object EddiStation {
    const val PACKAGE = "com.usage.claudewidget"
    /** A newer one hands over its address and code here, so that nobody has to type them. */
    private val LINK = Uri.parse("content://$PACKAGE.link")
    private const val ASKED = "station_asks"

    private fun prefs(context: Context) = context.getSharedPreferences("station", Context.MODE_PRIVATE)

    fun isHere(context: Context): Boolean = runCatching { context.packageManager.getPackageInfo(PACKAGE, 0) }.isSuccess

    /** Whether Eddi Station brings up [task], and EddiDo has to keep quiet. */
    fun bringsUp(context: Context, task: Task): Boolean =
        leaves(task, Cloud.isConnected(context), isHere(context), prefs(context).getBoolean(ASKED, false))

    internal fun leaves(task: Task, connected: Boolean, stationHere: Boolean, stationAsks: Boolean): Boolean =
        connected && stationHere && !stationAsks && task.sid.isNotEmpty() && task.reminder == ReminderKind.NOTIFY

    /** Eddi Station asks who brings up the list's items. True when EddiDo does. */
    internal fun onAsked(context: Context): Boolean {
        if (!Cloud.isConnected(context) || !Alerts.canShow(context)) return false
        if (!prefs(context).getBoolean(ASKED, false)) {
            prefs(context).edit().putBoolean(ASKED, true).commit()
            // The ones it was left with until now. What has come up there already doesn't come up again.
            Alerts.markAlive(context, System.currentTimeMillis())
            TaskRepository.get(context).rescheduleAll()
        }
        return true
    }

    /** The address and the code from Eddi Station, or null where it is too old to give them. */
    fun sender(context: Context): Pair<String, String>? = runCatching {
        if (context.packageManager.checkSignatures(PACKAGE, context.packageName) != PackageManager.SIGNATURE_MATCH) return null
        val b = context.contentResolver.call(LINK, "sender", null, null) ?: return null
        (b.getString("address") ?: return null) to (b.getString("code") ?: return null)
    }.getOrNull()
}

/** Answers Eddi Station, and nobody that isn't signed by the same owner. */
class LinkProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val context = context ?: return null
        if (context.packageManager.checkSignatures(Binder.getCallingUid(), Process.myUid()) != PackageManager.SIGNATURE_MATCH) return null
        if (method != "rings") return null
        // As this app itself, not as the one that asks.
        val me = Binder.clearCallingIdentity()
        return try {
            Bundle().apply { putBoolean("rings", EddiStation.onAsked(context.applicationContext)) }
        } finally {
            Binder.restoreCallingIdentity(me)
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
