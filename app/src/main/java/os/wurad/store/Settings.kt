package os.wurad.store

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

internal data class Options(
    val automatic: Boolean = true, val notify: Boolean = false, val wifi: Boolean = true,
    val theme: Int = 0, val experimental: Boolean = false
)

internal class Settings(private val context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun owner(): String = BuildConfig.CATALOG_OWNER.ifBlank { prefs.getString("owner", "").orEmpty() }
    fun setOwner(owner: String) {
        if (BuildConfig.CATALOG_OWNER.isBlank()) prefs.edit { putString("owner", owner) }
    }
    fun read() = Options(
        prefs.getBoolean("automatic", true), prefs.getBoolean("notify", false),
        prefs.getBoolean("wifi", true), prefs.getInt("theme", 0), prefs.getBoolean("experimental", false)
    )
    fun save(options: Options) {
        prefs.edit {
            putBoolean("automatic", options.automatic)
            putBoolean("notify", options.notify)
            putBoolean("wifi", options.wifi)
            putInt("theme", options.theme)
            putBoolean("experimental", options.experimental)
        }
    }
    fun schedule(options: Options) {
        val work = WorkManager.getInstance(context)
        if (!options.automatic || owner().isBlank()) {
            work.cancelUniqueWork("catalog")
            return
        }
        val request = PeriodicWorkRequestBuilder<UpdateWorker>(24, TimeUnit.HOURS, 6, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        work.enqueueUniquePeriodicWork("catalog", ExistingPeriodicWorkPolicy.KEEP, request)
    }
}

class UpdateWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val context = applicationContext
        val options = Settings(context).read()
        if (!options.automatic || Settings(context).owner().isBlank()) return@withContext Result.success()
        val catalog = try {
            CatalogRepository(context).refresh(false)
        } catch (_: Exception) {
            return@withContext if (runAttemptCount < 2) Result.retry() else Result.success()
        }
        if (!options.notify || (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) {
            return@withContext Result.success()
        }
        val updates = catalog.apps.mapNotNull { app ->
            val local = context.installed(app.packageName) ?: return@mapNotNull null
            val release = app.latest(options.experimental) ?: return@mapNotNull null
            if (release.code > local.code) "${app.packageName}:${release.code}" else null
        }.sorted()
        val state = context.getSharedPreferences("notifications", Context.MODE_PRIVATE)
        val previous = state.getStringSet("seen", emptySet()).orEmpty()
        if (updates.any { it !in previous }) {
            val notifications = context.getSystemService(NotificationManager::class.java)
            notifications.createNotificationChannel(NotificationChannel("updates", "Обновления приложений", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(context, 0, Intent(context, StoreActivity::class.java)
                .putExtra("updates", true), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            notifications.notify(1, NotificationCompat.Builder(context, "updates")
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Доступны обновления приложений")
                .setContentText("Приложений к обновлению: ${updates.size}")
                .setContentIntent(open).setAutoCancel(true).build())
        }
        state.edit { putStringSet("seen", updates.toSet()) }
        Result.success()
    }
}
