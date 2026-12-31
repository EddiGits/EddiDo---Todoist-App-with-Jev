package com.eddigits.eddido.cloud

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.eddigits.eddido.data.TaskRepository
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The list in the user's own Cloudflare account, which Eddi Station and Claude have too. Tasks are
 * always on this phone first; what was changed goes there as soon as there is a connection.
 */
object Cloud {
    /** So many steps at a time; the list takes a thousand. */
    private const val AT_ONCE = 300
    /** It takes no more than 200,000 bytes, and long notes add up. */
    private const val BYTES_AT_ONCE = 100_000

    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sending = Mutex()
    private var planned: Job? = null

    private val trouble = MutableStateFlow<String?>(null)

    /** Why the last try failed, in words; null when all is well. */
    val problem: StateFlow<String?> = trouble

    fun isConnected(context: Context): Boolean = Secrets.get(context).run { listKey != null && listAddress != null }

    /**
     * Joins the list at [address] with Eddi Station's sign-in [code]. Null when it worked, else the
     * reason. The code goes nowhere before the address has shown that it is such a list.
     */
    suspend fun connect(context: Context, address: String, code: String): String? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val home = homeOf(address) ?: return@withContext "That isn't a web address"
        val key = code.trim()
        if (!CODE.matches(key)) return@withContext "That isn't a sign-in code. Copy it again in Eddi Station."
        try {
            val name = ask("GET", "$home/.well-known/oauth-protected-resource", null, null)
            if (name.code != 200 || "\"$home/mcp\"" !in name.body.replace("\\/", "/")) return@withContext "There is no list at that address"
            val first = ask("POST", "$home/list", key, request(emptyList()))
            wrong(first)?.let { return@withContext it }
        } catch (_: IOException) {
            return@withContext NO_CONNECTION
        }
        val s = Secrets.get(app)
        // Not kept, for example because the phone's key store is broken: better not to start at all.
        runCatching { s.listAddress = home; s.listKey = key }
        if (s.listKey != key || s.listAddress != home) return@withContext "This phone couldn't keep the code"
        TaskRepository.get(app).onConnected()
        listen(app)
        sync(app)
        null
    }

    /** The tasks stay on this phone, and on the list. */
    fun disconnect(context: Context) {
        val s = Secrets.get(context)
        val key = s.listKey
        s.listKey = null
        s.listAddress = null
        if (key != null && hasFirebase(context)) runCatching { FirebaseMessaging.getInstance().unsubscribeFromTopic(topic(key)) }
        trouble.value = null
        TaskRepository.get(context).onDisconnected()
    }

    /** After a change here. Several in a row go together, and without a connection Android wakes the app for it later. */
    fun soon(context: Context) {
        val app = context.applicationContext
        if (!isConnected(app)) return
        synchronized(this) {
            planned?.cancel()
            planned = work.launch {
                delay(500)
                // From here on it isn't cancelled by the next change, which waits its turn.
                work.launch { if (!sync(app)) later(app) }
            }
        }
    }

    /** Sends what waits and takes over what others changed. False when it has to be tried again. */
    suspend fun sync(context: Context): Boolean = sending.withLock {
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val s = Secrets.get(app)
            val key = s.listKey ?: return@withContext true
            val home = s.listAddress ?: return@withContext true
            val repo = TaskRepository.get(app)
            // More than one round when more waits, or when something has to go back on the list.
            for (round in 1..50) {
                val sent = fitting(repo.waiting(AT_ONCE))
                val answer = try {
                    ask("POST", "$home/list", key, request(sent))
                } catch (_: IOException) {
                    trouble.value = NO_CONNECTION
                    return@withContext false
                }
                wrong(answer)?.let {
                    trouble.value = it
                    // Trying again soon only helps when it was the other side's fault.
                    return@withContext answer.code < 500 && answer.code != 429
                }
                val o = JSONObject(answer.body)
                fun texts(name: String) = o.getJSONArray(name).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
                val items = o.getJSONArray("items").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
                // Disconnected meanwhile: what is on the phone stays as it is.
                if (s.listKey != key) return@withContext true
                val full = repo.merge(sent, items, texts("gone"), texts("refused"))
                trouble.value = if (full) "The shared list is full. Some tasks are only on this phone." else null
                if (full || repo.waiting(1).isEmpty()) break
            }
            true
        }
    }

    /** Shows a pop-up on the phone, by way of Eddi Station. Null when it was sent, else the reason. */
    suspend fun sendPopup(context: Context, title: String, text: String): String? = withContext(Dispatchers.IO) {
        val s = Secrets.get(context)
        val key = s.listKey
        val home = s.listAddress
        if (key == null || home == null) return@withContext "Connect the shared list first"
        val note = JSONObject().put("from", "EddiDo").put("title", title.trim()).put("text", text.trim()).put("kind", "note")
        try {
            wrong(ask("POST", "$home/send", key, note.toString()), isList = false)
        } catch (_: IOException) {
            NO_CONNECTION
        }
    }

    // Firebase only says "the list has changed", so that nothing has to look all the time.

    fun hasFirebase(context: Context): Boolean = FirebaseApp.getApps(context).isNotEmpty()

    /** At each start, as Firebase forgets it when the phone gets a new address. */
    fun listen(context: Context) {
        val key = Secrets.get(context).listKey ?: return
        if (hasFirebase(context)) runCatching { FirebaseMessaging.getInstance().subscribeToTopic(topic(key)) }
    }

    /** As Eddi Station and the list itself make it out of the same key. */
    internal fun topic(key: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(Base64.getUrlDecoder().decode(key), "HmacSHA256")) }
        return "popup-" + mac.doFinal("topic".toByteArray()).joinToString("") { "%02x".format(it) }.take(40)
    }

    // The network.

    internal class Answer(val code: Int, val body: String)

    /** As many of the first [steps] as go in one request, and at least one. */
    internal fun fitting(steps: List<JSONObject>): List<JSONObject> {
        var bytes = 0
        val fit = steps.takeWhile { bytes += it.toString().toByteArray().size + 1; bytes <= BYTES_AT_ONCE }
        return fit.ifEmpty { steps.take(1) }
    }

    private fun request(steps: List<JSONObject>): String =
        JSONObject().put("changes", JSONArray(steps)).put("zone", TimeZone.getDefault().id).put("app", "eddido").toString()

    /** What is wrong with an answer. An older list doesn't say what is gone, and would lose what only EddiDo knows. */
    internal fun wrong(a: Answer, isList: Boolean = true): String? = when {
        a.code == 200 -> if (!isList || runCatching { JSONObject(a.body).run { has("gone") && has("refused") } }.getOrDefault(false)) null
        else "The shared list needs its own update first. Your tasks are safe on this phone."
        a.code == 401 -> "The code no longer opens the list. Copy it again in Eddi Station and connect."
        else -> runCatching { JSONObject(a.body).optString("error") }.getOrNull()?.takeIf { it.isNotBlank() }?.take(120) ?: "The list answered with error ${a.code}"
    }

    private fun ask(method: String, url: String, key: String?, json: String?): Answer {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 10_000
            c.readTimeout = 20_000
            // Never carry the key to another address.
            c.instanceFollowRedirects = false
            c.setRequestProperty("Accept", "application/json")
            if (key != null) c.setRequestProperty("Authorization", "Bearer $key")
            if (json != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(json.toByteArray()) }
            }
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            return Answer(code, body)
        } finally {
            c.disconnect()
        }
    }

    /** "example.workers.dev/" becomes "https://example.workers.dev". */
    internal fun homeOf(address: String): String? {
        val bare = address.trim().removePrefix("https://").substringBefore('/')
        return if (Regex("[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+").matches(bare)) "https://${bare.lowercase()}" else null
    }

    /** Has Android wake the app once there is a connection, also after a restart. */
    private fun later(context: Context) {
        val job = JobInfo.Builder(JOB, ComponentName(context, SyncJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build()
        runCatching { context.getSystemService(JobScheduler::class.java).schedule(job) }
    }

    private const val JOB = 1
    private const val NO_CONNECTION = "No connection just now. Your changes wait on this phone."
    private val CODE = Regex("[\\w-]{43}")
}

class SyncJob : JobService() {
    private var job: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        job = CoroutineScope(Dispatchers.IO).launch { jobFinished(params, !Cloud.sync(this@SyncJob)) }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        job?.cancel()
        return true
    }
}
