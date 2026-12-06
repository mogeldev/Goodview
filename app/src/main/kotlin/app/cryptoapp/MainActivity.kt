package app.cryptoapp

import android.content.Context
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.compose.setContent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.jdtech.mpv.MPVLib
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

private val IMAGES = setOf("jpg", "jpeg", "png", "webp", "bmp", "heic", "heif", "avif", "gif")
private val VIDEOS = setOf("mp4", "m4v", "mkv", "webm", "3gp", "mov", "avi", "wmv", "flv", "ts", "m2ts", "mpg", "mpeg", "ogv")
private val MEDIA = IMAGES + VIDEOS
private const val LOCK_AFTER_MS = 5 * 60_000L

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // keep decrypted content out of screenshots and the recent-apps thumbnail
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        cacheDir.listFiles()?.forEach { it.delete() } // leftover decrypted files from a crash
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { App(cacheDir) } } }
    }
}

@Composable
fun App(cache: File) {
    var vault by remember { mutableStateOf<Vault?>(null) }
    var stack by remember { mutableStateOf(listOf("" to "/")) } // (dirId, display name)
    var open by remember { mutableStateOf<Pair<List<VEntry>, Int>?>(null) }
    val v = vault
    // Off the main thread: SMB logoff is network I/O. Plaintext is deleted here too, because in the background
    // Compose pauses recomposition, so the viewer (which deletes its own file) only goes away once the app is reopened.
    fun lock() {
        vault?.let { thread { cache.listFiles()?.forEach(File::delete); it.close() } }
        vault = null; open = null
    }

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

    BackHandler(v != null) {
        when {
            open != null -> open = null
            stack.size > 1 -> stack = stack.dropLast(1)
            else -> lock()
        }
    }
    // Login and Browser stay clear of the system bars and keyboard; the viewer is drawn edge to edge
    if (v == null) Box(Modifier.safeDrawingPadding()) { Login { vault = it; stack = listOf("" to "/") } }
    else Box(Modifier.fillMaxSize()) {
        // Browser stays composed under the viewer, so closing a file keeps the listing and scroll position
        Box(Modifier.safeDrawingPadding()) {
            Browser(v, stack.last().first, stack.joinToString("/") { it.second }.replace("//", "/"),
                onDir = { stack = stack + (it.ref to it.name) }, onFile = { list, i -> open = list to i })
        }
        open?.let { (list, i) -> Viewer(v, list, i, cache) }
    }
}

@Composable
fun Login(onUnlocked: (Vault) -> Unit) {
    val prefs = LocalContext.current.getSharedPreferences("conn", Context.MODE_PRIVATE)
    val saved = listOf("type", "server", "share", "user", "vaultPath")
    val f = remember { mutableStateMapOf<String, String>().apply { saved.forEach { put(it, prefs.getString(it, "") ?: "") } } }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val smb = f["type"] == "smb"
    // plain remember, not rememberTextFieldState: that one is saveable and would put passwords into saved instance state
    val pass = remember { TextFieldState() }
    val vaultPass = remember { TextFieldState() }

    @Composable
    fun field(label: String, key: String) = OutlinedTextField(
        value = f[key] ?: "", onValueChange = { f[key] = it }, label = { Text(label) }, singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )

    @Composable
    fun secret(label: String, state: TextFieldState) =
        OutlinedSecureTextField(state, Modifier.fillMaxWidth(), label = { Text(label) })

    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            for ((label, type) in listOf("WebDAV" to "dav", "SMB" to "smb")) {
                val on = smb == (type == "smb")
                // the whole option (circle + label) is the tap target, not just the small circle
                Row(Modifier.selectable(on, role = Role.RadioButton) { f["type"] = type }.padding(end = 16.dp),
                    verticalAlignment = Alignment.CenterVertically) { RadioButton(on, onClick = null); Text(label) }
            }
        }
        field(if (smb) "Host" else "WebDAV URL (https://host/dav/)", "server")
        if (smb) field("Share", "share")
        field("Username", "user")
        secret("Password", pass)
        field("Vault folder (contains vault.cryptomator)", "vaultPath")
        secret("Vault password", vaultPass)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(enabled = !busy, onClick = {
            busy = true; error = null
            prefs.edit().apply { saved.forEach { putString(it, f[it] ?: "") } }.apply() // secrets are never stored
            val p = pass.text.toString()
            val vp = vaultPass.text.toString()
            scope.launch {
                try {
                    onUnlocked(withContext(Dispatchers.IO) {
                        val remote: Remote = if (smb) Smb(f["server"]!!.trim(), f["share"]!!.trim(), f["user"] ?: "", p)
                        else WebDav(f["server"]!!.trim(), f["user"] ?: "", p)
                        val vault = try { Vault(remote, f["vaultPath"]!!.trim('/', ' '), vp) }
                        catch (t: Throwable) { remote.close(); throw t }
                        // user left (Back) while unlocking: nobody will ever close this vault, so do it now
                        if (!isActive) vault.close()
                        vault
                    })
                } catch (t: Throwable) { error = t.message ?: t.toString() }
                busy = false
            }
        }) { Text(if (busy) "Unlocking…" else "Unlock") }
    }
}

@Composable
fun Browser(vault: Vault, dirId: String, title: String, onDir: (VEntry) -> Unit, onFile: (List<VEntry>, Int) -> Unit) {
    var rows by remember(dirId) { mutableStateOf<List<VEntry>?>(null) }
    var error by remember(dirId) { mutableStateOf<String?>(null) }
    LaunchedEffect(dirId) {
        try { rows = withContext(Dispatchers.IO) { vault.list(dirId).sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() })) } }
        catch (t: Throwable) { ensureActive(); error = t.message ?: t.toString() } // screen already left (vault closed): stay quiet
    }
    val media = rows.orEmpty().filter { !it.isDir && ext(it.name) in MEDIA } // swipe set = this folder's media
    Column {
        Text(title, Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium)
        error?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
        if (rows == null && error == null) CircularProgressIndicator(Modifier.padding(16.dp))
        LazyColumn {
            items(rows.orEmpty()) { e ->
                val ok = e.isDir || ext(e.name) in MEDIA
                Text((if (e.isDir) "📁 " else "") + e.name,
                    Modifier.fillMaxWidth().clickable(ok) { if (e.isDir) onDir(e) else onFile(media, media.indexOf(e)) }.padding(16.dp),
                    color = if (ok) Color.Unspecified else Color.Gray)
            }
        }
    }
}

private fun ext(name: String) = name.substringAfterLast('.', "").lowercase()

@Composable
fun Viewer(vault: Vault, media: List<VEntry>, start: Int, cache: File) {
    // fullscreen while viewing: hide status and navigation bars, a swipe from the edge shows them briefly.
    // On start (not once) because Android may show them again after the app returns from the background.
    val window = LocalActivity.current?.window
    LifecycleStartEffect(window) {
        val bars = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        onStopOrDispose { bars?.show(WindowInsetsCompat.Type.systemBars()) }
    }
    val pager = rememberPagerState(start) { media.size }
    HorizontalPager(pager, Modifier.fillMaxSize().background(Color.Black), key = { media[it].ref }) { i ->
        Page(vault, media[i], cache, active = pager.settledPage == i)
    }
}

@OptIn(ExperimentalFoundationApi::class) // transformable(canPan) lets the pager swipe at 1x
@Composable
fun Page(vault: Vault, e: VEntry, cache: File, active: Boolean) {
    val kind = ext(e.name)
    // shortcut: whole file is decrypted to cache before showing (no streaming/seek-on-demand); upgrade for huge videos
    val tmp = remember(e) { File.createTempFile("view", ".$kind", cache) /* prefix needs >= 3 chars */ }
    DisposableEffect(tmp) { onDispose { tmp.delete() } } // never leave plaintext behind
    var drawable by remember(e) { mutableStateOf<Drawable?>(null) }
    var ready by remember(e) { mutableStateOf(false) }
    var error by remember(e) { mutableStateOf<String?>(null) }

    LaunchedEffect(e) {
        try {
            withContext(Dispatchers.IO) {
                // swiped away: stop downloading within one chunk instead of fetching the whole file
                vault.decrypt(e.ref, tmp) { !isActive }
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
        error?.let { Text(it, color = Color.White) }
        if (!ready && error == null) CircularProgressIndicator()
        if (ready && active && kind in VIDEOS) MpvVideo(tmp)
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
                    .pointerInput(Unit) { detectTapGestures(onDoubleTap = { scale = if (scale > 1f) 1f else 3f; off = Offset.Zero }) }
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

/** libmpv: hardware decoding where possible, FFmpeg software decoding otherwise. Tap = pause/resume. */
@Composable
fun MpvVideo(file: File) {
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
    // a SliderState's range is fixed, so it is rebuilt once the real duration is known
    val seek = remember(dur) { SliderState(0f, 0, 0f..dur) }
    val loaded = remember { AtomicBoolean() }
    // video output off before the surface goes, else mpv tries to rebuild it on a missing surface
    fun detach() { mpv.setPropertyString("vo", "null"); mpv.setOptionString("force-window", "no"); mpv.detachSurface() }
    DisposableEffect(mpv) { onDispose { dead.set(true); detach(); mpv.destroy() } }
    // Home / screen off: losing the surface does not stop mpv, so the audio would keep playing
    LifecycleStartEffect(mpv) { onStopOrDispose { if (!dead.get()) mpv.setPropertyBoolean("pause", true) } }
    LaunchedEffect(mpv, seek) {
        while (true) {
            if (!seek.isDragging) mpv.getPropertyDouble("time-pos")?.let { seek.value = it.toFloat().coerceIn(0f, dur) }
            mpv.getPropertyDouble("duration")?.let { dur = it.toFloat().coerceAtLeast(1f) }
            delay(500)
        }
    }
    Box(Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize().clickable { mpv.command(arrayOf("cycle", "pause")) }, // mpv owns the state (it also pauses itself at the end)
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
        // move the thumb while dragging, seek once on release
        Slider(seek, onValueChange = { seek.value = it },
            // lifted off the bottom edge, where a swipe opens the hidden navigation bar
            modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp, vertical = 32.dp),
            onValueChangeFinished = { mpv.command(arrayOf("seek", seek.value.toString(), "absolute")) })
    }
}
