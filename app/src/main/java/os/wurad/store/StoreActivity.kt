package os.wurad.store

import android.Manifest
import android.app.DownloadManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date

class StoreActivity : ComponentActivity() {
    private var foreground by mutableStateOf(false)
    private var resumeCount by mutableIntStateOf(0)
    private var updatesIntent by mutableIntStateOf(0)
    private val settings by lazy { Settings(applicationContext) }
    private var options by mutableStateOf(Options())
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        updateOptions(options.copy(notify = allowed))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        options = settings.read()
        if (intent.getBooleanExtra("updates", false)) updatesIntent++
        settings.schedule(options)
        enableEdgeToEdge()
        setContent {
            val dark = options.theme == 2 || options.theme == 0 && isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) darkColors else lightColors) { Store() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("updates", false)) updatesIntent++
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        resumeCount++
    }

    override fun onPause() {
        foreground = false
        super.onPause()
    }

    private fun updateOptions(value: Options) {
        val reschedule = value.automatic != options.automatic
        options = value
        settings.save(value)
        if (reschedule) settings.schedule(value)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Store() {
        var owner by remember { mutableStateOf(settings.owner()) }
        var configure by rememberSaveable { mutableStateOf(false) }
        val repository = remember(owner) { CatalogRepository(applicationContext, owner) }
        val downloads = remember { Downloads(applicationContext) }
        val scope = rememberCoroutineScope()
        val snack = remember { SnackbarHostState() }
        var tab by rememberSaveable { mutableIntStateOf(0) }
        var detailId by rememberSaveable { mutableStateOf<String?>(null) }
        var catalog by remember(owner) { mutableStateOf(Catalog(emptyList())) }
        var installed by remember { mutableStateOf<Map<String, Installed>>(emptyMap()) }
        var transfers by remember { mutableStateOf<Map<String, Transfer>>(emptyMap()) }
        var revision by remember { mutableIntStateOf(0) }
        var iconRevision by remember { mutableIntStateOf(0) }
        var refreshing by remember(owner) { mutableStateOf(false) }
        var installing by remember { mutableStateOf(false) }
        var loaded by remember(owner) { mutableStateOf(false) }
        var syncError by remember(owner) { mutableStateOf<String?>(null) }
        val detail = catalog.apps.firstOrNull { it.id == detailId }
        val self = catalog.apps.firstOrNull { it.packageName == STORE_PACKAGE }
        val sections = listOf("Приложения", "Обновления", "Настройки")
        val updates = catalog.apps.mapNotNull { item ->
            val current = installed[item.packageName] ?: return@mapNotNull null
            val latest = item.latest(options.experimental) ?: return@mapNotNull null
            if (latest.code > current.code) Triple(item, current, latest) else null
        }
        fun refresh(force: Boolean) {
            if (refreshing) return
            refreshing = true
            scope.launch {
                try {
                    catalog = withContext(Dispatchers.IO) { repository.refresh(force) }
                    syncError = null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    syncError = when (failure) {
                        is java.io.IOException -> "Нет связи с GitHub. Доступен сохранённый каталог."
                        else -> failure.message ?: "Не удалось обновить каталог"
                    }
                    if (force) snack.showSnackbar(syncError.orEmpty())
                } finally {
                    refreshing = false
                }
            }
        }
        fun operate(work: suspend () -> Unit) {
            scope.launch {
                try {
                    work()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    snack.showSnackbar(failure.message ?: "Не удалось выполнить действие")
                }
            }
        }
        var exportId by rememberSaveable { mutableStateOf<String?>(null) }
        var exportCode by rememberSaveable { mutableLongStateOf(0L) }
        val exportPicker = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")
        ) { destination ->
            val entry = catalog.apps.firstOrNull { it.id == exportId }
            val release = entry?.releases?.firstOrNull { it.code == exportCode }
            exportId = null
            if (destination != null && entry != null && release != null) operate {
                try {
                    withContext(Dispatchers.IO) { downloads.export(entry, release, destination) }
                    snack.showSnackbar("APK сохранён")
                } finally {
                    revision++
                }
            }
        }
        fun enqueue(items: List<Pair<Entry, Release>>) = operate {
            try {
                withContext(Dispatchers.IO) {
                    items.forEach { (entry, release) -> downloads.enqueue(entry, release, options.wifi) }
                }
            } finally {
                revision++
            }
        }
        fun handle(entry: Entry, release: Release) {
            when {
                transfers[release.sha]?.status != DownloadManager.STATUS_SUCCESSFUL -> enqueue(listOf(entry to release))
                installed[entry.packageName]?.let { it.code > release.code } == true -> operate {
                    exportId = entry.id
                    exportCode = release.code
                    exportPicker.launch("${entry.id}-${release.code}.apk")
                }
                !packageManager.canRequestPackageInstalls() -> operate {
                    startActivity(Intent(ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:$packageName".toUri()))
                }
                !installing -> operate {
                    installing = true
                    try {
                        val uri = withContext(Dispatchers.IO) { downloads.verify(entry, release) }
                        startInstaller(uri)
                    } finally {
                        installing = false
                        revision++
                    }
                }
            }
        }
        fun open(entry: Entry) = operate {
            val launchIntent = packageManager.getLaunchIntentForPackage(entry.packageName)
                ?: error("У приложения нет экрана для запуска")
            startActivity(launchIntent)
        }
        fun clearCache() = operate {
            withContext(Dispatchers.IO) {
                repository.clear()
                val icons = iconDirectory(applicationContext)
                icons.listFiles()?.forEach { it.delete() }
                downloads.clearFinished()
            }
            catalog = Catalog(emptyList())
            iconRevision++
            revision++
            snack.showSnackbar("Кеш очищен")
        }
        LaunchedEffect(repository) {
            catalog = withContext(Dispatchers.IO) { repository.local() }
            loaded = true
            if (repository.configured) refresh(false)
        }
        LaunchedEffect(updatesIntent) {
            if (updatesIntent > 0) { tab = 1; detailId = null }
        }
        LaunchedEffect(foreground, resumeCount, catalog.apps, revision) {
            if (!foreground) return@LaunchedEffect
            installed = withContext(Dispatchers.IO) {
                catalog.apps.mapNotNull { item ->
                    applicationContext.installed(item.packageName)?.let { item.packageName to it }
                }.toMap()
            }
            val releases = catalog.apps.flatMap { it.releases }
            do {
                transfers = withContext(Dispatchers.IO) {
                    releases.mapNotNull { release -> downloads.state(release)?.let { release.sha to it } }.toMap()
                }
                val active = transfers.values.any { it.status in setOf(DownloadManager.STATUS_RUNNING,
                    DownloadManager.STATUS_PENDING, DownloadManager.STATUS_PAUSED) }
                if (!active) break
                delay(1200)
            } while (true)
        }
        BackHandler(detailId != null) { detailId = null }

        if (configure) {
            var input by rememberSaveable { mutableStateOf(owner) }
            val valid = input.trim().matches(Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})"))
            AlertDialog(onDismissRequest = { configure = false },
                title = { Text("Владелец каталога") },
                text = {
                    OutlinedTextField(value = input, onValueChange = { input = it },
                        singleLine = true, label = { Text("Логин GitHub") },
                        supportingText = { Text("Публичный репозиторий wurados-catalog, ветка main") })
                },
                confirmButton = {
                    TextButton(enabled = valid, onClick = {
                        val value = input.trim().lowercase()
                        settings.setOwner(value)
                        settings.schedule(options)
                        owner = value
                        detailId = null
                        configure = false
                    }) { Text("Подключить") }
                },
                dismissButton = { TextButton(onClick = { configure = false }) { Text("Отмена") } })
        }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(detail?.name ?: "WuradOS Store", fontWeight = FontWeight.SemiBold, maxLines = 1) },
                    navigationIcon = {
                        if (detail != null) TextButton(onClick = { detailId = null }) { Text("‹ Назад") }
                    }
                )
            },
            bottomBar = {
                if (detail == null) NavigationBar {
                    sections.forEachIndexed { index, label ->
                        NavigationBarItem(selected = tab == index, onClick = { tab = index },
                            icon = { SectionIcon(index) }, label = { Text(label) })
                    }
                }
            },
            snackbarHost = { SnackbarHost(snack) }
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                AnimatedVisibility(refreshing) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    if (detail != null) {
                        item {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(15.dp)) {
                                AppIcon(detail, iconRevision, 62)
                                Column {
                                    Text(detail.name, style = MaterialTheme.typography.headlineSmall)
                                    Text(detail.packageName, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                            Text(detail.description)
                            installed[detail.packageName]?.let { Text("Установлена версия ${it.version}", style = MaterialTheme.typography.bodySmall) }
                        }
                        item { Heading("История версий") }
                        items(detail.releases.filter { options.experimental || !it.experimental }, key = { it.code }) { release ->
                            val current = installed[detail.packageName]
                            val transfer = transfers[release.sha]
                            Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                                Column(Modifier.fillMaxWidth().padding(15.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(release.version + if (release.experimental) " · экспериментальная" else "",
                                        fontWeight = FontWeight.SemiBold)
                                    Text("${date(release.published.toEpochMilli())} · ${size(release.size)}",
                                        style = MaterialTheme.typography.bodySmall)
                                    if (release.changes.isNotBlank()) Text(release.changes, style = MaterialTheme.typography.bodyMedium)
                                    if (current != null && current.code > release.code) {
                                        Text("Для установки старой версии Android требует удалить текущую. Это может удалить данные.",
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                    ReleaseAction(current, release, transfer, historical = true, installing = installing,
                                        onOpen = { open(detail) }, onAction = { handle(detail, release) },
                                        onCancel = { operate { withContext(Dispatchers.IO) { downloads.remove(release) }; revision++ } })
                                }
                            }
                        }
                    } else when (tab) {
                        0 -> {
                            item { Heading("Приложения") }
                            val entries = catalog.apps.filter { it.latest(options.experimental) != null }
                            if (loaded && entries.isEmpty()) item {
                                Text(when {
                                    !repository.configured -> "Каталог пока не подключён к GitHub."
                                    syncError != null -> syncError.orEmpty()
                                    refreshing -> "Получаем каталог…"
                                    else -> "В каталоге пока нет приложений."
                                }, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (entries.isNotEmpty() && syncError != null) item { Text(syncError.orEmpty()) }
                            items(entries, key = { it.id }) { entry ->
                                val release = requireNotNull(entry.latest(options.experimental))
                                val current = installed[entry.packageName]
                                AppCard(entry, release, current, iconRevision, onDetails = { detailId = entry.id }) {
                                    ReleaseAction(current, release, transfers[release.sha], installing = installing,
                                        onOpen = { open(entry) }, onAction = { handle(entry, release) },
                                        onCancel = { operate { withContext(Dispatchers.IO) { downloads.remove(release) }; revision++ } })
                                }
                            }
                        }
                        1 -> {
                            item {
                                Heading("Обновления")
                                Text(if (catalog.checked == 0L) "Проверка ещё не выполнялась" else "Последняя проверка · ${date(catalog.checked, true)}",
                                    style = MaterialTheme.typography.bodyMedium)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(enabled = !refreshing && repository.configured, onClick = { refresh(true) }) { Text("Проверить") }
                                    val pending = updates.filter { (_, _, release) ->
                                        val status = transfers[release.sha]?.status
                                        status == null || status == DownloadManager.STATUS_FAILED
                                    }
                                    if (updates.size > 1) Button(enabled = pending.isNotEmpty(),
                                        onClick = { enqueue(pending.map { (entry, _, release) -> entry to release }) }) { Text("Обновить всё") }
                                }
                                if (updates.isEmpty() && loaded && !refreshing) Text(syncError
                                    ?: if (!repository.configured) "Каталог пока не подключён к GitHub." else "Доступных обновлений нет.")
                            }
                            items(updates, key = { it.first.id }) { (entry, current, release) ->
                                AppCard(entry, release, current, iconRevision, onDetails = { detailId = entry.id }, showChanges = true) {
                                    ReleaseAction(current, release, transfers[release.sha], installing = installing,
                                        onOpen = { open(entry) }, onAction = { handle(entry, release) },
                                        onCancel = { operate { withContext(Dispatchers.IO) { downloads.remove(release) }; revision++ } })
                                }
                            }
                        }
                        else -> {
                            item { Heading("Настройки") }
                            if (BuildConfig.CATALOG_OWNER.isBlank()) item {
                                OutlinedButton(enabled = !refreshing, onClick = { configure = true }) {
                                    Text(if (owner.isBlank()) "Подключить каталог GitHub" else "Каталог · $owner")
                                }
                            }
                            item { Toggle("Автоматическая проверка", options.automatic) { updateOptions(options.copy(automatic = it)) } }
                            item { Toggle("Уведомления о новых версиях", options.notify) { value ->
                                if (value && Build.VERSION.SDK_INT >= 33 &&
                                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                                    notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else updateOptions(options.copy(notify = value))
                            } }
                            item { Toggle("Загрузка APK только по Wi-Fi", options.wifi) { updateOptions(options.copy(wifi = it)) } }
                            item { Toggle("Экспериментальные версии", options.experimental) { updateOptions(options.copy(experimental = it)) } }
                            item {
                                Text("Тема оформления", fontWeight = FontWeight.Medium)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf("Системная", "Светлая", "Тёмная").forEachIndexed { index, name ->
                                        FilterChip(selected = options.theme == index, onClick = { updateOptions(options.copy(theme = index)) },
                                            label = { Text(name) })
                                    }
                                }
                            }
                            item { HorizontalDivider() }
                            item { OutlinedButton(enabled = !refreshing && !installing, onClick = ::clearCache) { Text("Очистить кеш") } }
                            item {
                                Text("WuradOS Store ${BuildConfig.VERSION_NAME}", fontWeight = FontWeight.Medium)
                                TextButton(enabled = !refreshing && repository.configured, onClick = { tab = 1; refresh(true) }) {
                                    Text("Проверить обновления магазина")
                                }
                                if (self == null && loaded && repository.configured) {
                                    Text("Магазин пока не опубликован в каталоге.", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private val lightColors = lightColorScheme(
    primary = Color(0xFF252629), onPrimary = Color.White, surface = Color(0xFFFAFAFA),
    surfaceVariant = Color(0xFFEFEFF0), onSurface = Color(0xFF19191B), onSurfaceVariant = Color(0xFF4D4E54),
    secondaryContainer = Color(0xFFE6E6E9), onSecondaryContainer = Color(0xFF222226)
)
private val darkColors = darkColorScheme(
    primary = Color(0xFFE4E4E7), onPrimary = Color(0xFF252629), surface = Color(0xFF121214),
    surfaceVariant = Color(0xFF242428), onSurface = Color(0xFFF3F3F4), onSurfaceVariant = Color(0xFFC6C6CA),
    secondaryContainer = Color(0xFF36363B), onSecondaryContainer = Color(0xFFF3F3F4)
)

@Composable
private fun Heading(label: String) {
    Text(label, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun SectionIcon(index: Int) {
    val ink = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val unit = size.width / 24
        val stroke = Stroke(width = 1.7f * unit)
        fun line(x: Int, y: Int, endX: Int, endY: Int) =
            drawLine(ink, Offset(x * unit, y * unit), Offset(endX * unit, endY * unit), stroke.width)
        when (index) {
            0 -> for (x in listOf(4, 13)) for (y in listOf(4, 13)) {
                drawRect(ink, Offset(x * unit, y * unit), Size(7 * unit, 7 * unit), style = stroke)
            }
            1 -> { line(12, 4, 12, 15); line(7, 10, 12, 15); line(12, 15, 17, 10); line(5, 20, 19, 20) }
            else -> {
                listOf(6, 12, 18).forEach { line(4, it, 20, it) }
                for ((x, y) in listOf(8 to 6, 15 to 12, 9 to 18)) {
                    drawCircle(ink, 2.4f * unit, Offset(x * unit, y * unit))
                }
            }
        }
    }
}

@Composable
private fun Toggle(title: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).padding(end = 16.dp))
        Switch(checked = checked, onCheckedChange = change)
    }
}

@Composable
private fun AppCard(
    entry: Entry, release: Release, current: Installed?, icons: Int, onDetails: () -> Unit,
    showChanges: Boolean = false, action: @Composable () -> Unit
) {
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(Modifier.fillMaxWidth().clickable(onClick = onDetails),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AppIcon(entry, icons, 49)
                Column(Modifier.weight(1f)) {
                    Text(entry.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(entry.description, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
                Text("›", style = MaterialTheme.typography.titleLarge)
            }
            val version = if (current == null) release.version else if (current.code < release.code)
                "${current.version} → ${release.version}" else current.version
            val status = if (current == null) "Не установлено" else "Установлено"
            Text("$version · ${size(release.size)} · $status", style = MaterialTheme.typography.bodySmall)
            if (showChanges && release.changes.isNotBlank()) Text(release.changes, style = MaterialTheme.typography.bodyMedium)
            action()
        }
    }
}

@Composable
private fun ReleaseAction(
    current: Installed?, release: Release, transfer: Transfer?, installing: Boolean,
    onOpen: () -> Unit, onAction: () -> Unit, onCancel: () -> Unit, historical: Boolean = false
) {
    val status = transfer?.status
    val isOlder = current != null && current.code > release.code
    if (status == DownloadManager.STATUS_PENDING || status == DownloadManager.STATUS_RUNNING || status == DownloadManager.STATUS_PAUSED) {
        LinearProgressIndicator(progress = { transfer?.progress ?: 0f }, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            val message = if (status == DownloadManager.STATUS_PAUSED) "Ожидает сеть или повтор загрузки"
                else "${((transfer?.progress ?: 0f) * 100).toInt()} %"
            Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onCancel) { Text("Отмена") }
        }
        return
    }
    if (!historical && current != null && current.code >= release.code) {
        OutlinedButton(onClick = onOpen) { Text("Открыть") }
        return
    }
    if (status == DownloadManager.STATUS_FAILED) Text("Загрузка прервана · код ${transfer.reason}",
        style = MaterialTheme.typography.bodySmall)
    val label = when {
        status == DownloadManager.STATUS_SUCCESSFUL && isOlder -> "Сохранить APK"
        status == DownloadManager.STATUS_SUCCESSFUL -> "Установить APK"
        status == DownloadManager.STATUS_FAILED -> "Повторить"
        historical -> "Скачать APK"
        current != null -> "Обновить"
        else -> "Установить"
    }
    Button(onClick = onAction, enabled = !installing) { Text(label) }
}

private fun iconDirectory(context: android.content.Context) = context.cacheDir.resolve("catalog-icons")

@Composable
private fun AppIcon(entry: Entry, revision: Int, dimension: Int) {
    val context = LocalContext.current.applicationContext
    val bitmap by produceState<ImageBitmap?>(null, entry.icon, revision) {
        value = null
        if (entry.icon.isNotEmpty()) value = withContext(Dispatchers.IO) {
            runCatching {
                val name = MessageDigest.getInstance("SHA-256").digest(entry.icon.toByteArray()).joinToString("") { "%02x".format(it) }
                val dir = iconDirectory(context).apply { mkdirs() }
                if (dir.listFiles().orEmpty().size >= 100) dir.listFiles()?.minByOrNull { it.lastModified() }?.delete()
                val file = dir.resolve(name)
                val bytes = if (file.isFile) file.readBytes() else {
                    val http = connection(entry.icon)
                    try {
                        check(http.responseCode == 200)
                        http.responseBytes(256 * 1024).also { file.writeBytes(it) }
                    } finally { http.disconnect() }
                }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                check(bounds.outWidth in 1..2048 && bounds.outHeight in 1..2048)
                val options = BitmapFactory.Options().apply {
                    inSampleSize = Integer.highestOneBit((maxOf(bounds.outWidth, bounds.outHeight) / 160).coerceAtLeast(1))
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
            }.getOrNull()
        }
    }
    Surface(modifier = Modifier.size(dimension.dp), shape = RoundedCornerShape(13.dp),
        color = MaterialTheme.colorScheme.secondaryContainer) {
        Box(contentAlignment = Alignment.Center) {
            val image = bitmap
            if (image != null) Image(image, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text(entry.name.take(1).uppercase(), fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun size(bytes: Long) = Formatter.formatFileSize(LocalContext.current, bytes)

private fun date(time: Long, includeTime: Boolean = false): String =
    (if (includeTime) DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
    else DateFormat.getDateInstance(DateFormat.MEDIUM)).format(Date(time))

