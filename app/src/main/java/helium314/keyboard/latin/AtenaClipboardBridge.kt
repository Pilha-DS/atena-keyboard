// SPDX-License-Identifier: GPL-3.0-only

package helium314.keyboard.latin

import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Bridge between the keyboard and the Atena Sync app running on this device.
 *
 * Android 10+ blocks clipboard reads for background apps, but the IME in use
 * is exempt. That is why the phone -> PC direction lives here and not in the
 * sync app: we publish what the user copies while the keyboard is active.
 *
 * Opening the keyboard also nudges the Sync daemon awake (invisible
 * WakeActivity) so clipboard publish does not fail when ColorOS killed it.
 *
 * Every call is fire-and-forget on a single background thread. A keyboard that
 * waits on the network is a keyboard that drops keystrokes.
 */
object AtenaClipboardBridge {
    private const val TAG = "AtenaClipboardBridge"
    private const val BASE = "http://127.0.0.1:18765"
    private const val SYNC_PACKAGE = "com.openappslabs.atena.sync"
    private const val WAKE_ACTION = "com.openappslabs.sync.action.WAKE"
    private const val MAX_TEXT_CHARS = 200_000
    /** Do not spam WakeActivity on every keystroke / clip event. */
    private const val WAKE_COOLDOWN_MS = 30_000L

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "atena-clipboard").apply { isDaemon = true }
    }

    @Volatile
    private var token: String = ""

    @Volatile
    private var lastPublished: String = ""

    private val lastWakeAt = AtomicLong(0L)

    data class RemoteClip(val itemId: String, val text: String, val createdAt: Long)

    /**
     * Asks Atena Sync to start its foreground service. Safe to call often:
     * throttled and never blocks the UI thread.
     */
    fun ensureSyncRunning(context: Context) {
        val now = System.currentTimeMillis()
        val previous = lastWakeAt.get()
        if (now - previous < WAKE_COOLDOWN_MS) return
        if (!lastWakeAt.compareAndSet(previous, now)) return
        val appContext = context.applicationContext
        executor.execute {
            // Fast path: daemon already answers on loopback.
            if (healthOk()) return@execute
            lastWakeAt.set(System.currentTimeMillis())
            runCatching {
                val intent = Intent(WAKE_ACTION).apply {
                    setPackage(SYNC_PACKAGE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                }
                appContext.startActivity(intent)
                Log.i(TAG, "woke Atena Sync")
            }.onFailure {
                Log.d(TAG, "wake Sync failed (app missing?): ${it.message}")
                // Allow an earlier retry if the activity was not found.
                lastWakeAt.set(0L)
            }
        }
    }

    /** Publishes a locally copied text; duplicates are dropped by the app. */
    fun publish(context: Context, text: String) {
        if (text.isBlank() || text.length > MAX_TEXT_CHARS) return
        if (text == lastPublished) return
        lastPublished = text
        ensureSyncRunning(context)
        executor.execute {
            runCatching {
                Log.i(TAG, "publishing ${text.length} chars")
                if (!send(text)) {
                    // Daemon may still be booting after wake; brief retry.
                    Thread.sleep(400)
                    token = ""
                    if (!send(text)) {
                        token = ""
                        if (!send(text)) Log.w(TAG, "publish refused by the sync app")
                    }
                }
            }.onFailure { Log.w(TAG, "publish failed: ${it.message}") }
        }
    }

    /** @deprecated Prefer [publish] with a Context so Sync can be woken. */
    fun publish(text: String) {
        // Call sites without Context still publish; wake only if we already
        // have an application context from a previous ensureSyncRunning.
        if (text.isBlank() || text.length > MAX_TEXT_CHARS) return
        if (text == lastPublished) return
        lastPublished = text
        executor.execute {
            runCatching {
                Log.i(TAG, "publishing ${text.length} chars")
                if (!send(text)) {
                    token = ""
                    if (!send(text)) Log.w(TAG, "publish refused by the sync app")
                }
            }.onFailure { Log.w(TAG, "publish failed: ${it.message}") }
        }
    }

    private fun send(text: String): Boolean {
        val auth = ensureToken() ?: return false
        val body = JSONObject()
            .put("kind", "text")
            .put("text", text)
            .put("mimeType", "text/plain")
        return request("/v1/clipboard/publish", "POST", body.toString(), auth) != null
    }

    /** Latest text items known by the app, newest first. */
    fun fetchRecent(limit: Int, onResult: (List<RemoteClip>) -> Unit) {
        executor.execute {
            val items = runCatching {
                val auth = ensureToken() ?: return@execute
                val response = request("/v1/clipboard?since=0&limit=$limit", "GET", null, auth)
                    ?: return@execute
                parseItems(response)
            }.getOrElse {
                Log.d(TAG, "fetch failed: ${it.message}")
                emptyList()
            }
            post { onResult(items) }
        }
    }

    private fun parseItems(json: String): List<RemoteClip> {
        val array = JSONObject(json).optJSONArray("items") ?: return emptyList()
        val result = ArrayList<RemoteClip>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.optString("kind") != "text") continue
            val text = item.optString("text")
            if (text.isBlank()) continue
            result.add(
                RemoteClip(
                    itemId = item.optString("itemId"),
                    text = text,
                    createdAt = item.optLong("createdAt")
                )
            )
        }
        return result.asReversed()
    }

    private fun healthOk(): Boolean =
        runCatching {
            val body = request("/health", "GET", null, null) ?: return false
            body.contains("\"status\":\"ok\"") || body.contains("\"ok\"")
        }.getOrDefault(false)

    private fun ensureToken(): String? {
        if (token.isNotBlank()) return token
        val setup = request("/v1/setup", "GET", null, null) ?: return null
        token = runCatching { JSONObject(setup).optString("token") }.getOrDefault("")
        return token.ifBlank { null }
    }

    private fun request(path: String, method: String, body: String?, auth: String?): String? {
        val connection = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 1_500
            readTimeout = 3_000
            if (auth != null) setRequestProperty("Authorization", "Bearer $auth")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        return try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray()) }
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "$method $path -> $code")
                return null
            }
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun post(block: () -> Unit) {
        android.os.Handler(android.os.Looper.getMainLooper()).post(block)
    }
}
