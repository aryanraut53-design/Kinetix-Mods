package com.kinetix.mods.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.core.content.FileProvider
import com.kinetix.mods.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Corporate-style OTA manifest schema published by the Kinetix Admin Panel (`admin/index.html`) to `ota.json`:
 * ```json
 * {
 *   "updatedAt": "2026-12-29T10:30:00Z",
 *   "publishedBy": "Kinetix Admin",
 *   "channels": {
 *     "stable": { ...OtaManifest },
 *     "beta": null
 *   }
 * }
 * ```
 * When `ota.json` is reachable, the app strictly trusts the Admin Panel's channel slots (`null` = no update).
 * GitHub Releases API is used only if `ota.json` is missing (404) or unreachable.
 */
@Serializable
data class OtaManifest(
    val version: String = "",
    val versionCode: Int = 0,
    val minVersion: String = "",
    val channel: String = "stable",
    val title: String = "",
    val releaseDate: String = "",
    val downloadUrl: String = "",
    val sha256: String = "",
    val sizeBytes: Long = 0L,
    val mandatory: Boolean = false,
    val rollout: Int = 100,
    val changelog: List<String> = emptyList(),
    val notes: String = "",
    val source: String = "OTA Manifest",
) {
    val resolvedNotes: List<String>
        get() = when {
            changelog.isNotEmpty() -> changelog.map { it.trim() }.filter { it.isNotEmpty() }
            notes.isNotBlank() -> notes
                .lines()
                .map { it.trim().removePrefix("- ").removePrefix("* ").removePrefix("• ").trim() }
                .filter { it.isNotEmpty() }
                .take(12)
            else -> emptyList()
        }
}

enum class OtaStatus {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    AVAILABLE,
    DOWNLOADING,
    VERIFYING,
    READY_TO_INSTALL,
    INSTALLING,
    FAILED,
}

data class OtaUiState(
    val status: OtaStatus = OtaStatus.IDLE,
    val currentVersion: String = BuildConfig.VERSION_NAME,
    val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    val channel: String = "stable",
    val autoCheck: Boolean = true,
    val customUrl: String = "",
    val lastCheckedAt: Long = 0L,
    val skippedVersion: String = "",
    val manifest: OtaManifest? = null,
    val progress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long = -1L,
    val verifiedSha256: Boolean = false,
    val downloadedFile: File? = null,
    val error: String = "",
    val needsInstallPermission: Boolean = false,
    val isMandatory: Boolean = false,
    val dismissedThisSession: Boolean = false,
) {
    val hasUpdate: Boolean
        get() = manifest != null && status in setOf(
            OtaStatus.AVAILABLE,
            OtaStatus.DOWNLOADING,
            OtaStatus.VERIFYING,
            OtaStatus.READY_TO_INSTALL,
            OtaStatus.INSTALLING,
        )

    val shouldAutoShow: Boolean
        get() = manifest != null && (
            isMandatory ||
                (status == OtaStatus.AVAILABLE && !dismissedThisSession && skippedVersion != manifest.version)
            )
}

/**
 * Production-ready, corporate-style OTA updater for Kinetix Mods.
 *
 * Features:
 * - Primary OTA manifest JSON (`ota.json`) + automatic GitHub Releases API fallback
 * - Stable / Beta release channels
 * - Deterministic staged rollout support (`rollout: 1..100`)
 * - Mandatory (`minVersion` / `mandatory: true`) vs optional updates
 * - Streaming download with live progress, speed (MB/s), and ETA
 * - Cryptographic SHA-256 verification before handing off to Android installer
 * - Safe FileProvider self-install (never kills mid-install like root/Shizuku)
 * - Skip-this-version & snooze persistence
 */
class OtaManager(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("kinetix_ota", Context.MODE_PRIVATE)
    private val otaDir = File(ctx.cacheDir, "ota").apply { mkdirs() }
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private var downloadJob: Job? = null

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<OtaUiState> = _state.asStateFlow()

    val deviceBucket: Int by lazy {
        val id = prefs.getString("install_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("install_id", it).apply()
        }
        (abs(id.hashCode()) % 100) + 1
    }

    private fun loadInitialState(): OtaUiState {
        val channel = prefs.getString("channel", "stable") ?: "stable"
        val autoCheck = prefs.getBoolean("auto_check", true)
        val customUrl = prefs.getString("custom_url", "").orEmpty()
        val lastCheckedAt = prefs.getLong("last_checked_at", 0L)
        val skippedVersion = prefs.getString("skipped_version", "").orEmpty()
        val cachedManifest = prefs.getString("cached_manifest", null)?.let { raw ->
            runCatching { json.decodeFromString(OtaManifest.serializer(), raw) }.getOrNull()
        }?.takeIf { isNewer(it) }

        val readyFile = cachedManifest?.let { apkFileFor(it.version) }?.takeIf { it.exists() && it.length() > 0L }
        val mandatory = cachedManifest?.let { isUpdateMandatory(it) } == true
        val initialStatus = when {
            cachedManifest != null && readyFile != null -> OtaStatus.READY_TO_INSTALL
            cachedManifest != null -> OtaStatus.AVAILABLE
            else -> OtaStatus.IDLE
        }

        return OtaUiState(
            status = initialStatus,
            channel = channel,
            autoCheck = autoCheck,
            customUrl = customUrl,
            lastCheckedAt = lastCheckedAt,
            skippedVersion = skippedVersion,
            manifest = cachedManifest,
            downloadedFile = readyFile,
            totalBytes = readyFile?.length() ?: cachedManifest?.sizeBytes ?: 0L,
            downloadedBytes = readyFile?.length() ?: 0L,
            progress = if (readyFile != null) 1f else 0f,
            verifiedSha256 = readyFile != null && !cachedManifest?.sha256.isNullOrBlank(),
            isMandatory = mandatory,
        )
    }

    private fun apkFileFor(version: String): File {
        val safe = version.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifEmpty { "latest" }
        return File(otaDir, "KinetixMods-$safe.apk")
    }

    fun setChannel(channel: String) {
        val clean = if (channel.equals("beta", ignoreCase = true)) "beta" else "stable"
        prefs.edit().putString("channel", clean).apply()
        _state.update { it.copy(channel = clean, dismissedThisSession = false) }
    }

    fun setAutoCheck(enabled: Boolean) {
        prefs.edit().putBoolean("auto_check", enabled).apply()
        _state.update { it.copy(autoCheck = enabled) }
    }

    fun setCustomUrl(url: String) {
        val clean = url.trim()
        prefs.edit().putString("custom_url", clean).apply()
        _state.update { it.copy(customUrl = clean) }
    }

    fun dismissForSession() {
        if (_state.value.isMandatory) return
        _state.update { it.copy(dismissedThisSession = true) }
    }

    fun skipCurrentVersion() {
        val cur = _state.value
        val v = cur.manifest?.version ?: return
        if (cur.isMandatory) return
        prefs.edit().putString("skipped_version", v).apply()
        _state.update { it.copy(skippedVersion = v, dismissedThisSession = true) }
    }

    fun clearSkippedVersion() {
        prefs.edit().remove("skipped_version").apply()
        _state.update { it.copy(skippedVersion = "", dismissedThisSession = false) }
    }

    fun shouldRunAutoCheck(now: Long = System.currentTimeMillis()): Boolean {
        val s = _state.value
        if (!s.autoCheck) return false
        if (s.status == OtaStatus.CHECKING || s.status == OtaStatus.DOWNLOADING || s.status == OtaStatus.VERIFYING) return false
        return now - s.lastCheckedAt >= AUTO_CHECK_INTERVAL_MS
    }

    /**
     * Checks for an OTA update.
     * Order: custom manifest URL (if set) → `BuildConfig.DEFAULT_OTA_URL` → GitHub Releases API fallback.
     */
    suspend fun check(manual: Boolean = false): OtaManifest? = withContext(Dispatchers.IO) {
        val prev = _state.value
        if (prev.status == OtaStatus.DOWNLOADING || prev.status == OtaStatus.VERIFYING || prev.status == OtaStatus.INSTALLING) {
            return@withContext prev.manifest
        }

        _state.update {
            it.copy(
                status = OtaStatus.CHECKING,
                error = "",
                needsInstallPermission = false,
                dismissedThisSession = if (manual) false else it.dismissedThisSession,
            )
        }

        val now = System.currentTimeMillis()
        val channel = _state.value.channel
        val custom = _state.value.customUrl.trim()

        val candidateUrls = buildList {
            if (custom.isNotEmpty()) add(custom)
            if (BuildConfig.DEFAULT_OTA_URL.isNotBlank() && BuildConfig.DEFAULT_OTA_URL != custom) {
                add(BuildConfig.DEFAULT_OTA_URL)
            }
        }

        var found: OtaManifest? = null
        var adminManifestReachable = false
        var lastError: String? = null

        for (url in candidateUrls) {
            runCatching {
                val raw = httpGetText(url)
                adminManifestReachable = true
                parseManifest(raw, channel)
            }.onSuccess { m ->
                if (m != null && m.downloadUrl.isNotBlank()) found = m
            }.onFailure { e ->
                lastError = e.message
            }
            if (adminManifestReachable) break
        }

        // Only fall back to GitHub Releases API if the admin-managed ota.json endpoint is not reachable yet (404 / missing).
        // When ota.json IS reachable and the selected channel is null/unpublished, strictly trust the Admin Panel.
        if (!adminManifestReachable && found == null) {
            runCatching {
                val releasesUrl = githubReleasesApiUrl()
                val raw = httpGetText(releasesUrl)
                parseGitHubReleases(raw, channel)
            }.onSuccess { m ->
                if (m != null && m.downloadUrl.isNotBlank()) found = m
            }.onFailure { e ->
                if (lastError == null) lastError = e.message
            }
        }

        prefs.edit().putLong("last_checked_at", now).apply()

        val manifest = found
        if (manifest == null) {
            // If we got no manifest and had a network error on manual check, surface cleanly.
            val errMsg = if (manual && lastError != null && lastError?.contains("404") == false) {
                "Unable to reach update server. Check your connection and try again."
            } else ""
            _state.update {
                it.copy(
                    status = if (errMsg.isNotEmpty()) OtaStatus.FAILED else OtaStatus.UP_TO_DATE,
                    lastCheckedAt = now,
                    manifest = null,
                    isMandatory = false,
                    error = errMsg,
                )
            }
            return@withContext null
        }

        // Staged rollout gate (always bypass for mandatory updates)
        val mandatory = isUpdateMandatory(manifest)
        val inRollout = mandatory || manifest.rollout >= 100 || deviceBucket <= manifest.rollout.coerceIn(1, 100)
        val newer = isNewer(manifest)

        if (!newer || !inRollout) {
            prefs.edit().remove("cached_manifest").apply()
            _state.update {
                it.copy(
                    status = OtaStatus.UP_TO_DATE,
                    lastCheckedAt = now,
                    manifest = manifest.takeIf { newer },
                    isMandatory = false,
                    error = "",
                )
            }
            return@withContext null
        }

        prefs.edit().putString("cached_manifest", json.encodeToString(OtaManifest.serializer(), manifest)).apply()
        val existingApk = apkFileFor(manifest.version).takeIf { it.exists() && it.length() > 0L }

        _state.update {
            it.copy(
                status = if (existingApk != null) OtaStatus.READY_TO_INSTALL else OtaStatus.AVAILABLE,
                lastCheckedAt = now,
                manifest = manifest,
                isMandatory = mandatory,
                downloadedFile = existingApk,
                totalBytes = existingApk?.length() ?: manifest.sizeBytes,
                downloadedBytes = existingApk?.length() ?: 0L,
                progress = if (existingApk != null) 1f else 0f,
                verifiedSha256 = existingApk != null && manifest.sha256.isBlank(),
                error = "",
            )
        }
        return@withContext manifest
    }

    /** Downloads the active manifest APK with live speed/ETA telemetry, then verifies SHA-256. */
    suspend fun downloadAndVerify(): Boolean = withContext(Dispatchers.IO) {
        val manifest = _state.value.manifest ?: return@withContext false
        val url = manifest.downloadUrl.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            _state.update { it.copy(status = OtaStatus.FAILED, error = "Invalid update download URL.") }
            return@withContext false
        }

        val target = apkFileFor(manifest.version)
        val part = File(otaDir, "${target.name}.part")
        // Clean older cached APKs
        otaDir.listFiles()?.forEach { f -> if (f != target && f != part && f.name.endsWith(".apk")) f.delete() }

        _state.update {
            it.copy(
                status = OtaStatus.DOWNLOADING,
                progress = 0f,
                downloadedBytes = 0L,
                totalBytes = manifest.sizeBytes,
                speedBytesPerSec = 0L,
                etaSeconds = -1L,
                verifiedSha256 = false,
                error = "",
            )
        }

        try {
            val req = Request.Builder().url(url).header("User-Agent", "KinetixMods-OTA/${BuildConfig.VERSION_NAME}").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Server returned HTTP ${resp.code}")
                }
                val body = resp.body ?: throw IllegalStateException("Empty download response")
                val total = body.contentLength().takeIf { it > 0 } ?: manifest.sizeBytes
                var downloaded = 0L
                val startedAt = System.currentTimeMillis()
                var lastEmit = 0L

                body.byteStream().use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read == -1) break
                            out.write(buf, 0, read)
                            downloaded += read

                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 120L || downloaded == total) {
                                lastEmit = now
                                val elapsedSec = ((now - startedAt).coerceAtLeast(1L)) / 1000.0
                                val speed = (downloaded / elapsedSec).toLong()
                                val eta = if (total > 0 && speed > 0) ((total - downloaded).coerceAtLeast(0L) / speed) else -1L
                                val pct = if (total > 0) (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                                _state.update {
                                    it.copy(
                                        progress = pct,
                                        downloadedBytes = downloaded,
                                        totalBytes = total,
                                        speedBytesPerSec = speed,
                                        etaSeconds = eta,
                                    )
                                }
                            }
                        }
                        out.fd.sync()
                    }
                }
            }

            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }

            // Integrity verification
            _state.update { it.copy(status = OtaStatus.VERIFYING, progress = 1f, speedBytesPerSec = 0L, etaSeconds = 0L) }
            val expectedSha = manifest.sha256.trim().lowercase()
            val actualSha = computeSha256(target)
            if (expectedSha.isNotEmpty() && actualSha != expectedSha) {
                target.delete()
                _state.update {
                    it.copy(
                        status = OtaStatus.FAILED,
                        downloadedFile = null,
                        verifiedSha256 = false,
                        error = "Integrity check failed (SHA-256 mismatch). The package was removed for safety.",
                    )
                }
                return@withContext false
            }

            _state.update {
                it.copy(
                    status = OtaStatus.READY_TO_INSTALL,
                    downloadedFile = target,
                    downloadedBytes = target.length(),
                    totalBytes = target.length(),
                    progress = 1f,
                    verifiedSha256 = expectedSha.isNotEmpty(),
                    error = "",
                )
            }
            return@withContext true
        } catch (ce: CancellationException) {
            part.delete()
            _state.update {
                it.copy(
                    status = OtaStatus.AVAILABLE,
                    progress = 0f,
                    downloadedBytes = 0L,
                    speedBytesPerSec = 0L,
                    etaSeconds = -1L,
                    error = "",
                )
            }
            throw ce
        } catch (e: Exception) {
            part.delete()
            _state.update {
                it.copy(
                    status = OtaStatus.FAILED,
                    error = e.message?.takeIf { m -> m.isNotBlank() } ?: "Download failed. Please retry.",
                    speedBytesPerSec = 0L,
                    etaSeconds = -1L,
                )
            }
            return@withContext false
        }
    }

    fun attachDownloadJob(job: Job) {
        downloadJob?.cancel()
        downloadJob = job
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _state.update {
            it.copy(
                status = if (it.manifest != null) OtaStatus.AVAILABLE else OtaStatus.IDLE,
                progress = 0f,
                downloadedBytes = 0L,
                speedBytesPerSec = 0L,
                etaSeconds = -1L,
            )
        }
    }

    /** Launches the system APK installer safely via FileProvider (survives self-replacement). */
    fun installReadyUpdate(): Boolean {
        val st = _state.value
        val file = st.downloadedFile?.takeIf { it.exists() && it.length() > 0L }
            ?: st.manifest?.let { apkFileFor(it.version) }?.takeIf { it.exists() && it.length() > 0L }
        if (file == null) {
            _state.update { it.copy(status = OtaStatus.FAILED, error = "Downloaded update file not found. Please download again.") }
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.packageManager.canRequestPackageInstalls()) {
            _state.update { it.copy(needsInstallPermission = true, error = "Allow \"Install unknown apps\" for Kinetix Mods to complete the update.") }
            runCatching {
                ctx.startActivity(
                    Intent(AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                        .setData(Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return false
        }

        return runCatching {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            _state.update { it.copy(status = OtaStatus.READY_TO_INSTALL, needsInstallPermission = false, error = "") }
            true
        }.getOrElse { e ->
            _state.update { it.copy(status = OtaStatus.FAILED, error = e.message ?: "Unable to launch installer.") }
            false
        }
    }

    private fun isNewer(m: OtaManifest): Boolean {
        if (m.versionCode > 0 && m.versionCode > BuildConfig.VERSION_CODE) return true
        return m.version.isNotBlank() && isStoreUpdateAvailable(BuildConfig.VERSION_NAME, m.version)
    }

    private fun isUpdateMandatory(m: OtaManifest): Boolean {
        if (m.mandatory) return true
        if (m.minVersion.isNotBlank() && isStoreUpdateAvailable(BuildConfig.VERSION_NAME, m.minVersion)) return true
        return false
    }

    private fun httpGetText(url: String): String {
        val sep = if (url.contains('?')) '&' else '?'
        val liveUrl = if (url.contains("raw.githubusercontent.com")) "$url${sep}t=${System.currentTimeMillis()}" else url
        val req = Request.Builder()
            .url(liveUrl)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .header("User-Agent", "KinetixMods-OTA/${BuildConfig.VERSION_NAME}")
            .build()
        return client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body.string()
        }
    }

    private fun parseManifest(raw: String, channel: String): OtaManifest? {
        val el = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return null
        val obj = when (el) {
            is JsonObject -> {
                val channelsObj = el["channels"] as? JsonObject
                if (channelsObj != null) {
                    // Strictly honor the admin panel's channel slot (null means no release published for that channel).
                    val slot = channelsObj[channel]
                    if (slot is JsonObject) slot
                    else if (channel.equals("beta", ignoreCase = true)) (channelsObj["stable"] as? JsonObject) ?: return null
                    else return null
                } else el
            }
            else -> return null
        }

        val version = obj.str("version").ifEmpty { obj.str("latestVersion") }.ifEmpty { obj.str("tag_name").removePrefix("v") }
        val dl = obj.str("downloadUrl").ifEmpty { obj.str("apkUrl") }.ifEmpty { obj.str("url") }
        if (version.isEmpty() || dl.isEmpty()) return null

        val notesList = (obj["changelog"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()

        return OtaManifest(
            version = version.removePrefix("v").trim(),
            versionCode = obj["versionCode"]?.jsonPrimitive?.intOrNull ?: 0,
            minVersion = obj.str("minVersion").removePrefix("v").trim(),
            channel = obj.str("channel").ifEmpty { channel },
            title = obj.str("title").ifEmpty { "Kinetix Mods v${version.removePrefix("v")}" },
            releaseDate = obj.str("releaseDate"),
            downloadUrl = dl,
            sha256 = obj.str("sha256"),
            sizeBytes = obj["sizeBytes"]?.jsonPrimitive?.longOrNull ?: 0L,
            mandatory = obj["mandatory"]?.jsonPrimitive?.booleanOrNull == true,
            rollout = (obj["rollout"]?.jsonPrimitive?.intOrNull ?: 100).coerceIn(1, 100),
            changelog = notesList,
            notes = obj.str("notes"),
            source = obj.str("source").ifEmpty { "Admin Panel OTA" },
        )
    }

    private fun parseGitHubReleases(raw: String, channel: String): OtaManifest? {
        val arr = runCatching { json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return null
        val wantBeta = channel.equals("beta", ignoreCase = true)

        for (item: JsonElement in arr) {
            val obj = item as? JsonObject ?: continue
            if (obj["draft"]?.jsonPrimitive?.booleanOrNull == true) continue
            val isPre = obj["prerelease"]?.jsonPrimitive?.booleanOrNull == true
            if (!wantBeta && isPre) continue

            val assets = obj["assets"] as? JsonArray ?: continue
            val apkAsset = assets.mapNotNull { it as? JsonObject }.firstOrNull {
                it.str("name").endsWith(".apk", ignoreCase = true)
            } ?: continue

            val tag = obj.str("tag_name").removePrefix("v").trim()
            val url = apkAsset.str("browser_download_url")
            if (tag.isEmpty() || url.isEmpty()) continue

            val digestRaw = apkAsset.str("digest") // GitHub provides "sha256:<hex>"
            val sha = if (digestRaw.startsWith("sha256:", ignoreCase = true)) digestRaw.substringAfter(":") else ""

            return OtaManifest(
                version = tag,
                channel = if (isPre) "beta" else "stable",
                title = obj.str("name").ifEmpty { "Kinetix Mods v$tag" },
                releaseDate = obj.str("published_at").take(10),
                downloadUrl = url,
                sha256 = sha,
                sizeBytes = apkAsset["size"]?.jsonPrimitive?.longOrNull ?: 0L,
                mandatory = obj.str("body").contains("[MANDATORY]", ignoreCase = true),
                rollout = 100,
                notes = obj.str("body"),
                source = "GitHub Releases",
            )
        }
        return null
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun githubReleasesApiUrl(): String {
        // Derive owner/repo from DEFAULT_CATALOG_URL if it's a raw.githubusercontent.com URL
        val rawUrl = BuildConfig.DEFAULT_CATALOG_URL
        val match = Regex("""raw\.githubusercontent\.com/([^/]+)/([^/]+)/""").find(rawUrl)
        return if (match != null) {
            "https://api.github.com/repos/${match.groupValues[1]}/${match.groupValues[2]}/releases?per_page=8"
        } else {
            Defaults.RELEASES_API
        }
    }

    companion object {
        private const val AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L // 6 hours
    }
}

fun formatOtaBytes(bytes: Long): String {
    if (bytes <= 0L) return "—"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) String.format(java.util.Locale.US, "%.1f MB", mb)
    else String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0)
}

fun formatOtaEta(seconds: Long): String = when {
    seconds < 0 -> "Calculating…"
    seconds < 60 -> "${seconds}s left"
    else -> "${seconds / 60}m ${seconds % 60}s left"
}

fun formatRelativeCheck(timestamp: Long): String {
    if (timestamp <= 0L) return "Never checked"
    val diffMs = (System.currentTimeMillis() - timestamp).coerceAtLeast(0L)
    val mins = diffMs / 60_000L
    return when {
        mins < 1 -> "Just now"
        mins < 60 -> "${mins}m ago"
        mins < 24 * 60 -> "${mins / 60}h ago"
        else -> "${mins / (24 * 60)}d ago"
    }
}
