package com.advnotes.app.ai

import com.advnotes.app.i18n.tr

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import com.advnotes.app.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * "Sign in with ChatGPT" using the same public OAuth flows as the open-source Codex CLI.
 *
 * The primary flow is the device-code flow (`codex login --device-auth`): the app shows a short
 * code, the user enters it at auth.openai.com/codex/device, and the app polls for the result.
 * It needs no loopback redirect, which on Android is the fragile part — a Custom Tab redirecting
 * to localhost can drop the connection ("Broken pipe") before the app ever sees the code.
 * The loopback flow ([signIn]) stays as a fallback, with a paste-the-URL escape hatch
 * ([completeFromUrl]).
 */
class ChatGptAuth(private val settings: SettingsStore) {
    companion object {
        private const val CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
        private const val ISSUER = "https://auth.openai.com"
        private const val PORT = 1455
        private const val REDIRECT = "http://localhost:$PORT/auth/callback"
        private const val DEVICE_PAGE = "$ISSUER/codex/device"
        private const val DEVICE_REDIRECT = "$ISSUER/deviceauth/callback"

        /** A device-code grant in progress: show [userCode] and poll every [intervalSec]. */
        data class DeviceCode(val deviceAuthId: String, val userCode: String, val intervalSec: Long)

        sealed interface DevicePoll {
            data object Pending : DevicePoll
            data object SlowDown : DevicePoll
            data class Done(val authorizationCode: String, val codeVerifier: String) : DevicePoll
            data class Failed(val code: String, val serverMessage: String? = null) : DevicePoll
        }

        internal fun parseDeviceCode(body: String): DeviceCode? = runCatching {
            val o = Http.json.parseToJsonElement(body).jsonObject
            DeviceCode(
                deviceAuthId = o["device_auth_id"].str() ?: return null,
                userCode = o["user_code"].str() ?: return null,
                intervalSec = o["interval"].str()?.toLongOrNull()?.coerceIn(1, 60) ?: 5,
            )
        }.getOrNull()

        internal fun parseDevicePoll(status: Int, body: String): DevicePoll = runCatching {
            val o = Http.json.parseToJsonElement(body).jsonObject
            if (status in 200..299) {
                val code = o["authorization_code"].str()
                val verifier = o["code_verifier"].str()
                if (code != null && verifier != null) DevicePoll.Done(code, verifier)
                else DevicePoll.Failed("unexpected")
            } else {
                val err = o["error"].obj()
                when (err?.get("code").str()) {
                    "deviceauth_authorization_pending", "authorization_pending" -> DevicePoll.Pending
                    "slow_down" -> DevicePoll.SlowDown
                    "deviceauth_authorization_expired", "expired_token" ->
                        DevicePoll.Failed("expired")
                    "access_denied" -> DevicePoll.Failed("denied")
                    else -> DevicePoll.Failed("failed", err?.get("message").str())
                }
            }
        }.getOrElse { DevicePoll.Failed("unexpected") }
        private const val K_ACCESS = "chatgpt_access"
        private const val K_REFRESH = "chatgpt_refresh"
        private const val K_ID = "chatgpt_id_token"
        private const val K_ACCOUNT = "chatgpt_account"
        private const val K_EMAIL = "chatgpt_email"
    }

    private var verifier: String? = null
    private var state: String? = null
    private var servers: List<ServerSocket> = emptyList()
    private val refreshLock = Mutex()

    fun isSignedIn() = settings.secret(K_REFRESH) != null
    fun accountId(): String? = settings.secret(K_ACCOUNT)
    fun email(): String? = settings.secret(K_EMAIL)

    fun signOut() {
        listOf(K_ACCESS, K_REFRESH, K_ID, K_ACCOUNT, K_EMAIL).forEach { settings.setSecret(it, null) }
    }

    private fun randomUrlSafe(bytes: Int): String {
        val b = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    /** Opens the browser and waits (up to 5 minutes) for the loopback redirect. */
    suspend fun signIn(context: Context) {
        val v = randomUrlSafe(64)
        val st = randomUrlSafe(24)
        verifier = v; state = st
        val challenge = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(v.toByteArray()),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        val url = Uri.parse("$ISSUER/oauth/authorize").buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("redirect_uri", REDIRECT)
            .appendQueryParameter("scope", "openid profile email offline_access")
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("id_token_add_organizations", "true")
            .appendQueryParameter("codex_cli_simplified_flow", "true")
            .appendQueryParameter("state", st)
            .appendQueryParameter("originator", "codex_cli_rs")
            .build()

        // "localhost" may resolve to ::1 first on Android; listening only on 127.0.0.1 then
        // makes the browser's redirect miss the server entirely. Listen on both loopbacks.
        val sockets = withContext(Dispatchers.IO) {
            servers.forEach { runCatching { it.close() } }
            listOf("127.0.0.1", "::1").mapNotNull { addr ->
                runCatching { ServerSocket(PORT, 8, InetAddress.getByName(addr)) }.getOrNull()
            }.also { servers = it }
        }
        if (sockets.isEmpty()) throw AiException(tr("Sign-in failed."))
        withContext(Dispatchers.Main) { launchAuthTab(context, url) }
        try {
            val code = withTimeout(5 * 60_000) {
                coroutineScope {
                    val waits = sockets.map { async(Dispatchers.IO) { waitForCode(it, st) } }
                    try {
                        select { waits.forEach { w -> w.onAwait { it } } }
                    } finally {
                        sockets.forEach { runCatching { it.close() } }
                        waits.forEach { it.cancel() }
                    }
                }
            }
            exchange(code, v)
        } finally {
            sockets.forEach { runCatching { it.close() } }
            servers = emptyList()
        }
    }

    /**
     * Device-code sign-in: requests a code, reports it via [onUserCode] (on the main thread) so
     * the UI can show it, opens the device page, and polls until the user approves, the code
     * expires (~15 minutes), or the coroutine is cancelled.
     */
    suspend fun signInDevice(context: Context, onUserCode: (String) -> Unit) {
        val device = requestDeviceCode()
        withContext(Dispatchers.Main) {
            onUserCode(device.userCode)
            // Carry the code in the URL so the user never has to read a 9-character string in
            // the app, switch to the browser, and type it from memory: the device page
            // redirects to its authorize step with the code already filled in. The UI also
            // copies the code to the clipboard as a fallback.
            val url = Uri.parse(DEVICE_PAGE).buildUpon()
                .appendQueryParameter("user_code", device.userCode).build()
            launchAuthTab(context, url)
        }
        var intervalSec = device.intervalSec
        var transientFailures = 0
        val deadline = System.currentTimeMillis() + 15 * 60_000
        while (System.currentTimeMillis() < deadline) {
            delay(intervalSec * 1000)
            val poll = try {
                val body = buildJsonObject {
                    put("device_auth_id", device.deviceAuthId)
                    put("user_code", device.userCode)
                }.toString()
                val req = Request.Builder().url("$ISSUER/api/accounts/deviceauth/token")
                    .post(body.toRequestBody("application/json".toMediaType())).build()
                Http.client.newCall(req).await().use { r -> parseDevicePoll(r.code, r.body?.string().orEmpty()) }
            } catch (e: IOException) {
                // A dropped poll (network switch, "Broken pipe", …) must not kill the sign-in:
                // the code is still valid, so keep polling a few times before giving up.
                if (++transientFailures > 5) throw AiException(tr("Connection interrupted during sign-in. Check your connection and try again."))
                continue
            }
            transientFailures = 0
            when (poll) {
                DevicePoll.Pending -> Unit
                DevicePoll.SlowDown -> intervalSec += 5
                is DevicePoll.Done -> { exchange(poll.authorizationCode, poll.codeVerifier, DEVICE_REDIRECT); return }
                is DevicePoll.Failed -> throw AiException(
                    poll.serverMessage ?: when (poll.code) {
                        "expired" -> tr("The sign-in code expired. Start the sign-in again.")
                        "denied" -> tr("Sign-in was declined.")
                        "unexpected" -> tr("Unexpected response from the sign-in server.")
                        else -> tr("Sign-in failed.")
                    }
                )
            }
        }
        throw AiException(tr("The sign-in code expired. Start the sign-in again."))
    }

    private suspend fun requestDeviceCode(): DeviceCode {
        val body = buildJsonObject { put("client_id", CLIENT_ID) }.toString()
        val req = Request.Builder().url("$ISSUER/api/accounts/deviceauth/usercode")
            .post(body.toRequestBody("application/json".toMediaType())).build()
        val resp = try {
            Http.client.newCall(req).await()
        } catch (e: IOException) {
            throw AiException(tr("Connection interrupted during sign-in. Check your connection and try again."))
        }
        resp.use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw AiException(errorMessage(r.code, text))
            return parseDeviceCode(text)
                ?: throw AiException(tr("Unexpected response from the sign-in server."))
        }
    }

    /** Cancels a pending loopback wait. */
    fun cancel() { servers.forEach { runCatching { it.close() } } }

    /**
     * Opens the auth page as a partial Custom Tab (a sheet over the app) where supported.
     * A full-screen tab backgrounds the app, and Android may freeze the cached process —
     * which pauses the loopback server / device-code polling until the user comes back.
     * Keeping the app partly visible keeps it running, so the redirect lands immediately.
     * The tab also shares the browser's session, so an already-signed-in ChatGPT account
     * only has to approve: that is the SSO-like path.
     */
    private fun launchAuthTab(context: Context, url: Uri) {
        val height = (context.resources.displayMetrics.heightPixels * 0.85f).toInt()
        val intent = CustomTabsIntent.Builder()
            .setInitialActivityHeightPx(height, CustomTabsIntent.ACTIVITY_HEIGHT_ADJUSTABLE)
            .build()
        runCatching { intent.launchUrl(context, url) }
            .onFailure { CustomTabsIntent.Builder().build().launchUrl(context, url) }
    }

    private suspend fun waitForCode(socket: ServerSocket, expectedState: String): String = withContext(Dispatchers.IO) {
        while (true) {
            val client = try { socket.accept() } catch (e: SocketException) { throw AiException(tr("Sign-in cancelled")) }
            client.use { c ->
                // Browsers open speculative/preconnect sockets and ask for /favicon.ico; a socket
                // the browser has already dropped must not abort the sign-in ("Broken pipe").
                val reqLine = runCatching { c.getInputStream().bufferedReader().readLine() }.getOrNull().orEmpty()
                val path = reqLine.split(" ").getOrNull(1).orEmpty()
                if (!path.startsWith("/auth/callback")) {
                    runCatching {
                        c.getOutputStream().apply {
                            write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            flush()
                        }
                    }
                    return@use
                }
                val query = parseQuery(path.substringAfter('?', ""))
                val ok = query["code"] != null && query["state"] == expectedState
                val html = if (ok) "<h2>Signed in to Adv Notes.</h2><p><a href='advnotes://signed-in'>Return to the app</a></p>" +
                    "<script>location.href='advnotes://signed-in'</script>"
                else "<h2>Sign-in failed</h2><p>${query["error_description"] ?: query["error"] ?: "Unexpected request"}</p>"
                val bytes = "<html><body style='font-family:sans-serif;padding:2em'>$html</body></html>".toByteArray()
                // The code matters, not this page: ignore a failed write to a dropped socket.
                runCatching {
                    c.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(bytes); flush()
                    }
                }
                if (ok) return@withContext query["code"]!!
                if (query["error"] != null) {
                    throw AiException(query["error_description"] ?: query["error"]!!)
                }
            }
        }
        @Suppress("UNREACHABLE_CODE") ""
    }

    /** Fallback: the user pastes the localhost URL their browser ended up on. */
    suspend fun completeFromUrl(pasted: String) {
        val v = verifier ?: throw AiException(tr("Start the sign-in first."))
        val q = parseQuery(pasted.substringAfter('?', ""))
        val code = q["code"] ?: throw AiException(tr("That URL has no ?code= parameter."))
        if (q["state"] != null && q["state"] != state) throw AiException(tr("State mismatch — start the sign-in again."))
        cancel()
        exchange(code, v)
    }

    private fun parseQuery(q: String): Map<String, String> = q.split('&').filter { it.contains('=') }.associate {
        val (k, v) = it.split('=', limit = 2)
        URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
    }

    private suspend fun exchange(code: String, verifier: String, redirect: String = REDIRECT) {
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", redirect)
            .add("client_id", CLIENT_ID)
            .add("code_verifier", verifier)
            .build()
        tokenRequest(form)
    }

    private suspend fun tokenRequest(form: FormBody) {
        val req = Request.Builder().url("$ISSUER/oauth/token").post(form).build()
        val resp = try {
            Http.client.newCall(req).await()
        } catch (e: IOException) {
            throw AiException(tr("Connection interrupted during sign-in. Check your connection and try again."))
        }
        resp.use { r ->
            val body = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw AiException(errorMessage(r.code, body))
            val o = Http.json.parseToJsonElement(body).jsonObject
            o["access_token"].str()?.let { settings.setSecret(K_ACCESS, it) }
            o["refresh_token"].str()?.let { settings.setSecret(K_REFRESH, it) }
            o["id_token"].str()?.let { id ->
                settings.setSecret(K_ID, id)
                val claims = jwtClaims(id)
                claims?.get("email").str()?.let { settings.setSecret(K_EMAIL, it) }
                claims?.get("https://api.openai.com/auth").obj()?.get("chatgpt_account_id").str()
                    ?.let { settings.setSecret(K_ACCOUNT, it) }
            }
        }
    }

    private fun jwtClaims(jwt: String) = runCatching {
        val part = jwt.split('.')[1]
        val json = String(Base64.decode(part, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
        Http.json.parseToJsonElement(json).jsonObject
    }.getOrNull()

    /** Returns an access token, refreshing it when it expires within 5 minutes. */
    suspend fun validAccessToken(): String? = refreshLock.withLock {
        val access = settings.secret(K_ACCESS)
        val refresh = settings.secret(K_REFRESH) ?: return null
        val exp = access?.let { jwtClaims(it)?.get("exp").str()?.toLongOrNull() } ?: 0L
        if (access != null && exp * 1000 - System.currentTimeMillis() > 5 * 60_000) return access
        tokenRequest(
            FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", refresh)
                .add("client_id", CLIENT_ID)
                .add("scope", "openid profile email")
                .build()
        )
        settings.secret(K_ACCESS)
    }
}
