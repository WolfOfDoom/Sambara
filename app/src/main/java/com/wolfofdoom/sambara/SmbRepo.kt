package com.wolfofdoom.sambara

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
import java.util.EnumSet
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
        // Cerrar una conexión muerta puede bloquear hasta el timeout:
        // se cierra en segundo plano y la reconexión no espera por ella.
        val oldShare = share; val oldSession = session
        val oldConnection = connection; val oldClient = client
        share = null; session = null; connection = null; client = null; key = ""
        lastSuccessAtMs = 0L
        if (oldShare != null || oldConnection != null) {
            Thread {
                try { oldShare?.close() } catch (_: Exception) {}
                try { oldSession?.close() } catch (_: Exception) {}
                try { oldConnection?.close() } catch (_: Exception) {}
                try { oldClient?.close() } catch (_: Exception) {}
            }.apply { isDaemon = true }.start()
        }
    }

    @Synchronized
    private fun ensure(cfg: SmbConfig): DiskShare {
        val k = listOf(cfg.host, cfg.share, cfg.user, cfg.password).joinToString("|")
        val current = share
        if (current != null && k == key) {
            val alive = try {
                current.isConnected && (connection?.isConnected ?: false)
            } catch (_: Exception) { false }
            // Aunque haya pasado un rato, si el share sigue conectado se
            // reutiliza: forzar reconexión por inactividad era lo que hacía
            // lenta la primera carga tras dejar la app quieta. Si la sesión
            // murió en silencio, la operación falla rápido (timeouts cortos)
            // y run() reconecta una vez de forma transparente.
            if (alive) return current
        }
        reset()
        val config = SmbjConfig.builder()
            .withTimeout(12, TimeUnit.SECONDS)
            .withSoTimeout(10, TimeUnit.SECONDS)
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
