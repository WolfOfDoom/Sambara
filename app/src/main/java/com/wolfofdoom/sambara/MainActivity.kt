package com.wolfofdoom.sambara

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Bundle
import android.util.LruCache
import android.view.Surface
import android.view.TextureView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Bg = Color(0xFF0F0F12)
private val SurfaceCol = Color(0xFF1A1A20)
private val SurfaceAlt = Color(0xFF22222B)
private val SelectedSurface = Color(0xFF342C4D)
private val Accent = Color(0xFFB8A7E8)
private val OnAccent = Color(0xFF17131F)
private val TextMain = Color.White
private val TextDim = Color.White.copy(alpha = 0.65f)
private val Danger = Color(0xFFC0392B)

// Caché de miniaturas en memoria, compartida entre álbumes y cuadrícula.
private val memCache = object : LruCache<String, Bitmap>(64 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
}
// Portadas perezosas: carpeta -> primera imagen (null = ya se buscó, no hay).
private val coverCache = mutableMapOf<String, String?>()
// Listado de cada carpeta con su hora: al volver a una carpeta ya vista
// se muestra al instante y solo se refresca en segundo plano si caducó.
private val gridCache = mutableMapOf<String, Pair<Long, List<Photo>>>()
private const val GRID_CACHE_MS = 120_000L

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Accent,
                    onPrimary = OnAccent,
                    background = Bg,
                    surface = SurfaceCol,
                    onBackground = TextMain,
                    onSurface = TextMain
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = Bg) {
                    SambaraApp()
                }
            }
        }
    }
}

// ---------- configuración y utilidades (reutilizadas de la 1.0) ----------

private fun loadConfig(ctx: Context): SmbConfig? {
    val p = ctx.getSharedPreferences("sambara", Context.MODE_PRIVATE)
    val host = p.getString("host", "") ?: ""
    if (host.isBlank()) return null
    return SmbConfig(
        host = host,
        share = p.getString("share", "") ?: "",
        user = p.getString("user", "") ?: "",
        password = p.getString("password", "") ?: "",
        folder = normalizeFolder(p.getString("folder", "") ?: "")
    )
}

private fun saveConfig(ctx: Context, cfg: SmbConfig) {
    ctx.getSharedPreferences("sambara", Context.MODE_PRIVATE).edit()
        .putString("host", cfg.host).putString("share", cfg.share)
        .putString("user", cfg.user).putString("password", cfg.password)
        .putString("folder", cfg.folder).apply()
}

private fun normalizeFolder(raw: String): String =
    raw.trim().trim('/', '\\').replace('/', '\\')

private fun join(base: String, name: String): String =
    if (base.isBlank()) name else "$base\\$name"

private fun isImage(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in
        setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")

private fun isVideo(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in
        setOf("mp4", "mov", "mkv", "webm", "3gp")

private fun isMedia(name: String): Boolean = isImage(name) || isVideo(name)

private fun friendly(e: Exception): String =
    if (e is SmbOperationException) e.message ?: SmbRepo.describe(e)
    else SmbRepo.describe(e)

private fun cacheFile(ctx: Context, kind: String, path: String): File {
    val cfg = loadConfig(ctx)
    val raw = "${cfg?.host}/${cfg?.share}/$path"
    val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        .joinToString("") { "%02x".format(it) }
    val dir = File(ctx.filesDir, kind).apply { mkdirs() }
    return File(dir, "$hash.jpg")
}

private fun videoCacheFile(ctx: Context, path: String): File {
    val cfg = loadConfig(ctx)
    val raw = "${cfg?.host}/${cfg?.share}/$path"
    val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        .joinToString("") { "%02x".format(it) }
    val ext = path.substringAfterLast('.', "mp4").lowercase()
    val dir = File(ctx.filesDir, "videos").apply { mkdirs() }
    return File(dir, "$hash.$ext")
}

private fun deleteLocalCaches(ctx: Context, path: String) {
    try { cacheFile(ctx, "thumbs", path).delete() } catch (_: Exception) {}
    try { cacheFile(ctx, "full", path).delete() } catch (_: Exception) {}
    try { videoCacheFile(ctx, path).delete() } catch (_: Exception) {}
    memCache.remove("t:$path")
}

/** Video en caché local; se descarga una vez en streaming y se reutiliza. */
private fun ensureVideoFile(ctx: Context, path: String): File {
    val file = videoCacheFile(ctx, path)
    if (file.exists() && file.length() > 0) return file
    val cfg = loadConfig(ctx) ?: throw IllegalStateException("No hay configuración guardada")
    SmbRepo.downloadTo(cfg, path, file)
    return file
}

private fun decodeSampled(bytes: ByteArray, maxDim: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
    try {
        val exif = ExifInterface(ByteArrayInputStream(bytes))
        val rotation = when (
            exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        ) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (rotation != 0f) {
            val m = Matrix().apply { postRotate(rotation) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
    } catch (_: Exception) {}
    return bmp
}

/** Miniatura de video: frame del archivo en caché, guardado como las de fotos. */
private fun videoThumb(ctx: Context, path: String): Bitmap? {
    val file = ensureVideoFile(ctx, path)
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(file.absolutePath)
        val frame = retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: retriever.frameAtTime
        if (frame == null) null else {
            val scale = 360f / maxOf(frame.width, frame.height)
            if (scale < 1f) Bitmap.createScaledBitmap(
                frame, (frame.width * scale).toInt().coerceAtLeast(1),
                (frame.height * scale).toInt().coerceAtLeast(1), true
            ) else frame
        }
    } finally {
        try { retriever.release() } catch (_: Exception) {}
    }
}

/** Miniatura con caché en memoria y disco. Llamar fuera del hilo principal. */
private fun thumbBitmap(ctx: Context, path: String): Bitmap? {
    memCache.get("t:$path")?.let { return it }
    return try {
        val file = cacheFile(ctx, "thumbs", path)
        val bmp = if (file.exists()) {
            BitmapFactory.decodeFile(file.absolutePath)
        } else {
            val cfg = loadConfig(ctx) ?: return null
            val decoded = if (isVideo(path)) videoThumb(ctx, path)
                else decodeSampled(SmbRepo.readBytes(cfg, path), 360)
            if (decoded != null) {
                FileOutputStream(file).use { decoded.compress(Bitmap.CompressFormat.JPEG, 82, it) }
            }
            decoded
        }
        if (bmp != null) memCache.put("t:$path", bmp)
        bmp
    } catch (_: Exception) {
        null
    }
}

/** Foto grande (máx. 2048 px) con caché en disco. Fuera del hilo principal. */
private fun fullBitmap(ctx: Context, path: String): Bitmap? {
    val file = cacheFile(ctx, "full", path)
    if (file.exists()) return BitmapFactory.decodeFile(file.absolutePath)
    val cfg = loadConfig(ctx) ?: throw IllegalStateException("No hay configuración guardada")
    val decoded = decodeSampled(SmbRepo.readBytes(cfg, path), 2048)
        ?: throw IllegalStateException("No se pudo decodificar la imagen")
    FileOutputStream(file).use { decoded.compress(Bitmap.CompressFormat.JPEG, 90, it) }
    return decoded
}

private fun mimeOf(name: String): String =
    when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"; "webp" -> "image/webp"; "gif" -> "image/gif"
        "bmp" -> "image/bmp"; "heic" -> "image/heic"; "heif" -> "image/heif"
        "mp4" -> "video/mp4"; "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"; "webm" -> "video/webm"; "3gp" -> "video/3gpp"
        else -> "image/jpeg"
    }

private fun formatTime(ms: Int): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(total / 60, total % 60)
}

// ---------- piezas compartidas ----------

private data class Msg(val title: String, val message: String, val onOk: (() -> Unit)? = null)

@Composable
private fun PillButton(
    text: String,
    container: Color = SurfaceAlt,
    content: Color = TextMain,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(999.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = container, contentColor = content,
            disabledContainerColor = SurfaceAlt, disabledContentColor = TextDim
        ),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp)
    ) {
        Text(text, fontSize = 16.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun LoadingOverlay() {
    Box(
        modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier.clip(RoundedCornerShape(20.dp)).background(SurfaceCol)
                .padding(22.dp)
        ) {
            CircularProgressIndicator(color = Accent)
        }
    }
}

@Composable
private fun ShimmerBox(modifier: Modifier, radius: Int = 12) {
    val transition = rememberInfiniteTransition(label = "shimmer")
    val progress by transition.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1400), RepeatMode.Restart),
        label = "shimmerProgress"
    )
    Box(
        modifier = modifier.clip(RoundedCornerShape(radius.dp)).background(SurfaceAlt)
    ) {
        Box(
            modifier = Modifier.fillMaxSize().background(
                Brush.horizontalGradient(
                    colors = listOf(
                        Color.Transparent,
                        Color.White.copy(alpha = 0.10f * (1f - kotlin.math.abs(progress - 0.5f) * 2f)),
                        Color.Transparent
                    ),
                    startX = -200f + progress * 900f,
                    endX = 200f + progress * 900f
                )
            )
        )
    }
}

@Composable
private fun EmptyState(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Canvas(modifier = Modifier.size(96.dp)) {
            val w = size.width
            val h = size.height
            val inset = w * 0.08f
            drawRoundRect(
                color = Accent,
                topLeft = Offset(inset, inset),
                size = androidx.compose.ui.geometry.Size(w - inset * 2, h - inset * 2),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.14f),
                style = Stroke(width = 5f, cap = StrokeCap.Round)
            )
            drawCircle(Accent, radius = w * 0.07f, center = Offset(w * 0.68f, h * 0.32f),
                style = Stroke(width = 5f))
            val path = Path().apply {
                moveTo(w * 0.16f, h * 0.78f)
                lineTo(w * 0.40f, h * 0.50f)
                lineTo(w * 0.56f, h * 0.66f)
                lineTo(w * 0.68f, h * 0.55f)
                lineTo(w * 0.84f, h * 0.78f)
            }
            drawPath(path, Accent, style = Stroke(width = 5f, cap = StrokeCap.Round,
                join = androidx.compose.ui.graphics.StrokeJoin.Round))
        }
        Spacer(Modifier.height(18.dp))
        Text(message, color = TextDim, fontSize = 16.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(18.dp))
        PillButton("Reintentar", container = Accent, content = OnAccent, onClick = onRetry)
    }
}

@Composable
private fun RefreshPill() {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Row(
            modifier = Modifier.padding(top = 6.dp)
                .clip(RoundedCornerShape(999.dp)).background(SurfaceCol)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircularProgressIndicator(
                color = Accent, modifier = Modifier.size(16.dp), strokeWidth = 2.dp
            )
            Spacer(Modifier.width(10.dp))
            Text("Actualizando", color = TextDim, fontSize = 14.sp)
        }
    }
}

/** Tres puntos verticales dibujados, sin emoji. */
@Composable
private fun OverflowButton(onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Canvas(modifier = Modifier.size(24.dp)) {
            val cx = size.width / 2f
            listOf(0.22f, 0.5f, 0.78f).forEach { fy ->
                drawCircle(TextMain, radius = size.minDimension * 0.09f,
                    center = Offset(cx, size.height * fy))
            }
        }
    }
}

/** Play (triángulo) o pausa (dos barras) dibujados, sin emoji. */
@Composable
private fun PlayPauseIcon(playing: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (playing) {
            val barW = w * 0.30f
            drawRect(Color.White, topLeft = Offset(0f, 0f),
                size = androidx.compose.ui.geometry.Size(barW, h))
            drawRect(Color.White, topLeft = Offset(w - barW, 0f),
                size = androidx.compose.ui.geometry.Size(barW, h))
        } else {
            val path = Path().apply {
                moveTo(w * 0.12f, 0f)
                lineTo(w * 0.12f, h)
                lineTo(w, h / 2f)
                close()
            }
            drawPath(path, Color.White)
        }
    }
}

@Composable
private fun Header(title: String, actions: @Composable () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().statusBarsPadding()
            .padding(start = 16.dp, end = 8.dp, top = 18.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            title, color = TextMain, fontSize = 30.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f), maxLines = 1
        )
        actions()
    }
}

@Composable
private fun SelectionBar(countText: String, onCancel: () -> Unit, onDelete: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(20.dp)).background(SurfaceCol)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(countText, color = TextMain, fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        PillButton("Cancelar", onClick = onCancel)
        Spacer(Modifier.width(8.dp))
        PillButton("Borrar", container = Danger, content = Color.White, onClick = onDelete)
    }
}

private enum class Screen { CONFIG, ALBUMS, GRID, VIEWER }

@Composable
private fun SambaraApp() {
    val ctx = LocalContext.current
    var screen by remember {
        mutableStateOf(if (loadConfig(ctx) == null) Screen.CONFIG else Screen.ALBUMS)
    }
    var albums by remember { mutableStateOf<List<Album>>(emptyList()) }
    var photos by remember { mutableStateOf<List<Photo>>(emptyList()) }
    var currentAlbum by remember { mutableStateOf<Album?>(null) }
    var viewerIndex by remember { mutableIntStateOf(0) }
    var albumsReload by remember { mutableIntStateOf(1) }
    var gridReload by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<Msg?>(null) }
    var showAbout by remember { mutableStateOf(false) }
    var easterTaps by remember { mutableIntStateOf(0) }
    var easterLastAt by remember { mutableLongStateOf(0L) }
    var showEaster by remember { mutableStateOf(false) }

    fun easterTap() {
        val now = System.currentTimeMillis()
        if (now - easterLastAt > 3000) easterTaps = 0
        easterLastAt = now
        easterTaps++
        if (easterTaps >= 7) {
            easterTaps = 0
            showEaster = true
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Bg)) {
        AnimatedContent(
            targetState = screen,
            transitionSpec = {
                fadeIn(tween(225)) togetherWith fadeOut(tween(225))
            },
            label = "pantallas"
        ) { current ->
            when (current) {
                Screen.CONFIG -> ConfigScreen(
                    onEasterTap = { easterTap() },
                    onConnected = {
                        albums = emptyList()
                        albumsReload++
                        screen = Screen.ALBUMS
                    },
                    onBackToAlbums = {
                        if (loadConfig(ctx) != null) screen = Screen.ALBUMS
                    }
                )
                Screen.ALBUMS -> AlbumsScreen(
                    albums = albums,
                    reloadKey = albumsReload,
                    onAlbumsLoaded = { albums = it },
                    onOpen = { album ->
                        currentAlbum = album
                        photos = emptyList()
                        gridReload++
                        screen = Screen.GRID
                    },
                    onEditCredentials = { screen = Screen.CONFIG },
                    onAbout = { showAbout = true },
                    setBusy = { busy = it },
                    showMsg = { msg = it },
                    onDeleted = {
                        albums = emptyList()
                        albumsReload++
                    }
                )
                Screen.GRID -> {
                    val album = currentAlbum
                    if (album == null) {
                        screen = Screen.ALBUMS
                    } else {
                        GridScreen(
                            album = album,
                            photos = photos,
                            reloadKey = gridReload,
                            onPhotosLoaded = { photos = it },
                            onOpen = { index ->
                                viewerIndex = index
                                screen = Screen.VIEWER
                            },
                            onBack = { screen = Screen.ALBUMS },
                            setBusy = { busy = it },
                            onDeleted = {
                                albums = emptyList()
                                gridReload++
                            }
                        )
                    }
                }
                Screen.VIEWER -> ViewerScreen(
                    photos = photos,
                    index = viewerIndex,
                    onIndexChange = { viewerIndex = it },
                    onBack = { screen = Screen.GRID },
                    onPhotosChanged = { photos = it },
                    onAlbumsStale = { albums = emptyList() },
                    setBusy = { busy = it },
                    showMsg = { msg = it }
                )
            }
        }
        // Degradado translúcido bajo la barra de estado (edge-to-edge),
        // sin bloquear toques.
        Box(
            modifier = Modifier.fillMaxWidth().height(72.dp).align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = 0.45f), Color.Transparent)
                    )
                )
        )
        if (busy) LoadingOverlay()
    }

    msg?.let { m ->
        AlertDialog(
            onDismissRequest = { msg = null; m.onOk?.invoke() },
            containerColor = SurfaceCol,
            title = { Text(m.title, color = TextMain, fontWeight = FontWeight.SemiBold) },
            text = { Text(m.message, color = TextDim) },
            confirmButton = {
                TextButton(onClick = { msg = null; m.onOk?.invoke() }) {
                    Text("Entendido", color = Accent)
                }
            }
        )
    }

    if (showAbout) {
        val version = try {
            @Suppress("DEPRECATION")
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "2.1"
        } catch (_: Exception) { "2.1" }
        AlertDialog(
            onDismissRequest = { showAbout = false },
            containerColor = SurfaceCol,
            title = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "Sambara", color = TextMain, fontSize = 36.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { easterTap() }
                    )
                    Spacer(Modifier.height(6.dp))
                    Text("Versión $version", color = TextDim, fontSize = 15.sp)
                }
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "Hecho con ❤️ por WolfOfDoom", color = TextMain, fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Galería para ver las fotos y videos de tu servidor casero " +
                            "por SMB, sin subir nada a la nube: tus archivos se quedan en tu casa.",
                        color = TextDim, fontSize = 15.sp, textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Hecha con Kotlin y Jetpack Compose · SMB con smbj",
                        color = TextDim, fontSize = 14.sp, textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Gracias por usar Sambara 🫘",
                        color = TextDim, fontSize = 14.sp, textAlign = TextAlign.Center
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showAbout = false }) {
                    Text("Cerrar", color = Accent)
                }
            }
        )
    }

    if (showEaster) {
        AlertDialog(
            onDismissRequest = { showEaster = false },
            containerColor = SurfaceCol,
            title = { Text("🫘", fontSize = 28.sp) },
            text = { Text("Esto es un easter egg", color = TextDim) },
            confirmButton = {
                TextButton(onClick = { showEaster = false }) {
                    Text("¡Eso!", color = Accent)
                }
            }
        )
    }
}

// ---------- configuración ----------

@Composable
private fun ConfigScreen(
    onEasterTap: () -> Unit,
    onConnected: () -> Unit,
    onBackToAlbums: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val saved = remember { loadConfig(ctx) }
    // Sin valores predeterminados: la primera vez todo vacío; si ya se
    // guardaron datos, se muestran los guardados.
    var host by remember { mutableStateOf(saved?.host ?: "") }
    var share by remember { mutableStateOf(saved?.share ?: "") }
    var user by remember { mutableStateOf(saved?.user ?: "") }
    var password by remember { mutableStateOf(saved?.password ?: "") }
    var folder by remember { mutableStateOf(saved?.folder ?: "") }
    var status by remember { mutableStateOf("") }
    var connecting by remember { mutableStateOf(false) }

    BackHandler { onBackToAlbums() }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = TextMain, unfocusedTextColor = TextMain,
        focusedBorderColor = Accent, unfocusedBorderColor = SurfaceAlt,
        focusedLabelColor = Accent, unfocusedLabelColor = TextDim,
        cursorColor = Accent,
        focusedContainerColor = SurfaceCol, unfocusedContainerColor = SurfaceCol
    )

    Box(
        modifier = Modifier.fillMaxSize().background(Bg)
            .statusBarsPadding().navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                "Sambara", color = TextMain, fontSize = 44.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { onEasterTap() }
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Galería de fotos por SMB.\nLos datos se guardan solo en este dispositivo.",
                color = TextDim, fontSize = 15.sp, textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(22.dp))
            OutlinedTextField(
                value = host, onValueChange = { host = it },
                label = { Text("Servidor (IP o nombre)") },
                singleLine = true, colors = fieldColors,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = share, onValueChange = { share = it },
                label = { Text("Carpeta compartida (share)") },
                singleLine = true, colors = fieldColors,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = user, onValueChange = { user = it },
                label = { Text("Usuario") },
                singleLine = true, colors = fieldColors,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = password, onValueChange = { password = it },
                label = { Text("Contraseña") },
                singleLine = true, colors = fieldColors,
                shape = RoundedCornerShape(16.dp),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = folder, onValueChange = { folder = it },
                label = { Text("Carpeta inicial") },
                singleLine = true, colors = fieldColors,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = {
                    val cfg = SmbConfig(
                        host.trim(),
                        share.trim().trim('/', '\\'),
                        user.trim(),
                        password,
                        normalizeFolder(folder)
                    )
                    if (cfg.host.isBlank() || cfg.share.isBlank()) {
                        status = "Falta el servidor o la carpeta compartida."
                        return@Button
                    }
                    saveConfig(ctx, cfg)
                    SmbRepo.reset()
                    status = ""
                    connecting = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { SmbRepo.list(cfg, cfg.folder) }
                            connecting = false
                            onConnected()
                        } catch (e: Exception) {
                            connecting = false
                            status = "No se pudo conectar: ${friendly(e)}"
                        }
                    }
                },
                enabled = !connecting,
                shape = RoundedCornerShape(999.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Accent, contentColor = OnAccent,
                    disabledContainerColor = SurfaceAlt, disabledContentColor = TextDim
                ),
                contentPadding = PaddingValues(horizontal = 28.dp, vertical = 14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Guardar y conectar", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(16.dp))
            if (connecting) CircularProgressIndicator(color = Accent)
            if (status.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(status, color = TextDim, fontSize = 15.sp, textAlign = TextAlign.Center)
            }
        }
    }
}

// ---------- álbumes ----------

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AlbumsScreen(
    albums: List<Album>,
    reloadKey: Int,
    onAlbumsLoaded: (List<Album>) -> Unit,
    onOpen: (Album) -> Unit,
    onEditCredentials: () -> Unit,
    onAbout: () -> Unit,
    setBusy: (Boolean) -> Unit,
    showMsg: (Msg) -> Unit,
    onDeleted: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    var selectionMode by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmChosen by remember { mutableStateOf<List<Album>?>(null) }
    val cfg = loadConfig(ctx)

    fun load() {
        val c = cfg ?: return
        loading = true
        error = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val entries = SmbRepo.list(c, c.folder)
                    val out = mutableListOf<Album>()
                    val rootImages = entries.filter { !it.isDirectory && isMedia(it.name) }
                    if (rootImages.isNotEmpty()) {
                        out.add(Album("(raíz)", c.folder, rootImages.size,
                            join(c.folder, rootImages.first().name)))
                    }
                    // Sin entrar a cada subcarpeta: la portada se busca
                    // después, perezosa y solo en el primer nivel.
                    entries.filter { it.isDirectory }
                        .sortedBy { it.name.lowercase() }
                        .forEach { dir -> out.add(Album(dir.name, join(c.folder, dir.name), -1, null)) }
                    out
                }
                // No se limpia coverCache: las portadas ya encontradas se
                // reutilizan y no se re-lista cada carpeta al reconectar.
                onAlbumsLoaded(result)
            } catch (e: Exception) {
                error = "No se pudo leer el servidor.\n${friendly(e)}"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(reloadKey) {
        if (albums.isEmpty() || reloadKey > 1) load()
    }

    BackHandler(enabled = selectionMode) {
        selectionMode = false
        selected = emptySet()
    }

    Column(modifier = Modifier.fillMaxSize().background(Bg)) {
        Header("Álbumes") {
            Box {
                OverflowButton { menuOpen = true }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    containerColor = SurfaceCol
                ) {
                    DropdownMenuItem(
                        text = { Text("Editar credenciales", color = TextMain) },
                        onClick = { menuOpen = false; onEditCredentials() }
                    )
                    DropdownMenuItem(
                        text = { Text("Acerca de", color = TextMain) },
                        onClick = { menuOpen = false; onAbout() }
                    )
                }
            }
        }
        Text(
            when {
                selectionMode -> "Toca para marcar o desmarcar · atrás para cancelar"
                albums.isNotEmpty() ->
                    "${albums.size} álbumes\nDeja presionada una carpeta para seleccionar y borrar"
                else -> ""
            },
            color = TextDim, fontSize = 15.sp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
        )
        AnimatedVisibility(visible = selectionMode) {
            SelectionBar(
                countText = if (selected.size == 1) "1 carpeta seleccionada"
                    else "${selected.size} carpetas seleccionadas",
                onCancel = { selectionMode = false; selected = emptySet() },
                onDelete = {
                    val chosen = albums.filter { it.path in selected }
                    if (chosen.isEmpty()) {
                        Toast.makeText(ctx, "No hay carpetas seleccionadas", Toast.LENGTH_SHORT).show()
                    } else confirmChosen = chosen
                }
            )
        }
        Box(modifier = Modifier.weight(1f)) {
            when {
                loading && albums.isEmpty() -> Column(
                    modifier = Modifier.fillMaxSize().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    repeat(6) { ShimmerBox(Modifier.fillMaxWidth().height(88.dp), radius = 20) }
                }
                error != null && albums.isEmpty() -> EmptyState(error!!) { load() }
                albums.isEmpty() && !loading -> EmptyState(
                    "No hay carpetas ni fotos. Revisa la configuración desde el menú de tres puntos."
                ) { load() }
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(albums, key = { it.path }) { album ->
                        val isSelected = selectionMode && album.path in selected
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(20.dp))
                                .background(if (isSelected) SelectedSurface else SurfaceCol)
                                .combinedClickable(
                                    onClick = {
                                        if (selectionMode) {
                                            if (cfg != null && album.path == cfg.folder) {
                                                Toast.makeText(ctx, "La carpeta raíz no se puede borrar",
                                                    Toast.LENGTH_SHORT).show()
                                            } else {
                                                selected = if (album.path in selected)
                                                    selected - album.path else selected + album.path
                                                if (selected.isEmpty()) selectionMode = false
                                            }
                                        } else onOpen(album)
                                    },
                                    onLongClick = {
                                        if (cfg != null && album.path == cfg.folder) {
                                            Toast.makeText(ctx, "La carpeta raíz no se puede borrar",
                                                Toast.LENGTH_SHORT).show()
                                        } else {
                                            selectionMode = true
                                            selected = selected + album.path
                                        }
                                    }
                                )
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (selectionMode) {
                                Text(
                                    if (isSelected) "☑" else "☐",
                                    color = if (isSelected) Accent else TextDim,
                                    fontSize = 26.sp,
                                    modifier = Modifier.padding(end = 10.dp)
                                )
                            }
                            AlbumCover(album, dimmed = selectionMode && !isSelected)
                            Column(modifier = Modifier.padding(start = 16.dp)) {
                                Text(album.name, color = TextMain, fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (album.count >= 0) "${album.count} elementos"
                                    else "Toca para abrir",
                                    color = TextDim, fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            }
            if (loading && albums.isNotEmpty()) RefreshPill()
        }
    }

    confirmChosen?.let { chosen ->
        val names = chosen.take(5).joinToString("\n") { "• ${it.name}" } +
            if (chosen.size > 5) "\n• …y ${chosen.size - 5} más" else ""
        AlertDialog(
            onDismissRequest = { confirmChosen = null },
            containerColor = SurfaceCol,
            title = {
                Text(
                    if (chosen.size == 1) "Borrar 1 carpeta" else "Borrar ${chosen.size} carpetas",
                    color = TextMain, fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Text(
                    "Se borrarán del servidor ${chosen.size} carpeta(s) con TODO su contenido " +
                        "(fotos, archivos y subcarpetas):\n\n$names\n\n" +
                        "Esta acción no se puede deshacer.\n\n¿Seguro que quieres borrarlas?",
                    color = TextDim
                )
            },
            dismissButton = {
                TextButton(onClick = { confirmChosen = null }) {
                    Text("Cancelar", color = Accent)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmChosen = null
                    val c = cfg ?: return@TextButton
                    setBusy(true)
                    scope.launch {
                        var ok = 0
                        var deletedFiles = 0
                        val failures = mutableListOf<String>()
                        withContext(Dispatchers.IO) {
                            for (album in chosen) {
                                try {
                                    val result = SmbRepo.deleteFolderRecursive(c, album.path)
                                    deletedFiles += result.deletedFiles.size
                                    result.deletedFiles.forEach { deleteLocalCaches(ctx, it) }
                                    if (result.errors.isEmpty()) ok++ else failures.add(
                                        "${album.name}: se borraron ${result.deletedFiles.size} archivo(s), " +
                                            "pero falló ${result.errors.size} cosa(s). " +
                                            "Primer error: ${result.errors.first()}"
                                    )
                                } catch (e: Exception) {
                                    failures.add("${album.name}: ${friendly(e)}")
                                }
                            }
                        }
                        setBusy(false)
                        selectionMode = false
                        selected = emptySet()
                        if (failures.isEmpty()) {
                            Toast.makeText(
                                ctx,
                                if (ok == 1) "Carpeta borrada ($deletedFiles archivos)"
                                else "$ok carpetas borradas ($deletedFiles archivos)",
                                Toast.LENGTH_LONG
                            ).show()
                            gridCache.clear()
                            onDeleted()
                        } else {
                            showMsg(
                                Msg(
                                    "Borrado con errores",
                                    (if (ok > 0) "Se borraron $ok carpeta(s) completas.\n\n" else "") +
                                        failures.joinToString("\n\n")
                                ) { onDeleted() }
                            )
                        }
                    }
                }) { Text("Borrar", color = Danger) }
            }
        )
    }
}

@Composable
private fun AlbumCover(album: Album, dimmed: Boolean) {
    val ctx = LocalContext.current
    val bitmap by produceState<Bitmap?>(initialValue = null, album.path) {
        // Espera breve: si pasa de largo con el scroll, no se busca nada.
        delay(180)
        value = withContext(Dispatchers.IO) {
            val known = album.coverPath ?: coverCache[album.path]
            val cover = when {
                known != null -> known
                coverCache.containsKey(album.path) -> null
                else -> {
                    val cfg = loadConfig(ctx)
                    val found = if (cfg == null) null else try {
                        SmbRepo.list(cfg, album.path)
                            .filter { !it.isDirectory && isMedia(it.name) }
                            .minByOrNull { it.name.lowercase() }
                            ?.let { join(album.path, it.name) }
                    } catch (_: Exception) { null }
                    coverCache[album.path] = found
                    found
                }
            }
            if (cover != null) {
                album.coverPath = cover
                thumbBitmap(ctx, cover)
            } else null
        }
    }
    val alpha by animateFloatAsState(
        targetValue = if (dimmed) 0.55f else 1f, tween(250), label = "portada"
    )
    Box(
        modifier = Modifier.size(64.dp).alpha(alpha)
            .clip(RoundedCornerShape(12.dp)).background(SurfaceAlt),
        contentAlignment = Alignment.Center
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(), contentDescription = null,
                contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()
            )
        } else {
            Image(
                painter = painterResource(android.R.drawable.ic_menu_gallery),
                contentDescription = null,
                modifier = Modifier.size(36.dp).alpha(0.6f)
            )
        }
    }
}

// ---------- cuadrícula ----------

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GridScreen(
    album: Album,
    photos: List<Photo>,
    reloadKey: Int,
    onPhotosLoaded: (List<Photo>) -> Unit,
    onOpen: (Int) -> Unit,
    onBack: () -> Unit,
    setBusy: (Boolean) -> Unit,
    onDeleted: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var selectionMode by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmChosen by remember { mutableStateOf<List<Photo>?>(null) }

    fun load(force: Boolean = false) {
        val cfg = loadConfig(ctx) ?: return
        val cached = gridCache[album.path]
        if (!force && cached != null) {
            // Ya se vio esta carpeta: se muestra al instante desde caché y,
            // si el listado caducó, se refresca detrás con la píldora sutil
            // en vez de bloquear con skeleton y re-listar todo.
            onPhotosLoaded(cached.second)
            if (System.currentTimeMillis() - cached.first < GRID_CACHE_MS) return
        }
        loading = true
        error = null
        scope.launch {
            try {
                val imgs = withContext(Dispatchers.IO) {
                    SmbRepo.list(cfg, album.path)
                        .filter { !it.isDirectory && isMedia(it.name) }
                        .sortedBy { it.name.lowercase() }
                        .map { Photo(it.name, join(album.path, it.name)) }
                }
                gridCache[album.path] = System.currentTimeMillis() to imgs
                onPhotosLoaded(imgs)
            } catch (e: Exception) {
                if (gridCache[album.path] == null) {
                    error = "No se pudo leer esta carpeta.\n${friendly(e)}"
                }
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(album.path, reloadKey) {
        load()
    }

    BackHandler {
        if (selectionMode) {
            selectionMode = false
            selected = emptySet()
        } else onBack()
    }

    Column(modifier = Modifier.fillMaxSize().background(Bg)) {
        Header(album.name) {
            IconButton(onClick = { load(force = true) }) {
                Text("↻", color = TextMain, fontSize = 26.sp)
            }
        }
        Text(
            when {
                selectionMode -> "Toca para marcar o desmarcar · atrás para cancelar"
                photos.isEmpty() && !loading && error == null -> "Esta carpeta está vacía"
                photos.isNotEmpty() ->
                    "${photos.size} elementos · toca uno para verlo · deja presionado para seleccionar"
                else -> ""
            },
            color = TextDim, fontSize = 15.sp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
        )
        AnimatedVisibility(visible = selectionMode) {
            SelectionBar(
                countText = if (selected.size == 1) "1 elemento seleccionado"
                    else "${selected.size} elementos seleccionados",
                onCancel = { selectionMode = false; selected = emptySet() },
                onDelete = {
                    val chosen = photos.filter { it.path in selected }
                    if (chosen.isEmpty()) {
                        Toast.makeText(ctx, "No hay elementos seleccionados", Toast.LENGTH_SHORT).show()
                    } else confirmChosen = chosen
                }
            )
        }
        Box(modifier = Modifier.weight(1f)) {
            when {
                loading && photos.isEmpty() -> LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    items(18) {
                        ShimmerBox(Modifier.aspectRatio(1f), radius = 8)
                    }
                }
                error != null && photos.isEmpty() -> EmptyState(error!!) { load(force = true) }
                photos.isEmpty() && !loading -> EmptyState("Esta carpeta está vacía") { load(force = true) }
                else -> LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    items(photos, key = { it.path }) { photo ->
                        val isSelected = selectionMode && photo.path in selected
                        Box(
                            modifier = Modifier.aspectRatio(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isSelected) SelectedSurface else SurfaceCol)
                                .combinedClickable(
                                    onClick = {
                                        if (selectionMode) {
                                            selected = if (photo.path in selected)
                                                selected - photo.path else selected + photo.path
                                            if (selected.isEmpty()) selectionMode = false
                                        } else onOpen(photos.indexOf(photo))
                                    },
                                    onLongClick = {
                                        selectionMode = true
                                        selected = selected + photo.path
                                    }
                                )
                                .padding(if (isSelected) 6.dp else 0.dp)
                        ) {
                            ThumbImage(
                                path = photo.path,
                                dimmed = selectionMode && !isSelected,
                                modifier = Modifier.fillMaxSize()
                                    .clip(RoundedCornerShape(8.dp))
                            )
                            if (isVideo(photo.name)) {
                                Box(
                                    modifier = Modifier.align(Alignment.Center).size(56.dp)
                                        .clip(CircleShape)
                                        .background(Color.Black.copy(alpha = 0.47f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    PlayPauseIcon(
                                        playing = false,
                                        modifier = Modifier.size(24.dp)
                                            .padding(start = 3.dp)
                                    )
                                }
                            }
                            if (selectionMode) {
                                Text(
                                    if (isSelected) "☑" else "☐",
                                    color = if (isSelected) Accent else Color.White,
                                    fontSize = 24.sp, fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.align(Alignment.TopStart)
                                        .padding(start = 6.dp, top = 2.dp)
                                )
                            }
                        }
                    }
                }
            }
            if (loading && photos.isNotEmpty()) RefreshPill()
        }
    }

    confirmChosen?.let { chosen ->
        AlertDialog(
            onDismissRequest = { confirmChosen = null },
            containerColor = SurfaceCol,
            title = {
                Text(
                    if (chosen.size == 1) "Borrar 1 elemento"
                    else "Borrar ${chosen.size} elementos",
                    color = TextMain, fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Text(
                    "Se borrarán ${chosen.size} elemento(s) del servidor. " +
                        "Esta acción no se puede deshacer.\n\n¿Seguro que quieres borrarlas?",
                    color = TextDim
                )
            },
            dismissButton = {
                TextButton(onClick = { confirmChosen = null }) {
                    Text("Cancelar", color = Accent)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmChosen = null
                    val cfg = loadConfig(ctx) ?: return@TextButton
                    setBusy(true)
                    scope.launch {
                        var ok = 0
                        val failures = mutableListOf<String>()
                        withContext(Dispatchers.IO) {
                            for (photo in chosen) {
                                try {
                                    SmbRepo.delete(cfg, photo.path)
                                    deleteLocalCaches(ctx, photo.path)
                                    ok++
                                } catch (e: Exception) {
                                    failures.add("${photo.name}: ${friendly(e)}")
                                }
                            }
                        }
                        setBusy(false)
                        selectionMode = false
                        selected = emptySet()
                        when {
                            failures.isEmpty() -> Toast.makeText(
                                ctx,
                                if (ok == 1) "Elemento borrado" else "$ok elementos borrados",
                                Toast.LENGTH_LONG
                            ).show()
                            ok > 0 -> Toast.makeText(
                                ctx, "$ok borrada(s). Falló: ${failures.joinToString("; ")}",
                                Toast.LENGTH_LONG
                            ).show()
                            else -> Toast.makeText(
                                ctx, "No se pudo borrar: ${failures.joinToString("; ")}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        gridCache.remove(album.path)
                        onDeleted()
                    }
                }) { Text("Borrar", color = Danger) }
            }
        )
    }
}

@Composable
private fun ThumbImage(path: String, dimmed: Boolean, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val bitmap by produceState<Bitmap?>(initialValue = memCache.get("t:$path"), path) {
        if (value == null) value = withContext(Dispatchers.IO) { thumbBitmap(ctx, path) }
    }
    val alpha by animateFloatAsState(
        targetValue = when {
            bitmap == null -> 0f
            dimmed -> 0.55f
            else -> 1f
        },
        animationSpec = tween(250), label = "miniatura"
    )
    Box(modifier = modifier.background(SurfaceCol)) {
        bitmap?.let { bmp ->
            Image(
                bitmap = bmp.asImageBitmap(), contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().alpha(alpha)
            )
        }
    }
}

// ---------- visor ----------

/** Ajusta el video dentro del TextureView sin deformarlo (fit-center). */
private fun applyVideoTransform(texture: TextureView, videoW: Int, videoH: Int) {
    val viewW = texture.width
    val viewH = texture.height
    if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return
    val viewAspect = viewW.toFloat() / viewH
    val videoAspect = videoW.toFloat() / videoH
    val matrix = Matrix()
    if (videoAspect > viewAspect) {
        matrix.setScale(1f, viewAspect / videoAspect, viewW / 2f, viewH / 2f)
    } else {
        matrix.setScale(videoAspect / viewAspect, 1f, viewW / 2f, viewH / 2f)
    }
    texture.setTransform(matrix)
}

@Composable
private fun ViewerScreen(
    photos: List<Photo>,
    index: Int,
    onIndexChange: (Int) -> Unit,
    onBack: () -> Unit,
    onPhotosChanged: (List<Photo>) -> Unit,
    onAlbumsStale: () -> Unit,
    setBusy: (Boolean) -> Unit,
    showMsg: (Msg) -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val photo = photos.getOrNull(index)
    if (photo == null) {
        LaunchedEffect(Unit) { onBack() }
        Box(modifier = Modifier.fillMaxSize().background(Color.Black))
        return
    }
    val video = isVideo(photo.name)

    var chromeVisible by remember(photo.path) { mutableStateOf(true) }
    var loading by remember(photo.path) { mutableStateOf(true) }
    var confirmDelete by remember { mutableStateOf(false) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var isPlaying by remember(photo.path) { mutableStateOf(false) }
    var position by remember(photo.path) { mutableIntStateOf(0) }
    var duration by remember(photo.path) { mutableIntStateOf(0) }
    var scrubbing by remember { mutableStateOf(false) }
    var zoomView by remember { mutableStateOf<ZoomImageView?>(null) }
    var textureView by remember(photo.path) { mutableStateOf<TextureView?>(null) }
    var videoFile by remember(photo.path) { mutableStateOf<File?>(null) }
    var videoPrepared by remember(photo.path) { mutableStateOf(false) }
    var videoErrorShown by remember(photo.path) { mutableStateOf(false) }

    fun pausePlayer() {
        try {
            val p = player
            if (p != null && p.isPlaying) p.pause()
        } catch (_: Exception) {}
        isPlaying = false
        // Pausado: el cuadro no se auto-oculta.
        chromeVisible = true
    }

    fun releasePlayer() {
        try { player?.pause() } catch (_: Exception) {}
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        isPlaying = false
    }

    // Atrás siempre pausa y vuelve a la carpeta, se vean o no los controles.
    BackHandler {
        pausePlayer()
        releasePlayer()
        onBack()
    }

    // Al salir del visor o cambiar de elemento, liberar el reproductor.
    DisposableEffect(photo.path) {
        onDispose {
            try { player?.pause() } catch (_: Exception) {}
            try { player?.stop() } catch (_: Exception) {}
            try { player?.release() } catch (_: Exception) {}
            player = null
            isPlaying = false
        }
    }

    // Pausar si la app pasa a segundo plano.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) pausePlayer()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // En video reproduciéndose, cuadro y controles se ocultan a los 2 s.
    // Pausado o arrastrando la barra, quedan visibles.
    LaunchedEffect(chromeVisible, isPlaying, scrubbing, photo.path) {
        if (video && chromeVisible && isPlaying && !scrubbing) {
            delay(2000)
            chromeVisible = false
        }
    }

    // Reloj de posición del video.
    LaunchedEffect(player) {
        while (player != null) {
            try {
                val p = player ?: break
                duration = p.duration.coerceAtLeast(0)
                if (!scrubbing) position = p.currentPosition.coerceAtLeast(0)
                isPlaying = p.isPlaying
            } catch (_: Exception) {}
            delay(500)
        }
    }

    // Foto grande con caché.
    LaunchedEffect(photo.path) {
        if (!video) {
            loading = true
            try {
                val bmp = withContext(Dispatchers.IO) { fullBitmap(ctx, photo.path) }
                if (bmp != null) zoomView?.showBitmap(bmp)
                else Toast.makeText(
                    ctx, "No se pudo abrir la foto: archivo dañado o formato no soportado",
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: Exception) {
                Toast.makeText(ctx, "No se pudo abrir la foto: ${friendly(e)}",
                    Toast.LENGTH_LONG).show()
            } finally {
                loading = false
            }
        }
    }

    // Descarga del video a caché local (una vez, en streaming).
    LaunchedEffect(photo.path) {
        if (video) {
            loading = true
            try {
                videoFile = withContext(Dispatchers.IO) { ensureVideoFile(ctx, photo.path) }
            } catch (e: Exception) {
                loading = false
                Toast.makeText(ctx, "No se pudo descargar el video: ${friendly(e)}",
                    Toast.LENGTH_LONG).show()
            }
        }
    }

    // Arranque del reproductor cuando hay archivo y superficie.
    LaunchedEffect(videoFile, textureView) {
        val file = videoFile ?: return@LaunchedEffect
        val texture = textureView ?: return@LaunchedEffect
        if (player != null) return@LaunchedEffect
        fun startWith(surfaceTexture: SurfaceTexture) {
            if (player != null) return
            val mp = MediaPlayer()
            player = mp
            try {
                mp.setSurface(Surface(surfaceTexture))
                mp.setDataSource(file.absolutePath)
                mp.setOnPreparedListener { p ->
                    videoPrepared = true
                    videoErrorShown = false
                    loading = false
                    applyVideoTransform(texture, p.videoWidth, p.videoHeight)
                    duration = p.duration.coerceAtLeast(0)
                    p.start()
                    isPlaying = true
                    chromeVisible = true
                }
                // Avisos de buffering/rendimiento no son errores.
                mp.setOnInfoListener { _, _, _ -> true }
                mp.setOnVideoSizeChangedListener { _, w, h ->
                    applyVideoTransform(texture, w, h)
                }
                mp.setOnCompletionListener {
                    isPlaying = false
                    position = duration
                    chromeVisible = true
                }
                mp.setOnErrorListener { p, what, extra ->
                    // MediaPlayer a veces reporta errores recuperables
                    // (p. ej. -1004) aunque el video se está reproduciendo:
                    // si ya preparó o está sonando, se ignora y no salta
                    // ningún diálogo. Solo se avisa, una vez, si tras una
                    // breve espera de verdad no hay reproducción.
                    val playingNow = try { p.isPlaying } catch (_: Exception) { false }
                    val progressed = try { p.currentPosition > 0 } catch (_: Exception) { false }
                    if (videoPrepared || playingNow || progressed) {
                        loading = false
                        true
                    } else {
                        scope.launch {
                            delay(1200)
                            val alive = try {
                                videoPrepared || p.isPlaying || p.currentPosition > 0
                            } catch (_: Exception) { false }
                            if (!alive && !videoErrorShown && player === p) {
                                videoErrorShown = true
                                loading = false
                                isPlaying = false
                                chromeVisible = true
                                showMsg(
                                    Msg(
                                        "No se pudo reproducir el video",
                                        "El formato o códec de «${photo.name}» no lo puede decodificar " +
                                            "esta tablet (error $what/$extra). Puedes usar Compartir para " +
                                            "abrirlo en otro reproductor, o atrás para volver a la carpeta."
                                    )
                                )
                            } else if (alive) {
                                loading = false
                            }
                        }
                        true
                    }
                }
                mp.prepareAsync()
            } catch (e: Exception) {
                loading = false
                Toast.makeText(
                    ctx, "No se pudo reproducir este video: ${e.message ?: "error desconocido"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        if (texture.isAvailable) {
            texture.surfaceTexture?.let { startWith(it) }
        } else {
            texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    startWith(st)
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    player?.let { applyVideoTransform(texture, it.videoWidth, it.videoHeight) }
                }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    pausePlayer()
                    return true
                }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        if (video) {
            // TextureView se compone dentro de la jerarquía: no queda detrás
            // de los overlays como le pasaba a la superficie de VideoView.
            AndroidView(
                factory = { c ->
                    TextureView(c).apply {
                        isOpaque = true
                        setOnClickListener { chromeVisible = !chromeVisible }
                        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                            player?.let { applyVideoTransform(this, it.videoWidth, it.videoHeight) }
                        }
                        textureView = this
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            AndroidView(
                factory = { c -> ZoomImageView(c).also { zoomView = it } },
                update = { view ->
                    zoomView = view
                    view.onTap = { chromeVisible = !chromeVisible }
                    view.onSwipeLeft = {
                        if (index < photos.size - 1) onIndexChange(index + 1)
                    }
                    view.onSwipeRight = {
                        if (index > 0) onIndexChange(index - 1)
                    }
                    view.onSwipeDown = { onBack() }
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        if (loading) {
            Box(
                modifier = Modifier.align(Alignment.Center)
                    .clip(RoundedCornerShape(20.dp))
                    .background(SurfaceCol.copy(alpha = 0.85f))
                    .padding(22.dp)
            ) {
                CircularProgressIndicator(color = Accent)
            }
        }

        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(tween(220)),
            exit = fadeOut(tween(220)),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Column(
                modifier = Modifier
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 20.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xDA0A0A0E))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (video) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = {
                            val p = player ?: return@IconButton
                            try {
                                if (p.isPlaying) {
                                    p.pause()
                                    isPlaying = false
                                    chromeVisible = true
                                } else {
                                    p.start()
                                    isPlaying = true
                                }
                            } catch (_: Exception) {}
                        }) {
                            PlayPauseIcon(
                                playing = isPlaying,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                        Slider(
                            value = position.toFloat(),
                            onValueChange = { v ->
                                scrubbing = true
                                position = v.toInt()
                                try { player?.seekTo(v.toInt()) } catch (_: Exception) {}
                            },
                            onValueChangeFinished = { scrubbing = false },
                            valueRange = 0f..duration.coerceAtLeast(1).toFloat(),
                            colors = SliderDefaults.colors(
                                thumbColor = Accent, activeTrackColor = Accent,
                                inactiveTrackColor = SurfaceAlt
                            ),
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            "${formatTime(position)} / ${formatTime(duration)}",
                            color = TextMain, fontSize = 14.sp,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }
                Text(
                    photo.name, color = TextMain, fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { if (index > 0) onIndexChange(index - 1) },
                        enabled = index > 0
                    ) {
                        Text("‹", color = if (index > 0) TextMain else TextDim, fontSize = 30.sp)
                    }
                    Text(
                        "${index + 1} / ${photos.size}",
                        color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                    IconButton(
                        onClick = {
                            if (index < photos.size - 1) onIndexChange(index + 1)
                        },
                        enabled = index < photos.size - 1
                    ) {
                        Text(
                            "›",
                            color = if (index < photos.size - 1) TextMain else TextDim,
                            fontSize = 30.sp
                        )
                    }
                }
                Row(
                    modifier = Modifier.padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    PillButton("Compartir") {
                        pausePlayer()
                        val cfg = loadConfig(ctx) ?: return@PillButton
                        setBusy(true)
                        scope.launch {
                            try {
                                val uri = withContext(Dispatchers.IO) {
                                    val dir = File(ctx.cacheDir, "shared").apply { mkdirs() }
                                    val out = File(dir, photo.name)
                                    SmbRepo.downloadTo(cfg, photo.path, out)
                                    FileProvider.getUriForFile(
                                        ctx, "${ctx.packageName}.fileprovider", out
                                    )
                                }
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = mimeOf(photo.name)
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                setBusy(false)
                                ctx.startActivity(Intent.createChooser(intent, "Compartir"))
                            } catch (e: Exception) {
                                setBusy(false)
                                Toast.makeText(
                                    ctx, "No se pudo compartir: ${friendly(e)}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                    PillButton("Borrar") {
                        pausePlayer()
                        confirmDelete = true
                    }
                }
                Text(
                    if (video) "toca para mostrar/ocultar controles · atrás para volver"
                    else "toca para mostrar/ocultar · desliza, pellizca para zoom o baja para cerrar",
                    color = TextDim, fontSize = 14.sp, textAlign = TextAlign.Center
                )
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = SurfaceCol,
            title = {
                Text(
                    if (video) "Borrar video" else "Borrar foto",
                    color = TextMain, fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Text(
                    "Se borrará \"${photo.name}\" del servidor. " +
                        "Esta acción no se puede deshacer.\n\n¿Seguro que quieres borrarla?",
                    color = TextDim
                )
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text("Cancelar", color = Accent)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    releasePlayer()
                    val cfg = loadConfig(ctx) ?: return@TextButton
                    setBusy(true)
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                SmbRepo.delete(cfg, photo.path)
                                deleteLocalCaches(ctx, photo.path)
                            }
                            setBusy(false)
                            val remaining = photos.filter { it.path != photo.path }
                            onAlbumsStale()
                            Toast.makeText(
                                ctx, if (video) "Video borrado" else "Foto borrada",
                                Toast.LENGTH_SHORT
                            ).show()
                            gridCache.clear()
                            onPhotosChanged(remaining)
                            if (remaining.isEmpty()) onBack()
                            else onIndexChange(minOf(index, remaining.size - 1))
                        } catch (e: Exception) {
                            setBusy(false)
                            Toast.makeText(
                                ctx, "No se pudo borrar: ${friendly(e)}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }) { Text("Borrar", color = Danger) }
            }
        )
    }
}
