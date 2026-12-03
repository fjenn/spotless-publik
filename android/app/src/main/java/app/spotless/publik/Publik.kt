// SPDX-License-Identifier: GPL-3.0-or-later
// publik edition (publik/README.md): Sign in with publik and usage counting on Android.
//
// A Kotlin port of publik's phone module (https://publikhq.com/sdk/publik.rn.md), one file, the same
// endpoints, stored fields and words. At app start, before any screen of the app (PublikGate.kt):
//   1. loads or provisions this phone's publik key (POST /api/v1/installs), kept encrypted with a key
//      of the Android Keystore;
//   2. shows Sign in with publik until GET /api/v1/wallet says "claimed" (no other way past it). The
//      sign-in runs inside the app: publik's embed_url page in a full-screen web view; no browser opens;
//   3. USES_AI is false: the app calls no model, so there is no plan screen and no stored choice;
//   4. starts usage counting: app_opened now, active_session every 30 minutes in the foreground
//      (POST /api/v1/telemetry, "os": "android").
package app.spotless.publik

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.spotless.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object Publik {
    const val APP_SLUG = "spotless"
    val APP_VERSION: String = BuildConfig.VERSION_NAME
    /** false: the app calls no model. It still signs in and counts users; it stores no choice. */
    const val USES_AI = false
    private val APP_TOKEN: String = BuildConfig.PUBLIK_APP_TOKEN.trim()
    private const val ORIGIN = "https://publikhq.com"
    const val TELEMETRY_INTERVAL_SECONDS = 1_800L
    private const val OS = "android"
    private const val UNREACHABLE = "publik is not reachable. Check your connection."
    private const val SIGN_IN_NO_LINK = "publik did not send a sign-in link for this phone. Tap Sign in with publik to try again."

    data class Wallet(val claimed: Boolean, val claimUrl: String?, val embedUrl: String?, val handle: String?)
    data class Screen(val id: String, val title: String, val body: String, val note: String?, val buttons: List<Pair<String, String>>)
    private data class Stored(val key: String, val installId: String, val claimUrl: String?, val embedUrl: String?, val claimed: Boolean)

    /** show(): draw the screen and return the button tapped. signIn(): publik's page in a full-screen web view; "done" or "closed". */
    interface GateUI {
        suspend fun show(screen: Screen): String
        suspend fun signIn(embedUrl: String): String
    }

    // ---------- storage: the install in SharedPreferences, encrypted with an AES key of the Android Keystore ----------
    private const val INSTALL_KEY = "publik.install"
    private const val TELEMETRY_ID_KEY = "publik.telemetry_install_id"
    private const val COUNT_USE_KEY = "publik.count_use"
    private const val KEY_ALIAS = "publik.install.key"
    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        if (!::prefs.isInitialized) prefs = context.applicationContext.getSharedPreferences("publik", Context.MODE_PRIVATE)
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }

    private fun encrypt(text: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secretKey()) }
        val out = c.iv + c.doFinal(text.toByteArray())
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(b64: String): String {
        val all = Base64.decode(b64, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, all.copyOfRange(0, 12))) }
        return String(c.doFinal(all, 12, all.size - 12))
    }

    /** The stored key, or null: a store that cannot be read is "no key" (the gate mints a new one), never a lockout. */
    private fun load(): Stored? = try {
        prefs.getString(INSTALL_KEY, null)?.let { JSONObject(decrypt(it)) }?.let { o ->
            val key = o.optString("key")
            if (!key.startsWith("pk_")) null
            else Stored(key, o.optString("installId"), o.str("claimUrl"), o.str("embedUrl"), o.optBoolean("claimed"))
        }
    } catch (_: Throwable) { null }

    private fun save(s: Stored) {
        val o = JSONObject().put("key", s.key).put("installId", s.installId).put("claimUrl", s.claimUrl ?: JSONObject.NULL)
            .put("embedUrl", s.embedUrl ?: JSONObject.NULL).put("choice", JSONObject.NULL).put("claimed", s.claimed)
        prefs.edit().putString(INSTALL_KEY, encrypt(o.toString())).commit()
    }

    /** Sign out on this phone: forget the key and stop counting. The next start shows Sign in with publik again. */
    fun signOut() { stopTelemetry(); prefs.edit().remove(INSTALL_KEY).commit() }

    private fun JSONObject.str(name: String): String? = if (isNull(name)) null else optString(name).ifEmpty { null }

    /** Only publik links are ever opened. */
    private fun isSafePublikLink(url: String?): Boolean = url != null && (url == ORIGIN || url.startsWith("$ORIGIN/"))
    /** The sign-in page inside the app: publik's own /embed/claim/<code>, and nothing else. */
    fun isEmbedClaimUrl(url: String?): Boolean = url != null && url.startsWith("$ORIGIN/embed/claim/") && !Regex("[\\s\\\\]").containsMatchIn(url)
    /** The last page of the sign-in: a path that starts with /embed/done on publik. The web view closes there. */
    fun isEmbedDoneUrl(url: String?): Boolean = url != null && url.startsWith("$ORIGIN/embed/done")
    private fun embedUrlFor(embed: String?, claim: String?): String? =
        (embed ?: claim?.replaceFirst("/claim/", "/embed/claim/"))?.takeIf { isEmbedClaimUrl(it) }

    // ---------- HTTP ----------
    private class Answer(val status: Int, val body: JSONObject?)

    private fun request(path: String, method: String, key: String?, body: JSONObject?, timeoutMs: Int): Answer {
        val c = URL("$ORIGIN$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false
            key?.let { c.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("content-type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val status = c.responseCode
            val text = (if (status < 400) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            return Answer(status, try { JSONObject(text) } catch (_: Throwable) { null })
        } finally { c.disconnect() }
    }

    private sealed class Provisioned {
        class Ok(val stored: Stored) : Provisioned()
        class Failed(val message: String?) : Provisioned()
    }

    /** POST /api/v1/installs: this phone's publik key. A replay (200) or a disconnected install gets a new install ID. */
    private suspend fun provision(): Provisioned = withContext(Dispatchers.IO) {
        if (!APP_TOKEN.startsWith("pat_")) return@withContext Provisioned.Failed("This build has no publik app token. Ask the developer for a new build.")
        var installId = load()?.installId?.ifEmpty { null } ?: newUUID()
        repeat(2) {
            val body = JSONObject().put("app_token", APP_TOKEN).put("app_slug", APP_SLUG).put("app_version", APP_VERSION).put("os", OS)
                .put("os_version", Build.VERSION.RELEASE.take(32)).put("device_name", "Android phone").put("install_id", installId)
                .put("disclosure_version", 1).put("dialects", JSONArray().put("chat_completions"))
            val r = try { request("/api/v1/installs", "POST", null, body, 15_000) } catch (_: Throwable) { return@withContext Provisioned.Failed(null) }
            val b = r.body ?: JSONObject()
            val key = b.optString("key")
            if (r.status == 201 && key.startsWith("pk_")) {
                val stored = Stored(key, b.str("install_id") ?: installId, b.str("claim_url")?.takeIf { isSafePublikLink(it) },
                    b.str("embed_url")?.takeIf { isEmbedClaimUrl(it) }, b.optString("claim_state") == "claimed")
                try { save(stored) } catch (_: Throwable) { return@withContext Provisioned.Failed("This phone could not keep its publik key. Restart the app and try again.") }
                return@withContext Provisioned.Ok(stored)
            }
            val type = b.optJSONObject("error")?.optString("type")
            if (r.status == 200 || type == "install_revoked") { installId = newUUID(); return@repeat }
            return@withContext when {
                r.status == 401 -> Provisioned.Failed("This app token is not valid. Ask the developer for a new build.")
                r.status == 429 -> Provisioned.Failed("Too many phones on this network signed in to publik in the last hour. Try again later.")
                r.status == 408 || r.status >= 500 -> Provisioned.Failed(null)
                else -> Provisioned.Failed(b.optJSONObject("error")?.str("message") ?: "publik could not set up this phone (${r.status}).")
            }
        }
        Provisioned.Failed(null)
    }

    private class Unreachable : Exception(UNREACHABLE)
    private class WalletAnswer(val status: Int, val wallet: Wallet?, val message: String?)

    /** GET /api/v1/wallet. A 401 or 403 counts (the key is gone) only with publik's own JSON error, so a captive portal never signs the phone out. */
    private suspend fun readWallet(key: String): WalletAnswer = withContext(Dispatchers.IO) {
        val r = try { request("/api/v1/wallet", "GET", key, null, 15_000) } catch (_: Throwable) { throw Unreachable() }
        val b = r.body
        if (r.status == 408 || r.status == 429 || r.status >= 500 || b == null) throw Unreachable()
        if (r.status !in 200..299) {
            val e = b.optJSONObject("error") ?: throw Unreachable()
            if (e.str("type") == null && e.str("message") == null) throw Unreachable()
            return@withContext WalletAnswer(r.status, null, e.str("message"))
        }
        val claim = b.str("claim_state") ?: throw Unreachable()
        WalletAnswer(r.status, Wallet(claim == "claimed", b.str("claim_url")?.takeIf { isSafePublikLink(it) },
            b.str("embed_url")?.takeIf { isEmbedClaimUrl(it) }, b.optJSONObject("account")?.str("handle")), null)
    }

    /** The words of the gate. The same in every publik module; a phone says Tap. */
    fun gateScreen(id: String, note: String? = null, message: String? = null): Screen =
        if (id == "unreachable") Screen(id, "Sign in with publik", message ?: UNREACHABLE, note, listOf("retry" to "Retry"))
        else Screen(id, "Sign in with publik", "This app uses your publik account. Tap Sign in with publik and sign in here. No browser opens.",
            note, listOf("sign_in" to "Sign in with publik"))

    /** The gate (see the top of the file). Returns once the person is signed in. */
    suspend fun ensureSignedIn(ui: GateUI) {
        var signNote: String? = null
        var refused = 0
        while (true) {
            var stored = load()
            if (stored == null) {
                when (val p = provision()) {
                    is Provisioned.Ok -> stored = p.stored
                    is Provisioned.Failed -> { ui.show(gateScreen("unreachable", message = p.message)); continue }
                }
            }
            val r = try { readWallet(stored.key) } catch (_: Unreachable) {
                // publik did not answer. A phone that signed in before opens on that sign-in.
                if (stored.claimed) { startTelemetry(); return }
                ui.show(gateScreen("unreachable"))
                continue
            }
            if (r.status == 401 || r.status == 403) {
                // publik refused the key: forget it and provision again, once; a second refusal in a row waits for Retry.
                prefs.edit().remove(INSTALL_KEY).commit()
                if (++refused < 2) continue
                refused = 0
                ui.show(gateScreen("unreachable", message = r.message ?: "publik did not accept the key of this phone."))
                continue
            }
            refused = 0
            val w = r.wallet!!
            if (stored.claimed != w.claimed) { stored = stored.copy(claimed = w.claimed); try { save(stored) } catch (_: Throwable) {} }
            if (!w.claimed) {
                // The sign-in runs inside the app, then the loop reads GET /wallet again. No poll while the view is open.
                val a = ui.show(gateScreen("sign_in", signNote))
                val embed = embedUrlFor(w.embedUrl ?: stored.embedUrl, w.claimUrl ?: stored.claimUrl)
                if (a == "sign_in") {
                    signNote = if (embed == null) SIGN_IN_NO_LINK else null
                    if (embed != null) try { ui.signIn(embed) } catch (_: Throwable) {} // "done" or "closed": read GET /wallet again
                }
                continue
            }
            startTelemetry()
            return
        }
    }

    /** The builder's check (a phone app has no PUBLIK_SELF_TEST switch): log it from a test build. */
    suspend fun selfTest(): String = try {
        when (val p = provision()) {
            is Provisioned.Failed -> "publik self-test: failed: ${p.message ?: UNREACHABLE}"
            is Provisioned.Ok -> readWallet(p.stored.key).let { r ->
                if (r.wallet == null) "publik self-test: failed: ${r.message ?: "GET /wallet answered ${r.status}"}" else "publik self-test: ok $APP_SLUG $APP_VERSION"
            }
        }
    } catch (e: Throwable) { "publik self-test: failed: ${e.message}" }

    // ---------- usage counting: /skills/telemetry.md sections 3-5 ----------
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var timer: Job? = null
    private var started = false
    private val foreground = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) { if (started && timer == null) arm() }
        override fun onStop(owner: LifecycleOwner) { pause() }
    }

    /** Off when the person turned it off in the app (setCountUse(false)). */
    private fun usageOff(): Boolean = prefs.getString(COUNT_USE_KEY, null) == "0"
    /** A setting in the app: "Count app use". On unless the person turns it off. */
    fun setCountUse(on: Boolean) {
        prefs.edit().putString(COUNT_USE_KEY, if (on) "1" else "0").commit()
        if (!on) pause() else if (started && timer == null) arm()
    }
    fun countUse(): Boolean = !usageOff()

    private fun newUUID(): String = UUID.randomUUID().toString().lowercase()

    /** One random UUID for this app on this phone (telemetry only). */
    private fun telemetryInstallId(): String {
        val saved = prefs.getString(TELEMETRY_ID_KEY, null)
        if (saved != null && Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$").matches(saved)) return saved
        return newUUID().also { prefs.edit().putString(TELEMETRY_ID_KEY, it).apply() }
    }

    private fun sendEvent(event: String) {
        val say = { result: Any -> if (BuildConfig.DEBUG) Log.d("publik", "publik-telemetry: $event -> $result") }
        try {
            if (usageOff()) return say("off (opt-out)")
            val body = JSONObject().put("v", 1).put("app", APP_SLUG).put("install_id", telemetryInstallId()).put("event", event)
                .put("app_version", APP_VERSION.removePrefix("v").removePrefix("V")).put("os", OS)
            say(request("/api/v1/telemetry", "POST", load()?.key, body, 5_000).status)
        } catch (e: Throwable) { say(e.javaClass.simpleName) }
    }

    private fun arm() {
        timer = scope.launch {
            while (isActive) { delay(TELEMETRY_INTERVAL_SECONDS * 1000); sendEvent("active_session") }
        }
    }

    private fun pause() { timer?.cancel(); timer = null }

    /** Called by the gate. app_opened now, active_session every 30 minutes while the app is in the foreground; never fails the app. */
    fun startTelemetry() {
        if (started) return
        started = true
        scope.launch(Dispatchers.Main) { ProcessLifecycleOwner.get().lifecycle.addObserver(foreground) }
        arm()
        scope.launch { sendEvent("app_opened") }
    }

    fun stopTelemetry() {
        pause()
        scope.launch(Dispatchers.Main) { ProcessLifecycleOwner.get().lifecycle.removeObserver(foreground) }
        started = false
    }
}
