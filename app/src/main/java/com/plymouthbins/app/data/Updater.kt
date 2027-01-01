package com.plymouthbins.app.data

import android.content.Context
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import com.plymouthbins.app.work.InstallResultReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** An update that must not be installed. The message is shown to the user. */
class UpdateRejected(msg: String) : Exception(msg)

/**
 * Checks this project's GitHub releases, then downloads and installs the APK in-app.
 * Installing goes through a [PackageInstaller] session, which makes this app the owner of
 * its own updates: after the first one, Android 12+ may install the next without asking.
 */
object Updater {

    private const val REPO = "damonroberts95/plymouthBinApp"
    private const val URL = "https://api.github.com/repos/$REPO/releases/latest"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    data class Update(
        val tag: String,
        val htmlUrl: String,
        val apkUrl: String,
        val notes: String,
        /** Bytes GitHub says the APK holds, 0 if unknown. */
        val apkSize: Long = 0L,
        /** Lower-case hex SHA-256 from the release asset, empty if absent. */
        val apkSha256: String = "",
    )

    private fun request(url: String, accept: String = "*/*") = Request.Builder()
        .url(url)
        .header("Accept", accept)
        .header("User-Agent", "PlymouthBinsApp")
        .build()

    /** Returns the latest release if newer than [currentVersion], else null. Throws if the check fails. */
    suspend fun checkLatest(currentVersion: String): Update? = withContext(Dispatchers.IO) {
        client.newCall(request(URL, "application/vnd.github+json")).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("GitHub HTTP ${resp.code}")
            val j = JSONObject(resp.body?.string().orEmpty())
            val tag = j.optString("tag_name", "").trimStart('v')
            if (tag.isBlank() || !isNewer(tag, currentVersion)) return@withContext null
            val assets = j.optJSONArray("assets")
            val apk = (0 until (assets?.length() ?: 0))
                .mapNotNull { assets?.optJSONObject(it) }
                .firstOrNull { it.optString("name").endsWith(".apk", ignoreCase = true) }
            Update(
                tag = tag,
                htmlUrl = j.optString("html_url", ""),
                apkUrl = apk?.optString("browser_download_url").orEmpty(),
                notes = j.optString("body", "").take(300),
                apkSize = apk?.optLong("size") ?: 0L,
                apkSha256 = apk?.optString("digest").orEmpty()
                    .takeIf { it.startsWith("sha256:", ignoreCase = true) }
                    ?.substringAfter(':')?.lowercase().orEmpty(),
            )
        }
    }

    /**
     * Downloads the APK into the cache and checks its length, SHA-256 and signing key.
     * The installer makes the same signature check, but only says "app not installed".
     */
    suspend fun download(
        ctx: Context,
        update: Update,
        onProgress: (read: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        // Fixed names, so old builds never pile up in the cache.
        val target = File(dir, "update.apk")
        val partial = File(dir, "update.apk.part")
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            var read = 0L
            client.newCall(request(update.apkUrl)).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("Download HTTP ${resp.code}")
                val body = resp.body ?: throw IOException("Empty download")
                val total = update.apkSize.takeIf { it > 0 } ?: body.contentLength()
                body.byteStream().use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            sha.update(buffer, 0, n)
                            read += n
                            onProgress(read, total)
                        }
                    }
                }
                if (read == 0L || (total > 0 && read != total)) {
                    throw UpdateRejected("The download was incomplete. Please try again.")
                }
            }
            val hex = sha.digest().joinToString("") { "%02x".format(it) }
            if (update.apkSha256.isNotEmpty() && hex != update.apkSha256) {
                throw UpdateRejected("The download does not match the published release, so it was not installed.")
            }
            target.delete()
            if (!partial.renameTo(target)) throw IOException("Could not save the download")
            if (sameSigner(ctx, target) == false) {
                target.delete()
                throw UpdateRejected("The update is signed with a different key, so it was not installed.")
            }
            target
        } finally {
            partial.delete()
        }
    }

    /**
     * Whether [apk] is this app, signed with a key in its signing history.
     * Null when Android will not say; the installer then decides.
     */
    @Suppress("DEPRECATION")
    private fun sameSigner(ctx: Context, apk: File): Boolean? = runCatching {
        val pm = ctx.packageManager
        val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val flags = if (modern) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val theirs = pm.getPackageArchiveInfo(apk.path, flags) ?: return@runCatching null
        if (theirs.packageName != ctx.packageName) return@runCatching false
        val ours = pm.getPackageInfo(ctx.packageName, flags)
        fun certs(info: android.content.pm.PackageInfo) =
            if (modern) info.signingInfo?.let {
                if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory
            } else info.signatures
        val offered = certs(theirs)
        val accepted = certs(ours)
        if (offered.isNullOrEmpty() || accepted.isNullOrEmpty()) return@runCatching null
        offered.any { it in accepted }
    }.getOrNull()

    /**
     * Commits [apk] to an install session. Android answers through [InstallResultReceiver],
     * or by replacing this app, which ends the process.
     */
    suspend fun install(ctx: Context, apk: File) = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(apk.length())
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setRequestUpdateOwnership(true)
            }
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            try {
                apk.inputStream().use { input ->
                    session.openWrite("base.apk", 0, apk.length()).use { output ->
                        input.copyTo(output, 64 * 1024)
                        session.fsync(output)
                    }
                }
                session.commit(InstallResultReceiver.sender(app, id))
            } catch (e: Exception) {
                session.abandon()
                throw e
            }
        }
    }

    /** semver-lite comparator: split on '.', compare numerics. Non-numeric parts compared lex. */
    fun isNewer(latest: String, current: String): Boolean {
        val a = latest.split(".").map { it.toIntOrNull() ?: -1 }
        val b = current.split(".").map { it.toIntOrNull() ?: -1 }
        val len = maxOf(a.size, b.size)
        for (i in 0 until len) {
            val ai = a.getOrElse(i) { 0 }
            val bi = b.getOrElse(i) { 0 }
            if (ai != bi) return ai > bi
        }
        return false
    }
}
