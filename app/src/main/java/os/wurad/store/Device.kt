package os.wurad.store

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import java.io.File
import java.security.MessageDigest

internal const val STORE_PACKAGE = "os.wurad.store"
internal data class Installed(val version: String, val code: Long)
internal data class Transfer(val id: Long, val status: Int, val progress: Float, val reason: Int)
internal fun Context.installed(packageName: String): Installed? = try {
    val info = packageManager.getPackageInfo(packageName, 0)
    Installed(info.versionName ?: info.longVersionCode.toString(), info.longVersionCode)
} catch (_: PackageManager.NameNotFoundException) {
    null
}

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

private fun PackageInfo.certificates(): Set<String> =
    signingInfo?.apkContentsSigners.orEmpty().map {
        MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hex()
    }.toSet()

internal class Downloads(private val context: Context) {
    private val system = context.getSystemService(DownloadManager::class.java)
    private val prefs = context.getSharedPreferences("transfers", Context.MODE_PRIVATE)

    private fun path(release: Release) = "store/${release.sha}.apk"
    private fun file(release: Release) =
        requireNotNull(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)) { "Хранилище недоступно" }
            .resolve(path(release))

    fun state(release: Release): Transfer? {
        val id = prefs.getLong(release.sha, -1)
        if (id == -1L) return null
        return system.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            fun read(column: String) = cursor.getLong(cursor.getColumnIndexOrThrow(column))
            val bytes = read(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
            val status = read(DownloadManager.COLUMN_STATUS).toInt()
            if (status == DownloadManager.STATUS_SUCCESSFUL && !file(release).isFile) return@use null
            Transfer(id, status, (bytes.toDouble() / release.size).toFloat().coerceIn(0f, 1f),
                read(DownloadManager.COLUMN_REASON).toInt())
        }
    }

    // The KTX variant discards the commit result needed to roll back a failed write.
    @android.annotation.SuppressLint("UseKtx")
    @Synchronized
    fun enqueue(entry: Entry, release: Release, wifi: Boolean) {
        val existing = state(release)
        if (existing != null && existing.status != DownloadManager.STATUS_FAILED) return
        remove(release)
        val destination = file(release)
        destination.parentFile?.mkdirs()
        val request = DownloadManager.Request(release.url.toUri())
            .setTitle(entry.name + " " + release.version)
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setAllowedOverRoaming(false)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, path(release))
        if (wifi) request.setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI)
        val id = system.enqueue(request)
        if (!prefs.edit().putLong(release.sha, id).commit()) {
            system.remove(id)
            error("Не удалось сохранить состояние загрузки")
        }
    }

    @Synchronized
    fun remove(release: Release) {
        val id = prefs.getLong(release.sha, -1)
        if (id != -1L) system.remove(id)
        prefs.edit { remove(release.sha) }
        file(release).delete()
    }

    @Synchronized
    fun clearFinished() {
        for ((sha, value) in prefs.all) {
            val id = value as? Long ?: continue
            val finished = system.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                !cursor.moveToFirst() || cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) in setOf(DownloadManager.STATUS_SUCCESSFUL, DownloadManager.STATUS_FAILED)
            } ?: true
            if (finished) {
                system.remove(id)
                context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.resolve("store/$sha.apk")?.delete()
                prefs.edit { remove(sha) }
            }
        }
    }

    private fun verifiedFile(entry: Entry, release: Release, forInstall: Boolean): File {
        val apk = file(release)
        try {
            check(apk.isFile && apk.length() == release.size) { "Размер APK не совпадает с каталогом" }
            val hash = MessageDigest.getInstance("SHA-256")
            apk.inputStream().buffered(65536).use { stream ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    hash.update(buffer, 0, count)
                }
            }
            check(hash.digest().hex() == release.sha) { "Контрольная сумма APK не совпадает" }
            val flags = PackageManager.GET_SIGNING_CERTIFICATES
            val pm = context.packageManager
            val info = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: error("Android не распознал APK или его подпись")
            check(info.packageName == entry.packageName && info.longVersionCode == release.code) {
                "Пакет или код версии APK не совпадает"
            }
            val certs = info.certificates()
            check(certs == setOf(entry.certificate)) { "Сертификат APK не совпадает с каталогом" }
            val current = try {
                pm.getPackageInfo(entry.packageName, flags)
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
            if (forInstall && current != null) {
                check(release.code >= current.longVersionCode) { "Android запрещает понижение версии установленного приложения" }
                check(current.certificates() == certs) { "Установленная версия подписана другим ключом" }
            }
        } catch (failure: Exception) {
            if (failure is IllegalStateException && failure.message?.contains("APK") == true) {
                runCatching { remove(release) }
            }
            throw failure
        }
        return apk
    }

    fun verify(entry: Entry, release: Release): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.apk", verifiedFile(entry, release, true))

    fun export(entry: Entry, release: Release, destination: Uri) {
        try {
            val apk = verifiedFile(entry, release, false)
            val output = requireNotNull(context.contentResolver.openOutputStream(destination, "w"))
            output.use { apk.inputStream().use { source -> source.copyTo(it) } }
        } catch (failure: Exception) {
            runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, destination) }
            throw failure
        }
    }
}

internal fun Context.startInstaller(uri: Uri) {
    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        error("Системный установщик APK недоступен")
    }
}
