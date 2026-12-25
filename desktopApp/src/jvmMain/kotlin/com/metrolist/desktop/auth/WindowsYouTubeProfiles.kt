package com.metrolist.desktop.auth

import com.metrolist.desktop.utils.prepareAppOwnedDirectory
import com.metrolist.innertubex.utils.parseCookieString
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.utils.Logger
import com.metrolist.shared.utils.PortableMode
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * Browser profiles kept from Windows sign-ins.
 *
 * Google binds some sign-ins to the profile they were made in, so the profile has to stay for the sign-in to be renewed.
 * Each one is stored with a hash of the sign-in it belongs to. The browser encrypts its cookies for the Windows user.
 */
internal object WindowsYouTubeProfiles {
    private val localAppData =
        System.getenv("LOCALAPPDATA")?.takeIf(String::isNotBlank)?.let(::File)
            ?: File(System.getProperty("user.home"), "AppData/Local")

    // Names stay short because browser profiles nest deeply and Windows limits path lengths.
    private val root = File(localAppData, "Metrolist/YouTubeLogin/${PortableMode.id?.take(16) ?: "installed"}")

    /** Creates an empty profile for a new sign-in. */
    fun create(): File =
        File(root, UUID.randomUUID().toString().take(8)).also { prepareAppOwnedDirectory(it, localAppData) }

    fun browserData(profile: File) = File(profile, "wv")

    /** Records which sign-in [profile] holds. */
    fun bind(
        profile: File,
        cookie: String,
    ) {
        val signIn = signInId(cookie) ?: return
        File(profile, MARKER).writeText(signIn)
    }

    fun delete(profile: File) {
        if (profile.parentFile != root) return
        repeat(5) {
            if (!profile.exists() || profile.deleteRecursively()) return
            Thread.sleep(300)
        }
    }

    /** Deletes every profile that does not belong to the saved sign-in. */
    fun deleteUnused() {
        if (Settings.shared.credentialsPending) return
        val current = signInId(Settings.shared.innerTubeCookie)
        root
            .listFiles(File::isDirectory)
            .orEmpty()
            .filter { current == null || markerOf(it) != current }
            .forEach(::delete)
    }

    suspend fun renew(savedCookie: String): String? {
        val signIn = signInId(savedCookie) ?: return null
        val profile = root.listFiles(File::isDirectory).orEmpty().firstOrNull { markerOf(it) == signIn }
        if (profile == null) {
            Logger.w(TAG, "No browser profile is kept for this sign-in; signing in again creates one")
            return null
        }
        val helper = windowsLoginHelper() ?: return null
        var exitCode: Int? = null
        val output =
            withTimeoutOrNull(75.seconds) {
                readWindowsLoginHelperOutput(
                    ProcessBuilder(helper.absolutePath, "--refresh", "--profile", browserData(profile).absolutePath),
                ) { exitCode = it }
            }
        if (output.isNullOrBlank()) {
            Logger.w(TAG, "Browser renewal helper returned nothing exitCode=$exitCode")
            return null
        }
        return Json.parseToJsonElement(output).jsonObject["cookie"]?.jsonPrimitive?.content?.takeIf(String::isNotBlank)
    }

    private fun markerOf(profile: File) = runCatching { File(profile, MARKER).readText().trim() }.getOrNull()

    private fun signInId(cookie: String): String? {
        val cookies = parseCookieString(cookie)
        val value = (cookies["__Secure-1PSID"] ?: cookies["SID"])?.takeIf(String::isNotBlank) ?: return null
        return MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private const val TAG = "YouTubeCookies"
    private const val MARKER = "signin.sha256"
}

internal fun windowsLoginHelper(): File? {
    val name = "metro-wv2-helper.exe"
    val resources = System.getProperty("compose.application.resources.dir")
    return if (resources != null) {
        listOf(File(resources, "windows/$name"), File(resources, name))
    } else {
        listOf(File("desktopApp/src/desktopMain/resources/windows/$name"), File("src/desktopMain/resources/windows/$name"))
    }.firstOrNull(File::exists)
}
