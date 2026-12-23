// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Optional sync of Continue Watching and Saved programmes through a secret gist in the user's own GitHub account.
 * Sign-in uses GitHub's device flow (code shown on the TV, approved on a phone), so no password or token is typed
 * on the remote. Only the public OAuth client ID is built in; the user's token stays on the TV, Keystore-encrypted.
 */
object GitHubSync {
    const val FILE = "beeb-sync.json"
    private const val DESCRIPTION = "Beeb sync: watch history and saved programmes, managed by the Beeb TV app"
    private const val API = "https://api.github.com"
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    val configured get() = BuildConfig.GITHUB_CLIENT_ID.isNotBlank()

    class AuthExpired : Exception("GitHub sign-in has expired or was revoked")
    class NotFound : Exception("Not found")
    class SignInFailed(message: String) : Exception(message)
    data class DeviceCode(val deviceCode: String, val userCode: String, val verificationUri: String, val expiresIn: Int, val interval: Int)
    sealed class Poll {
        data class Token(val token: String) : Poll()
        object Pending : Poll()
        object SlowDown : Poll()
        data class Failed(val message: String) : Poll()
    }
    data class Status(val signedIn: Boolean, val login: String, val lastSync: Long, val needsReconnect: Boolean, val problem: String)

    // ---- Pure parsing (unit tested) ----
    fun parseDeviceCode(j: JSONObject): DeviceCode {
        val code = j.text("device_code"); val user = j.text("user_code"); val uri = j.text("verification_uri")
        if (code.isEmpty() || user.isEmpty() || !uri.startsWith("https://")) throw SignInFailed(j.text("error_description").ifEmpty { "GitHub did not return a sign-in code. Try again." })
        return DeviceCode(code, user, uri, j.optInt("expires_in", 900), j.optInt("interval", 5).coerceAtLeast(1))
    }
    fun parsePoll(j: JSONObject): Poll {
        j.text("access_token").takeIf { it.isNotEmpty() }?.let { return Poll.Token(it) }
        return when (j.text("error")) {
            "authorization_pending" -> Poll.Pending
            "slow_down" -> Poll.SlowDown
            "expired_token" -> Poll.Failed("The sign-in code expired. Try again.")
            "access_denied" -> Poll.Failed("Sign-in was cancelled on GitHub.")
            else -> Poll.Failed(j.text("error_description").ifEmpty { "GitHub sign-in failed. Try again." })
        }
    }
    /** The id of the user's Beeb sync gist in one page of `GET /gists`, if present. */
    fun findSyncGist(page: JSONArray): String? = page.objects().firstOrNull { it.optJSONObject("files")?.has(FILE) == true }?.text("id")?.takeIf { it.isNotEmpty() }

    // ---- Device-flow sign-in (blocking; call off the main thread) ----
    fun requestDeviceCode(): DeviceCode = parseDeviceCode(form("https://github.com/login/device/code", "client_id" to BuildConfig.GITHUB_CLIENT_ID, "scope" to "gist"))
    /** Polls until approved; [cancelled] is checked every interval. Throws [SignInFailed] on denial or expiry. */
    fun awaitToken(code: DeviceCode, cancelled: () -> Boolean): String {
        var interval = code.interval
        val deadline = System.currentTimeMillis() + code.expiresIn * 1000L
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(interval * 1000L)
            if (cancelled()) throw java.util.concurrent.CancellationException()
            val poll = runCatching { parsePoll(form("https://github.com/login/oauth/access_token", "client_id" to BuildConfig.GITHUB_CLIENT_ID, "device_code" to code.deviceCode, "grant_type" to "urn:ietf:params:oauth:grant-type:device_code")) }
                .getOrElse { Poll.Pending } // A dropped poll on flaky Wi-Fi is retried at the next interval.
            when (poll) {
                is Poll.Token -> return poll.token
                Poll.Pending -> Unit
                Poll.SlowDown -> interval += 5
                is Poll.Failed -> throw SignInFailed(poll.message)
            }
        }
        throw SignInFailed("The sign-in code expired. Try again.")
    }
    /** Stores the token and returns the GitHub username. */
    fun completeSignIn(context: Context, token: String): String {
        val login = JSONObject(call(token, "GET", "/user")).text("login")
        prefs(context).edit().putString("token", encrypt(token)).putString("login", login).remove("gistId").remove("problem").remove("lastSync").apply()
        return login
    }
    fun signOut(context: Context) { prefs(context).edit().clear().apply() }

    fun status(context: Context): Status {
        val p = prefs(context); val problem = p.getString("problem", null).orEmpty()
        return Status(p.contains("token"), p.getString("login", null).orEmpty(), p.getLong("lastSync", 0), problem == RECONNECT, problem.takeIf { it != RECONNECT }.orEmpty())
    }
    private const val RECONNECT = "reconnect"

    // ---- Sync (blocking; call off the main thread) ----
    /** Merges this TV with the gist both ways. Returns true when this TV's history or Saved list changed. */
    fun sync(context: Context): Boolean {
        val p = prefs(context)
        val token = p.getString("token", null)?.let { runCatching { decrypt(it) }.getOrNull() }
        if (token == null) { if (p.contains("token")) p.edit().putString("problem", RECONNECT).apply(); return false }
        val store = LocalStore(context)
        return try {
            var id = p.getString("gistId", null) ?: findGist(token)
            var remote: SyncState? = null
            if (id != null) remote = try { readGist(token, id) } catch (_: NotFound) { id = null; null }
            val now = System.currentTimeMillis()
            val merged = SyncMerge.merge(store.snapshot(), remote ?: SyncState(), now)
            if (remote == null || SyncMerge.needsUpload(remote, merged)) id = writeGist(token, id, merged)
            p.edit().putString("gistId", id).putLong("lastSync", now).remove("problem").apply()
            store.apply(merged, now)
        } catch (_: AuthExpired) { p.edit().putString("problem", RECONNECT).apply(); false }
        catch (e: SyncMerge.NewerFormatException) { p.edit().putString("problem", e.message).apply(); false }
        catch (e: Exception) { p.edit().putString("problem", friendlyError(e)).apply(); false }
    }
    private fun findGist(token: String): String? {
        for (page in 1..10) {
            val list = JSONArray(call(token, "GET", "/gists?per_page=100&page=$page"))
            findSyncGist(list)?.let { return it }
            if (list.length() < 100) return null
        }
        return null
    }
    private fun readGist(token: String, id: String): SyncState {
        val file = JSONObject(call(token, "GET", "/gists/$id")).optJSONObject("files")?.optJSONObject(FILE) ?: return SyncState()
        val text = if (file.optBoolean("truncated")) file.text("raw_url").takeIf { it.startsWith("https://") }?.let { call(token, "GET", it) } ?: "" else file.text("content")
        // An unreadable file is treated as empty; the merge then rewrites it from this TV.
        return runCatching { SyncMerge.parse(JSONObject(text)) }.getOrElse { if (it is SyncMerge.NewerFormatException) throw it else SyncState() }
    }
    private fun writeGist(token: String, id: String?, state: SyncState): String {
        val files = JSONObject().put(FILE, JSONObject().put("content", state.json().toString(1)))
        if (id != null) { call(token, "PATCH", "/gists/$id", JSONObject().put("files", files)); return id }
        return JSONObject(call(token, "POST", "/gists", JSONObject().put("description", DESCRIPTION).put("public", false).put("files", files))).text("id").ifEmpty { error("GitHub did not create the sync gist") }
    }

    // ---- HTTP ----
    private fun form(url: String, vararg fields: Pair<String, String>): JSONObject {
        val body = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        BbcApi.sharedHttp.newCall(Request.Builder().url(url).header("Accept", "application/json").post(body).build()).execute().use { r ->
            return JSONObject(r.body?.string().orEmpty().ifEmpty { "{}" })
        }
    }
    private fun call(token: String, method: String, path: String, body: JSONObject? = null): String {
        val url = if (path.startsWith("https://")) path else API + path
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token").header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28")
            .method(method, body?.toString()?.toRequestBody(jsonType)).build()
        BbcApi.sharedHttp.newCall(request).execute().use { r ->
            if (r.code == 401) throw AuthExpired()
            if (r.code == 404) throw NotFound()
            check(r.isSuccessful) { "GitHub returned HTTP ${r.code}" }
            return r.body?.string().orEmpty()
        }
    }

    // ---- Token storage: AES-GCM with a non-exportable Android Keystore key ----
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("BeebSync", Context.MODE_PRIVATE)
    private const val KEY_ALIAS = "BeebSyncTokenKey"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }
    private fun decrypt(value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12))) }
        return String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
    }

    /** Black-on-white QR code for [text], for the TV sign-in panel. */
    fun qr(text: String, size: Int): Bitmap {
        val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size, mapOf(com.google.zxing.EncodeHintType.MARGIN to 2))
        val pixels = IntArray(matrix.width * matrix.height) { i -> if (matrix.get(i % matrix.width, i / matrix.width)) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.RGB_565)
    }
}

/**
 * Runs syncs one at a time on a background thread. Requests during a sync coalesce into one follow-up run.
 * User changes (save/unsave, remove, clear) push a few seconds later; screens sync on resume and after playback.
 */
object SyncManager {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var running = false
    private var again = false
    @Volatile private var lastRun = 0L
    /** Main-thread callback after each sync: true when this TV's history or Saved list changed. */
    var listener: ((Boolean) -> Unit)? = null
    private val debounced = Runnable { app?.let { request(it) } }

    fun install(context: Context) {
        app = context.applicationContext
        LocalStore.onUserChange = { main.removeCallbacks(debounced); main.postDelayed(debounced, 3000) }
    }
    fun request(context: Context, minIntervalMs: Long = 0) {
        if (!GitHubSync.configured || !GitHubSync.status(context).signedIn) return
        if (System.currentTimeMillis() - lastRun < minIntervalMs) return
        val appContext = context.applicationContext
        synchronized(this) { if (running) { again = true; return }; running = true; again = false }
        worker.execute {
            while (true) {
                lastRun = System.currentTimeMillis()
                val changed = runCatching { GitHubSync.sync(appContext) }.getOrDefault(false)
                main.post { listener?.invoke(changed) }
                synchronized(this) { if (again) again = false else { running = false; return@execute } }
            }
        }
    }
}
