package com.metrolist.shared.auth

import com.metrolist.innertubex.utils.parseCookieString
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.utils.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.URLProtocol
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val TAG = "YouTubeCookies"
private const val ROTATE_COOKIES_URL = "https://accounts.youtube.com/RotateCookies"
private const val ROTATE_COOKIES_ORIGIN = "https://accounts.youtube.com"
private const val ROTATE_COOKIES_BODY = """[000,"-0000000000000000000"]"""

// YouTube's own pages rotate at this interval and get HTTP 429 when they ask much sooner.
private val rotationInterval = 10.minutes
private val minimumRotationGap = 1.minutes
private val browserRenewalInterval = 8.minutes

// Google sets these on sign-ins that only the browser profile they were made in can renew.
private val boundCookieNames = setOf("__Secure-1PSIDRTS", "__Secure-3PSIDRTS")
private val persistedCookieNames = setOf("__Secure-1PSIDTS", "__Secure-3PSIDTS") + boundCookieNames
private val rotatedCookieNames = persistedCookieNames + setOf("SIDCC", "__Secure-1PSIDCC", "__Secure-3PSIDCC")

// These stay the same for the whole sign-in, so they tie rotated values to the sign-in that received them.
private val identityCookieNames = listOf("SID", "__Secure-1PSID", "__Secure-3PSID")

/**
 * Keeps the short-lived cookies of the saved YouTube sign-in current, as an open YouTube tab does.
 *
 * Fresh values are laid over outgoing Cookie headers instead of replacing the session's cookie, because a session change
 * cancels every request in progress.
 */
object YouTubeCookieRotation {
    private val lock = SynchronizedObject()
    private val rotationMutex = Mutex()
    private var identity: Map<String, String> = emptyMap()
    private var fresh: Map<String, String> = emptyMap()
    private var lastAttempt: TimeMark? = null

    /** Renews a sign-in through the browser profile it was made in and returns that profile's cookies, or null. */
    var browserRenewal: (suspend (savedCookie: String) -> String?)? = null

    /** Returns [cookie] with rotated values in place, or unchanged when it belongs to another sign-in. */
    fun apply(cookie: String): String {
        val parsed = parseCookieString(cookie)
        val values = synchronized(lock) { if (activate(parsed)) fresh else emptyMap() }
        if (values.isEmpty()) return cookie
        return (parsed + values).entries.joinToString("; ") { (name, value) -> "$name=$value" }
    }

    /** Records rotated cookies from a response to a request that sent [requestCookie]. */
    internal fun store(
        requestCookie: String,
        setCookies: List<String>,
    ): Boolean {
        val updates = setCookies.mapNotNull(::parseRotatedCookie).toMap()
        if (updates.isEmpty()) return false
        return synchronized(lock) {
            if (!activate(parseCookieString(requestCookie))) return@synchronized false
            val previous = fresh
            fresh = previous + updates
            val rotated = persistedCookieNames.any { fresh[it] != previous[it] }
            // SIDCC changes on every response, so it is only written along with a rotation.
            if (rotated) {
                Settings.shared.youTubeRotatedCookies =
                    (identity + fresh).entries.joinToString("; ") { (name, value) -> "$name=$value" }
            }
            rotated
        }
    }

    /** Returns true when newer cookies than [rejectedCookie] are available, asking YouTube for them if needed. */
    internal suspend fun renew(
        client: HttpClient,
        rejectedCookie: String,
    ): Boolean = rotate(client, rejectedCookie)

    /** Asks YouTube for new cookies. Returns true when it issued some. */
    private suspend fun rotate(
        client: HttpClient,
        rejectedCookie: String? = null,
    ): Boolean =
        rotationMutex.withLock {
            val cookie = Settings.shared.innerTubeCookie
            if (Settings.shared.credentialsPending || !hasSupportedYouTubeAuthCookie(cookie)) return false
            // Another rotation may have finished while the rejected request was out.
            if (rejectedCookie != null && rotatingValues(apply(cookie)) != rotatingValues(rejectedCookie)) return true
            if (lastAttempt?.let { it.elapsedNow() < minimumRotationGap } == true) return false
            lastAttempt = TimeSource.Monotonic.markNow()
            try {
                val current = apply(cookie)
                val renewInBrowser = browserRenewal
                if (renewInBrowser != null && isBound(cookie)) {
                    val renewed = renewInBrowser(cookie)
                    val accepted = renewed != null && storeBrowserCookies(cookie, renewed)
                    val changed = rotatingValues(apply(cookie)) != rotatingValues(current)
                    Logger.w(TAG, "Browser renewal succeeded=${renewed != null} accepted=$accepted changed=$changed")
                    return changed
                }
                val response =
                    client.post(ROTATE_COOKIES_URL) {
                        timeout { requestTimeoutMillis = 15_000 }
                        contentType(ContentType.Application.Json)
                        header(HttpHeaders.Origin, ROTATE_COOKIES_ORIGIN)
                        header(HttpHeaders.Cookie, current)
                        setBody(ROTATE_COOKIES_BODY)
                    }
                // The client plugin has already stored the cookies from this response.
                val rotated = rotatingValues(apply(cookie)) != rotatingValues(current)
                // Names only; the values are credentials.
                val received =
                    response.headers
                        .getAll(HttpHeaders.SetCookie)
                        .orEmpty()
                        .map { it.substringBefore('=').trim() }
                Logger.w(
                    TAG,
                    "Cookie rotation status=${response.status.value} rotated=$rotated " +
                        "sent=${rotatingValues(current).keys} received=$received",
                )
                rotated
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Logger.w(TAG, "Cookie rotation failed type=${error::class.simpleName}")
                false
            }
        }

    suspend fun keepAlive(client: HttpClient) {
        while (true) {
            val _ = rotate(client)
            val bound = browserRenewal != null && isBound(Settings.shared.innerTubeCookie)
            delay(if (bound) browserRenewalInterval else rotationInterval)
        }
    }

    private fun isBound(cookie: String) = parseCookieString(cookie).keys.any { it in boundCookieNames }

    /** Takes over the renewable cookies of [renewed], unless it belongs to another sign-in than [savedCookie]. */
    internal fun storeBrowserCookies(
        savedCookie: String,
        renewed: String,
    ): Boolean {
        val cookies = parseCookieString(renewed)
        val saved = parseCookieString(savedCookie)
        return synchronized(lock) {
            if (identityOf(cookies) != identityOf(saved) || !activate(saved)) return@synchronized false
            fresh = cookies.filterKeys { it in rotatedCookieNames }
            Settings.shared.youTubeRotatedCookies =
                (identity + fresh).entries.joinToString("; ") { (name, value) -> "$name=$value" }
            true
        }
    }

    // Runs under [lock]. Only the saved sign-in is tracked, so a candidate sign-in cannot displace it.
    private fun activate(cookies: Map<String, String>): Boolean {
        val requested = identityOf(cookies)
        if (requested.isEmpty()) return false
        if (requested == identity) return true
        if (requested != identityOf(parseCookieString(Settings.shared.innerTubeCookie))) return false
        val saved = parseCookieString(Settings.shared.youTubeRotatedCookies)
        identity = requested
        fresh = if (identityOf(saved) == requested) saved.filterKeys { it in rotatedCookieNames } else emptyMap()
        return true
    }

    private fun rotatingValues(cookie: String) = parseCookieString(cookie).filterKeys { it in persistedCookieNames }

    private fun identityOf(cookies: Map<String, String>): Map<String, String> =
        identityCookieNames.mapNotNull { name -> cookies[name]?.takeIf(String::isNotBlank)?.let { name to it } }.toMap()
}

private fun parseRotatedCookie(header: String): Pair<String, String>? {
    val name = header.substringBefore('=').trim()
    if (name !in rotatedCookieNames) return null
    val value = header.substringAfter('=').substringBefore(';').trim()
    val removed = header.split(';').drop(1).any { it.trim().equals("Max-Age=0", ignoreCase = true) }
    return (name to value).takeUnless { removed || value.isEmpty() || value.equals("EXPIRED", ignoreCase = true) }
}

internal val YouTubeCookieRotationPlugin =
    createClientPlugin("YouTubeCookieRotation") {
        client.plugin(HttpSend).intercept { request ->
            val host = request.url.host
            val cookie = request.headers[HttpHeaders.Cookie]
            val isYouTube = host == "youtube.com" || host.endsWith(".youtube.com")
            if (cookie == null || !isYouTube || request.url.protocol != URLProtocol.HTTPS) return@intercept execute(request)
            request.headers[HttpHeaders.Cookie] = YouTubeCookieRotation.apply(cookie)
            execute(request).also { call ->
                if (call.response.status.isSuccess()) {
                    val _ =
                        YouTubeCookieRotation.store(
                            cookie,
                            call.response.headers
                                .getAll(HttpHeaders.SetCookie)
                                .orEmpty(),
                        )
                }
            }
        }
    }
