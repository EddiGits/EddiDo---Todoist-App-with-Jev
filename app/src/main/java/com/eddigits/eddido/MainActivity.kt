package com.eddigits.eddido

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.eddigits.eddido.cloud.Cloud
import com.eddigits.eddido.data.TaskRepository
import com.eddigits.eddido.ui.EddiDoApp
import com.eddigits.eddido.ui.dueLabel
import com.eddigits.eddido.ui.theme.EddiDoTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** The task to open, from a tap on a pop-up. */
    private var asked by mutableStateOf<Long?>(null)
    private var looking: Job? = null
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val repo = TaskRepository.get(this)
        if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        if (savedInstanceState == null) take(intent)
        setContent { EddiDoTheme { EddiDoApp(repo, com.eddigits.eddido.data.AppStore.get(this), asked, onAsked = { asked = null }) } }
    }

    override fun onStart() {
        super.onStart()
        TaskRepository.get(this).run {
            rescheduleAll()
            catchUp()
        }
        // A message tells of each change on the shared list; looking now and then is for when one is late.
        looking = lifecycleScope.launch {
            while (true) {
                Cloud.sync(this@MainActivity)
                delay(30_000)
            }
        }
    }

    override fun onStop() {
        looking?.cancel()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    private fun take(intent: Intent?) {
        handleShare(intent)
        intent?.getLongExtra(EXTRA_TASK, -1)?.takeIf { it > 0 }?.let { asked = it }
    }

    /** Text shared from another app becomes a task, parsed and sorted like typed text. */
    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        if (text.isEmpty()) return
        val t = TaskRepository.get(this).addFromText(text)
        Toast.makeText(this, "Added “${t.title}”" + (t.due?.let { " · " + dueLabel(it, t.hasTime) } ?: ""), Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_TASK = "task"
    }
}
