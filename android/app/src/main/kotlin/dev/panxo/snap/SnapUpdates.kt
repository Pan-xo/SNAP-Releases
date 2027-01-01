// SPDX-License-Identifier: GPL-3.0-or-later
package dev.panxo.snap

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import android.view.View
import android.widget.TextView
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

private const val LATEST = "https://api.github.com/repos/Pan-xo/SNAP-Releases/releases/latest"
private const val DOWNLOAD = "https://github.com/Pan-xo/SNAP-Releases/releases/download"
private const val DAY_MS = 86_400_000L

internal data class SnapRelease(
    val version: String, val code: Long, val notes: String, val size: Long, val digest: String,
) {
    val fileName get() = "SNAP-$version.apk"
    val url get() = "$DOWNLOAD/v$version/$fileName"

    companion object {
        private val tagPattern = Regex("v[0-9]{1,5}[.][0-9]{1,5}[.][0-9]{1,5}")
        private val buildLine = Regex("(?m)^Android build ([1-9][0-9]{0,9})$")

        fun parse(json: String, installedCode: Long): SnapRelease? {
            val release = JSONObject(json)
            if (release.getBoolean("draft") || release.getBoolean("prerelease")) return null
            val tag = release.getString("tag_name")
            require(tagPattern.matches(tag))
            val version = tag.drop(1)
            val body = release.getString("body").replace("\r\n", "\n")
            val build = buildLine.findAll(body).single()
            val code = build.groupValues[1].toLong()
            if (code <= installedCode) return null
            val assets = release.getJSONArray("assets")
            val asset = (0 until assets.length()).map { assets.getJSONObject(it) }
                .single { it.getString("name") == "SNAP-$version.apk" }
            require(asset.getString("state") == "uploaded")
            val size = asset.getLong("size")
            require(size in 1L..512L * 1024 * 1024)
            val digest = asset.getString("digest")
            require(Regex("sha256:[0-9a-f]{64}").matches(digest))
            val result = SnapRelease(version, code, body.removeRange(build.range).trim().take(2000),
                size, digest.substringAfter(':'))
            require(asset.getString("browser_download_url") == result.url)
            return result
        }
    }

    fun verifyBytes(input: InputStream, output: OutputStream? = null) {
        val hash = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= size)
            hash.update(buffer, 0, count)
            output?.write(buffer, 0, count)
        }
        require(total == size && hash.digest().joinToString("") { "%02x".format(it) } == digest)
    }

    fun download(context: Context): File {
        val directory = File(context.cacheDir, "verified-updates")
        check(directory.isDirectory || directory.mkdirs())
        val target = File(directory, fileName)
        if (target.isFile && target.length() == size) {
            val cached = runCatching { target.inputStream().use { verifyBytes(it) } }
            if (cached.isSuccess) {
                verifyPackage(context, target)
                return target
            }
        }
        val temporary = File.createTempFile("snap-", ".apk", context.cacheDir)
        try {
            val asset = withConnection(url) { request ->
                require(request.responseCode in listOf(302, 303, 307))
                URL(request.getHeaderField("Location")).also {
                    require(it.protocol == "https" && it.host == "release-assets.githubusercontent.com" &&
                        it.userInfo == null && it.port == -1)
                }
            }
            withConnection(asset.toExternalForm()) { request ->
                require(request.responseCode == 200)
                request.inputStream.use { input ->
                    temporary.outputStream().use { output -> verifyBytes(input, output) }
                }
            }
            verifyPackage(context, temporary)
            check(temporary.renameTo(target))
            directory.listFiles()?.filter { it != target && it.extension == "apk" }?.forEach { it.delete() }
            return target
        } finally {
            temporary.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyPackage(context: Context, apk: File) {
        val packages = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val installed = packages.getPackageInfo(context.packageName, flags)
        val downloaded = requireNotNull(packages.getPackageArchiveInfo(apk.path, flags))
        val signer = requireNotNull(installed.signingInfo).apkContentsSigners.single()
        require(downloaded.packageName == installed.packageName && downloaded.versionName == version &&
            downloaded.longVersionCode == code && code > installed.longVersionCode &&
            requireNotNull(downloaded.signingInfo).apkContentsSigners.single() == signer)
    }
}

private fun <T> withConnection(url: String, action: (HttpURLConnection) -> T): T {
    val connection = URL(url).openConnection() as HttpURLConnection
    return try {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 8_000
        connection.readTimeout = 20_000
        connection.setRequestProperty("User-Agent", "SNAP-Android")
        connection.setRequestProperty("Accept-Encoding", "identity")
        action(connection)
    } finally {
        connection.disconnect()
    }
}

internal class SnapUpdates(private val screen: MainActivity) {
    companion object {
        private val worker = Executors.newSingleThreadExecutor { Thread(it, "snap-update").apply { isDaemon = true } }

        internal fun due(last: Long, now: Long) = last <= 0 || now < last || now - last >= DAY_MS
    }

    val status = TextView(screen).apply {
        setTextColor(screen.palette.accent)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }
    private val app = screen.applicationContext
    private val settings = app.getSharedPreferences("release_checks", Context.MODE_PRIVATE)
    private var downloading = false
    private var checking = false
    private var showDetails = false
    private var dialog: AlertDialog? = null

    fun refresh(manual: Boolean = false) {
        if (downloading || dialog?.isShowing == true) return
        if (manual) {
            showDetails = true
            showMessage("Checking for updates…")
        }
        if (checking) return
        checking = true
        worker.execute {
            val result = runCatching {
                val now = System.currentTimeMillis()
                val fetch = due(settings.getLong("checked", 0), now)
                if (fetch && !due(settings.getLong("attempt", 0), now)) error("Last check failed")
                val json = if (fetch) {
                    settings.edit().putLong("attempt", now).apply()
                    withConnection(LATEST) { request ->
                        when (request.responseCode) {
                            404 -> ""
                            200 -> request.inputStream.use { readBounded(it, 256 * 1024).toString(Charsets.UTF_8) }
                            else -> error("Release service unavailable")
                        }
                    }
                } else settings.getString("latest", "").orEmpty()
                val release = if (json.isEmpty()) null else SnapRelease.parse(json, BuildConfig.VERSION_CODE.toLong())
                if (fetch) settings.edit().putString("latest", json).putLong("checked", now).apply()
                release
            }
            screen.runOnUiThread {
                checking = false
                val requested = showDetails
                showDetails = false
                if (screen.isFinishing || screen.isDestroyed || downloading) return@runOnUiThread
                val update = result.getOrNull()
                when {
                    update != null -> {
                        showMessage("SNAP ${update.version} is available · ${Formatter.formatFileSize(app, update.size)}")
                        if (requested && status.isShown && screen.hasWindowFocus()) offer(update)
                    }
                    requested && result.isFailure -> showMessage("Couldn’t check for updates. Next check within 24 hours.")
                    requested -> showMessage("No newer public release is available.")
                    else -> status.visibility = View.GONE
                }
            }
        }
    }

    private fun showMessage(message: String) {
        status.text = message
        status.visibility = View.VISIBLE
    }

    private fun offer(update: SnapRelease) {
        dialog = AlertDialog.Builder(screen).setTitle("SNAP ${update.version}")
            .setMessage("${Formatter.formatFileSize(app, update.size)}\n\n${update.notes}")
            .setNegativeButton("Later", null)
            .setPositiveButton("Download") { _, _ ->
                downloading = true
                showMessage("Downloading SNAP ${update.version}…")
                worker.execute {
                    val file = runCatching { update.download(app) }.getOrNull()
                    screen.runOnUiThread {
                        downloading = false
                        if (screen.isFinishing || screen.isDestroyed) return@runOnUiThread
                        if (file == null) {
                            showMessage("Update download or verification failed. Try again later.")
                        } else {
                            showMessage("Update verified. Check again to reopen the installer.")
                            if (status.isShown && screen.hasWindowFocus()) confirmInstall(file)
                        }
                    }
                }
            }.show()
    }

    private fun confirmInstall(file: File) {
        dialog = AlertDialog.Builder(screen).setTitle("Install verified update?")
            .setMessage("Android will ask you to confirm the update.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Continue") { _, _ ->
                runCatching {
                    if (!app.packageManager.canRequestPackageInstalls()) {
                        screen.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${app.packageName}")))
                        showMessage("Allow SNAP to install updates, then check again.")
                    } else {
                        val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", file)
                        screen.startActivity(Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    }
                }.onFailure { showMessage("Android couldn’t open the installer.") }
            }.show()
    }
}
