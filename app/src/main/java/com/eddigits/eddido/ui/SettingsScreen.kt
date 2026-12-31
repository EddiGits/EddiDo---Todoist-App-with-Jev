package com.eddigits.eddido.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.eddigits.eddido.cloud.Cloud
import com.eddigits.eddido.cloud.EddiStation
import com.eddigits.eddido.cloud.Secrets
import kotlinx.coroutines.launch

/** The settings with what the phone says right now. */
@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val secrets = remember { Secrets.get(ctx) }
    // Goes up when something was changed here, or in Android's own settings.
    var look by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { look++ }
    val problem by Cloud.problem.collectAsState()
    val connected = remember(look) { Cloud.isConnected(ctx) }
    val station = remember(look) { if (connected) null else EddiStation.sender(ctx) }
    SettingsContent(
        connectedTo = if (connected) secrets.listAddress?.removePrefix("https://") else null,
        problem = problem,
        offersCode = station != null,
        popsUp = remember(look) { Settings.canDrawOverlays(ctx) },
        hasJev = remember(look) { secrets.jevKey != null },
        hasOpenRouter = remember(look) { secrets.openRouterKey != null },
        version = remember { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty() },
        onConnect = { address, code -> Cloud.connect(ctx, station?.first ?: address, station?.second ?: code).also { look++ } },
        onSync = { scope.launch { Cloud.sync(ctx) } },
        onDisconnect = { Cloud.disconnect(ctx); look++ },
        onAllowPopups = { openOverlaySetting(ctx) },
        onSend = { title, text -> Cloud.sendPopup(ctx, title, text) },
        onJevKey = { secrets.jevKey = it; look++ },
        onOpenRouterKey = { secrets.openRouterKey = it; look++ },
    )
}

internal fun openOverlaySetting(ctx: Context) {
    runCatching { ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))) }
}

@Composable
internal fun SettingsContent(
    connectedTo: String?, problem: String?, offersCode: Boolean, popsUp: Boolean, hasJev: Boolean, hasOpenRouter: Boolean, version: String,
    onConnect: suspend (String, String) -> String?, onSync: () -> Unit, onDisconnect: () -> Unit, onAllowPopups: () -> Unit,
    onSend: suspend (String, String) -> String?, onJevKey: (String?) -> Unit, onOpenRouterKey: (String?) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SharedListCard(connectedTo, problem, offersCode, onConnect, onSync, onDisconnect)
        PopupCard(connectedTo != null, popsUp, onAllowPopups, onSend)
        Section("Smart typing") {
            Quiet("Dates, times and repeats are read on this phone. With a Jev key, EddiDo also picks the tab, the project and the priority.")
            KeyField("Jev key", hasJev, onJevKey)
            KeyField("OpenRouter key, for unusual dates", hasOpenRouter, onOpenRouterKey)
        }
        Quiet("EddiDo $version. New versions come up in Eddi Station.", Modifier.padding(horizontal = 4.dp))
    }
}

@Composable
private fun SharedListCard(
    connectedTo: String?, problem: String?, offersCode: Boolean,
    onConnect: suspend (String, String) -> String?, onSync: () -> Unit, onDisconnect: () -> Unit,
) = Section("Shared list") {
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf<String?>(null) }
    if (connectedTo != null) {
        Quiet("Connected to $connectedTo. Your tasks are the same here, in Eddi Station and for Claude. Habits, timers, lists and notes stay on this phone.")
        problem?.let { Trouble(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onSync) { Text("Sync now") }
            TextButton(onClick = onDisconnect) { Text("Disconnect") }
        }
        return@Section
    }
    fun connect() {
        busy = true
        failed = null
        scope.launch {
            failed = onConnect(address, code)
            if (failed == null) code = ""
            busy = false
        }
    }
    if (offersCode) Quiet("Eddi Station is on this phone and has a list. One tap brings it here.")
    else {
        Quiet("In Eddi Station, open Settings, then Pop-ups from Claude. Type the address you see there, then tap Copy sign-in code and paste it here.")
        OutlinedTextField(
            address, { address = it }, Modifier.fillMaxWidth(), label = { Text("Address") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        OutlinedTextField(
            code, { code = it }, Modifier.fillMaxWidth(), label = { Text("Sign-in code") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
    }
    failed?.let { Trouble(it) }
    Button(onClick = ::connect, enabled = !busy && (offersCode || address.isNotBlank() && code.isNotBlank())) { Text(if (busy) "Connecting…" else "Connect") }
}

@Composable
private fun PopupCard(connected: Boolean, popsUp: Boolean, onAllow: () -> Unit, onSend: suspend (String, String) -> String?) = Section("Pop-ups") {
    if (popsUp) Quiet("Your reminders pop up over any app.")
    else {
        Quiet("To pop up over other apps, reminders need your okay in Android's settings. Until then they come as notifications.")
        Button(onClick = onAllow) { Text("Allow pop-ups") }
    }
    if (!connected) return@Section
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var said by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    OutlinedTextField(title, { title = it; said = null }, Modifier.fillMaxWidth(), label = { Text("Send a pop-up") }, singleLine = true)
    if (title.isNotBlank()) OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text("More, if you like") }, maxLines = 4)
    said?.let { (ok, words) -> if (ok) Quiet(words) else Trouble(words) }
    Button(
        onClick = {
            busy = true
            scope.launch {
                val wrong = onSend(title, text)
                said = if (wrong == null) true to "Sent." else false to wrong
                if (wrong == null) { title = ""; text = "" }
                busy = false
            }
        },
        enabled = !busy && title.isNotBlank(),
    ) { Text("Send") }
}

@Composable
private fun KeyField(label: String, saved: Boolean, onSave: (String?) -> Unit) {
    var key by remember { mutableStateOf("") }
    if (saved) Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Quiet("Saved")
        TextButton(onClick = { onSave(null) }) { Text("Remove") }
    } else Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            key, { key = it }, Modifier.weight(1f), label = { Text(label) }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        TextButton(onClick = { onSave(key); key = "" }, enabled = key.isNotBlank()) { Text("Save") }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

@Composable
private fun Quiet(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, fontSize = 14.sp, lineHeight = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Trouble(text: String) = Text(text, fontSize = 14.sp, lineHeight = 20.sp, color = MaterialTheme.colorScheme.error)
