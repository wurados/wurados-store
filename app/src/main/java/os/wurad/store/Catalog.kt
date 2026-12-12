package os.wurad.store

import android.content.Context
import android.util.AtomicFile
import androidx.core.content.edit
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.time.Instant
import java.util.concurrent.TimeUnit

data class Release(
    val version: String, val code: Long, val url: String, val size: Long, val sha: String,
    val changes: String, val published: Instant, val experimental: Boolean
)

data class Entry(
    val id: String, val packageName: String, val name: String, val description: String,
    val icon: String, val repository: String, val certificate: String, val releases: List<Release>
) {
    fun latest(experimental: Boolean) = releases.firstOrNull { experimental || !it.experimental }
}

data class Catalog(val apps: List<Entry>, val checked: Long = 0)

private val digestFormat = Regex("[0-9a-f]{64}")
private val repositoryFormat = Regex("[A-Za-z0-9-]+/[A-Za-z0-9_.-]+")
private val packageFormat = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

internal fun parseCatalog(source: String): Catalog {
    val root = JSONObject(source)
    require(root.getInt("schema") == 1)
    val array = root.getJSONArray("apps")
    val apps = List(array.length()) { index ->
        val item = array.getJSONObject(index)
        val packageName = item.getString("packageName").also { require(packageFormat.matches(it)) }
        val repository = item.getString("repository").also { require(repositoryFormat.matches(it)) }
        val certificate = item.getString("certificateSha256").also { require(digestFormat.matches(it)) }
        val icon = item.optString("icon")
        if (icon.isNotEmpty()) require(URI(icon).run {
            scheme == "https" && host == "raw.githubusercontent.com" && userInfo == null && port == -1
        })
        val releases = item.getJSONArray("releases")
        val versions = List(releases.length()) { i ->
            val release = releases.getJSONObject(i)
            val url = release.getString("apkUrl")
            require(URI(url).run {
                scheme == "https" && host == "github.com" && userInfo == null && port == -1 &&
                    path.startsWith("/$repository/releases/download/") && path.endsWith(".apk") &&
                    rawPath == normalize().rawPath && query == null && fragment == null
            })
            val channel = release.getString("channel")
            require(channel == "stable" || channel == "experimental")
            Release(
                release.getString("version"),
                release.getLong("versionCode").also { require(it in 1..2100000000) },
                url, release.getLong("size").also { require(it in 1..MAX_APK_SIZE) },
                release.getString("sha256").also { require(digestFormat.matches(it)) },
                release.getString("changes"), Instant.parse(release.getString("publishedAt")),
                channel == "experimental"
            )
        }.sortedByDescending { it.code }
        require(versions.isNotEmpty() && versions.distinctBy { it.code }.size == versions.size)
        Entry(item.getString("id").also { require(it.matches(Regex("[a-z0-9-]+"))) },
            packageName, item.getString("name"), item.getString("description"),
            icon, repository, certificate, versions)
    }
    require(apps.distinctBy { it.id }.size == apps.size)
    require(apps.distinctBy { it.packageName }.size == apps.size)
    return Catalog(apps.sortedBy { it.name.lowercase() })
}

internal const val MAX_APK_SIZE = 1024L * 1024 * 1024
internal const val MAX_CATALOG_BYTES = 2 * 1024 * 1024

internal fun HttpURLConnection.responseBytes(limit: Int): ByteArray = inputStream.use { input ->
    val result = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        check(result.size() + count <= limit) { "Файл превышает допустимый размер" }
        result.write(buffer, 0, count)
    }
    result.toByteArray()
}

internal fun connection(url: String): HttpURLConnection =
    (URI(url).toURL().openConnection() as HttpURLConnection).apply {
        connectTimeout = 12_000
        readTimeout = 15_000
        instanceFollowRedirects = false
        setRequestProperty("User-Agent", "WuradOS-Store/${BuildConfig.VERSION_NAME}")
    }

internal class CatalogRepository(private val context: Context, private val owner: String = Settings(context).owner()) {
    private val cache = AtomicFile(context.filesDir.resolve("catalog-$owner.json"))
    private val prefs = context.getSharedPreferences("catalog-$owner", Context.MODE_PRIVATE)
    val configured get() = owner.isNotEmpty()

    fun local(): Catalog = runCatching {
        parseCatalog(cache.readFully().toString(Charsets.UTF_8)).copy(checked = prefs.getLong("checked", 0))
    }.getOrDefault(Catalog(emptyList()))

    fun refresh(force: Boolean): Catalog = synchronized(lock) {
        check(configured) { "Каталог ещё не подключён к GitHub" }
        val previous = local()
        val now = System.currentTimeMillis()
        if (!force && previous.checked != 0L && now - previous.checked in 0L until TimeUnit.MINUTES.toMillis(15)) {
            return@synchronized previous
        }
        val api = connection("https://api.github.com/repos/$owner/wurados-catalog/contents/catalog.json?ref=main")
        val payload = try {
            api.setRequestProperty("Accept", "application/vnd.github.raw+json")
            api.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            val etag = prefs.getString("etag", null)
            if (previous.checked != 0L && etag != null) api.setRequestProperty("If-None-Match", etag)
            when (api.responseCode) {
                304 -> null
                200 -> api.responseBytes(MAX_CATALOG_BYTES) to api.getHeaderField("ETag")
                403, 429 -> raw(owner)
                404 -> error("Каталог GitHub не найден")
                else -> error("GitHub вернул HTTP ${api.responseCode}")
            }
        } finally {
            api.disconnect()
        }
        val result = if (payload == null) previous else {
            val parsed = parseCatalog(payload.first.toString(Charsets.UTF_8))
            val output = cache.startWrite()
            try {
                output.write(payload.first)
                cache.finishWrite(output)
            } catch (failure: Exception) {
                cache.failWrite(output)
                throw failure
            }
            prefs.edit { putString("etag", payload.second) }
            parsed
        }
        prefs.edit { putLong("checked", now) }
        result.copy(checked = now)
    }

    private fun raw(owner: String): Pair<ByteArray, String?> {
        val http = connection("https://raw.githubusercontent.com/$owner/wurados-catalog/main/catalog.json")
        return try {
            check(http.responseCode == 200) { "GitHub ограничил запросы. Повторите позже." }
            http.responseBytes(MAX_CATALOG_BYTES) to null
        } finally {
            http.disconnect()
        }
    }

    fun clear() = synchronized(lock) {
        cache.delete()
        prefs.edit { clear() }
    }

    companion object { private val lock = Any() }
}
