package com.kinetix.mods.data

import android.content.Context
import com.kinetix.mods.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File

/** One modded app entry in a Kinetix catalog.json feed. */
@Serializable data class KinetixApp(
    val id: String = "",
    val name: String = "",
    val packageName: String = "",
    val version: String = "",
    val versionCode: Long = 0,
    val minSdk: Int = 0,
    val size: String = "",
    val category: String = "Mods",
    val iconUrl: String = "",
    val bannerUrl: String = "",
    val apkUrl: String = "",
    val sourceBadge: String = "Official Build",
    val modFeatures: List<String> = emptyList(),
    val changelog: String = "",
    val updatedAt: String = "",
    val description: String = "",
    val author: String = "Aryan Raut",
    val sourceName: String = "",
    val screenshots: List<String> = emptyList(),
)

/** A remote catalog.json source. Multiple feeds are merged at the same time. */
@Serializable data class CatalogFeed(
    val id: String = "",
    val name: String = "",
    val url: String = "",
    val enabled: Boolean = true,
    val builtIn: Boolean = false,
)

@Serializable private data class CatalogEnvelope(
    val name: String = "",
    val apps: List<KinetixApp> = emptyList(),
)

object KinetixCatalogDefaults {
    const val MAIN_FEED_NAME = "Kinetix Main Feed"
    /** Primary catalog endpoint. Override per build with -PkinetixCatalogUrl=https://.../catalog.json */
    val MAIN_FEED_URL: String get() = BuildConfig.DEFAULT_CATALOG_URL
    const val MAIN_FEED_ID = "kinetix-main"

    fun defaultFeeds() = listOf(
        CatalogFeed(MAIN_FEED_ID, MAIN_FEED_NAME, MAIN_FEED_URL, enabled = true, builtIn = true),
    )

    /** Store config used for the About / support screens when the old remote config is not reachable. */
    fun defaultConfig() = StoreConfig(
        appsJsonUrl = "",
        socials = SocialLinks(github = "https://github.com/AryanRaut"),
        donation = DonationConfig(),
        devProfile = DevProfile("Aryan Raut", null, "Built by Aryan Raut · The Modding Devil"),
        faqs = Defaults.FAQS,
        supportEmail = Defaults.SUPPORT_EMAIL,
    )
}

/**
 * Multi-Source JSON Catalog Manager.
 *
 * Load order: bundled assets/catalog.json (instant offline start) → local cache file → every enabled remote
 * catalog.json feed (merged by id, remote overrides bundled). Successful remote loads update the local cache.
 * Feeds are stored in SharedPreferences "kinetix_catalog".
 */
class KinetixCatalogManager(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("kinetix_catalog", Context.MODE_PRIVATE)
    private val cacheFile = File(ctx.filesDir, "kinetix_catalog_cache.json")
    private val serializer = ListSerializer(KinetixApp.serializer())

    val feeds = MutableStateFlow(loadFeeds())

    @kotlinx.serialization.ExperimentalSerializationApi
    private fun loadFeeds(): List<CatalogFeed> {
        val raw = prefs.getString("feeds", null) ?: return KinetixCatalogDefaults.defaultFeeds()
        val list = runCatching { json.decodeFromString(ListSerializer(CatalogFeed.serializer()), raw) }.getOrNull()
        return if (list.isNullOrEmpty()) KinetixCatalogDefaults.defaultFeeds() else list
    }

    @kotlinx.serialization.ExperimentalSerializationApi
    fun saveFeeds(next: List<CatalogFeed>) {
        feeds.value = next
        prefs.edit().putString("feeds", json.encodeToString(ListSerializer(CatalogFeed.serializer()), next)).apply()
    }

    fun addFeed(name: String, url: String): Boolean {
        val clean = url.trim()
        if (clean.isEmpty() || feeds.value.any { it.url.equals(clean, ignoreCase = true) }) return false
        val label = name.trim().ifEmpty { runCatching { java.net.URI(clean).host }.getOrNull() ?: "Community Feed" }
        val id = "feed-" + System.currentTimeMillis().toString(36)
        saveFeeds(feeds.value + CatalogFeed(id, label, clean, enabled = true, builtIn = false))
        return true
    }

    fun toggleFeed(id: String) = saveFeeds(feeds.value.map { if (it.id == id) it.copy(enabled = !it.enabled) else it })

    fun removeFeed(id: String) = saveFeeds(feeds.value.filterNot { it.id == id && !it.builtIn })

    /** Parses a feed that is either a plain JSON array of apps or { "name": "...", "apps": [...] }. Null means the body is not valid catalog JSON. */
    private fun parse(text: String): List<KinetixApp>? {
        val el = runCatching { json.parseToJsonElement(text) }.getOrNull() ?: return null
        return runCatching {
            when (el) {
                is kotlinx.serialization.json.JsonArray -> json.decodeFromJsonElement(serializer, el)
                is kotlinx.serialization.json.JsonObject -> json.decodeFromJsonElement(CatalogEnvelope.serializer(), el).apps
                else -> null
            }
        }.getOrNull()
    }

    private fun bundled(): List<KinetixApp> =
        runCatching { ctx.assets.open("catalog.json").bufferedReader().use { parse(it.readText()) } }.getOrNull().orEmpty()

    private fun cached(): List<KinetixApp> =
        runCatching { if (cacheFile.exists()) parse(cacheFile.readText()) else emptyList() }.getOrNull().orEmpty()

    /** Adds an app and removes any earlier entry with the same id or the same package name, so merged feeds never duplicate an app. */
    private fun putUnique(target: LinkedHashMap<String, KinetixApp>, app: KinetixApp) {
        val pkg = app.packageName.trim().lowercase()
        if (pkg.isNotEmpty()) {
            val twins = target.entries.filter { it.key != app.id && it.value.packageName.trim().lowercase() == pkg }.map { it.key }
            twins.forEach { target.remove(it) }
        }
        target.remove(app.id)
        target[app.id] = app
    }

    /** Merges bundled + every enabled remote feed (later feeds override earlier ones by id or package), with the remote copy replacing the cache. */
    suspend fun load(force: Boolean = false): List<AppItem> = withContext(Dispatchers.IO) {
        val remote = LinkedHashMap<String, KinetixApp>()
        var fetchedAny = false
        for (feed in feeds.value.filter { it.enabled && it.url.isNotBlank() }) {
            // Bypass raw.githubusercontent.com's ~5 min CDN cache so newly auto-published R2 mods show up instantly.
            val sep = if (feed.url.contains('?')) '&' else '?'
            val liveUrl = if (feed.url.contains("raw.githubusercontent.com")) "${feed.url}${sep}t=${System.currentTimeMillis()}" else feed.url
            val body = runCatching { Net.text(liveUrl, noStore = true, c = Net.catalog) }.getOrNull()
            if (body.isNullOrBlank()) continue
            val list = parse(body) ?: continue
            fetchedAny = true
            list.forEachIndexed { index, app ->
                val clean = app.copy(
                    id = app.id.ifBlank { "feed-${feed.id}-$index" },
                    sourceName = app.sourceName.ifBlank { feed.name },
                )
                if (clean.id.isNotBlank()) putUnique(remote, clean)
            }
        }
        val merged = LinkedHashMap<String, KinetixApp>()
        bundled().forEach { if (it.id.isNotBlank()) putUnique(merged, it) }
        if (fetchedAny) {
            // A valid remote catalog replaces the cached copy, including an empty one, so deleted releases never stay on screen.
            remote.values.forEach { putUnique(merged, it) }
            runCatching { cacheFile.writeText(json.encodeToString(serializer, remote.values.toList())) }
        } else {
            cached().forEach { if (it.id.isNotBlank()) putUnique(merged, it) }
        }
        mergeSources(merged.values.toList())
    }

    /** Remote feeds override an app with the same id; new feeds add new apps under their own id. */
    private suspend fun mergeSources(apps: List<KinetixApp>): List<AppItem> = withContext(Dispatchers.Default) {
        apps.map { it.toAppItem() }
    }

    fun sourceCount(): Int = feeds.value.count { it.enabled && it.url.isNotBlank() }
}

fun KinetixApp.toAppItem(): AppItem = AppItem(
    id = id,
    name = name.ifBlank { id },
    description = description.ifBlank { "$name modded build with ${modFeatures.joinToString(", ").ifBlank { "custom mods" }}. ${changelog.takeIf { it.isNotBlank() } ?: "Created by Aryan Raut."}" },
    icon = iconUrl,
    version = version.ifBlank { "Latest" },
    latestVersion = version.ifBlank { "Latest" },
    downloadUrl = apkUrl.ifBlank { "#" },
    packageName = packageName.takeIf { it.isNotBlank() },
    category = category.ifBlank { "Mods" },
    size = size.ifBlank { "Varies" },
    author = author.ifBlank { "Aryan Raut" },
    screenshots = (if (bannerUrl.isNotBlank()) listOf(bannerUrl) else emptyList()) + screenshots.filter { it.isNotBlank() },
    releaseNotes = changelog.takeIf { it.isNotBlank() },
    patches = modFeatures,
    sourceBadge = sourceBadge,
    modFeatures = modFeatures,
    changelog = changelog,
    bannerUrl = bannerUrl,
    updatedAt = updatedAt,
    minSdk = minSdk,
)
