package com.eddigits.eddido.alarm

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.eddigits.eddido.MainActivity
import com.eddigits.eddido.model.Task
import com.eddigits.eddido.ui.theme.Brand
import com.eddigits.eddido.ui.theme.EddiDoTheme
import com.eddigits.eddido.ui.timeLabel

/** One reminder in the pop-up, as it was when it came up; a repeating task has moved on since. */
data class Pop(val id: Long, val title: String, val time: String, val detail: String)

/**
 * A reminder over whatever is open, and over the lock screen. A tap beside it does nothing, so that
 * it isn't lost by accident. What comes while it's open joins it. Closed without an answer, its
 * notification stays.
 */
class PopActivity : ComponentActivity() {
    private var shown by mutableStateOf(emptyList<Pop>())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        open = this
        // Turned or redrawn, it comes back with everything that is still to be answered.
        savedInstanceState?.getStringArray(KEEP)?.let { shown = it.toList().chunked(4).mapNotNull(::unpack) }
        take(intent, new = savedInstanceState == null)
        setContent {
            EddiDoTheme {
                Box(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), contentAlignment = Alignment.Center) {
                    PopCard(shown, onDone = { answer(it, ActionReceiver.ACTION_DONE) }, onSnooze = { p, action -> answer(p, action) }, onOpen = ::openApp, onClose = ::finish)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        take(intent, new = true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArray(KEEP, shown.flatMap(::pack).toTypedArray())
    }

    override fun onDestroy() {
        if (open === this) open = null
        super.onDestroy()
    }

    private fun take(intent: Intent, new: Boolean) {
        val pop = intent.getStringArrayExtra(POP)?.toList()?.let(::unpack)
        if (pop != null && new) {
            shown = listOf(pop) + shown.filter { it.id != pop.id }
            attract()
        }
        if (shown.isEmpty()) finish()
    }

    private fun answer(pop: Pop, action: String) {
        ActionReceiver.handle(this, pop.id, action)
        drop(pop.id)
    }

    private fun drop(id: Long) {
        shown = shown.filter { it.id != id }
        if (shown.isEmpty()) finish()
    }

    private fun openApp(pop: Pop) {
        Notifications.dismiss(this, pop.id)
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.EXTRA_TASK, pop.id))
        drop(pop.id)
    }

    /** A sound and a short buzz, as loud as the phone is set for notifications. */
    private fun attract() {
        val use = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        runCatching {
            RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))?.apply { audioAttributes = use }?.play()
        }
        if (getSystemService(AudioManager::class.java)?.ringerMode != AudioManager.RINGER_MODE_SILENT) runCatching {
            getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 300, 200, 300), -1), use)
        }
    }

    companion object {
        private const val POP = "pop"
        private const val KEEP = "keep"
        private var open: PopActivity? = null

        fun intent(context: Context, task: Task): Intent = Intent(context, PopActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(POP, pack(popOf(task)).toTypedArray())

        /** Answered on its notification, so it is gone here too. */
        fun answered(id: Long) {
            val now = open ?: return
            now.runOnUiThread { now.drop(id) }
        }

        internal fun popOf(task: Task) = Pop(
            task.id, task.title, task.due?.takeIf { task.hasTime }?.let(::timeLabel).orEmpty(),
            listOf(task.project.takeIf { it != Task.INBOX }.orEmpty(), task.description).filter { it.isNotBlank() }.joinToString("\n"),
        )

        private fun pack(p: Pop): List<String> = listOf(p.id.toString(), p.title, p.time, p.detail)
        private fun unpack(l: List<String>): Pop? = if (l.size == 4) l[0].toLongOrNull()?.let { Pop(it, l[1], l[2], l[3]) } else null
    }
}

/** One reminder large, or several as a list. */
@Composable
internal fun PopCard(pops: List<Pop>, onDone: (Pop) -> Unit, onSnooze: (Pop, String) -> Unit, onOpen: (Pop) -> Unit, onClose: () -> Unit) {
    if (pops.isEmpty()) return
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surface, shadowElevation = 12.dp) {
        Column(Modifier.background(Brush.verticalGradient(listOf(Brand.copy(alpha = 0.28f), Color.Transparent), endY = 420f)).padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(40.dp).background(Brand, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.NotificationsActive, null, tint = Color.White, modifier = Modifier.size(22.dp))
                }
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text("EddiDo", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    val one = pops.singleOrNull()
                    Text(
                        if (one == null) "${pops.size} reminders" else listOf("Reminder", one.time).filter { it.isNotEmpty() }.joinToString(" · "),
                        fontSize = 14.sp, maxLines = 1, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            Column(Modifier.padding(top = 16.dp).weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                pops.forEach { One(it, alone = pops.size == 1, onDone, onSnooze, onOpen) }
            }
        }
    }
}

@Composable
private fun One(pop: Pop, alone: Boolean, onDone: (Pop) -> Unit, onSnooze: (Pop, String) -> Unit, onOpen: (Pop) -> Unit) {
    Column(
        if (alone) Modifier.fillMaxWidth()
        else Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(14.dp),
    ) {
        Column(Modifier.fillMaxWidth().clickable(onClickLabel = "Open") { onOpen(pop) }) {
            Text(pop.title, fontSize = if (alone) 24.sp else 18.sp, lineHeight = if (alone) 30.sp else 24.sp, fontWeight = FontWeight.Bold, maxLines = 5, overflow = TextOverflow.Ellipsis)
            if (!alone && pop.time.isNotEmpty()) Text(pop.time, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (pop.detail.isNotEmpty()) Text(
                pop.detail, Modifier.padding(top = 4.dp), fontSize = 15.sp, lineHeight = 20.sp, maxLines = if (alone) 8 else 2, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(Modifier.padding(top = if (alone) 20.dp else 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("10 min", null, Modifier.weight(1f)) { onSnooze(pop, ActionReceiver.ACTION_SNOOZE) }
            Pill("1 hour", null, Modifier.weight(1f)) { onSnooze(pop, ActionReceiver.ACTION_SNOOZE_HOUR) }
            Pill("Done", Icons.Filled.Check, Modifier.weight(1.2f), strong = true) { onDone(pop) }
        }
    }
}

@Composable
private fun Pill(text: String, icon: ImageVector?, modifier: Modifier, strong: Boolean = false, onClick: () -> Unit) {
    val color = if (strong) Color.White else MaterialTheme.colorScheme.onSurface
    Row(
        modifier.height(48.dp).clip(CircleShape).background(if (strong) Brand else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f)).clickable(onClick = onClick),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, Modifier.padding(end = 6.dp).size(18.dp), tint = color)
        Text(text, color = color, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}
