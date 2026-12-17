package net.assaga.hub

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import android.os.Build
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// =====================================================================================
// Home
// =====================================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    live: Boolean = true,
    previewHealth: Map<String, Health>? = null,
    previewStatus: Map<String, AppStatus>? = null,
    previewEvents: List<HubEvent>? = null,
    startInInbox: Boolean = false,
) {
    val ctx = LocalContext.current
    val c = LocalHub.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    var apps by remember { mutableStateOf(AppStore.load(ctx)) }
    var health by remember { mutableStateOf(previewHealth ?: emptyMap()) }
    var refreshing by remember { mutableStateOf(false) }
    var driveInfo by remember { mutableStateOf<DriveInfo>(if (live) DriveInfo.Loading else DriveInfo.Ready(DriveStorage(48_300_000_000, 412_000_000_000, 1284))) }
    var actionsFor by remember { mutableStateOf<HubApp?>(null) }
    var editing by remember { mutableStateOf<HubApp?>(null) }
    var creating by remember { mutableStateOf(false) }
    var statuses by remember { mutableStateOf(previewStatus ?: emptyMap()) }
    var events by remember { mutableStateOf(previewEvents ?: emptyList()) }
    var eventsLoaded by remember { mutableStateOf(previewEvents != null) }
    var inboxOpen by remember { mutableStateOf(startInInbox) }
    var seenId by remember { mutableStateOf(if (live) HubServer.seenId(ctx) else (previewEvents?.lastOrNull()?.id ?: 0)) }
    var pushOn by remember { mutableStateOf(if (live) HubServer.pushEnabled(ctx) else true) }
    var updates by remember { mutableStateOf<List<AppUpdate>>(emptyList()) }
    val updateProgress by Updater.progress.collectAsState()
    var track by remember { mutableStateOf(if (live) Tracker.status(ctx) else null) }
    var trackBusy by remember { mutableStateOf(false) }
    var trackMsg by remember { mutableStateOf<String?>(null) }

    fun persist(next: List<HubApp>) {
        apps = next
        AppStore.save(ctx, next)
        Shortcuts.sync(ctx, next)
    }

    suspend fun refreshHub() {
        runCatching { statuses = HubServer.apps() }
        runCatching { events = HubServer.events(limit = 60).first; eventsLoaded = true }
        runCatching { updates = Updater.fetch(ctx) }
    }

    suspend fun refresh() {
        if (live) scope.launch { refreshHub() }
        if (live) track = Tracker.status(ctx)
        health = StatusChecker.checkAll(apps)
        apps.firstOrNull { it.isDrive }?.let { d -> driveInfo = DriveStats.fetch(d.url) }
    }

    // Check every app while the hub is on screen.
    if (live) LaunchedEffect(apps) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                refresh()
                delay(20_000)
            }
        }
    }

    // ---- location for KASPER TRACKS: one button walks through every step that is missing
    lateinit var trackStep: () -> Unit
    val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.values.any { it }) trackStep() else { trackBusy = false; trackMsg = "בלי הרשאת מיקום אי אפשר לשלוח מיקום" }
    }
    val askBackground = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) trackStep() else { trackBusy = false; trackMsg = "צריך לבחור \"לאפשר כל הזמן\" כדי שהמיקום יישלח גם כשה-HUB סגור" }
    }
    val askBattery = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Continue even if refused: it only makes the service easier for Android to stop.
        trackStep()
    }
    trackStep = {
        trackBusy = true
        trackMsg = null
        when {
            !Tracker.hasPermission(ctx) -> askLocation.launch(arrayOf(
                android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION))
            !Tracker.hasBackground(ctx) && Build.VERSION.SDK_INT >= 29 ->
                askBackground.launch(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            !Tracker.batteryFree(ctx) && track?.battery != false -> {
                track = track?.copy(battery = false) // ask once per run
                runCatching { askBattery.launch(Tracker.batteryIntent(ctx)) }.onFailure { trackStep() }
            }
            !Tracker.configured(ctx) || track?.error == "revoked" -> scope.launch {
                val err = withContext(Dispatchers.IO) { Tracker.connect(ctx) }
                if (err != null) { trackMsg = err; trackBusy = false }
                else { Tracker.setEnabled(ctx, true); track = Tracker.status(ctx); trackBusy = false; trackMsg = "מחובר. הנקודה הראשונה תישלח תוך דקה" }
            }
            else -> {
                Tracker.setEnabled(ctx, true)
                track = Tracker.status(ctx)
                trackBusy = false
            }
        }
    }

    // ---- uploads straight from the home screen (into DRIVE › מהטלפון)
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            TransferService.enqueue(ctx, Transfer.Upload(uris.map { UploadItem(it) }, null, "מהטלפון"))
            toast(ctx, "מעלה ${uris.size} קבצים ל-DRIVE › מהטלפון")
        }
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) {
            runCatching { ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            scope.launch {
                val items = withContext(Dispatchers.IO) { FolderWalker.collect(ctx, tree) }
                if (items.isEmpty()) toast(ctx, "התיקייה ריקה")
                else {
                    TransferService.enqueue(ctx, Transfer.Upload(items, null, "מהטלפון"))
                    toast(ctx, "מעלה ${items.size} קבצים ל-DRIVE › מהטלפון")
                }
            }
        }
    }

    val visible = apps.filterNot { it.hidden }
    val drive = visible.firstOrNull { it.isDrive }
    val others = visible.filterNot { it.isDrive }
    val upCount = visible.count { health[it.id] is Health.Up }
    val checked = visible.isNotEmpty() && visible.all { health[it.id] != null }
    val tailnetDown = checked && visible.all { (health[it.id] as? Health.Down)?.reason == "אין Tailscale" }

    val grid = rememberLazyGridState()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Box(Modifier.fillMaxSize().background(c.bg), contentAlignment = Alignment.TopCenter) {
      // On tablets / wide windows the content stays a comfortable width, centered.
      Column(
          Modifier.fillMaxHeight().widthIn(max = 980.dp).fillMaxWidth()
              .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
      ) {
        // The header stays put while the apps scroll under it.
        Column(Modifier.fillMaxWidth().background(c.bg).padding(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 10.dp)) {
            Header(
                total = visible.size, up = upCount, checked = checked,
                avgMs = visible.mapNotNull { (health[it.id] as? Health.Up)?.ms }.takeIf { it.isNotEmpty() }?.average()?.toLong(),
                onAdd = { creating = true },
                unread = events.count { it.id > seenId },
                onBell = { inboxOpen = true },
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(if (grid.canScrollBackward) c.line else Color.Transparent))
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { scope.launch { refreshing = true; refresh(); refreshing = false } },
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentAlignment = Alignment.TopCenter,
        ) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 158.dp),
                state = grid,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 10.dp, bottom = 32.dp + navBottom),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (tailnetDown) {
                    item(span = { GridItemSpan(maxLineSpan) }) { TailnetBanner { openTailscale(ctx) } }
                }
                if (drive != null) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = drive.id) {
                        DriveCard(
                            app = drive, health = health[drive.id] ?: Health.Unknown, info = driveInfo,
                            onOpen = { Shortcuts.open(ctx, drive) },
                            onLong = { actionsFor = drive },
                            onUploadFiles = { pickFiles.launch(arrayOf("*/*")) },
                            onUploadFolder = { pickFolder.launch(null) },
                        )
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) { SectionLabel("האפליקציות", "${others.size}") }
                items(others, key = { it.id }) { app ->
                    AppTile(
                        app = app, health = health[app.id] ?: Health.Unknown, status = statuses[app.id],
                        onClick = { Shortcuts.open(ctx, app) },
                        onLong = { actionsFor = app },
                    )
                }
                track?.let { t ->
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        SectionLabel("מיקום", if (t.enabled) "פעיל" else "כבוי")
                    }
                    item(span = { GridItemSpan(maxLineSpan) }, key = "tracker") {
                        TrackerCard(
                            s = t, busy = trackBusy, message = trackMsg,
                            onSetup = { trackStep() },
                            onStop = { Tracker.setEnabled(ctx, false); track = Tracker.status(ctx) },
                            onSettings = { runCatching { ctx.startActivity(Tracker.appSettingsIntent(ctx)) } },
                        )
                    }
                }
                if (updates.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        SectionLabel("עדכונים", updates.count { it.available && it.installed }.let { if (it == 0) "הכל מעודכן" else "$it זמינים" })
                    }
                    item(span = { GridItemSpan(maxLineSpan) }, key = "updates") {
                        UpdatesCard(
                            updates = updates, progress = updateProgress, canInstall = Updater.canInstall(ctx),
                            onAllow = { runCatching { ctx.startActivity(Updater.installSettingsIntent(ctx)) } },
                            onInstall = { list -> scope.launch(Dispatchers.IO) { Updater.installAll(ctx, list, onlyInstalled = false) } },
                        )
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        "לחיצה ארוכה על אפליקציה: אייקון למסך הבית, עריכה וסידור",
                        style = Type.body.copy(fontSize = 12.5.sp), color = c.faint,
                        modifier = Modifier.padding(top = 14.dp), textAlign = TextAlign.Center,
                    )
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        "ASSAGA HUB ${BuildConfigLite.VERSION} · homebox-1",
                        style = Type.monoSmall, color = c.faint, textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    )
                }
            }
        }
      }
    }

    actionsFor?.let { app ->
        ActionsSheet(
            app = app,
            canPin = Shortcuts.canPin(ctx),
            onDismiss = { actionsFor = null },
            onOpen = { Shortcuts.open(ctx, app) },
            onPin = { if (!Shortcuts.pin(ctx, app)) toast(ctx, "המסך הראשי לא תומך בהוספת אייקונים") },
            onBrowser = { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(app.url))) } },
            onEdit = { editing = app },
            onMove = { delta ->
                val list = apps.toMutableList()
                val i = list.indexOfFirst { it.id == app.id }
                val j = (i + delta).coerceIn(0, list.lastIndex)
                if (i >= 0 && i != j) { list.add(j, list.removeAt(i)); persist(list) }
            },
        )
    }

    if (inboxOpen) {
        LaunchedEffect(Unit) { if (live) refreshHub() }
        InboxSheet(
            events = events, loaded = eventsLoaded, apps = apps, pushOn = pushOn, seenId = seenId,
            onPush = { on ->
                pushOn = on
                HubServer.setPushEnabled(ctx, on)
                if (on) PushService.start(ctx) else PushService.stop(ctx)
            },
            onOpen = { ev -> runCatching { ctx.startActivity(PushService.openIntent(ctx, ev.app, ev.url)) } },
            onDismiss = {
                inboxOpen = false
                val top = events.maxOfOrNull { it.id } ?: seenId
                seenId = maxOf(seenId, top)
                if (live) HubServer.setSeenId(ctx, seenId)
            },
        )
    }

    if (editing != null || creating) {
        EditSheet(
            initial = editing,
            onDismiss = { editing = null; creating = false },
            onSave = { saved ->
                persist(if (apps.any { it.id == saved.id }) apps.map { if (it.id == saved.id) saved else it } else apps + saved)
                editing = null; creating = false
            },
            onDelete = { gone ->
                persist(apps.filterNot { it.id == gone.id })
                editing = null
            },
        )
    }
}

/** Keeps numbers and units ("44.9 GB") in order inside a Hebrew sentence. */
private fun ltr(s: String) = "\u2066$s\u2069"

private fun shortSize(b: Long): String = when {
    b >= 1L shl 40 -> "%.1f TB".format(b / (1L shl 40).toDouble())
    b >= 1L shl 30 -> "%.0f GB".format(b / (1L shl 30).toDouble())
    else -> fmtSize(b)
}

/** Version without generating BuildConfig. */
object BuildConfigLite { const val VERSION = "1.7" }

private fun toast(ctx: Context, s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()

private fun openTailscale(ctx: Context) {
    val i = ctx.packageManager.getLaunchIntentForPackage(WebAppActivity.TAILSCALE_PKG)
    if (i != null) ctx.startActivity(i) else toast(ctx, "Tailscale לא מותקן בטלפון")
}

// =====================================================================================
// Header
// =====================================================================================

@Composable
private fun Header(total: Int, up: Int, checked: Boolean, avgMs: Long?, onAdd: () -> Unit, unread: Int = 0, onBell: () -> Unit = {}) {
    val c = LocalHub.current
    Column(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Brand()
            Spacer(Modifier.weight(1f))
            Box {
                RoundIcon(painterResource(R.drawable.ic_bell), "התראות", onBell)
                if (unread > 0) {
                    Box(
                        Modifier.align(Alignment.TopEnd).size(18.dp).clip(CircleShape).background(c.accent),
                        contentAlignment = Alignment.Center,
                    ) { Text(if (unread > 9) "9+" else "$unread", style = Type.monoSmall.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Bold), color = c.onAccent) }
                }
            }
            Spacer(Modifier.width(8.dp))
            RoundIcon(painterResource(R.drawable.ic_plus), "הוספת אפליקציה", onAdd)
        }
        Spacer(Modifier.height(14.dp))

        // A strip of status: how many are up, which server, how fast.
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).border(1.dp, c.line, RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val allUp = checked && up == total
            StatusDot(if (!checked) Health.Unknown else if (up > 0) Health.Up(0) else Health.Down(""), size = 9.dp, pulse = allUp)
            Spacer(Modifier.width(10.dp))
            Text(
                when {
                    !checked -> "בודק את השרת…"
                    allUp -> "הכול פועל"
                    up == 0 -> "השרת לא זמין"
                    else -> "$up מתוך $total פועלות"
                },
                style = Type.body.copy(fontWeight = FontWeight.Bold), color = c.ink,
            )
            Spacer(Modifier.weight(1f))
            LtrText(
                listOfNotNull("HOME-BIG", avgMs?.let { "${it}ms" }).joinToString("  ·  "),
                style = Type.monoSmall, color = c.muted,
            )
        }
    }
}

@Composable
private fun Brand() {
    val c = LocalHub.current
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("ASSAGA", style = Type.label.copy(fontSize = 12.sp), color = c.ink)
            Spacer(Modifier.width(7.dp))
            Box(Modifier.size(9.dp).clip(RoundedCornerShape(2.dp)).background(c.accent))
            Spacer(Modifier.width(7.dp))
            Text("HUB", style = Type.label.copy(fontSize = 12.sp), color = c.muted)
        }
    }
}

@Composable
private fun SectionLabel(text: String, count: String) {
    val c = LocalHub.current
    Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = Type.body.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold), color = c.muted)
        Spacer(Modifier.width(8.dp))
        Text(count, style = Type.label, color = c.faint)
        Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f).height(1.dp).background(c.line))
    }
}

@Composable
private fun TailnetBanner(onOpen: () -> Unit) {
    val c = LocalHub.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.accent).clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Tailscale לא מחובר", style = Type.title, color = c.onAccent)
            Text("בלי Tailscale הטלפון לא רואה את השרת. לחיצה פותחת אותו.", style = Type.body, color = c.onAccent.copy(alpha = 0.8f))
        }
        Text("←", style = Type.display.copy(fontSize = 26.sp), color = c.onAccent)
    }
}

// =====================================================================================
// Tiles
// =====================================================================================

@Composable
private fun pressScale(source: MutableInteractionSource): Float {
    val pressed by source.collectIsPressedAsState()
    return animateFloatAsState(if (pressed) 0.965f else 1f, tween(120), label = "press").value
}

@Composable
private fun AppTile(app: HubApp, health: Health, onClick: () -> Unit, onLong: () -> Unit, status: AppStatus? = null) {
    val c = LocalHub.current
    val haptic = LocalHapticFeedback.current
    val source = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(22.dp)
    Column(
        Modifier
            .scale(pressScale(source))
            .clip(shape)
            .background(c.surface)
            .border(1.dp, c.line, shape)
            .combinedClickable(
                interactionSource = source, indication = null,
                onClick = onClick,
                onLongClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onLong() },
            )
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Mark(app, 48.dp)
            Spacer(Modifier.weight(1f))
            HealthBadge(health)
        }
        Spacer(Modifier.height(12.dp))
        // Long names shrink to fit instead of being cut off (big system font sizes too).
        androidx.compose.foundation.text.BasicText(
            app.name, style = Type.title.copy(color = c.ink), maxLines = 1,
            autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = Type.title.fontSize, stepSize = 0.5.sp),
        )
        Spacer(Modifier.height(2.dp))
        Text(
            status?.summary ?: app.subtitle, style = Type.body,
            color = when (status?.level) { "alert" -> c.down; "warn" -> c.accent; null -> c.muted; else -> c.ink.copy(alpha = 0.85f) },
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DriveCard(
    app: HubApp, health: Health, info: DriveInfo,
    onOpen: () -> Unit, onLong: () -> Unit, onUploadFiles: () -> Unit, onUploadFolder: () -> Unit,
) {
    val c = LocalHub.current
    val haptic = LocalHapticFeedback.current
    val source = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(22.dp)
    Column(
        Modifier
            .scale(pressScale(source))
            .clip(shape)
            .background(c.surface)
            .border(1.dp, c.line, shape)
            .combinedClickable(
                interactionSource = source, indication = null, onClick = onOpen,
                onLongClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onLong() },
            )
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Mark(app, 40.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(app.name, style = Type.title, color = c.ink, maxLines = 1)
                Text(
                    when (info) {
                        is DriveInfo.Ready -> "${ltr(shortSize(info.s.used))} מתוך ${ltr(shortSize(info.s.total))} · ${ltr("%,d".format(info.s.files))} קבצים"
                        DriveInfo.SignedOut -> "פתחו את DRIVE והתחברו פעם אחת"
                        DriveInfo.Unavailable -> "האחסון לא זמין כרגע"
                        DriveInfo.Loading -> "טוען אחסון…"
                    },
                    style = Type.body, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            HealthBadge(health)
        }
        Spacer(Modifier.height(12.dp))
        StorageBar(info, Color(app.color))
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionChip(painterResource(R.drawable.ic_upload), "העלאה", filled = true, onClick = onUploadFiles, modifier = Modifier.weight(1f))
            ActionChip(painterResource(R.drawable.ic_folder), "תיקייה", filled = false, onClick = onUploadFolder)
            ActionChip(painterResource(R.drawable.ic_open), "פתיחה", filled = false, onClick = onOpen)
        }
    }
}

/** One thin bar: how full the drive is. Turns orange past 85%, red past 95%. */
@Composable
private fun StorageBar(info: DriveInfo, tint: Color) {
    val c = LocalHub.current
    val frac = (info as? DriveInfo.Ready)?.s?.let { if (it.total > 0) (it.used.toFloat() / it.total).coerceIn(0f, 1f) else 0f } ?: 0f
    val shown by animateFloatAsState(frac, tween(700, easing = FastOutSlowInEasing), label = "storage")
    val color = when {
        frac > 0.95f -> c.down
        frac > 0.85f -> c.accent
        else -> tint
    }
    Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(c.line)) {
        if (shown > 0f) {
            Box(Modifier.fillMaxWidth(shown.coerceAtLeast(0.015f)).height(6.dp).clip(CircleShape).background(color))
        }
    }
}

@Composable
private fun ActionChip(icon: Painter, label: String, filled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = LocalHub.current
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier
            .clip(shape)
            .then(if (filled) Modifier.background(c.accent) else Modifier.border(1.dp, c.line, shape))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = if (filled) c.onAccent else c.ink, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, style = Type.body.copy(fontWeight = FontWeight.Bold), color = if (filled) c.onAccent else c.ink, maxLines = 1)
    }
}

@Composable
fun Mark(app: HubApp, size: androidx.compose.ui.unit.Dp) {
    Box(
        Modifier.size(size).clip(RoundedCornerShape(size * 0.3f)).background(Color(app.color)),
        contentAlignment = Alignment.Center,
    ) {
        val res = app.iconRes
        if (res != null) {
            androidx.compose.material3.Icon(
                painterResource(res), contentDescription = null, tint = Color(0xFF121212),
                modifier = Modifier.size(size * 0.58f),
            )
            return@Box
        }
        val fs = (size.value * when (app.mark.length) { 1 -> 0.5f; 2 -> 0.36f; else -> 0.27f }).sp
        Text(
            app.mark, color = Color(0xFF121212), fontSize = fs, fontWeight = FontWeight.Black,
            letterSpacing = (-0.5).sp, maxLines = 1,
            style = Type.title.copy(textDirection = TextDirection.Ltr, lineHeight = fs),
        )
    }
}

@Composable
private fun HealthBadge(health: Health, onColor: Boolean = false) {
    val c = LocalHub.current
    val txtColor = if (onColor) Color(0xFF121212).copy(alpha = 0.75f) else c.muted
    Row(verticalAlignment = Alignment.CenterVertically) {
        when (health) {
            is Health.Up -> LtrText("${health.ms}ms", style = Type.monoSmall, color = txtColor)
            is Health.Down -> Text(health.reason, style = Type.monoSmall.copy(fontFamily = null), color = if (onColor) txtColor else c.down)
            Health.Unknown -> {}
        }
        Spacer(Modifier.width(6.dp))
        StatusDot(health, onColor = onColor)
    }
}

@Composable
fun StatusDot(health: Health, size: androidx.compose.ui.unit.Dp = 8.dp, pulse: Boolean = false, onColor: Boolean = false) {
    val c = LocalHub.current
    val color = when (health) {
        is Health.Up -> if (onColor) Color(0xFF121212) else c.up
        is Health.Down -> if (onColor) Color(0xFF121212).copy(alpha = 0.4f) else c.down
        Health.Unknown -> c.faint
    }
    val t = rememberInfiniteTransition(label = "pulse")
    val ring by t.animateFloat(0f, 1f, infiniteRepeatable(tween(1800, easing = FastOutSlowInEasing), RepeatMode.Restart), label = "ring")
    Box(Modifier.size(size * 2.2f), contentAlignment = Alignment.Center) {
        if (pulse) {
            Box(Modifier.size(size * (1f + ring * 1.2f)).clip(CircleShape).background(color.copy(alpha = (1f - ring) * 0.35f)))
        }
        Box(Modifier.size(size).clip(CircleShape).background(color))
    }
}

@Composable
private fun RoundIcon(icon: Painter, desc: String, onClick: () -> Unit) {
    val c = LocalHub.current
    Box(
        Modifier.size(42.dp).clip(CircleShape).border(1.dp, c.line, CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, desc, tint = c.ink, modifier = Modifier.size(20.dp)) }
}

/** Ports, ms and URLs read left-to-right even inside the RTL layout. */
@Composable
private fun LtrText(text: String, style: androidx.compose.ui.text.TextStyle, color: Color) {
    Text(text, style = style.copy(textDirection = TextDirection.Ltr), color = color, maxLines = 1)
}

// =====================================================================================
// Sheets
// =====================================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ActionsSheet(
    app: HubApp, canPin: Boolean, onDismiss: () -> Unit,
    onOpen: () -> Unit, onPin: () -> Unit, onBrowser: () -> Unit, onEdit: () -> Unit, onMove: (Int) -> Unit,
) {
    val c = LocalHub.current
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = c.surface) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp).navigationBarsPadding()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Mark(app, 52.dp)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(app.name, style = Type.title.copy(fontSize = 20.sp), color = c.ink)
                        LtrText(app.url.removePrefix("https://"), style = Type.monoSmall, color = c.muted)
                    }
                }
                Spacer(Modifier.height(18.dp))
                if (canPin) {
                    SheetRow(R.drawable.ic_pin, "אייקון במסך הבית", "אייקון משלה, עם הצבע והאותיות שלה", accent = true) { onPin(); onDismiss() }
                }
                SheetRow(R.drawable.ic_open, "פתיחה", null) { onOpen(); onDismiss() }
                SheetRow(R.drawable.ic_edit, "עריכה", "שם, כתובת, צבע ואותיות") { onDismiss(); onEdit() }
                SheetRow(R.drawable.ic_globe, "פתיחה בדפדפן", null) { onBrowser(); onDismiss() }
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton("→ הזזה קדימה", Modifier.weight(1f)) { onMove(-1) }
                    SmallButton("הזזה אחורה ←", Modifier.weight(1f)) { onMove(1) }
                }
            }
        }
    }
}

@Composable
private fun SheetRow(icon: Int, title: String, sub: String?, accent: Boolean = false, onClick: () -> Unit) {
    val c = LocalHub.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)).background(if (accent) c.accent else c.bg),
            contentAlignment = Alignment.Center,
        ) { Icon(painterResource(icon), null, tint = if (accent) c.onAccent else c.ink, modifier = Modifier.size(19.dp)) }
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, style = Type.body.copy(fontSize = 15.5.sp, fontWeight = FontWeight.Bold), color = c.ink)
            if (sub != null) Text(sub, style = Type.body.copy(fontSize = 12.5.sp), color = c.muted)
        }
    }
}

/** Location for KASPER TRACKS: state of the pipeline, and what is still missing. */
@Composable
private fun TrackerCard(
    s: Tracker.Status, busy: Boolean, message: String?,
    onSetup: () -> Unit, onStop: () -> Unit, onSettings: () -> Unit,
) {
    val c = LocalHub.current
    val shape = RoundedCornerShape(22.dp)
    val now = System.currentTimeMillis() / 1000.0
    Column(
        Modifier.fillMaxWidth().clip(shape).background(c.surface).border(1.dp, c.line, shape).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(if (s.configured) "KASPER TRACKS · ${s.device ?: ""}" else "KASPER TRACKS",
            style = Type.title.copy(fontSize = 15.sp), color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!s.configured) {
            Text("ה-HUB ישלח את המיקום של הטלפון ל-KASPER TRACKS במקום OwnTracks: בלי לאבד נקודות כשאין רשת, והשרת יתריע אם המיקום מפסיק להגיע.",
                style = Type.body, color = c.muted)
        } else {
            val lines = buildList {
                add(if (s.lastFix > 0) "מיקום אחרון ${HubServer.ago(s.lastFix / 1000.0, now)}" else "עוד אין מיקום")
                if (s.lastSent > 0) add("נשלח ${HubServer.ago(s.lastSent / 1000.0, now)}")
                if (s.queued > 0) add("${s.queued} ממתינות לשליחה")
                if (s.enabled) add(if (s.moving) "בתנועה" else "במקום")
            }
            Text(lines.joinToString(" · "), style = Type.body, color = c.muted)
            val err = when (s.error) {
                null -> null
                "revoked" -> "TRACKS דחה את פרטי החיבור – לחצו \"חיבור מחדש\""
                "offline" -> "אין חיבור לשרת כרגע – הנקודות נשמרות בטלפון"
                else -> "שגיאה: ${s.error}"
            }
            if (err != null && s.enabled) Text(err, style = Type.body, color = c.down)
            if (s.enabled && !s.permission) Text("אין הרשאת מיקום", style = Type.body, color = c.down)
            else if (s.enabled && !s.background) Text("המיקום לא מאושר \"כל הזמן\" – ייתכנו חורים כשה-HUB סגור", style = Type.body, color = c.down)
            if (s.enabled && !s.battery) Text("חיסכון הסוללה פעיל ל-HUB – אנדרואיד עלול לעצור אותו", style = Type.body, color = c.down)
        }
        message?.let { Text(it, style = Type.body, color = c.ink) }
        val needs = !s.enabled || !s.permission || !s.background || !s.battery || s.error == "revoked"
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (busy) {
                Text("רגע…", style = Type.body, color = c.muted, modifier = Modifier.padding(vertical = 12.dp))
            } else if (needs) {
                SmallButton(
                    when {
                        !s.configured -> "חיבור והפעלה"
                        s.error == "revoked" -> "חיבור מחדש"
                        !s.enabled -> "הפעלה"
                        else -> "השלמת ההגדרה"
                    },
                    Modifier.weight(1f),
                ) { onSetup() }
            }
            if (s.enabled && !busy) SmallButton("כיבוי", Modifier.width(90.dp), onClick = onStop)
            if (s.configured && !busy && (!s.permission || !s.background)) SmallButton("הגדרות", Modifier.width(90.dp), onClick = onSettings)
        }
    }
}

/** Apps the hub server offers: installed vs. available version, one-tap update. */
@Composable
private fun UpdatesCard(
    updates: List<AppUpdate>, progress: Map<String, String>, canInstall: Boolean,
    onAllow: () -> Unit, onInstall: (List<AppUpdate>) -> Unit,
) {
    val c = LocalHub.current
    val shape = RoundedCornerShape(22.dp)
    val pending = updates.filter { it.available && it.installed }
    Column(
        Modifier.fillMaxWidth().clip(shape).background(c.surface).border(1.dp, c.line, shape).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        updates.forEach { u ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(u.name, style = Type.title.copy(fontSize = 15.sp), color = c.ink, maxLines = 1)
                    val line = progress[u.pkg] ?: when {
                        !u.installed -> "לא מותקן · ${ltr(u.versionName)}"
                        u.available -> "${ltr(u.installedName.orEmpty())} ← ${ltr(u.versionName)}"
                        else -> "מעודכן · ${ltr(u.installedName.orEmpty())}"
                    }
                    Text(line, style = Type.body, color = if (progress[u.pkg]?.startsWith("נכשל") == true) c.down else c.muted,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (u.available && canInstall && progress[u.pkg] == null) {
                    Spacer(Modifier.width(10.dp))
                    SmallButton(if (u.installed) "עדכן" else "התקן", Modifier.width(76.dp)) { onInstall(listOf(u)) }
                }
            }
        }
        if (!canInstall && updates.any { it.available }) {
            Text("כדי להתקין עדכונים, אפשרו ל-ASSAGA HUB להתקין אפליקציות (פעם אחת).",
                style = Type.body, color = c.muted)
            SmallButton("פתיחת ההגדרה", Modifier.fillMaxWidth(), onClick = onAllow)
        } else if (pending.size > 1) {
            SmallButton("עדכן הכל (${pending.size})", Modifier.fillMaxWidth()) { onInstall(pending) }
        }
    }
}

@Composable
private fun SmallButton(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = LocalHub.current
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier.clip(shape).border(1.dp, c.line, shape).clickable(onClick = onClick).padding(vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, style = Type.body.copy(fontWeight = FontWeight.Bold), color = c.ink) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditSheet(initial: HubApp?, onDismiss: () -> Unit, onSave: (HubApp) -> Unit, onDelete: (HubApp) -> Unit) {
    val c = LocalHub.current
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var subtitle by remember { mutableStateOf(initial?.subtitle ?: "") }
    var url by remember { mutableStateOf(initial?.url ?: "${AppStore.HOST}:") }
    var mark by remember { mutableStateOf(initial?.mark ?: "") }
    var icon by remember { mutableStateOf(initial?.icon ?: "") }
    var color by remember { mutableStateOf(initial?.color ?: AppPalette.first()) }
    val valid = name.isNotBlank() && (url.startsWith("https://") || url.startsWith("http://")) && url.length > 10

    val preview = HubApp(initial?.id ?: "new", name.ifBlank { "שם" }, subtitle, url, mark.ifBlank { name.take(2).ifBlank { "?" } }, color, icon = icon)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = c.surface) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp)
                    .navigationBarsPadding().imePadding(),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Mark(preview, 56.dp)
                    Spacer(Modifier.width(14.dp))
                    Text(if (initial == null) "אפליקציה חדשה" else "עריכה", style = Type.title.copy(fontSize = 22.sp), color = c.ink)
                }
                Spacer(Modifier.height(16.dp))
                Field("שם", name) { name = it }
                Field("תיאור קצר", subtitle) { subtitle = it }
                Field("כתובת", url, ltr = true, keyboard = KeyboardType.Uri) { url = it.trim() }
                Spacer(Modifier.height(10.dp))
                Text("אייקון", style = Type.label, color = c.muted)
                Spacer(Modifier.height(8.dp))
                IconPicker(selected = icon, tint = Color(color)) { icon = it }
                if (icon.isBlank()) Field("אותיות על האייקון (עד 3)", mark, ltr = true) { mark = it.take(3) }
                Spacer(Modifier.height(10.dp))
                Text("צבע", style = Type.label, color = c.muted)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    AppPalette.forEach { p ->
                        Box(
                            Modifier.weight(1f).aspectRatio(1f).widthIn(max = 40.dp).clip(CircleShape).background(Color(p))
                                .then(if (p == color) Modifier.border(BorderStroke(3.dp, c.ink), CircleShape) else Modifier)
                                .clickable { color = p },
                        )
                    }
                }
                Spacer(Modifier.height(20.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val shape = RoundedCornerShape(14.dp)
                    Box(
                        Modifier.weight(1f).clip(shape).background(if (valid) c.accent else c.line)
                            .clickable(enabled = valid) {
                                onSave(
                                    HubApp(
                                        id = initial?.id ?: "app_${System.currentTimeMillis()}",
                                        name = name.trim(), subtitle = subtitle.trim(),
                                        url = url.trim().let { if (it.endsWith("/")) it else "$it/" },
                                        mark = mark.trim().ifBlank { name.trim().take(2) }, color = color,
                                        hidden = initial?.hidden ?: false, icon = icon,
                                    ),
                                )
                            }
                            .padding(vertical = 15.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text("שמירה", style = Type.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold), color = if (valid) c.onAccent else c.muted) }
                    if (initial != null) {
                        Box(
                            Modifier.clip(shape).border(1.dp, c.down.copy(alpha = 0.5f), shape).clickable { onDelete(initial) }
                                .padding(horizontal = 20.dp, vertical = 15.dp),
                            contentAlignment = Alignment.Center,
                        ) { Text("מחיקה", style = Type.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold), color = c.down) }
                    }
                }
            }
        }
    }
}

/** Pictograms to choose from, plus "Aa" for letters. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun IconPicker(selected: String, tint: Color, onPick: (String) -> Unit) {
    val c = LocalHub.current
    androidx.compose.foundation.layout.FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        val shape = RoundedCornerShape(12.dp)
        (listOf("" to 0) + AppIcons.all).forEach { (key, res) ->
            val on = key == selected
            Box(
                Modifier.size(46.dp).clip(shape).background(if (on) tint else c.bg)
                    .border(if (on) 2.dp else 1.dp, if (on) c.ink else c.line, shape)
                    .clickable { onPick(key) },
                contentAlignment = Alignment.Center,
            ) {
                val ink = if (on) Color(0xFF121212) else c.ink
                if (key.isBlank()) Text("Aa", style = Type.body.copy(fontWeight = FontWeight.Black, fontSize = 15.sp), color = ink)
                else androidx.compose.material3.Icon(painterResource(res), contentDescription = key, tint = ink, modifier = Modifier.size(24.dp))
            }
        }
    }
}

@Composable
private fun Field(label: String, value: String, ltr: Boolean = false, keyboard: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit) {
    val c = LocalHub.current
    OutlinedTextField(
        value = value, onValueChange = onChange, singleLine = true,
        label = { Text(label) },
        textStyle = Type.body.copy(fontSize = 15.sp, color = c.ink, textDirection = if (ltr) TextDirection.Ltr else TextDirection.Content,
            fontFamily = if (ltr) Type.mono else null),
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        shape = RoundedCornerShape(14.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = c.accent, unfocusedBorderColor = c.line, focusedLabelColor = c.accent,
            unfocusedLabelColor = c.muted, cursorColor = c.accent,
        ),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    )
}

// =====================================================================================
// Inbox: what the apps sent through the hub server
// =====================================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InboxSheet(
    events: List<HubEvent>, loaded: Boolean, apps: List<HubApp>, pushOn: Boolean, seenId: Long,
    onPush: (Boolean) -> Unit, onOpen: (HubEvent) -> Unit, onDismiss: () -> Unit,
) {
    val c = LocalHub.current
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = c.surface) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 16.dp).navigationBarsPadding()) {
                Text("התראות", style = Type.title.copy(fontSize = 22.sp), color = c.ink)
                Spacer(Modifier.height(12.dp))
                val shape = RoundedCornerShape(14.dp)
                Row(
                    Modifier.fillMaxWidth().clip(shape).border(1.dp, c.line, shape).clickable { onPush(!pushOn) }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("התראות ברקע מהשרת", style = Type.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold), color = c.ink)
                        Text(
                            if (pushOn) "מגיעות גם כשה-HUB סגור. השתקה לכל אפליקציה: בהגדרות ההתראות של אנדרואיד."
                            else "כבוי – התראות יופיעו רק כאן.",
                            style = Type.body.copy(fontSize = 12.sp), color = c.muted,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    androidx.compose.material3.Switch(
                        checked = pushOn, onCheckedChange = onPush,
                        colors = androidx.compose.material3.SwitchDefaults.colors(
                            checkedTrackColor = c.accent, checkedThumbColor = c.onAccent,
                            uncheckedTrackColor = c.bg, uncheckedBorderColor = c.line, uncheckedThumbColor = c.muted,
                        ),
                    )
                }
                Spacer(Modifier.height(12.dp))
                when {
                    !loaded -> Text("טוען…", style = Type.body, color = c.muted, modifier = Modifier.padding(vertical = 24.dp))
                    events.isEmpty() -> Text("אין עדיין התראות. כשאפליקציה בשרת תשלח משהו – זה יופיע כאן.", style = Type.body, color = c.muted, modifier = Modifier.padding(vertical = 24.dp))
                    else -> androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().heightIn(max = 560.dp)) {
                        items(events.size, key = { events[it].id }) { i -> InboxRow(events[i], apps, events[i].id > seenId) { onOpen(events[i]) } }
                    }
                }
            }
        }
    }
}

@Composable
private fun InboxRow(ev: HubEvent, apps: List<HubApp>, unread: Boolean, onClick: () -> Unit) {
    val c = LocalHub.current
    val app = apps.firstOrNull { it.id == ev.app } ?: HubApp(ev.app, ev.appName, "", "", ev.appName.take(2), 0xFFA3B1C6)
    val levelColor = when (ev.level) { "alert" -> c.down; "warn" -> c.accent; else -> null }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(horizontal = 4.dp, vertical = 9.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Mark(app, 34.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (levelColor != null) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(levelColor))
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    ev.title.ifBlank { app.name }, style = Type.body.copy(fontSize = 14.5.sp, fontWeight = if (unread) FontWeight.Bold else FontWeight.Medium),
                    color = levelColor ?: c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                )
            }
            if (ev.body.isNotBlank()) Text(ev.body, style = Type.body.copy(fontSize = 12.5.sp), color = c.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("${app.name} · ${HubServer.ago(ev.ts)}", style = Type.body.copy(fontSize = 11.sp), color = c.faint)
        }
        if (unread) {
            Spacer(Modifier.width(8.dp))
            Box(Modifier.padding(top = 6.dp).size(8.dp).clip(CircleShape).background(c.accent))
        }
    }
}
