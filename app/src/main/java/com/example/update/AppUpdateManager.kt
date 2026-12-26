package com.example.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val currentVersion: String) : UpdateState
    data class Available(
        val versionName: String,
        val versionCode: Int,
        val notes: String,
        val sizeBytes: Long?,
        val apkUrl: String,
        val sha256: String?
    ) : UpdateState

    data class Downloading(
        val bytesRead: Long,
        val totalBytes: Long?,
        val percent: Int?,
        val versionName: String
    ) : UpdateState

    data class ReadyToInstall(
        val versionName: String,
        val filePath: String,
        val sizeBytes: Long
    ) : UpdateState

    data class Failed(val message: String) : UpdateState
}

/**
 * In-app APK updater.
 *
 * Fetches an HTTPS JSON manifest (`UPDATE_MANIFEST_URL`):
 * `{"versionCode":9,"versionName":"2.7.0","apkUrl":"https://.../nova.apk","sizeBytes":123,"sha256":"<64 hex>","notes":"..."}`
 * If `versionCode` is newer than [BuildConfig.VERSION_CODE], downloads the APK into
 * `filesDir/updates/` with byte-accurate progress, verifies the optional SHA-256 digest and
 * package identity, then hands the file to the system package installer via FileProvider.
 * All network hops must stay on HTTPS; plain-HTTP redirects are refused.
 */
class AppUpdateManager(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        // Never downgrade an HTTPS manifest/APK request to cleartext via a redirect.
        .followSslRedirects(false)
        .build()

    private var activeJob: Job? = null
    @Volatile
    private var activeCall: Call? = null
    @Volatile
    private var cancelled = false
    @Volatile
    private var pendingInstallPath: String? = null

    val currentVersionName: String get() = BuildConfig.VERSION_NAME

    val isConfigured: Boolean
        get() = BuildConfig.UPDATE_MANIFEST_URL.trim().startsWith("https://")

    private val updateDir: File
        get() = File(appContext.filesDir, "updates")

    /** Checks the manifest and, when a newer version exists, downloads it automatically. */
    fun checkForUpdate() {
        if (activeJob?.isActive == true) return
        cancelled = false
        activeJob = scope.launch {
            _state.value = UpdateState.Checking
            try {
                val checked = fetchManifestState()
                _state.value = checked
                if (checked is UpdateState.Available) {
                    downloadInternal(checked)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!cancelled) {
                    _state.value = UpdateState.Failed(friendlyError(e, "Could not check for updates"))
                }
            }
        }
    }

    /** Starts downloading a previously discovered [UpdateState.Available] release. */
    fun downloadUpdate() {
        when (val current = _state.value) {
            is UpdateState.Available -> {
                if (activeJob?.isActive == true) return
                cancelled = false
                activeJob = scope.launch {
                    try {
                        downloadInternal(current)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!cancelled) {
                            _state.value = UpdateState.Failed(friendlyError(e, "Update download failed"))
                        }
                    }
                }
            }
            is UpdateState.Failed, is UpdateState.Idle -> checkForUpdate()
            else -> Unit
        }
    }

    /** Cancels an in-flight manifest check or APK download. */
    fun cancelDownload() {
        cancelled = true
        activeCall?.cancel()
        activeJob?.cancel()
        activeJob = null
        when (_state.value) {
            is UpdateState.Checking, is UpdateState.Available, is UpdateState.Downloading -> {
                _state.value = UpdateState.Idle
            }
            else -> Unit
        }
    }

    /**
     * Launches the system package installer for the downloaded APK.
     * When Android requires the "Install unknown apps" grant, opens the per-app settings screen
     * and remembers the pending install so [onAppResumed] can continue automatically.
     */
    fun install(activity: Activity): Boolean {
        val ready = _state.value as? UpdateState.ReadyToInstall ?: return false
        val file = File(ready.filePath)
        if (!file.isFile || file.length() <= 0L) {
            _state.value = UpdateState.Failed("Update file is missing. Please download again.")
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !appContext.packageManager.canRequestPackageInstalls()) {
            pendingInstallPath = ready.filePath
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appContext.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return try {
                appContext.startActivity(settingsIntent)
                false
            } catch (e: Exception) {
                pendingInstallPath = null
                _state.value = UpdateState.Failed("Enable 'Install unknown apps' for NOVA VPN, then tap Install again.")
                false
            }
        }
        return launchInstaller(activity, file)
    }

    /** Call from Activity.onResume to resume a pending install after the user grants permission. */
    fun onAppResumed(activity: Activity) {
        val pending = pendingInstallPath ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !appContext.packageManager.canRequestPackageInstalls()) {
            return
        }
        pendingInstallPath = null
        val ready = _state.value as? UpdateState.ReadyToInstall
        val file = File(pending)
        if (ready != null && ready.filePath == pending && file.isFile && file.length() > 0L) {
            launchInstaller(activity, file)
        }
    }

    private fun fetchManifestState(): UpdateState {
        val manifestUrl = BuildConfig.UPDATE_MANIFEST_URL.trim()
        return if (manifestUrl.startsWith("https://")) {
            fetchFromManifest(manifestUrl)
        } else {
            // No custom manifest URL configured — fall back to GitHub Releases API so the
            // updater works out of the box for sideloaded builds.
            fetchFromGitHubRelease()
        }
    }

    private fun fetchFromManifest(manifestUrl: String): UpdateState {
        val request = Request.Builder()
            .url(manifestUrl)
            .header("Accept", "application/json")
            .build()
        var parsed: UpdateState? = null
        execute(request) { response ->
            if (!response.isSuccessful) throw UpdateException("Update server returned HTTP ${response.code}")
            val body = response.body?.string() ?: throw UpdateException("Empty update manifest")
            if (body.length > 64 * 1024) throw UpdateException("Update manifest is too large")
            val json = try {
                JSONObject(body)
            } catch (e: Exception) {
                throw UpdateException("Update manifest is not valid JSON")
            }
            val remoteCode = json.optInt("versionCode", -1)
            val remoteName = json.optString("versionName").trim().take(64).ifBlank { "New version" }
            val apkUrl = json.optString("apkUrl").trim()
            val notes = json.optString("notes").trim().take(600)
            val size = json.optLong("sizeBytes", -1L).takeIf { it in 1L..MAX_APK_BYTES }
            val sha = json.optString("sha256").trim().lowercase().takeIf { SHA256_PATTERN.matches(it) }
            if (remoteCode <= 0) throw UpdateException("Update manifest is missing versionCode")
            if (remoteCode <= BuildConfig.VERSION_CODE) {
                parsed = UpdateState.UpToDate(BuildConfig.VERSION_NAME)
                return@execute
            }
            if (!apkUrl.startsWith("https://")) throw UpdateException("Update APK URL must use HTTPS")
            parsed = UpdateState.Available(
                versionName = remoteName,
                versionCode = remoteCode,
                notes = notes,
                sizeBytes = size,
                apkUrl = apkUrl,
                sha256 = sha
            )
        }
        return parsed ?: UpdateState.Failed("Could not read update manifest")
    }

    private fun fetchFromGitHubRelease(): UpdateState {
        val apiUrl = "https://api.github.com/repos/ahmad-abdullah-chaudary/nova-vpn/releases/latest"
        val request = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "NovaVPN-Updater")
            .build()
        var parsed: UpdateState? = null
        execute(request) { response ->
            if (!response.isSuccessful) throw UpdateException("GitHub release check returned HTTP ${response.code}")
            val body = response.body?.string() ?: throw UpdateException("Empty GitHub release response")
            val json = try {
                JSONObject(body)
            } catch (e: Exception) {
                throw UpdateException("GitHub release response is not valid JSON")
            }
            val tagName = json.optString("tag_name").trim()
            val remoteName = tagName.ifBlank { "New version" }
            val notes = json.optString("body").trim().take(600)
            // Find the APK asset in the release assets
            val apkUrl = json.optJSONArray("assets")?.let { arr ->
                var found = ""
                for (i in 0 until arr.length()) {
                    val asset = arr.optJSONObject(i) ?: continue
                    val name = asset.optString("name").trim().lowercase()
                    if (name.endsWith(".apk")) {
                        found = asset.optString("browser_download_url").trim()
                        break
                    }
                }
                found
            } ?: ""
            if (apkUrl.isEmpty()) throw UpdateException("No APK asset found in latest GitHub release")
            if (!apkUrl.startsWith("https://")) throw UpdateException("Update APK URL must use HTTPS")
            // Compare semantic version names: installed version vs remote tag name.
            val remoteNameClean = remoteName.removePrefix("v").removePrefix("V")
            val localName = BuildConfig.VERSION_NAME
            if (remoteNameClean == localName) {
                parsed = UpdateState.UpToDate(localName)
                return@execute
            }
            // If remote is newer (semantic comparison), show as available.
            val remoteCode = parseVersionCode(remoteName)
            val localCode = parseVersionCode(localName)
            if (remoteCode > 0 && remoteCode <= localCode) {
                parsed = UpdateState.UpToDate(localName)
                return@execute
            }
            parsed = UpdateState.Available(
                versionName = remoteName,
                versionCode = if (remoteCode > 0) remoteCode else BuildConfig.VERSION_CODE + 1,
                notes = notes,
                sizeBytes = null,
                apkUrl = apkUrl,
                sha256 = null
            )
        }
        return parsed ?: UpdateState.Failed("Could not read GitHub release")
    }

    private suspend fun downloadInternal(available: UpdateState.Available) {
        val dir = updateDir
        if (!dir.exists() && !dir.mkdirs()) throw UpdateException("Unable to prepare update storage")
        // Remove stale APKs/partial files from older attempts before downloading.
        runCatching { dir.listFiles()?.forEach { if (it.isFile) it.delete() } }

        val target = File(dir, "nova-vpn-${available.versionCode}.apk")
        val part = File(dir, "nova-vpn-${available.versionCode}.apk.part")
        val request = Request.Builder()
            .url(available.apkUrl)
            .header("Accept", "application/vnd.android.package-archive")
            .build()

        execute(request) { response ->
            if (!response.isSuccessful) throw UpdateException("Download failed: HTTP ${response.code}")
            val body = response.body ?: throw UpdateException("Empty update download")
            val contentLength = body.contentLength().takeIf { it > 0L }
            val totalBytes = contentLength ?: available.sizeBytes
            if (totalBytes != null && totalBytes > MAX_APK_BYTES) {
                throw UpdateException("Update package is too large")
            }
            val digest = available.sha256?.let { MessageDigest.getInstance("SHA-256") }
            var readTotal = 0L
            var lastEmitMs = 0L

            fun publish(force: Boolean) {
                val now = System.currentTimeMillis()
                if (!force && now - lastEmitMs < 120L) return
                lastEmitMs = now
                val percent = totalBytes?.takeIf { it > 0L }
                    ?.let { ((readTotal * 100L) / it).toInt().coerceIn(0, 100) }
                _state.value = UpdateState.Downloading(
                    bytesRead = readTotal,
                    totalBytes = totalBytes,
                    percent = percent,
                    versionName = available.versionName
                )
            }

            publish(force = true)
            FileOutputStream(part).use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled) throw CancellationException("Update download cancelled")
                        val read = input.read(buffer)
                        if (read == -1) break
                        readTotal += read.toLong()
                        if (readTotal > MAX_APK_BYTES) throw UpdateException("Update package exceeds the size limit")
                        out.write(buffer, 0, read)
                        digest?.update(buffer, 0, read)
                        publish(force = false)
                    }
                }
                out.flush()
            }
            if (cancelled) throw CancellationException("Update download cancelled")
            if (readTotal <= 0L) throw UpdateException("Downloaded update is empty")
            if (available.sizeBytes != null && readTotal != available.sizeBytes) {
                runCatching { part.delete() }
                throw UpdateException("Download incomplete ($readTotal of ${available.sizeBytes} bytes)")
            }
            if (digest != null) {
                val actual = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
                if (!actual.equals(available.sha256, ignoreCase = true)) {
                    runCatching { part.delete() }
                    throw UpdateException("Update package failed integrity check")
                }
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            verifyDownloadedPackage(target, available)
            _state.value = UpdateState.Downloading(
                bytesRead = readTotal,
                totalBytes = totalBytes ?: readTotal,
                percent = 100,
                versionName = available.versionName
            )
            _state.value = UpdateState.ReadyToInstall(
                versionName = available.versionName,
                filePath = target.absolutePath,
                sizeBytes = target.length()
            )
        }
    }

    private fun verifyDownloadedPackage(file: File, available: UpdateState.Available) {
        val archive = try {
            appContext.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
        } catch (e: Exception) {
            null
        }
        val archiveCode = if (archive == null) {
            null
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archive.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            archive.versionCode.toLong()
        }
        if (archive == null ||
            archive.packageName != appContext.packageName ||
            archiveCode != available.versionCode.toLong()
        ) {
            runCatching { file.delete() }
            throw UpdateException("Downloaded file is not a valid NOVA VPN update")
        }
    }

    private fun execute(request: Request, block: (Response) -> Unit) {
        if (!request.url.isHttps) throw UpdateException("Update server must use HTTPS")
        val call = http.newCall(request)
        activeCall = call
        try {
            call.execute().use { response ->
                // Verify every hop in the redirect chain stayed on HTTPS.
                var hop: Response? = response
                while (hop != null) {
                    if (!hop.request.url.isHttps) throw UpdateException("Update server must use HTTPS")
                    hop = hop.priorResponse
                }
                if (response.isRedirect) throw UpdateException("Update server sent an insecure redirect")
                block(response)
            }
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    private fun launchInstaller(activity: Activity?, file: File): Boolean = try {
        val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.updates", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (activity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (activity != null) {
            activity.startActivity(intent)
        } else {
            appContext.startActivity(intent)
        }
        true
    } catch (e: Exception) {
        _state.value = UpdateState.Failed("Could not open the package installer")
        false
    }

    /** Only messages authored by this manager are shown to users; raw network/OS errors are not leaked. */
    private fun friendlyError(e: Exception, fallback: String): String =
        (e as? UpdateException)?.message?.takeIf { it.isNotBlank() } ?: fallback

    private class UpdateException(message: String) : IOException(message)

    companion object {
        private const val MAX_APK_BYTES = 400L * 1024L * 1024L
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
        private val SHA256_PATTERN = Regex("^[0-9a-f]{64}$")

        /** Parses a semantic version string like "v2.7.0" or "2.7.0" into a comparable integer code. */
        private fun parseVersionCode(version: String): Int {
            val clean = version.trim()
                .removePrefix("v")
                .removePrefix("V")
            val parts = clean.split(".").map { it.filter { it.isDigit() }.toIntOrNull() ?: 0 }
            var code = 0
            for ((i, part) in parts.withIndex()) {
                code += part * (1000 / (10 * (i + 1))).toInt()
            }
            return code
        }
    }
}
