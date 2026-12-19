package com.wolfofdoom.sambara

import android.animation.ObjectAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.LruCache
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig as SmbjConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.EnumSet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class SmbConfig(
    val host: String,
    val share: String,
    val user: String,
    val password: String,
    val folder: String
)

data class Album(val name: String, val path: String, val count: Int, var coverPath: String?)
data class Photo(val name: String, val path: String)
data class Entry(val name: String, val isDirectory: Boolean, val attributes: Long = 0L, val size: Long = 0L)

class SmbOperationException(message: String, cause: Throwable) : Exception(message, cause)

data class DeleteResult(
    val deletedFiles: List<String>,
    val deletedFolders: Int,
    val errors: List<String>
)

object SmbRepo {
    private var client: SMBClient? = null
    private var connection: Connection? = null
    private var session: Session? = null
    private var share: DiskShare? = null
    private var key: String = ""
    // Última operación SMB exitosa. Si pasa un rato sin uso, Samba/el
    // servidor puede cerrar la sesión en silencio (el famoso
    // "DiskShare has already been closed"); al volver, se reconecta
    // antes de operar en vez de fallar. Sin pings periódicos: cero
    // gasto de batería mientras la app está quieta.
    private var lastSuccessAtMs: Long = 0L
    private const val IDLE_RECONNECT_MS = 90_000L

    private const val ATTR_READONLY = 0x01L
    private const val ATTR_HIDDEN = 0x02L
    private const val ATTR_SYSTEM = 0x04L
    private const val ATTR_DIRECTORY = 0x10L
    private const val ATTR_NORMAL = 0x80L

    @Synchronized
    fun reset() {
        try { share?.close() } catch (_: Exception) {}
        try { session?.close() } catch (_: Exception) {}
        try { connection?.close() } catch (_: Exception) {}
        try { client?.close() } catch (_: Exception) {}
        share = null; session = null; connection = null; client = null; key = ""
        lastSuccessAtMs = 0L
    }

    @Synchronized
    private fun ensure(cfg: SmbConfig): DiskShare {
        val k = listOf(cfg.host, cfg.share, cfg.user, cfg.password).joinToString("|")
        val current = share
        if (current != null && k == key) {
            val alive = try {
                current.isConnected && (connection?.isConnected ?: false)
            } catch (_: Exception) { false }
            val idleTooLong = lastSuccessAtMs != 0L &&
                System.currentTimeMillis() - lastSuccessAtMs > IDLE_RECONNECT_MS
            if (alive && !idleTooLong) return current
            // Share/sesión cerrada o demasiado tiempo sin uso: reconectar
            // de forma transparente antes de ejecutar la operación.
        }
        reset()
        val config = SmbjConfig.builder()
            .withTimeout(30, TimeUnit.SECONDS)
            .withSoTimeout(20, TimeUnit.SECONDS)
            .build()
        val c = SMBClient(config)
        val conn = c.connect(cfg.host)
        val auth = if (cfg.user.isBlank()) AuthenticationContext.guest()
            else AuthenticationContext(cfg.user, cfg.password.toCharArray(), "")
        val sess = conn.authenticate(auth)
        val sh = sess.connectShare(cfg.share) as DiskShare
        client = c; connection = conn; session = sess; share = sh; key = k
        lastSuccessAtMs = System.currentTimeMillis()
        return sh
    }

    /** Descripción útil en español, con el status SMB cuando existe. */
    fun describe(e: Throwable): String {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur is SMBApiException) {
                val status = try { cur.status?.name } catch (_: Exception) { null }
                    ?: "código ${cur.statusCode}"
                val hint = when (status) {
                    "STATUS_ACCESS_DENIED", "STATUS_CANNOT_DELETE" ->
                        "permiso denegado; revisa que el usuario pueda escribir/borrar en esa carpeta"
                    "STATUS_OBJECT_NAME_NOT_FOUND", "STATUS_NO_SUCH_FILE",
                    "STATUS_OBJECT_PATH_NOT_FOUND" -> "la ruta ya no existe en el servidor"
                    "STATUS_DIRECTORY_NOT_EMPTY" -> "la carpeta no quedó vacía"
                    "STATUS_SHARING_VIOLATION", "STATUS_FILE_LOCK_CONFLICT",
                    "STATUS_FILES_OPEN" -> "el archivo está abierto o en uso"
                    "STATUS_LOGON_FAILURE" -> "usuario o contraseña incorrectos"
                    "STATUS_BAD_NETWORK_NAME", "STATUS_BAD_NETWORK_PATH" ->
                        "no se encontró la carpeta compartida (share)"
                    else -> cur.message?.take(140) ?: "error SMB"
                }
                return "$status: $hint"
            }
            cur = cur.cause
        }
        val raw = e.message ?: ""
        if (raw.contains("already been closed", ignoreCase = true) ||
            raw.contains("DiskShare", ignoreCase = true)
        ) {
            return "se cerró la conexión con el servidor; " +
                "revisa que WannaCry esté encendida y vuelve a intentarlo"
        }
        return raw.take(220).ifBlank { e.javaClass.simpleName }
    }

    private fun shouldReconnect(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur is SMBApiException) {
                val status = try { cur.status?.name } catch (_: Exception) { null }
                if (status in setOf(
                        "STATUS_CONNECTION_DISCONNECTED", "STATUS_CONNECTION_RESET",
                        "STATUS_NETWORK_NAME_DELETED", "STATUS_USER_SESSION_DELETED",
                        "STATUS_FILE_CLOSED", "STATUS_IO_TIMEOUT", "STATUS_TIMEOUT",
                        "STATUS_INVALID_HANDLE", "STATUS_SESSION_EXPIRED",
                        "STATUS_CONNECTION_ABORTED", "STATUS_PIPE_DISCONNECTED"
                    )
                ) return true
            }
            if (cur is java.io.IOException) return true
            val name = cur.javaClass.name
            if (name.contains("TransportException") || name.contains("TimeoutException") ||
                name.contains("SMBRuntimeException") || name.contains("SocketException") ||
                name.contains("EOFException") || cur is IllegalStateException
            ) return true
            val msg = (cur.message ?: "").lowercase()
            if ("already been closed" in msg || "diskshare" in msg ||
                "share has" in msg || "connection closed" in msg ||
                "session closed" in msg || "transport closed" in msg ||
                "socket closed" in msg || "broken pipe" in msg ||
                "connection reset" in msg || "not connected" in msg ||
                "disconnected" in msg
            ) return true
            cur = cur.cause
        }
        return false
    }

    /**
     * Ejecuta una operación SMB. Si la sesión cayó (WannaCry se durmió,
     * Tailscale parpadeó), reconecta y reintenta UNA vez. Los errores
     * normales (permiso, no existe) NO tumban la conexión.
     */
    @Synchronized
    private fun <T> run(cfg: SmbConfig, operation: String, path: String, block: (DiskShare) -> T): T {
        try {
            val result = block(ensure(cfg))
            lastSuccessAtMs = System.currentTimeMillis()
            return result
        } catch (e: Exception) {
            if (!shouldReconnect(e)) {
                throw SmbOperationException(
                    "No se pudo $operation «${path.replace('\\', '/')}»: ${describe(e)}", e
                )
            }
            reset()
            try {
                val result = block(ensure(cfg))
                lastSuccessAtMs = System.currentTimeMillis()
                return result
            } catch (e2: Exception) {
                if (shouldReconnect(e2)) reset()
                throw SmbOperationException(
                    "No se pudo $operation «${path.replace('\\', '/')}» (reintenté reconectando): ${describe(e2)}", e2
                )
            }
        }
    }

    @Synchronized
    fun list(cfg: SmbConfig, path: String): List<Entry> =
        run(cfg, "listar", path) { sh ->
            sh.list(path).map {
                Entry(it.fileName, (it.fileAttributes and ATTR_DIRECTORY) != 0L, it.fileAttributes, it.endOfFile)
            }.filter { it.name != "." && it.name != ".." }
        }

    @Synchronized
    fun readBytes(cfg: SmbConfig, path: String): ByteArray =
        run(cfg, "leer", path) { sh ->
            val file = sh.openFile(
                path,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            )
            try {
                file.inputStream.use { it.readBytes() }
            } finally {
                try { file.close() } catch (_: Exception) {}
            }
        }

    /** Descarga en streaming a un archivo local (videos grandes sin cargar todo en RAM). */
    @Synchronized
    fun downloadTo(cfg: SmbConfig, path: String, out: java.io.File) {
        run(cfg, "descargar", path) { sh ->
            val file = sh.openFile(
                path,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            )
            try {
                out.parentFile?.mkdirs()
                val tmp = java.io.File(out.parentFile, out.name + ".part")
                file.inputStream.use { input ->
                    java.io.FileOutputStream(tmp).use { output -> input.copyTo(output, 128 * 1024) }
                }
                if (out.exists()) out.delete()
                if (!tmp.renameTo(out)) { tmp.copyTo(out, overwrite = true); tmp.delete() }
            } finally {
                try { file.close() } catch (_: Exception) {}
            }
        }
    }

    /** Quita solo-lectura/oculto/sistema para que Samba deje borrar. */
    private fun clearBlockingAttributes(sh: DiskShare, path: String, knownAttributes: Long?) {
        try {
            val current = knownAttributes
                ?: sh.getFileInformation(path, FileBasicInformation::class.java).fileAttributes
            var cleaned = current and (ATTR_READONLY or ATTR_HIDDEN or ATTR_SYSTEM).inv()
            if (cleaned == 0L) cleaned = ATTR_NORMAL
            if (cleaned != current) {
                sh.setFileInformation(
                    path,
                    FileBasicInformation(
                        FileBasicInformation.DONT_SET, FileBasicInformation.DONT_SET,
                        FileBasicInformation.DONT_SET, FileBasicInformation.DONT_SET,
                        cleaned
                    )
                )
            }
        } catch (_: Exception) {
            // Si no se pueden limpiar, el reintento de borrado dirá el error real.
        }
    }

    private fun isAlreadyGone(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur is SMBApiException) {
                val status = try { cur.status?.name } catch (_: Exception) { null }
                return status in setOf(
                    "STATUS_OBJECT_NAME_NOT_FOUND", "STATUS_NO_SUCH_FILE",
                    "STATUS_OBJECT_PATH_NOT_FOUND", "STATUS_FILE_DELETED"
                )
            }
            cur = cur.cause
        }
        return false
    }

    /** Borra un archivo: reintenta limpiando atributos y con delete-on-close. */
    private fun deleteFile(sh: DiskShare, path: String, attributes: Long? = null) {
        try {
            sh.rm(path)
            return
        } catch (e: Exception) {
            if (isAlreadyGone(e)) return
            if (shouldReconnect(e)) throw e
            clearBlockingAttributes(sh, path, attributes)
        }
        try {
            sh.rm(path)
            return
        } catch (e: Exception) {
            if (isAlreadyGone(e)) return
            if (shouldReconnect(e)) throw e
        }
        // Último intento: abrir con permiso de borrado y marcar delete-on-close.
        val file = sh.openFile(
            path,
            EnumSet.of(AccessMask.DELETE, AccessMask.FILE_WRITE_ATTRIBUTES),
            EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null
        )
        try {
            file.deleteOnClose()
        } finally {
            try { file.close() } catch (_: Exception) {}
        }
    }

    private fun deleteDir(sh: DiskShare, path: String, attributes: Long? = null) {
        try {
            sh.rmdir(path, false)
            return
        } catch (e: Exception) {
            if (isAlreadyGone(e)) return
            if (shouldReconnect(e)) throw e
            clearBlockingAttributes(sh, path, attributes)
        }
        try {
            sh.rmdir(path, false)
        } catch (e: Exception) {
            if (!isAlreadyGone(e)) throw e
        }
    }

    @Synchronized
    fun delete(cfg: SmbConfig, path: String) {
        run(cfg, "borrar", path) { sh -> deleteFile(sh, path) }
    }

    /**
     * Borra una carpeta y todo su contenido. NO aborta al primer error:
     * sigue con el resto y devuelve el resumen con los errores concretos.
     * Cada directorio se lista una sola vez.
     */
    @Synchronized
    fun deleteFolderRecursive(cfg: SmbConfig, path: String): DeleteResult =
        run(cfg, "borrar la carpeta", path) { sh ->
            val deletedFiles = mutableListOf<String>()
            val errors = mutableListOf<String>()
            var deletedFolders = 0
            // Recorrido iterativo: primero juntar directorios (una lista por
            // directorio), borrar archivos al pasar, y al final las carpetas
            // de la más profunda a la raíz.
            val dirsToDelete = mutableListOf<Pair<String, Long>>()
            val stack = ArrayDeque<Pair<String, Long>>()
            stack.addLast(path to ATTR_DIRECTORY)
            while (stack.isNotEmpty()) {
                val (dir, dirAttrs) = stack.removeLast()
                dirsToDelete.add(dir to dirAttrs)
                val entries = try {
                    sh.list(dir).map {
                        Entry(it.fileName, (it.fileAttributes and ATTR_DIRECTORY) != 0L, it.fileAttributes, it.endOfFile)
                    }.filter { it.name != "." && it.name != ".." }
                } catch (e: Exception) {
                    if (shouldReconnect(e)) throw e
                    errors.add("listar «${dir.replace('\\', '/')}»: ${describe(e)}")
                    continue
                }
                for (entry in entries) {
                    val child = if (dir.isBlank()) entry.name else "$dir\\${entry.name}"
                    if (entry.isDirectory) {
                        stack.addLast(child to entry.attributes)
                    } else {
                        try {
                            deleteFile(sh, child, entry.attributes)
                            deletedFiles.add(child)
                        } catch (e: Exception) {
                            if (shouldReconnect(e)) throw e
                            errors.add("borrar «${child.replace('\\', '/')}»: ${describe(e)}")
                        }
                    }
                }
            }
            for ((dir, attrs) in dirsToDelete.sortedByDescending { it.first.count { c -> c == '\\' } }) {
                try {
                    deleteDir(sh, dir, attrs)
                    deletedFolders++
                } catch (e: Exception) {
                    if (shouldReconnect(e)) throw e
                    errors.add("borrar carpeta «${dir.replace('\\', '/')}»: ${describe(e)}")
                }
            }
            DeleteResult(deletedFiles, deletedFolders, errors)
        }
}

class MainActivity : Activity() {

    private enum class Screen { CONFIG, ALBUMS, GRID, VIEWER }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(4)
    private val memCache = object : LruCache<String, Bitmap>(64 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private var screen = Screen.CONFIG
    private var albums: List<Album> = emptyList()
    private var albumAdapter: AlbumAdapter? = null
    // Portadas perezosas: ruta de carpeta -> ruta de su primera imagen
    // (null = ya se buscó y no hay imagen en el primer nivel o falló).
    private val coverCache = mutableMapOf<String, String?>()
    private val coversInFlight = mutableSetOf<String>()
    private var currentAlbum: Album? = null
    private var photos: List<Photo> = emptyList()
    private var viewerIndex = 0
    private var activePlayer: MediaPlayer? = null
    private var videoSeek: SeekBar? = null
    private var videoPlayBtn: PlayPauseIconView? = null
    // Cuadro inferior del visor (controles de video + nombre/botones):
    // se muestra/oculta junto con un toque y se auto-oculta en video.
    private var viewerChrome: View? = null
    private var viewerChromeVisible = true
    private val hideChromeRunnable = Runnable { setViewerChromeVisible(false) }
    private var videoTime: TextView? = null
    private var videoControls: View? = null
    private var videoScrubbing = false
    private val videoTick = object : Runnable {
        override fun run() {
            updateVideoUi()
            main.postDelayed(this, 500)
        }
    }

    // Selección múltiple (solo se entra dejando presionado)
    private var albumSelectionMode = false
    private val selectedAlbumPaths = mutableSetOf<String>()
    private var photoSelectionMode = false
    private val selectedPhotoPaths = mutableSetOf<String>()
    // Lo registra la pantalla visible para salir del modo selección con atrás
    private var exitSelection: (() -> Unit)? = null
    private var easterTaps = 0
    private var easterLastTapAtMs = 0L

    private val bg = Color.parseColor("#0F0F12")
    private val surface = Color.parseColor("#1A1A20")
    private val surfaceAlt = Color.parseColor("#22222B")
    private val selectedSurface = Color.parseColor("#342C4D")
    private val accent = Color.parseColor("#B8A7E8")
    private val onAccent = Color.parseColor("#17131F")
    private val textMain = Color.WHITE
    private val textDim = Color.argb(166, 255, 255, 255) // blanco al 65 %
    private val fadeInterpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge-to-edge: el contenido pasa bajo las barras del sistema;
        // cada pantalla respeta los insets donde importa.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        val cfg = loadConfig()
        if (cfg == null) showConfig() else showAlbums(reload = true)
    }

    private fun pauseVideo() {
        try {
            val player = activePlayer
            if (player != null && player.isPlaying) player.pause()
        } catch (_: Exception) {}
        // Pausado: el cuadro no se auto-oculta.
        main.removeCallbacks(hideChromeRunnable)
        if (screen == Screen.VIEWER) setViewerChromeVisible(true, scheduleAutoHide = false)
        updateVideoUi()
    }

    private fun setViewerChromeVisible(visible: Boolean, scheduleAutoHide: Boolean = true) {
        val chrome = viewerChrome
        val wasVisible = viewerChromeVisible
        viewerChromeVisible = visible
        if (chrome != null && visible != wasVisible) {
            chrome.animate().cancel()
            if (visible) {
                chrome.visibility = View.VISIBLE
                chrome.alpha = 0f
                chrome.animate().alpha(1f).setDuration(220)
                    .setInterpolator(fadeInterpolator).start()
            } else {
                chrome.animate().alpha(0f).setDuration(220)
                    .setInterpolator(fadeInterpolator)
                    .withEndAction { if (!viewerChromeVisible) chrome.visibility = View.GONE }
                    .start()
            }
        } else if (chrome != null && visible) {
            chrome.visibility = View.VISIBLE
            if (chrome.alpha < 1f) {
                chrome.animate().cancel()
                chrome.animate().alpha(1f).setDuration(220)
                    .setInterpolator(fadeInterpolator).start()
            }
        }
        main.removeCallbacks(hideChromeRunnable)
        if (visible && scheduleAutoHide) scheduleChromeAutoHide()
    }

    /** En video reproduciéndose, cuadro y controles se ocultan a los 2 s. */
    private fun scheduleChromeAutoHide() {
        main.removeCallbacks(hideChromeRunnable)
        val playing = try { activePlayer?.isPlaying == true } catch (_: Exception) { false }
        if (screen == Screen.VIEWER && viewerChromeVisible && playing) {
            main.postDelayed(hideChromeRunnable, 2000)
        }
    }

    private fun toggleViewerChrome() {
        // Mostrar mientras reproduce reinicia el temporizador de 2 s;
        // si está pausado (o es foto), queda visible.
        setViewerChromeVisible(!viewerChromeVisible)
    }

    private fun stopVideo() {
        main.removeCallbacks(videoTick)
        main.removeCallbacks(hideChromeRunnable)
        viewerChrome = null
        viewerChromeVisible = true
        try { activePlayer?.pause() } catch (_: Exception) {}
        try { activePlayer?.stop() } catch (_: Exception) {}
        try { activePlayer?.release() } catch (_: Exception) {}
        activePlayer = null
        videoSeek = null
        videoPlayBtn = null
        videoTime = null
        videoControls = null
        videoScrubbing = false
    }

    private fun updateVideoUi() {
        val player = activePlayer ?: return
        try {
            val duration = player.duration.coerceAtLeast(0)
            val position = player.currentPosition.coerceAtLeast(0)
            videoSeek?.let { seek ->
                if (duration > 0) seek.max = duration
                if (!videoScrubbing) seek.progress = position
            }
            videoTime?.text = "${formatTime(position)} / ${formatTime(duration)}"
            videoPlayBtn?.playing = player.isPlaying
            videoPlayBtn?.contentDescription = if (player.isPlaying) "Pausar" else "Reproducir"
        } catch (_: Exception) {}
    }

    private fun formatTime(ms: Int): String {
        val total = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(total / 60, total % 60)
    }

    override fun onPause() {
        super.onPause()
        pauseVideo()
    }

    override fun onBackPressed() {
        if ((albumSelectionMode || photoSelectionMode) && exitSelection != null) {
            exitSelection?.invoke()
            return
        }
        when (screen) {
            Screen.VIEWER -> {
                // Atrás siempre pausa y vuelve a la carpeta, se vean o no los controles.
                pauseVideo()
                stopVideo()
                val album = currentAlbum
                if (album != null) showGrid(album, reload = false) else showAlbums(reload = false)
            }
            Screen.GRID -> showAlbums(reload = false)
            Screen.CONFIG -> if (loadConfig() != null) showAlbums(reload = false) else super.onBackPressed()
            Screen.ALBUMS -> super.onBackPressed()
        }
    }

    // ---------- configuración ----------

    private fun prefs() = getSharedPreferences("sambara", Context.MODE_PRIVATE)

    private fun loadConfig(): SmbConfig? {
        val p = prefs()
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

    private fun normalizeFolder(raw: String): String =
        raw.trim().trim('/', '\\').replace('/', '\\')

    private fun showConfig() {
        screen = Screen.CONFIG
        exitSelection = null
        albumSelectionMode = false
        selectedAlbumPaths.clear()
        photoSelectionMode = false
        selectedPhotoPaths.clear()
        val saved = loadConfig()
        // Formulario agrupado y centrado vertical/horizontalmente,
        // con ancho cómodo también en tablet.
        val formWidth = minOf(dp(560), resources.displayMetrics.widthPixels - dp(48))
            .coerceAtLeast(dp(280))
        fun formParams() = LinearLayout.LayoutParams(formWidth, -2)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(bg)
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val sambaraTitle = title("Sambara", 44f).apply {
            gravity = Gravity.CENTER
            setOnClickListener { easterEggTap(it) }
        }
        root.addView(sambaraTitle, formParams())
        root.addView(
            subtitle("Galería de fotos por SMB.\nLos datos se guardan solo en este dispositivo.")
                .apply { gravity = Gravity.CENTER },
            formParams()
        )
        root.addView(space(16))

        val host = field("Servidor (IP o nombre)", saved?.host ?: "")
        val share = field("Carpeta compartida (share)", saved?.share ?: "")
        val user = field("Usuario", saved?.user ?: "")
        val pass = field("Contraseña", saved?.password ?: "", password = true)
        val folder = field("Carpeta inicial", saved?.folder ?: "")
        listOf(host, share, user, pass, folder).forEach {
            root.addView(it, formParams()); root.addView(space(10))
        }

        val status = subtitle("").apply { gravity = Gravity.CENTER }
        val progress = ProgressBar(this).apply { visibility = View.GONE; indeterminateTintList = ColorStateList.valueOf(accent) }
        val connect = primaryButton("Guardar y conectar")
        connect.setOnClickListener {
            val cfg = SmbConfig(
                host.text.toString().trim(),
                share.text.toString().trim().trim('/', '\\'),
                user.text.toString().trim(),
                pass.text.toString(),
                normalizeFolder(folder.text.toString())
            )
            if (cfg.host.isBlank() || cfg.share.isBlank()) {
                status.text = "Falta el servidor o la carpeta compartida."
                return@setOnClickListener
            }
            prefs().edit()
                .putString("host", cfg.host).putString("share", cfg.share)
                .putString("user", cfg.user).putString("password", cfg.password)
                .putString("folder", cfg.folder).apply()
            SmbRepo.reset()
            status.text = ""
            progress.visibility = View.VISIBLE
            connect.isEnabled = false
            io.execute {
                try {
                    SmbRepo.list(cfg, cfg.folder)
                    main.post { showAlbums(reload = true) }
                } catch (e: Exception) {
                    main.post {
                        progress.visibility = View.GONE
                        connect.isEnabled = true
                        status.text = "No se pudo conectar: ${friendly(e)}"
                    }
                }
            }
        }
        root.addView(connect, formParams())
        root.addView(space(12))
        root.addView(progress, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
        root.addView(space(8))
        root.addView(status, formParams())
        setContentAnimated(ScrollView(this).apply {
            setBackgroundColor(bg)
            isFillViewport = true
            addView(root, ViewGroup.LayoutParams(-1, -2))
        })
    }

    private fun showSettingsMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 0, 0, "Editar credenciales")
            menu.add(0, 1, 1, "Acerca de")
            setOnMenuItemClickListener { item ->
                if (item.itemId == 0) showConfig() else showAbout()
                true
            }
            show()
        }
    }

    private fun showAbout() {
        val version = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
        } catch (_: Exception) { "1.0" }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(20), dp(28), dp(8))
        }
        box.addView(title("Sambara", 36f).apply {
            gravity = Gravity.CENTER
            setOnClickListener { easterEggTap(it) }
        })
        box.addView(space(6))
        box.addView(subtitle("Versión $version").apply { gravity = Gravity.CENTER })
        box.addView(space(14))
        box.addView(subtitle("Hecho con ❤️ por WolfOfDoom").apply {
            gravity = Gravity.CENTER
            textSize = 17f
        })
        AlertDialog.Builder(this)
            .setView(box)
            .setPositiveButton("Cerrar", null)
            .show()
    }

    /** Easter egg: tocar varias veces el título Sambara. */
    private fun easterEggTap(view: View) {
        val now = System.currentTimeMillis()
        if (now - easterLastTapAtMs > 3000) easterTaps = 0
        easterLastTapAtMs = now
        easterTaps++
        if (easterTaps < 7) return
        easterTaps = 0
        view.animate().cancel()
        view.animate()
            .translationY(-dp(18).toFloat()).setDuration(160)
            .withEndAction {
                view.animate().translationY(0f).setDuration(220).start()
            }
            .start()
        AlertDialog.Builder(this)
            .setTitle("🫘")
            .setMessage("Tierno por fuera, hackerman por dentro.")
            .setPositiveButton("¡Eso!", null)
            .show()
    }

    // ---------- álbumes ----------

    private fun showAlbums(reload: Boolean) {
        screen = Screen.ALBUMS
        photoSelectionMode = false
        selectedPhotoPaths.clear()
        val cfg = loadConfig() ?: run { showConfig(); return }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(bg)
        }
        root.addView(header("Álbumes", overflowButton { anchor -> showSettingsMenu(anchor) }))
        val status = subtitle("").apply { setPadding(dp(16), dp(4), dp(16), dp(8)) }
        root.addView(status)

        // Barra del modo selección: solo aparece al dejar presionada una carpeta
        val selectionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(surface, 20)
            setPadding(dp(16), dp(8), dp(8), dp(8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(16), dp(4), dp(16), dp(8))
            }
        }
        val selectionCount = TextView(this).apply {
            setTextColor(textMain); textSize = 16f
            typeface = semibold()
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        selectionBar.addView(selectionCount)
        root.addView(selectionBar)

        val list = ListView(this).apply {
            setBackgroundColor(bg); divider = null; dividerHeight = dp(10)
            setPadding(dp(16), dp(2), dp(16), dp(16))
            clipToPadding = false
        }
        val frame = FrameLayout(this).apply { setBackgroundColor(bg) }
        frame.addView(root)
        val skeleton = albumSkeleton()
        frame.addView(skeleton, FrameLayout.LayoutParams(-1, -1).apply {
            setMargins(dp(16), dp(150), dp(16), dp(16))
        })
        val emptyState = emptyState("Todavía no hay álbumes por aquí.") { showAlbums(reload = true) }
        frame.addView(emptyState, FrameLayout.LayoutParams(-1, -1).apply {
            setMargins(dp(16), dp(120), dp(16), dp(16))
        })
        val refresh = refreshPill()
        frame.addView(refresh, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(118)
        })
        frame.addView(topScrim(), FrameLayout.LayoutParams(-1, dp(110), Gravity.TOP))
        val progress = loadingOverlay()
        frame.addView(progress)
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentAnimated(frame)

        fun isRootAlbum(album: Album): Boolean = album.path == cfg.folder

        fun refreshSelectionBar() {
            if (albumSelectionMode) {
                selectionBar.visibility = View.VISIBLE
                val n = selectedAlbumPaths.size
                selectionCount.text = if (n == 1) "1 carpeta seleccionada" else "$n carpetas seleccionadas"
            } else {
                selectionBar.visibility = View.GONE
            }
        }

        fun render() {
            emptyState.visibility = View.GONE
            status.text = if (albumSelectionMode) {
                "Toca para marcar o desmarcar · atrás para cancelar"
            } else {
                "${albums.size} álbumes\nDeja presionada una carpeta para seleccionar y borrar"
            }
            val adapter = AlbumAdapter(albums, selectedAlbumPaths, albumSelectionMode)
            albumAdapter = adapter
            list.adapter = adapter
            refreshSelectionBar()
        }

        fun exitAlbumSelection() {
            albumSelectionMode = false
            selectedAlbumPaths.clear()
            render()
        }
        exitSelection = { exitAlbumSelection() }

        // Botones de la barra de selección (Cancelar / Borrar)
        selectionBar.addView(actionButton("Cancelar") { exitAlbumSelection() })
        selectionBar.addView(spaceW(8))
        selectionBar.addView(Button(this).apply {
            text = "Borrar"
            setTextColor(Color.WHITE); textSize = 16f
            background = rounded(Color.parseColor("#C0392B"), 999)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            isAllCaps = false
            setOnClickListener {
                val chosen = albums.filter { it.path in selectedAlbumPaths }
                if (chosen.isEmpty()) {
                    Toast.makeText(this@MainActivity, "No hay carpetas seleccionadas", Toast.LENGTH_SHORT).show()
                } else {
                    confirmDeleteFolders(chosen, progress) {
                        albumSelectionMode = false
                        selectedAlbumPaths.clear()
                        albums = emptyList()
                        showAlbums(reload = true)
                    }
                }
            }
        })

        list.setOnItemClickListener { _, _, pos, _ ->
            val album = albums[pos]
            if (albumSelectionMode) {
                if (isRootAlbum(album)) {
                    Toast.makeText(this, "La carpeta raíz no se puede borrar", Toast.LENGTH_SHORT).show()
                } else {
                    if (!selectedAlbumPaths.remove(album.path)) selectedAlbumPaths.add(album.path)
                    if (selectedAlbumPaths.isEmpty()) exitAlbumSelection() else render()
                }
            } else {
                showGrid(album, reload = true)
            }
        }
        list.setOnItemLongClickListener { _, _, pos, _ ->
            val album = albums[pos]
            if (isRootAlbum(album)) {
                Toast.makeText(this, "La carpeta raíz no se puede borrar", Toast.LENGTH_SHORT).show()
            } else {
                albumSelectionMode = true
                selectedAlbumPaths.add(album.path)
                render()
            }
            true
        }

        if (!reload && albums.isNotEmpty()) { render(); return }
        coverCache.clear()
        coversInFlight.clear()
        // Primera carga: skeleton. Si ya hay álbumes, solo indicador sutil.
        if (albums.isEmpty()) skeleton.visibility = View.VISIBLE else refresh.visibility = View.VISIBLE
        emptyState.visibility = View.GONE
        status.text = ""
        io.execute {
            try {
                val entries = SmbRepo.list(cfg, cfg.folder)
                val result = mutableListOf<Album>()
                val rootImages = entries.filter { !it.isDirectory && isMedia(it.name) }
                if (rootImages.isNotEmpty()) {
                    result.add(Album("(raíz)", cfg.folder,
                        rootImages.size, join(cfg.folder, rootImages.first().name)))
                }
                // La lista sale de inmediato sin entrar a cada subcarpeta
                // (contar todo obligaba a recorrer carpetas enormes tipo
                // WhatsApp). La portada de cada carpeta se busca después,
                // perezosa y solo en su primer nivel: ver loadAlbumCover.
                entries.filter { it.isDirectory }.sortedBy { it.name.lowercase() }.forEach { dir ->
                    result.add(Album(dir.name, join(cfg.folder, dir.name), -1, null))
                }
                main.post {
                    skeleton.visibility = View.GONE
                    refresh.visibility = View.GONE
                    albums = result
                    if (result.isEmpty()) {
                        status.text = ""
                        setEmptyMessage(emptyState, "No hay carpetas ni fotos. Revisa la configuración desde el menú de tres puntos.")
                        emptyState.visibility = View.VISIBLE
                    } else render()
                }
            } catch (e: Exception) {
                main.post {
                    skeleton.visibility = View.GONE
                    refresh.visibility = View.GONE
                    status.text = ""
                    setEmptyMessage(emptyState, "No se pudo leer el servidor.\n${friendly(e)}")
                    emptyState.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun confirmDeleteFolders(chosen: List<Album>, progress: View, onDone: () -> Unit) {
        val names = chosen.take(5).joinToString("\n") { "• ${it.name}" } +
            if (chosen.size > 5) "\n• …y ${chosen.size - 5} más" else ""
        val title = if (chosen.size == 1) "Borrar 1 carpeta" else "Borrar ${chosen.size} carpetas"
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(
                "Se borrarán del servidor ${chosen.size} carpeta(s) con TODO su contenido " +
                    "(fotos, archivos y subcarpetas):\n\n$names\n\n" +
                    "Esta acción no se puede deshacer.\n\n¿Seguro que quieres borrarlas?"
            )
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Borrar") { _, _ -> deleteFolders(chosen, progress, onDone) }
            .show()
    }

    private fun deleteFolders(chosen: List<Album>, progress: View, onDone: () -> Unit) {
        val cfg = loadConfig() ?: return
        progress.visibility = View.VISIBLE
        io.execute {
            var ok = 0
            var deletedFiles = 0
            val failures = mutableListOf<String>()
            for (album in chosen) {
                try {
                    val result = SmbRepo.deleteFolderRecursive(cfg, album.path)
                    deletedFiles += result.deletedFiles.size
                    for (path in result.deletedFiles) {
                        deleteLocalCaches(path)
                    }
                    main.post { result.deletedFiles.forEach { memCache.remove("t:$it") } }
                    if (result.errors.isEmpty()) {
                        ok++
                    } else {
                        failures.add(
                            "${album.name}: se borraron ${result.deletedFiles.size} archivo(s), " +
                                "pero falló ${result.errors.size} cosa(s). " +
                                "Primer error: ${result.errors.first()}"
                        )
                    }
                } catch (e: Exception) {
                    failures.add("${album.name}: ${friendly(e)}")
                }
            }
            main.post {
                progress.visibility = View.GONE
                if (failures.isEmpty()) {
                    Toast.makeText(
                        this,
                        if (ok == 1) "Carpeta borrada ($deletedFiles archivos)"
                        else "$ok carpetas borradas ($deletedFiles archivos)",
                        Toast.LENGTH_LONG
                    ).show()
                    onDone()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("Borrado con errores")
                        .setMessage(
                            (if (ok > 0) "Se borraron $ok carpeta(s) completas.\n\n" else "") +
                                failures.joinToString("\n\n")
                        )
                        .setPositiveButton("Entendido") { _, _ -> onDone() }
                        .setOnCancelListener { onDone() }
                        .show()
                }
            }
        }
    }

    private inner class AlbumAdapter(
        private val items: List<Album>,
        private val selected: Set<String>,
        private val selectionMode: Boolean
    ) : ArrayAdapter<Album>(this, 0, items) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val album = items[position]
            val isSelected = selectionMode && album.path in selected
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(
                    if (isSelected) selectedSurface else surface, 20
                )
                setPadding(dp(12), dp(12), dp(12), dp(12))
            }
            if (selectionMode) {
                row.addView(TextView(this@MainActivity).apply {
                    text = if (isSelected) "☑" else "☐"
                    setTextColor(if (isSelected) accent else textDim)
                    textSize = 26f
                    setPadding(0, 0, dp(10), 0)
                })
            }
            val cover = ImageView(this@MainActivity).apply {
                // Placeholder centrado; loadThumb lo pasa a CENTER_CROP.
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(14), dp(14), dp(14), dp(14))
                background = rounded(surfaceAlt, 12)
                clipRounded(this, 12)
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
                if (selectionMode && !isSelected) alpha = 0.55f
            }
            cover.tag = album.path
            cover.setImageResource(android.R.drawable.ic_menu_gallery)
            loadAlbumCover(cover, album)
            row.addView(cover)
            val texts = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), 0, 0, 0)
            }
            texts.addView(TextView(this@MainActivity).apply {
                text = album.name; setTextColor(textMain); textSize = 18f
                typeface = semibold()
            })
            texts.addView(TextView(this@MainActivity).apply {
                text = if (album.count >= 0) "${album.count} elementos" else "Toca para abrir"
                setTextColor(textDim); textSize = 14f
                typeface = medium()
            })
            row.addView(texts)
            return row
        }
    }

    /**
     * Portada perezosa de una carpeta: la lista de álbumes ya se mostró y
     * esto corre en segundo plano buscando SOLO la primera imagen del
     * primer nivel de la carpeta (sin recursión ni conteo). Reutiliza la
     * caché de miniaturas vía loadThumb. Si no hay imagen o falla, queda
     * el placeholder y no se reintenta en esta sesión (se limpia al
     * recargar álbumes), para no martillar el servidor al hacer scroll.
     */
    private fun loadAlbumCover(target: ImageView, album: Album) {
        album.coverPath?.let { loadThumb(target, it); return }
        if (coverCache.containsKey(album.path)) {
            val cached = coverCache[album.path]
            if (cached != null) {
                album.coverPath = cached
                loadThumb(target, cached)
            }
            return
        }
        if (album.path in coversInFlight) return
        // Pequeña espera: si el usuario pasa de largo haciendo scroll, la
        // fila se desmonta y no se dispara la búsqueda innecesaria.
        main.postDelayed({
            if (!target.isAttachedToWindow || target.tag != album.path) return@postDelayed
            if (album.coverPath != null || coverCache.containsKey(album.path)) {
                loadAlbumCover(target, album)
                return@postDelayed
            }
            if (!coversInFlight.add(album.path)) return@postDelayed
            val cfg = loadConfig()
            if (cfg == null) {
                coversInFlight.remove(album.path)
                return@postDelayed
            }
            io.execute {
                var cover: String? = null
                try {
                    val first = SmbRepo.list(cfg, album.path)
                        .filter { !it.isDirectory && isMedia(it.name) }
                        .minByOrNull { it.name.lowercase() }
                    if (first != null) cover = join(album.path, first.name)
                } catch (_: Exception) {
                    // Sin portada: placeholder, sin bloquear las demás.
                    cover = null
                }
                main.post {
                    coversInFlight.remove(album.path)
                    coverCache[album.path] = cover
                    if (cover != null) {
                        album.coverPath = cover
                        // Refresca las filas visibles sin perder el scroll;
                        // la miniatura sale de la caché existente.
                        if (screen == Screen.ALBUMS) albumAdapter?.notifyDataSetChanged()
                    }
                }
            }
        }, 180)
    }

    // ---------- cuadrícula ----------

    private fun showGrid(album: Album, reload: Boolean) {
        screen = Screen.GRID
        currentAlbum = album
        albumSelectionMode = false
        selectedAlbumPaths.clear()
        val cfg = loadConfig() ?: run { showConfig(); return }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(bg)
        }
        root.addView(header(album.name, "↻") { showGrid(album, reload = true) })
        val status = subtitle("").apply { setPadding(dp(16), dp(4), dp(16), dp(8)) }
        root.addView(status)

        // Barra del modo selección: solo aparece al dejar presionada una foto
        val selectionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(surface, 20)
            setPadding(dp(16), dp(8), dp(8), dp(8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(16), dp(4), dp(16), dp(8))
            }
        }
        val selectionCount = TextView(this).apply {
            setTextColor(textMain); textSize = 16f
            typeface = semibold()
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        selectionBar.addView(selectionCount)
        root.addView(selectionBar)

        val grid = GridView(this).apply {
            numColumns = 3; horizontalSpacing = dp(3); verticalSpacing = dp(3)
            setBackgroundColor(bg); setPadding(dp(3), 0, dp(3), dp(3))
        }
        val emptyState = emptyState("Esta carpeta está vacía") { showGrid(album, reload = true) }
        val gridFrame = FrameLayout(this)
        gridFrame.addView(grid, FrameLayout.LayoutParams(-1, -1))
        gridFrame.addView(emptyState, FrameLayout.LayoutParams(-1, -1))
        val frame = FrameLayout(this).apply { setBackgroundColor(bg) }
        frame.addView(root)
        val skeleton = gridSkeleton()
        frame.addView(skeleton, FrameLayout.LayoutParams(-1, -1).apply {
            setMargins(dp(3), dp(150), dp(3), dp(16))
        })
        val refresh = refreshPill()
        frame.addView(refresh, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(118)
        })
        frame.addView(topScrim(), FrameLayout.LayoutParams(-1, dp(110), Gravity.TOP))
        val progress = loadingOverlay()
        frame.addView(progress)
        root.addView(gridFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentAnimated(frame)

        fun refreshSelectionBar() {
            if (photoSelectionMode) {
                selectionBar.visibility = View.VISIBLE
                val n = selectedPhotoPaths.size
                selectionCount.text = if (n == 1) "1 elemento seleccionado" else "$n elementos seleccionados"
            } else {
                selectionBar.visibility = View.GONE
            }
        }

        fun render() {
            status.text = when {
                photoSelectionMode -> "Toca para marcar o desmarcar · atrás para cancelar"
                photos.isEmpty() -> "Esta carpeta está vacía"
                else -> "${photos.size} elementos · toca uno para verlo · deja presionado para seleccionar"
            }
            if (photos.isEmpty() && !photoSelectionMode) setEmptyMessage(emptyState, "Esta carpeta está vacía")
            emptyState.visibility = if (photos.isEmpty() && !photoSelectionMode) View.VISIBLE else View.GONE
            grid.adapter = PhotoAdapter(photos, selectedPhotoPaths, photoSelectionMode)
            refreshSelectionBar()
        }

        fun exitPhotoSelection() {
            photoSelectionMode = false
            selectedPhotoPaths.clear()
            render()
        }
        exitSelection = { exitPhotoSelection() }

        selectionBar.addView(actionButton("Cancelar") { exitPhotoSelection() })
        selectionBar.addView(spaceW(8))
        selectionBar.addView(Button(this).apply {
            text = "Borrar"
            setTextColor(Color.WHITE); textSize = 16f
            background = rounded(Color.parseColor("#C0392B"), 999)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            isAllCaps = false
            setOnClickListener {
                val chosen = photos.filter { it.path in selectedPhotoPaths }
                if (chosen.isEmpty()) {
                    Toast.makeText(this@MainActivity, "No hay elementos seleccionados", Toast.LENGTH_SHORT).show()
                } else {
                    confirmDeletePhotos(chosen, progress) {
                        photoSelectionMode = false
                        selectedPhotoPaths.clear()
                        showGrid(album, reload = true)
                    }
                }
            }
        })

        grid.setOnItemClickListener { _, _, pos, _ ->
            val photo = photos[pos]
            if (photoSelectionMode) {
                if (!selectedPhotoPaths.remove(photo.path)) selectedPhotoPaths.add(photo.path)
                if (selectedPhotoPaths.isEmpty()) exitPhotoSelection() else render()
            } else {
                showViewer(pos)
            }
        }
        grid.setOnItemLongClickListener { _, _, pos, _ ->
            photoSelectionMode = true
            selectedPhotoPaths.add(photos[pos].path)
            render()
            true
        }

        if (!reload && photos.isNotEmpty()) { render(); return }
        if (photos.isEmpty()) skeleton.visibility = View.VISIBLE else refresh.visibility = View.VISIBLE
        emptyState.visibility = View.GONE
        status.text = ""
        io.execute {
            try {
                val imgs = SmbRepo.list(cfg, album.path)
                    .filter { !it.isDirectory && isMedia(it.name) }
                    .sortedBy { it.name.lowercase() }
                    .map { Photo(it.name, join(album.path, it.name)) }
                main.post {
                    skeleton.visibility = View.GONE
                    refresh.visibility = View.GONE
                    photos = imgs
                    render()
                }
            } catch (e: Exception) {
                main.post {
                    skeleton.visibility = View.GONE
                    refresh.visibility = View.GONE
                    status.text = ""
                    setEmptyMessage(emptyState, "No se pudo leer esta carpeta.\n${friendly(e)}")
                    emptyState.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun confirmDeletePhotos(chosen: List<Photo>, progress: View, onDone: () -> Unit) {
        val title = if (chosen.size == 1) "Borrar 1 elemento" else "Borrar ${chosen.size} elementos"
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(
                "Se borrarán ${chosen.size} elemento(s) del servidor. " +
                    "Esta acción no se puede deshacer.\n\n¿Seguro que quieres borrarlas?"
            )
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Borrar") { _, _ ->
                val cfg = loadConfig() ?: return@setPositiveButton
                progress.visibility = View.VISIBLE
                io.execute {
                    var ok = 0
                    val failures = mutableListOf<String>()
                    for (photo in chosen) {
                        try {
                            SmbRepo.delete(cfg, photo.path)
                            deleteLocalCaches(photo.path)
                            main.post { memCache.remove("t:${photo.path}") }
                            ok++
                        } catch (e: Exception) {
                            failures.add("${photo.name}: ${friendly(e)}")
                        }
                    }
                    main.post {
                        progress.visibility = View.GONE
                        albums = emptyList()
                        when {
                            failures.isEmpty() ->
                                Toast.makeText(this, if (ok == 1) "Elemento borrado" else "$ok elementos borrados", Toast.LENGTH_LONG).show()
                            ok > 0 ->
                                Toast.makeText(this, "$ok borrada(s). Falló: ${failures.joinToString("; ")}", Toast.LENGTH_LONG).show()
                            else ->
                                Toast.makeText(this, "No se pudo borrar: ${failures.joinToString("; ")}", Toast.LENGTH_LONG).show()
                        }
                        onDone()
                    }
                }
            }
            .show()
    }

    private inner class PhotoAdapter(
        private val items: List<Photo>,
        private val selected: Set<String>,
        private val selectionMode: Boolean
    ) : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val photo = items[position]
            val isSelected = selectionMode && photo.path in selected
            val cell = (resources.displayMetrics.widthPixels - dp(12)) / 3
            val frame = FrameLayout(this@MainActivity).apply {
                layoutParams = AbsListView.LayoutParams(-1, cell)
                background = rounded(
                    if (isSelected) selectedSurface else surface, 8
                )
                clipRounded(this, 8)
                setPadding(if (isSelected) dp(6) else 0, if (isSelected) dp(6) else 0,
                    if (isSelected) dp(6) else 0, if (isSelected) dp(6) else 0)
            }
            val img = ImageView(this@MainActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = rounded(surface, 8)
                clipRounded(this, 8)
                if (selectionMode && !isSelected) alpha = 0.55f
            }
            frame.addView(img, FrameLayout.LayoutParams(-1, -1))
            if (selectionMode) {
                frame.addView(TextView(this@MainActivity).apply {
                    text = if (isSelected) "☑" else "☐"
                    setTextColor(if (isSelected) accent else Color.WHITE)
                    textSize = 24f
                    typeface = semibold()
                    setShadowLayer(6f, 0f, 2f, Color.BLACK)
                    setPadding(dp(6), dp(2), 0, 0)
                }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
            }
            img.setImageBitmap(null)
            loadThumb(img, photo.path)
            if (isVideo(photo.name)) {
                frame.addView(PlayPauseIconView(this@MainActivity).apply {
                    playing = false
                    contentDescription = "Video"
                    background = rounded(Color.argb(120, 0, 0, 0), 999)
                    setPadding(dp(18), dp(15), dp(14), dp(15))
                }, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
            }
            return frame
        }
    }

    // ---------- visor ----------

    private fun showViewer(index: Int) {
        stopVideo()
        screen = Screen.VIEWER
        exitSelection = null
        viewerIndex = index.coerceIn(0, maxOf(0, photos.size - 1))
        val photo = photos.getOrNull(viewerIndex) ?: return
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val video = isVideo(photo.name)
        val zoom = if (video) null else ZoomImageView(this)
        // TextureView se compone dentro de la jerarquía de vistas: no queda
        // detrás de los overlays como le pasaba a la superficie de VideoView
        // (audio sí, imagen negra).
        val texture = if (video) TextureView(this).apply {
            isOpaque = true
        } else null
        if (zoom != null) root.addView(zoom, FrameLayout.LayoutParams(-1, -1))
        if (texture != null) root.addView(texture,
            FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

        val progress = loadingOverlay()
        progress.visibility = View.VISIBLE

        // Controles de reproducción propios (sin MediaController, que
        // interceptaba el botón atrás para ocultarse y no dejaba salir).
        // Van justo arriba de la barra con nombre/contador/botones.
        var controls: LinearLayout? = null
        if (video) {
            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(6), dp(12), dp(6))
            }
            val playBtn = PlayPauseIconView(this).apply {
                playing = true
                contentDescription = "Pausar"
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setOnClickListener {
                    val player = activePlayer ?: return@setOnClickListener
                    try {
                        if (player.isPlaying) {
                            player.pause()
                            // Pausado: controles visibles, sin auto-ocultar.
                            setViewerChromeVisible(true, scheduleAutoHide = false)
                        } else {
                            player.start()
                            // Reproduciendo: se ocultan a los 2 s.
                            scheduleChromeAutoHide()
                        }
                    } catch (_: Exception) {}
                    updateVideoUi()
                }
            }
            val seek = SeekBar(this).apply {
                max = 0
                progressTintList = ColorStateList.valueOf(accent)
                thumbTintList = ColorStateList.valueOf(accent)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                        if (fromUser) {
                            try { activePlayer?.seekTo(value) } catch (_: Exception) {}
                            videoTime?.text =
                                "${formatTime(value)} / ${formatTime(activePlayer?.duration ?: 0)}"
                        }
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {
                        videoScrubbing = true
                        main.removeCallbacks(hideChromeRunnable)
                    }
                    override fun onStopTrackingTouch(sb: SeekBar?) {
                        videoScrubbing = false
                        updateVideoUi()
                        scheduleChromeAutoHide()
                    }
                })
            }
            val time = TextView(this).apply {
                text = "0:00 / 0:00"; setTextColor(textMain); textSize = 14f
                gravity = Gravity.CENTER
                setPadding(dp(8), 0, dp(4), 0)
            }
            bar.addView(playBtn, LinearLayout.LayoutParams(dp(56), dp(48)))
            bar.addView(seek, LinearLayout.LayoutParams(0, -2, 1f))
            bar.addView(time)
            videoPlayBtn = playBtn
            videoSeek = seek
            videoTime = time
            videoControls = bar
            controls = bar
            texture?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                activePlayer?.let { applyVideoTransform(texture, it.videoWidth, it.videoHeight) }
            }
        }

        // Todo abajo: nombre, contador y botones agrupados en la barra inferior,
        // centrados y legibles, con margen seguro al borde inferior.
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(10), dp(16), dp(14))
        }
        bottom.addView(TextView(this).apply {
            text = photo.name
            setTextColor(textMain); textSize = 18f
            typeface = semibold()
            gravity = Gravity.CENTER
            setShadowLayer(6f, 0f, 2f, Color.BLACK)
            setPadding(dp(16), 0, dp(16), dp(4))
        })
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        }
        nav.addView(iconButton("‹") { if (viewerIndex > 0) showViewer(viewerIndex - 1) })
        nav.addView(TextView(this).apply {
            text = "   ${viewerIndex + 1} / ${photos.size}   "
            setTextColor(textMain); textSize = 18f
            typeface = semibold()
            gravity = Gravity.CENTER
            setShadowLayer(6f, 0f, 2f, Color.BLACK)
        })
        nav.addView(iconButton("›") { if (viewerIndex < photos.size - 1) showViewer(viewerIndex + 1) })
        bottom.addView(nav)
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        }
        actions.addView(actionButton("Compartir") { pauseVideo(); sharePhoto(photo, progress) })
        actions.addView(spaceW(10))
        actions.addView(actionButton("Borrar") { pauseVideo(); confirmDelete(photo, progress) })
        bottom.addView(actions)
        bottom.addView(TextView(this).apply {
            text = if (video) "toca para mostrar/ocultar controles · atrás para volver" else "toca para mostrar/ocultar · desliza, pellizca para zoom o baja para cerrar"
            setTextColor(textDim); textSize = 14f
            gravity = Gravity.CENTER
            setShadowLayer(6f, 0f, 2f, Color.BLACK)
        })
        // Controles de video arriba del nombre: mismo contenedor inferior,
        // controles primero y barra de info después.
        val bottomWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.argb(218, 10, 10, 14), 24)
            clipRounded(this, 24)
        }
        if (controls != null) bottomWrap.addView(controls,
            LinearLayout.LayoutParams(-1, -2))
        bottomWrap.addView(bottom, LinearLayout.LayoutParams(-1, -2))
        // Subir el cuadro: margen inferior que respeta la barra de
        // navegación en pantalla (abajo en vertical, de lado en
        // horizontal) más un extra, para que no se encime con los
        // botones del sistema.
        val chromeParams = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            setMargins(dp(12), 0, dp(12), dp(20))
        }
        root.addView(bottomWrap, chromeParams)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            chromeParams.setMargins(
                nav.left + dp(12), 0, nav.right + dp(12), nav.bottom + dp(20)
            )
            bottomWrap.layoutParams = chromeParams
            insets
        }
        viewerChrome = bottomWrap
        viewerChromeVisible = true
        bottomWrap.visibility = View.VISIBLE
        bottomWrap.alpha = 1f
        root.addView(topScrim(), FrameLayout.LayoutParams(-1, dp(120), Gravity.TOP))
        root.addView(progress)

        // Tocar la foto o el video muestra/oculta juntos el cuadro
        // inferior y los controles de reproducción.
        texture?.setOnClickListener { toggleViewerChrome() }
        zoom?.onTap = { toggleViewerChrome() }
        zoom?.onSwipeLeft = { if (viewerIndex < photos.size - 1) showViewer(viewerIndex + 1) }
        zoom?.onSwipeRight = { if (viewerIndex > 0) showViewer(viewerIndex - 1) }
        zoom?.onSwipeDown = {
            pauseVideo(); stopVideo()
            val album = currentAlbum
            if (album != null) showGrid(album, reload = false) else showAlbums(reload = false)
        }
        setContentAnimated(root)
        if (texture != null) loadVideo(texture, photo, progress)
        else if (zoom != null) loadFull(zoom, photo.path, progress)
    }

    /** Ajusta el video dentro del TextureView sin deformarlo (fit-center). */
    private fun applyVideoTransform(texture: TextureView, videoW: Int, videoH: Int) {
        val viewW = texture.width
        val viewH = texture.height
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return
        val viewAspect = viewW.toFloat() / viewH
        val videoAspect = videoW.toFloat() / videoH
        val matrix = Matrix()
        if (videoAspect > viewAspect) {
            // Video más ancho: llena el ancho, bandas arriba/abajo.
            matrix.setScale(1f, viewAspect / videoAspect, viewW / 2f, viewH / 2f)
        } else {
            // Video más alto: llena el alto, bandas a los lados.
            matrix.setScale(videoAspect / viewAspect, 1f, viewW / 2f, viewH / 2f)
        }
        texture.setTransform(matrix)
    }

    private fun loadVideo(texture: TextureView, photo: Photo, progress: View) {
        texture.tag = photo.path
        io.execute {
            try {
                val file = ensureVideoFile(photo.path)
                main.post {
                    if (texture.tag != photo.path) return@post
                    if (screen != Screen.VIEWER) return@post
                    if (photos.getOrNull(viewerIndex)?.path != photo.path) return@post
                    fun startWith(surfaceTexture: SurfaceTexture) {
                        if (texture.tag != photo.path || screen != Screen.VIEWER) return
                        stopVideoKeepingControls()
                        val player = MediaPlayer()
                        activePlayer = player
                        try {
                            player.setSurface(Surface(surfaceTexture))
                            player.setDataSource(file.absolutePath)
                            player.setOnPreparedListener { mp ->
                                progress.visibility = View.GONE
                                applyVideoTransform(texture, mp.videoWidth, mp.videoHeight)
                                videoSeek?.max = mp.duration.coerceAtLeast(0)
                                mp.start()
                                main.removeCallbacks(videoTick)
                                main.post(videoTick)
                                updateVideoUi()
                                // Reproduciendo: cuadro y controles se
                                // ocultan solos a los 2 segundos.
                                setViewerChromeVisible(true)
                            }
                            player.setOnVideoSizeChangedListener { mp, w, h ->
                                applyVideoTransform(texture, w, h)
                            }
                            player.setOnCompletionListener {
                                // Terminó (pausado): controles visibles.
                                setViewerChromeVisible(true, scheduleAutoHide = false)
                                updateVideoUi()
                            }
                            player.setOnErrorListener { _, what, extra ->
                                progress.visibility = View.GONE
                                setViewerChromeVisible(true, scheduleAutoHide = false)
                                AlertDialog.Builder(this)
                                    .setTitle("No se pudo reproducir el video")
                                    .setMessage("El formato o códec de «${photo.name}» no lo puede decodificar esta tablet (error $what/$extra). Puedes usar Compartir para abrirlo en otro reproductor, o atrás para volver a la carpeta.")
                                    .setPositiveButton("Entendido", null)
                                    .show()
                                true
                            }
                            player.prepareAsync()
                        } catch (e: Exception) {
                            progress.visibility = View.GONE
                            Toast.makeText(this,
                                "No se pudo reproducir este video: ${e.message ?: "error desconocido"}",
                                Toast.LENGTH_LONG).show()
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
                                activePlayer?.let { applyVideoTransform(texture, it.videoWidth, it.videoHeight) }
                            }
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                pauseVideo()
                                return true
                            }
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                }
            } catch (e: Exception) {
                main.post {
                    progress.visibility = View.GONE
                    Toast.makeText(this, "No se pudo descargar el video: ${friendly(e)}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Libera el reproductor sin perder las referencias a los controles visibles. */
    private fun stopVideoKeepingControls() {
        main.removeCallbacks(videoTick)
        try { activePlayer?.pause() } catch (_: Exception) {}
        try { activePlayer?.stop() } catch (_: Exception) {}
        try { activePlayer?.release() } catch (_: Exception) {}
        activePlayer = null
    }

    /** Video en caché local; se descarga una vez en streaming y se reutiliza. */
    private fun ensureVideoFile(path: String): File {
        val file = videoCacheFile(path)
        if (file.exists() && file.length() > 0) return file
        val cfg = loadConfig() ?: throw IllegalStateException("No hay configuración guardada")
        SmbRepo.downloadTo(cfg, path, file)
        return file
    }

    private fun sharePhoto(photo: Photo, progress: View) {
        val cfg = loadConfig() ?: return
        progress.visibility = View.VISIBLE
        io.execute {
            try {
                val dir = File(cacheDir, "shared").apply { mkdirs() }
                val out = File(dir, photo.name)
                SmbRepo.downloadTo(cfg, photo.path, out)
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", out)
                val ext = photo.name.substringAfterLast('.', "").lowercase()
                val mime = when (ext) {
                    "png" -> "image/png"; "webp" -> "image/webp"; "gif" -> "image/gif"
                    "bmp" -> "image/bmp"; "heic" -> "image/heic"; "heif" -> "image/heif"
                    "mp4" -> "video/mp4"; "mov" -> "video/quicktime"
                    "mkv" -> "video/x-matroska"; "webm" -> "video/webm"; "3gp" -> "video/3gpp"
                    else -> "image/jpeg"
                }
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                main.post {
                    progress.visibility = View.GONE
                    startActivity(Intent.createChooser(intent, "Compartir"))
                }
            } catch (e: Exception) {
                main.post {
                    progress.visibility = View.GONE
                    Toast.makeText(this, "No se pudo compartir: ${friendly(e)}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun confirmDelete(photo: Photo, progress: View) {
        AlertDialog.Builder(this)
            .setTitle(if (isVideo(photo.name)) "Borrar video" else "Borrar foto")
            .setMessage("Se borrará \"${photo.name}\" del servidor. Esta acción no se puede deshacer.\n\n¿Seguro que quieres borrarla?")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Borrar") { _, _ -> deletePhoto(photo, progress) }
            .show()
    }

    private fun deletePhoto(photo: Photo, progress: View) {
        stopVideo()
        val cfg = loadConfig() ?: return
        progress.visibility = View.VISIBLE
        io.execute {
            try {
                SmbRepo.delete(cfg, photo.path)
                deleteLocalCaches(photo.path)
                main.post {
                    progress.visibility = View.GONE
                    memCache.remove("t:${photo.path}")
                    val idx = viewerIndex
                    photos = photos.filter { it.path != photo.path }
                    currentAlbum?.let { a ->
                        currentAlbum = a.copy(count = maxOf(0, a.count - 1))
                    }
                    albums = emptyList()
                    Toast.makeText(this, if (isVideo(photo.name)) "Video borrado" else "Foto borrada", Toast.LENGTH_SHORT).show()
                    if (photos.isEmpty()) showGrid(currentAlbum!!, reload = false)
                    else showViewer(minOf(idx, photos.size - 1))
                }
            } catch (e: Exception) {
                main.post {
                    progress.visibility = View.GONE
                    Toast.makeText(this, "No se pudo borrar: ${friendly(e)}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // ---------- imágenes y caché ----------

    private fun cacheFile(kind: String, path: String): File {
        val cfg = loadConfig()
        val raw = "${cfg?.host}/${cfg?.share}/$path"
        val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val dir = File(filesDir, kind).apply { mkdirs() }
        return File(dir, "$hash.jpg")
    }

    private fun videoCacheFile(path: String): File {
        val cfg = loadConfig()
        val raw = "${cfg?.host}/${cfg?.share}/$path"
        val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val ext = path.substringAfterLast('.', "mp4").lowercase()
        val dir = File(filesDir, "videos").apply { mkdirs() }
        return File(dir, "$hash.$ext")
    }

    private fun deleteLocalCaches(path: String) {
        try { cacheFile("thumbs", path).delete() } catch (_: Exception) {}
        try { cacheFile("full", path).delete() } catch (_: Exception) {}
        try { videoCacheFile(path).delete() } catch (_: Exception) {}
    }

    /** Miniatura de video: frame del archivo en caché, guardado como las de fotos. */
    private fun videoThumb(path: String): Bitmap? {
        val file = ensureVideoFile(path)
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

    private fun loadThumb(target: ImageView, path: String) {
        target.tag = path
        val desiredAlpha = target.alpha
        memCache.get("t:$path")?.let {
            target.setPadding(0, 0, 0, 0)
            target.scaleType = ImageView.ScaleType.CENTER_CROP
            target.setImageBitmap(it); return
        }
        io.execute {
            try {
                val file = cacheFile("thumbs", path)
                val bmp = if (file.exists()) {
                    BitmapFactory.decodeFile(file.absolutePath)
                } else {
                    if (target.tag != path) return@execute
                    val cfg = loadConfig() ?: return@execute
                    val decoded = if (isVideo(path)) videoThumb(path) ?: return@execute
                        else decodeSampled(SmbRepo.readBytes(cfg, path), 360) ?: return@execute
                    FileOutputStream(file).use { decoded.compress(Bitmap.CompressFormat.JPEG, 82, it) }
                    decoded
                }
                if (bmp != null) {
                    memCache.put("t:$path", bmp)
                    main.post {
                        if (target.tag == path) {
                            target.setPadding(0, 0, 0, 0)
                            target.scaleType = ImageView.ScaleType.CENTER_CROP
                            target.alpha = 0f
                            target.setImageBitmap(bmp)
                            target.animate().cancel()
                            target.animate().alpha(desiredAlpha).setDuration(250)
                                .setInterpolator(fadeInterpolator).start()
                        }
                    }
                }
            } catch (_: Exception) {
                // miniatura fallida: queda el fondo gris, sin tumbar la galería
            }
        }
    }

    private fun loadFull(target: ZoomImageView, path: String, progress: View? = null) {
        target.tag = path
        io.execute {
            try {
                val file = cacheFile("full", path)
                val bmp = if (file.exists()) {
                    BitmapFactory.decodeFile(file.absolutePath)
                } else {
                    val cfg = loadConfig()
                        ?: throw IllegalStateException("No hay configuración guardada")
                    val decoded = decodeSampled(SmbRepo.readBytes(cfg, path), 2048)
                        ?: throw IllegalStateException("No se pudo decodificar la imagen")
                    FileOutputStream(file).use { decoded.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                    decoded
                }
                main.post {
                    progress?.visibility = View.GONE
                    if (bmp != null && target.tag == path) target.showBitmap(bmp)
                    else if (bmp == null) Toast.makeText(
                        this, "No se pudo abrir la foto: archivo dañado o formato no soportado",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                main.post {
                    progress?.visibility = View.GONE
                    Toast.makeText(this, "No se pudo abrir la foto: ${friendly(e)}", Toast.LENGTH_LONG).show()
                }
            }
        }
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
            val rotation = when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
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

    // ---------- utilidades de UI ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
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

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radiusDp).toFloat()
    }
    private fun semibold(): Typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    private fun medium(): Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private fun title(text: String, size: Float) = TextView(this).apply {
        this.text = text; setTextColor(textMain); textSize = size
        typeface = semibold()
        letterSpacing = -0.01f
    }
    private fun subtitle(text: String) = TextView(this).apply {
        this.text = text; setTextColor(textDim); textSize = 15f
        typeface = medium()
    }
    /** Crossfade corto entre pantallas (vistas clásicas, sin Compose). */
    private fun setContentAnimated(view: View) {
        view.alpha = 0f
        setContentView(view)
        view.animate().alpha(1f).setDuration(225)
            .setInterpolator(fadeInterpolator).start()
    }
    private fun clipRounded(view: View, radiusDp: Int) {
        val radius = dp(radiusDp).toFloat()
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, radius)
            }
        }
        view.clipToOutline = true
    }
    private fun topScrim(): View = View(this).apply {
        isClickable = false
        background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.argb(165, 15, 15, 18), Color.TRANSPARENT)
        )
    }
    private fun refreshPill(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        background = rounded(Color.argb(225, 26, 26, 32), 999)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        visibility = View.GONE
        addView(ProgressBar(this@MainActivity).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(accent)
        }, LinearLayout.LayoutParams(dp(18), dp(18)))
        addView(TextView(this@MainActivity).apply {
            text = "  Actualizando"
            setTextColor(textDim); textSize = 13f; typeface = medium()
        })
    }
    private fun albumSkeleton(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        repeat(6) {
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(surface, 20)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                layoutParams = LinearLayout.LayoutParams(-1, dp(88)).apply {
                    bottomMargin = dp(10)
                }
            }
            row.addView(SkeletonView(this@MainActivity, 12),
                LinearLayout.LayoutParams(dp(64), dp(64)))
            val lines = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), 0, dp(24), 0)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            lines.addView(SkeletonView(this@MainActivity, 6),
                LinearLayout.LayoutParams(-1, dp(16)))
            lines.addView(space(10))
            lines.addView(SkeletonView(this@MainActivity, 6),
                LinearLayout.LayoutParams(dp(110), dp(12)))
            row.addView(lines)
            addView(row)
        }
    }
    private fun gridSkeleton(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        val cell = (resources.displayMetrics.widthPixels - dp(12)) / 3
        repeat(5) {
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(-1, cell).apply {
                    bottomMargin = dp(3)
                }
            }
            repeat(3) { col ->
                row.addView(SkeletonView(this@MainActivity, 8),
                    LinearLayout.LayoutParams(0, -1, 1f).apply {
                        if (col < 2) rightMargin = dp(3)
                    })
            }
            addView(row)
        }
    }
    private fun emptyState(message: String, retry: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(32), dp(24), dp(32), dp(24))
            addView(EmptyIconView(this@MainActivity, accent),
                LinearLayout.LayoutParams(dp(72), dp(72)))
            addView(space(16))
            addView(TextView(this@MainActivity).apply {
                tag = "emptyMessage"
                text = message
                setTextColor(textDim); textSize = 16f; typeface = medium()
                gravity = Gravity.CENTER
            })
            addView(space(18))
            addView(primaryButton("Reintentar").apply {
                setOnClickListener { retry() }
            }, LinearLayout.LayoutParams(dp(180), -2))
        }
    private fun setEmptyMessage(state: View, message: String) {
        state.findViewWithTag<TextView>("emptyMessage")?.text = message
    }
    private fun space(h: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(-1, dp(h))
    }
    private fun spaceW(w: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(w), 1)
    }
    private fun field(label: String, value: String, password: Boolean = false): EditText {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // el EditText se devuelve envuelto vía tag no; mejor: el caller agrega el EditText directo
        return EditText(this).apply {
            hint = label
            setText(value)
            setTextColor(textMain); setHintTextColor(textDim)
            background = rounded(surface, 16)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
    }
    /** Solo el símbolo girando, sin texto que se corte. */
    private fun loadingOverlay(): FrameLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = rounded(Color.argb(225, 26, 26, 32), 20)
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        box.addView(ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(accent)
        },
            LinearLayout.LayoutParams(dp(56), dp(56)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        return FrameLayout(this).apply {
            setBackgroundColor(Color.argb(120, 0, 0, 0))
            visibility = View.GONE
            addView(box, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }
    }
    private fun actionButton(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text; setTextColor(textMain); textSize = 16f
        typeface = medium()
        background = rounded(surfaceAlt, 999)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        isAllCaps = false
        setOnClickListener { action() }
    }
    private fun primaryButton(text: String) = Button(this).apply {
        this.text = text; setTextColor(onAccent); textSize = 17f
        typeface = semibold()
        background = rounded(accent, 999)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        isAllCaps = false
    }
    private fun iconButton(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text; setTextColor(textMain); textSize = 22f
        setBackgroundColor(Color.TRANSPARENT)
        isAllCaps = false
        setOnClickListener { action() }
    }
    private fun overflowButton(action: (View) -> Unit) = ImageButton(this).apply {
        val size = dp(24)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = textMain }
        val radius = dp(2).toFloat()
        listOf(0.25f, 0.5f, 0.75f).forEach { fraction ->
            canvas.drawCircle(size / 2f, size * fraction, radius, paint)
        }
        setImageBitmap(bmp)
        contentDescription = "Más opciones"
        setBackgroundColor(Color.TRANSPARENT)
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        setOnClickListener { action(it) }
    }
    private fun header(text: String, actionLabel: String, action: () -> Unit): LinearLayout =
        header(text, iconButton(actionLabel, action))
    private fun header(text: String, actionView: View): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            val statusBar = resources.getIdentifier("status_bar_height", "dimen", "android")
                .takeIf { it > 0 }?.let { resources.getDimensionPixelSize(it) } ?: dp(24)
            setPadding(dp(16), statusBar + dp(16), dp(8), dp(4))
        }
        bar.addView(title(text, 26f).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        bar.addView(actionView)
        return bar
    }
}

class ZoomImageView(context: Context) : ImageView(context) {
    var onSwipeLeft: (() -> Unit)? = null
    var onSwipeRight: (() -> Unit)? = null
    var onSwipeDown: (() -> Unit)? = null
    var onTap: (() -> Unit)? = null
    private val matrix = Matrix()
    private var bmp: Bitmap? = null
    private var baseScale = 1f
    private var scaleFactor = 1f
    private var lastX = 0f; private var lastY = 0f
    private var downX = 0f; private var downY = 0f

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val target = (scaleFactor * detector.scaleFactor).coerceIn(1f, 5f)
                val factor = target / scaleFactor
                scaleFactor = target
                matrix.postScale(factor, factor, detector.focusX, detector.focusY)
                imageMatrix = matrix
                return true
            }
        })
    private val gestureDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onTap?.invoke()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (scaleFactor > 1.1f) fit()
                else {
                    scaleFactor = 2.5f
                    matrix.postScale(2.5f, 2.5f, e.x, e.y)
                    imageMatrix = matrix
                }
                return true
            }
        })

    init { scaleType = ScaleType.MATRIX; setBackgroundColor(Color.BLACK) }

    fun showBitmap(bitmap: Bitmap) {
        bmp = bitmap
        setImageBitmap(bitmap)
        fit()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fit()
    }

    private fun fit() {
        val b = bmp ?: return
        if (width == 0 || height == 0) return
        baseScale = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
        scaleFactor = 1f
        matrix.reset()
        matrix.postScale(baseScale, baseScale)
        matrix.postTranslate(
            (width - b.width * baseScale) / 2f,
            (height - b.height * baseScale) / 2f
        )
        imageMatrix = matrix
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y; lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (scaleFactor > 1.05f && event.pointerCount == 1) {
                    matrix.postTranslate(event.x - lastX, event.y - lastY)
                    imageMatrix = matrix
                }
                lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_UP -> {
                val dx = event.x - downX
                val dy = event.y - downY
                if (scaleFactor <= 1.05f && dy > 140 && dy > kotlin.math.abs(dx) * 1.5f) {
                    onSwipeDown?.invoke()
                } else if (scaleFactor <= 1.05f && kotlin.math.abs(dx) > 120 && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f) {
                    if (dx < 0) onSwipeLeft?.invoke() else onSwipeRight?.invoke()
                }
            }
        }
        return true
    }
}

/** Icono de play/pausa dibujado (triángulo / dos barras), sin emoji. */
class PlayPauseIconView(context: Context) : View(context) {
    var playing: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        setShadowLayer(6f, 0f, 2f, Color.BLACK)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = paddingLeft.toFloat()
        val top = paddingTop.toFloat()
        val right = (width - paddingRight).toFloat()
        val bottom = (height - paddingBottom).toFloat()
        val w = right - left
        val h = bottom - top
        if (w <= 0f || h <= 0f) return
        if (playing) {
            // Dos barras verticales.
            val barW = w * 0.30f
            canvas.drawRect(left, top, left + barW, bottom, paint)
            canvas.drawRect(right - barW, top, right, bottom, paint)
        } else {
            // Triángulo de play, ligeramente corrido a la derecha
            // para que se vea centrado ópticamente.
            val path = Path().apply {
                moveTo(left + w * 0.12f, top)
                lineTo(left + w * 0.12f, bottom)
                lineTo(right, top + h / 2f)
                close()
            }
            canvas.drawPath(path, paint)
        }
    }
}

/** Bloque skeleton con brillo que pasa de izquierda a derecha. */
class SkeletonView(context: Context, private val radiusDp: Int) : View(context) {
    private var progress = 0f
    private var animator: ObjectAnimator? = null
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22222B")
    }
    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator?.cancel()
        animator = ObjectAnimator.ofFloat(this, "shimmerProgress", 0f, 1f).apply {
            duration = 1400
            repeatCount = ObjectAnimator.INFINITE
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    fun setShimmerProgress(value: Float) {
        progress = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = radiusDp * resources.displayMetrics.density
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, basePaint)
        val band = width * 0.55f
        val startX = -band + progress * (width + band * 2)
        shinePaint.shader = LinearGradient(
            startX, 0f, startX + band, 0f,
            intArrayOf(Color.TRANSPARENT, Color.argb(42, 255, 255, 255), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, shinePaint)
    }
}

/** Icono de estado vacío de trazo fino: montañas y sol. */
class EmptyIconView(context: Context, accentColor: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentColor
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val inset = w * 0.08f
        canvas.drawRoundRect(inset, inset, w - inset, h - inset, w * 0.14f, w * 0.14f, paint)
        canvas.drawCircle(w * 0.68f, h * 0.32f, w * 0.07f, paint)
        val path = Path().apply {
            moveTo(w * 0.16f, h * 0.78f)
            lineTo(w * 0.40f, h * 0.50f)
            lineTo(w * 0.56f, h * 0.66f)
            lineTo(w * 0.68f, h * 0.55f)
            lineTo(w * 0.84f, h * 0.78f)
        }
        canvas.drawPath(path, paint)
    }
}
