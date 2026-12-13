package app.cryptoapp

import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.jdtech.mpv.MPVLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

private val IMAGES = setOf("jpg", "jpeg", "png", "webp", "bmp", "heic", "heif", "avif", "gif")
private val VIDEOS = setOf("mp4", "m4v", "mkv", "webm", "3gp", "mov", "avi", "wmv", "flv", "ts", "m2ts", "mpg", "mpeg", "ogv")
private val MEDIA = IMAGES + VIDEOS
private const val LOCK_AFTER_MS = 5 * 60_000L

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // dark UI everywhere, so light status and navigation bar icons
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        // keep decrypted content out of screenshots and the recent-apps thumbnail
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        cacheDir.listFiles()?.forEach { it.delete() } // leftover decrypted files from a crash
        setContent { MidnightTheme { Surface(Modifier.fillMaxSize(), color = Mid.Bg) { App(cacheDir) } } }
    }
}

/** An open vault plus what the gallery header says about it. Per folder (by dirId): its loaded [listings] and [scroll] position. */
class Session(val vault: Vault, val name: String, val proto: String) {
    val listings = mutableStateMapOf<String, List<VEntry>>() // gone with the session on lock; the list redraws when it changes
    val scroll = HashMap<String, LazyListState>() // back from the viewer or a subfolder lands where you left off
}

@Composable
fun App(cache: File) {
    var session by remember { mutableStateOf<Session?>(null) }
    var stack by remember { mutableStateOf(listOf("" to "")) } // (dirId, folder name), root first
    var open by remember { mutableStateOf<Pair<List<VEntry>, Int>?>(null) }
    val s = session
    // Off the main thread: SMB logoff is network I/O. Plaintext is deleted here too, because in the background
    // Compose pauses recomposition, so the viewer (which deletes its own file) only goes away once the app is reopened.
    fun lock() {
        session?.let { thread { cache.listFiles()?.forEach(File::delete); it.vault.close() } }
        session = null; open = null
    }

    // Android rebuilt or closed the screen (e.g. keyboard attached): the session is lost, so close it properly
    DisposableEffect(Unit) { onDispose { lock() } }

    // Auto-lock: only after LOCK_AFTER_MS in the background, never while the app is on screen (e.g. watching a video).
    val scope = rememberCoroutineScope()
    var stoppedAt by remember { mutableLongStateOf(0L) }
    var lockJob by remember { mutableStateOf<Job?>(null) }
    LifecycleStartEffect(Unit) {
        lockJob?.cancel()
        // the timer may not have fired if Android froze the app in the background, so check the clock too
        if (stoppedAt != 0L && SystemClock.elapsedRealtime() - stoppedAt >= LOCK_AFTER_MS) lock()
        stoppedAt = 0L
        onStopOrDispose {
            stoppedAt = SystemClock.elapsedRealtime()
            lockJob = scope.launch { delay(LOCK_AFTER_MS); lock() }
        }
    }

    BackHandler(s != null) {
        when {
            open != null -> open = null
            stack.size > 1 -> stack = stack.dropLast(1)
            else -> lock()
        }
    }
    // Vaults and Browser stay clear of the system bars and keyboard; the viewer is drawn edge to edge
    if (s == null) Box(Modifier.safeDrawingPadding()) { Vaults { session = it; stack = listOf("" to it.name) } }
    else Box(Modifier.fillMaxSize()) {
        // Browser stays composed under the viewer, so closing a file keeps the listing and scroll position
        Box(Modifier.safeDrawingPadding()) {
            Browser(s, stack.last().first, stack.last().second, canGoUp = stack.size > 1,
                onUp = { stack = stack.dropLast(1) }, onLock = { lock() },
                onDir = { stack = stack + (it.ref to it.name) }, onFile = { list, i -> open = list to i })
        }
        open?.let { (list, i) -> Viewer(s.vault, list, i, cache, onClose = { open = null }) }
    }
}

@Composable
fun Browser(
    session: Session, dirId: String, title: String, canGoUp: Boolean,
    onUp: () -> Unit, onLock: () -> Unit, onDir: (VEntry) -> Unit, onFile: (List<VEntry>, Int) -> Unit,
) {
    val vault = session.vault
    val listings = session.listings
    val proto = session.proto
    val listState = remember(dirId) { session.scroll.getOrPut(dirId) { LazyListState() } }
    val rows = listings[dirId] // a folder seen in this session shows at once
    var error by remember(dirId) { mutableStateOf<String?>(null) }
    var reloads by remember(dirId) { mutableIntStateOf(0) } // pull down to refresh: the cache never notices server changes
    var refreshing by remember(dirId) { mutableStateOf(false) }
    var filter by remember { mutableStateOf("All") }
    var sort by remember { mutableStateOf(Sort.Name) }
    var sortMenu by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) } // what adding or deleting is doing, or why it failed
    var busy by remember { mutableStateOf(false) }
    var toDelete by remember { mutableStateOf<VEntry?>(null) }
    // Browser stays on screen across folders, so this scope finishes work started in a folder the user has since left
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.contentResolver
    fun change(dir: String, edit: (List<VEntry>) -> List<VEntry>) { listings[dir]?.let { listings[dir] = edit(it) } }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val target = dirId
        busy = true
        scope.launch {
            try {
                for ((i, uri) in uris.withIndex()) {
                    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment ?: "file"
                    note = if (uris.size > 1) "Adding ${i + 1} of ${uris.size}: $name" else "Adding $name"
                    val added = withContext(Dispatchers.IO) { // not interruptible: a lock waits for this file instead of cutting it off
                        (resolver.openInputStream(uri) ?: throw IOException("Can't read $name")).use { vault.add(target, name, it) }
                    }
                    change(target) { it + added }
                }
                note = null
            } catch (t: Throwable) { ensureActive(); note = t.message ?: t.toString() }
            busy = false
        }
    }
    LaunchedEffect(dirId, reloads) {
        if (reloads == 0 && rows != null) return@LaunchedEffect
        try {
            // left before it finished: interrupt, so list() cancels its queued lookups instead of holding up the next folder
            val r = runInterruptible(Dispatchers.IO) { vault.list(dirId) }
            listings[dirId] = r; error = null
        } catch (t: Throwable) { ensureActive(); error = t.message ?: t.toString() } // screen already left (vault closed): stay quiet
        refreshing = false
    }
    val shown = remember(rows, sort, filter) {
        sorted(rows.orEmpty(), sort).filter {
            it.isDir || when (filter) { "Photos" -> ext(it.name) in IMAGES; "Videos" -> ext(it.name) in VIDEOS; else -> true }
        }
    }
    val media = remember(shown) { shown.filter { !it.isDir && ext(it.name) in MEDIA } } // swipe set = what the list shows
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = if (canGoUp) 4.dp else 24.dp, end = 16.dp, top = 16.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (canGoUp) IconButton(onClick = onUp) { Icon(Glyph.Back, contentDescription = "Back", tint = Mid.Text) }
            Column(Modifier.weight(1f)) {
                Text(title, fontFamily = Grotesk, fontWeight = FontWeight.Bold, fontSize = 26.sp, color = Mid.Text,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(rows?.let { "${it.size} items · $proto" } ?: proto, fontSize = 13.sp, color = Mid.Muted)
            }
            IconButton(onClick = { pickFiles.launch(arrayOf("*/*")) }, enabled = !busy,
                modifier = Modifier.size(44.dp).background(Mid.Surface, RoundedCornerShape(14.dp))) {
                Icon(Glyph.Plus, contentDescription = "Add files", tint = if (busy) Mid.Muted else Mid.Text, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = onLock, modifier = Modifier.size(44.dp).background(Mid.Surface, RoundedCornerShape(14.dp))) {
                Icon(Glyph.Lock, contentDescription = "Lock vault", tint = Mid.Text, modifier = Modifier.size(20.dp))
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            for (option in listOf("All", "Photos", "Videos")) Pill(option, filter == option) { filter = option }
            Spacer(Modifier.weight(1f))
            Box {
                TextButton(onClick = { sortMenu = true }, Modifier.semantics { contentDescription = "Sort by ${sort.label}" }) {
                    Icon(Glyph.Sort, contentDescription = null, tint = Mid.Soft, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(sort.label, color = Mid.Soft, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
                DropdownMenu(sortMenu, onDismissRequest = { sortMenu = false }, containerColor = Mid.Surface) {
                    for (option in Sort.entries) DropdownMenuItem(
                        text = { Text(option.menu, color = Mid.Text, fontWeight = if (option == sort) FontWeight.SemiBold else FontWeight.Normal) },
                        trailingIcon = { if (option == sort) Text("✓", color = Mid.AccentSoft) },
                        onClick = { sort = option; sortMenu = false },
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        note?.let { Text(it, color = if (busy) Mid.Muted else Mid.Error, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)) }
        error?.let { Text(it, color = Mid.Error, modifier = Modifier.padding(24.dp)) }
        if (rows == null && error == null) CircularProgressIndicator(Modifier.padding(24.dp), color = Mid.Accent)
        if (rows != null && shown.isEmpty()) Text("Nothing here", color = Mid.Muted, modifier = Modifier.padding(24.dp))
        PullToRefreshBox(refreshing, onRefresh = { refreshing = true; reloads++ }, Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), listState, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
                items(shown, key = { it.ref }) { e ->
                    FileRow(e, onLongClick = { if (!e.isDir && !busy) toDelete = e }) { if (e.isDir) onDir(e) else onFile(media, media.indexOf(e)) }
                }
            }
        }
    }
    toDelete?.let { e ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            confirmButton = {
                TextButton(onClick = {
                    toDelete = null
                    val target = dirId
                    busy = true; note = "Deleting ${e.name}"
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { vault.delete(e) }
                            change(target) { l -> l.filter { it.ref != e.ref } }
                            note = null
                        } catch (t: Throwable) { ensureActive(); note = t.message ?: t.toString() }
                        busy = false
                    }
                }) { Text("Delete", color = Mid.Error) }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel", color = Mid.Text) } },
            title = { Text("Delete ${e.name}?") },
            text = { Text("The file is removed from the vault. This can't be undone.") },
            containerColor = Mid.Surface,
        )
    }
}

/** One list row: icon, name, and format + size (no previews, by design). Long press on a file offers to delete it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileRow(e: VEntry, onLongClick: () -> Unit, onClick: () -> Unit) {
    val kind = ext(e.name)
    val ok = e.isDir || kind in MEDIA
    val ctx = LocalContext.current
    val meta = when {
        e.isDir -> "Folder"
        !ok -> "Not supported"
        e.size >= 0 -> kind.uppercase() + " · " + Formatter.formatShortFileSize(ctx, e.size)
        else -> kind.uppercase()
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .combinedClickable(onLongClickLabel = if (e.isDir) null else "Delete", onLongClick = if (e.isDir) null else onLongClick,
                onClick = { if (ok) onClick() })
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        IconTile(
            when { e.isDir -> Glyph.Folder; kind in VIDEOS -> Glyph.Play; kind in IMAGES -> Glyph.Image; else -> Glyph.File },
            if (ok) Mid.AccentSoft else Mid.Muted,
        )
        Column(Modifier.weight(1f)) {
            Text(e.name, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = if (ok) Mid.Text else Mid.Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(meta, fontSize = 13.sp, color = Mid.Muted)
        }
    }
}

private fun ext(name: String) = name.substringAfterLast('.', "").lowercase()

internal enum class Sort(val label: String, val menu: String) {
    Name("Name", "Name (A–Z)"), Size("Size", "Size (largest first)"), Type("Type", "File type")
}

/** Folders first, by name; files by [by], ties by name. Unknown sizes (-1) end up last. */
internal fun sorted(list: List<VEntry>, by: Sort): List<VEntry> = list.sortedWith(
    compareBy<VEntry> { !it.isDir }
        .then(if (by == Sort.Size) compareByDescending { it.size } else if (by == Sort.Type) compareBy { ext(it.name) } else compareBy { 0 })
        .thenBy { it.name.lowercase() },
)

private fun clock(seconds: Float) = seconds.toInt().coerceAtLeast(0).let { "%d:%02d".format(it / 60, it % 60) }

@Composable
fun Viewer(vault: Vault, media: List<VEntry>, start: Int, cache: File, onClose: () -> Unit) {
    // fullscreen while viewing: hide status and navigation bars, a swipe from the edge shows them briefly.
    // On start (not once) because Android may show them again after the app returns from the background.
    val window = LocalActivity.current?.window
    LifecycleStartEffect(window) {
        val bars = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        onStopOrDispose { bars?.show(WindowInsetsCompat.Type.systemBars()) }
    }
    // no sleep while viewing photos or videos; the file list and unlock screens keep the phone's normal timeout
    val view = LocalView.current
    DisposableEffect(view) { view.keepScreenOn = true; onDispose { view.keepScreenOn = false } }
    val pager = rememberPagerState(start) { media.size }
    var chrome by remember { mutableStateOf(true) } // top bar and video controls; a tap toggles them
    var loop by remember { mutableStateOf(false) } // kept while swiping, like a player's repeat mode
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), key = { media[it].ref }) { i ->
            Page(vault, media[i], cache, active = pager.settledPage == i, chrome = chrome, onTap = { chrome = !chrome },
                loop = loop, onLoop = { loop = !loop })
        }
        if (chrome) Row(
            Modifier.fillMaxWidth().background(Mid.Overlay)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onClose) { Icon(Glyph.Close, contentDescription = "Close", tint = Color.White) }
            Column(Modifier.weight(1f)) {
                Text(media[pager.currentPage].name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${pager.currentPage + 1} of ${media.size}", fontSize = 12.sp, color = Mid.OverlayText)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class) // transformable(canPan) lets the pager swipe at 1x
@Composable
fun Page(vault: Vault, e: VEntry, cache: File, active: Boolean, chrome: Boolean, onTap: () -> Unit, loop: Boolean, onLoop: () -> Unit) {
    val kind = ext(e.name)
    // shortcut: whole file is decrypted to cache before showing (no streaming/seek-on-demand); upgrade for huge videos
    val tmp = remember(e) { File.createTempFile("view", ".$kind", cache) /* prefix needs >= 3 chars */ }
    DisposableEffect(tmp) { onDispose { tmp.delete() } } // never leave plaintext behind
    var drawable by remember(e) { mutableStateOf<Drawable?>(null) }
    var ready by remember(e) { mutableStateOf(false) }
    var error by remember(e) { mutableStateOf<String?>(null) }
    var percent by remember(e) { mutableIntStateOf(if (e.size > 0) 0 else -1) } // -1: size unknown, so no percentage

    LaunchedEffect(e) {
        try {
            withContext(Dispatchers.IO) {
                // swiped away: stop downloading within one chunk instead of fetching the whole file
                vault.decrypt(e.ref, tmp, progress = { n ->
                    // only whole-percent steps reach Compose, not one update per 64 KB chunk
                    if (e.size > 0) (n * 100 / e.size).toInt().coerceAtMost(100).let { if (it != percent) percent = it }
                }) { !isActive }
                if (kind in IMAGES) drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(tmp)) { dec, info, _ ->
                    val m = maxOf(info.size.width, info.size.height)
                    if (m > 4096) dec.setTargetSize(info.size.width * 4096 / m, info.size.height * 4096 / m)
                }
            }
            ready = true
        } catch (t: Throwable) {
            ensureActive()
            error = t.message ?: t.toString()
        } finally {
            // blocking decrypt can finish after the page closed and onDispose ran: delete the plaintext it just wrote
            if (!isActive) tmp.delete()
        }
    }

    Box(Modifier.fillMaxSize(), Alignment.Center) {
        error?.let { Text(it, color = Color.White, modifier = Modifier.padding(24.dp)) }
        if (!ready && error == null) {
            if (percent < 0) CircularProgressIndicator(color = Mid.Accent)
            else Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                CircularProgressIndicator(progress = { percent / 100f }, color = Mid.Accent, trackColor = Mid.Line)
                Text("$percent% · ${Formatter.formatShortFileSize(LocalContext.current, e.size)}", fontSize = 13.sp, color = Mid.OverlayText)
            }
        }
        if (ready && active && kind in VIDEOS) MpvVideo(tmp, chrome, onTap, loop, onLoop)
        drawable?.let { d -> if (ready) {
            var scale by remember { mutableFloatStateOf(1f) }
            var off by remember { mutableStateOf(Offset.Zero) }
            var box by remember { mutableStateOf(IntSize.Zero) }
            val tf = rememberTransformableState { _, zoom, pan, _ ->
                scale = (scale * zoom).coerceIn(1f, 8f)
                off = clampPan(off + pan, box.width, box.height, d.intrinsicWidth, d.intrinsicHeight, scale)
            }
            AndroidView(
                modifier = Modifier.fillMaxSize()
                    .onSizeChanged { box = it }
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { onTap() }, onDoubleTap = { scale = if (scale > 1f) 1f else 3f; off = Offset.Zero })
                    }
                    .transformable(tf, canPan = { scale > 1f }) // at 1x the pager gets the horizontal swipe
                    .graphicsLayer(scaleX = scale, scaleY = scale, translationX = off.x, translationY = off.y),
                factory = { ImageView(it) },
                update = { it.setImageDrawable(d); (d as? AnimatedImageDrawable)?.start() },
            )
        } }
    }
}

/** Keeps a zoomed image's edges on screen: a fit-center image may pan only as far as it overflows the view. */
internal fun clampPan(o: Offset, viewW: Int, viewH: Int, imgW: Int, imgH: Int, scale: Float): Offset {
    if (viewW == 0 || viewH == 0) return Offset.Zero
    val iw = imgW.coerceAtLeast(1).toFloat()
    val ih = imgH.coerceAtLeast(1).toFloat()
    val fit = minOf(viewW / iw, viewH / ih)
    val mx = ((iw * fit * scale - viewW) / 2).coerceAtLeast(0f)
    val my = ((ih * fit * scale - viewH) / 2).coerceAtLeast(0f)
    return Offset(o.x.coerceIn(-mx, mx), o.y.coerceIn(-my, my))
}

/** libmpv: hardware decoding where possible, FFmpeg software decoding otherwise. Tap toggles the controls. */
@Composable
fun MpvVideo(file: File, chrome: Boolean, onTap: () -> Unit, loop: Boolean, onLoop: () -> Unit) {
    val ctx = LocalContext.current
    val dead = remember { AtomicBoolean() }
    val mpv = remember {
        (MPVLib.create(ctx) ?: error("libmpv failed to start")).also { m ->
            mapOf("vo" to "gpu", "gpu-context" to "android", "opengl-es" to "yes", "hwdec" to "mediacodec-copy",
                "ao" to "audiotrack,opensles", "keep-open" to "yes").forEach { (k, v) -> m.setOptionString(k, v) }
            m.init()
        }
    }
    var dur by remember { mutableFloatStateOf(1f) }
    var paused by remember { mutableStateOf(false) }
    // a SliderState's range is fixed, so it is rebuilt once the real duration is known
    val seek = remember(dur) { SliderState(0f, 0, 0f..dur) }
    val loaded = remember { AtomicBoolean() }
    // video output off before the surface goes, else mpv tries to rebuild it on a missing surface
    fun detach() { mpv.setPropertyString("vo", "null"); mpv.setOptionString("force-window", "no"); mpv.detachSurface() }
    DisposableEffect(mpv) { onDispose { dead.set(true); detach(); mpv.destroy() } }
    // Home / screen off: losing the surface does not stop mpv, so the audio would keep playing
    LifecycleStartEffect(mpv) { onStopOrDispose { if (!dead.get()) mpv.setPropertyBoolean("pause", true) } }
    LaunchedEffect(mpv, loop) { mpv.setPropertyString("loop-file", if (loop) "inf" else "no") }
    LaunchedEffect(mpv, seek) {
        while (true) {
            if (!seek.isDragging) mpv.getPropertyDouble("time-pos")?.let { seek.value = it.toFloat().coerceIn(0f, dur) }
            mpv.getPropertyDouble("duration")?.let { dur = it.toFloat().coerceAtLeast(1f) }
            mpv.getPropertyBoolean("pause")?.let { paused = it } // mpv owns the state (it also pauses itself at the end)
            delay(500)
        }
    }
    Box(Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize().clickable(onClick = onTap),
            factory = { c ->
                SurfaceView(c).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) {
                            if (dead.get()) return
                            mpv.attachSurface(h.surface)
                            mpv.setOptionString("force-window", "yes")
                            // first surface: load the file; surface back after Home: just turn video output on again
                            if (loaded.compareAndSet(false, true)) mpv.command(arrayOf("loadfile", file.absolutePath))
                            else mpv.setPropertyString("vo", "gpu")
                        }
                        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {
                            if (!dead.get()) mpv.setPropertyString("android-surface-size", "${w}x$hh")
                        }
                        override fun surfaceDestroyed(h: SurfaceHolder) { if (!dead.get()) detach() }
                    })
                }
            },
        )
        if (chrome) Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Mid.Overlay)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // move the thumb while dragging, seek once on release
            Slider(seek, onValueChange = { seek.value = it },
                onValueChangeFinished = { mpv.command(arrayOf("seek", seek.value.toString(), "absolute")) },
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Mid.Accent, inactiveTrackColor = Mid.Line))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(clock(seek.value), fontSize = 13.sp, color = Mid.OverlayText)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    // loop sits left of Play, an equal gap on the right keeps Play centred
                    IconToggleButton(loop, onCheckedChange = { onLoop() }, Modifier.size(48.dp)) {
                        Icon(Glyph.Repeat, contentDescription = "Loop video", tint = if (loop) Mid.AccentSoft else Mid.OverlayText,
                            modifier = Modifier.size(22.dp))
                    }
                    FilledIconButton(
                        onClick = {
                            // at the end mpv holds the last frame (keep-open); Play then starts over
                            if (paused && mpv.getPropertyBoolean("eof-reached") == true) mpv.command(arrayOf("seek", "0", "absolute"))
                            mpv.command(arrayOf("cycle", "pause")); paused = !paused
                        },
                        shape = CircleShape, modifier = Modifier.size(56.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color.White, contentColor = Color.Black),
                    ) { Icon(if (paused) Glyph.Play else Glyph.Pause, contentDescription = if (paused) "Play" else "Pause", modifier = Modifier.size(22.dp)) }
                    Spacer(Modifier.size(48.dp))
                }
                Text(clock(dur), fontSize = 13.sp, color = Mid.OverlayText)
            }
            Text("Swipe sideways for the next file", fontSize = 12.sp, color = Mid.Muted, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        }
    }
}
