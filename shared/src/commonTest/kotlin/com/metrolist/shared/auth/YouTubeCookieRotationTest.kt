package com.metrolist.shared.auth

import com.metrolist.innertubex.utils.parseCookieString
import com.metrolist.shared.settings.Settings
import com.russhwolf.settings.MapSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class YouTubeCookieRotationTest {
    private val previousSettings = Settings.shared

    @AfterTest
    fun tearDown() = Settings.replaceSharedForTest(previousSettings)

    @Test
    fun rotatedCookiesReplaceStaleOnesOnlyForTheSavedSignIn() =
        runTest {
            val saved = "SID=rotation-a; SAPISID=key; __Secure-1PSIDTS=old; LOGIN_INFO=info"
            Settings.replaceSharedForTest(Settings(MapSettings()).apply { innerTubeCookie = saved })
            val sent = mutableListOf<Pair<String, String?>>()
            val client =
                HttpClient(
                    MockEngine { request ->
                        sent += request.url.host to request.headers[HttpHeaders.Cookie]
                        val cookies =
                            if (request.url.encodedPath == "/RotateCookies") {
                                // YouTube answers HTTP 400 when the body is sent as a quoted JSON string.
                                assertEquals("""[000,"-0000000000000000000"]""", request.body.toByteArray().decodeToString())
                                listOf("__Secure-1PSIDTS=new; Domain=.youtube.com; Secure", "LOGIN_INFO=other; Path=/", "SIDCC=EXPIRED; Max-Age=0")
                            } else {
                                emptyList()
                            }
                        respond("", HttpStatusCode.OK, headersOf(HttpHeaders.SetCookie, cookies))
                    },
                ) {
                    install(HttpTimeout)
                    install(ContentNegotiation) { json() }
                    install(YouTubeCookieRotationPlugin)
                }
            try {
                assertTrue(YouTubeCookieRotation.renew(client, saved))
                assertEquals("accounts.youtube.com", sent.single().first)
                // A second rejection of the old cookie uses the new one without asking again.
                assertTrue(YouTubeCookieRotation.renew(client, saved))
                assertEquals(1, sent.size)

                suspend fun cookieSentTo(
                    url: String,
                    cookie: String,
                ): Map<String, String> {
                    client.get(url) { header(HttpHeaders.Cookie, cookie) }
                    return parseCookieString(sent.last().second.orEmpty())
                }

                val music = cookieSentTo("https://music.youtube.com/", saved)
                assertEquals(parseCookieString(saved) + ("__Secure-1PSIDTS" to "new"), music)
                assertEquals("old", cookieSentTo("https://youtube.com.example.org/", saved)["__Secure-1PSIDTS"])
                val otherAccount = saved.replace("rotation-a", "rotation-b")
                assertEquals("old", cookieSentTo("https://music.youtube.com/", otherAccount)["__Secure-1PSIDTS"])

                assertEquals("new", parseCookieString(Settings.shared.youTubeRotatedCookies)["__Secure-1PSIDTS"])
                assertFalse("SIDCC" in parseCookieString(Settings.shared.youTubeRotatedCookies))
            } finally {
                client.close()
            }
        }

    @Test
    fun savedRotationSurvivesARestart() {
        val saved = "SID=restart; SAPISID=key; __Secure-3PSIDTS=old"
        Settings.replaceSharedForTest(
            Settings(MapSettings()).apply {
                innerTubeCookie = saved
                youTubeRotatedCookies = "SID=restart; __Secure-3PSIDTS=rotated"
            },
        )
        assertEquals("rotated", parseCookieString(YouTubeCookieRotation.apply(saved))["__Secure-3PSIDTS"])
    }

    @Test
    fun boundSignInIsRenewedThroughItsBrowserProfile() {
        val saved = "SID=bound; SAPISID=key; __Secure-1PSIDTS=old; __Secure-1PSIDRTS=old"
        Settings.replaceSharedForTest(Settings(MapSettings()).apply { innerTubeCookie = saved })

        assertFalse(YouTubeCookieRotation.storeBrowserCookies(saved, "SID=other; __Secure-1PSIDTS=wrong"))
        assertEquals("old", parseCookieString(YouTubeCookieRotation.apply(saved))["__Secure-1PSIDTS"])

        assertTrue(YouTubeCookieRotation.storeBrowserCookies(saved, "SID=bound; SAPISID=x; __Secure-1PSIDTS=new; __Secure-1PSIDRTS=new"))
        val sent = parseCookieString(YouTubeCookieRotation.apply(saved))
        assertEquals(parseCookieString(saved) + mapOf("__Secure-1PSIDTS" to "new", "__Secure-1PSIDRTS" to "new"), sent)
        assertEquals("new", parseCookieString(Settings.shared.youTubeRotatedCookies)["__Secure-1PSIDRTS"])
    }
}
