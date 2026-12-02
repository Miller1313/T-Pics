package com.miller.tpics.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.miller.tpics.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class UploadItem(
    val id: String,
    val uri: String,
    val name: String,
    val size: Long,
    val isVideo: Boolean,
    val mime: String,
    val date: Long,
    val w: Int,
    val h: Int,
    val dur: Long,
    val tags: List<String>,
    val auto: Boolean = false,      // vino del respaldo automático
    val folder: String = "",        // carpeta de origen
    val suggest: Boolean = false,   // proponer etiquetas después de subir
    val status: String = QUEUED,
    val progress: Float = 0f,
    val error: String = "",
    // Lo ya subido, para continuar donde quedó si se corta (no se repite desde cero).
    val hash: String = "",
    val total: Long = 0,
    val thumbRef: String = "",
    val partRefs: List<String> = emptyList(),
    // Reintentos automáticos ante fallos pasajeros.
    val attempts: Int = 0,
    val retryAt: Long = 0,
) {
    val waitingRetry: Boolean get() = status == QUEUED && attempts > 0

    companion object {
        const val QUEUED = "queued"
        const val RUNNING = "running"
        const val DONE = "done"
        const val DUPLICATE = "dup"
        const val ERROR = "error"
    }
}

/** Cola de subida. Sobrevive a cerrar la app y sigue en segundo plano. */
object UploadQueue {
    const val PART_SIZE = 18 * 1024 * 1024
    const val MAX_FILE = 400L * 1024 * 1024
    const val CHANNEL = "uploads"
    private const val WORK = "uploads"

    val items = MutableStateFlow<List<UploadItem>>(emptyList())
    private lateinit var appContext: Context
    private var owner = ""

    fun init(ctx: Context) {
        appContext = ctx.applicationContext
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Subidas", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun file() = File(appContext.filesDir, "queue_$owner.json")

    private fun strings(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        return (0 until a.length()).map { a.getString(it) }
    }

    /** @param kick si es true, retoma la subida pendiente (al abrir la app). El propio trabajo de subida usa false. */
    fun open(uid: String, kick: Boolean = true) {
        if (owner == uid) {
            if (kick && items.value.any { it.status == UploadItem.QUEUED }) start()
            return
        }
        owner = uid
        val list = ArrayList<UploadItem>()
        runCatching {
            val f = file()
            if (f.exists()) {
                val a = JSONArray(f.readText())
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    var status = o.optString("status", UploadItem.QUEUED)
                    if (status == UploadItem.RUNNING) status = UploadItem.QUEUED
                    list.add(
                        UploadItem(
                            id = o.getString("id"), uri = o.getString("uri"), name = o.optString("name"),
                            size = o.optLong("size"), isVideo = o.optBoolean("video"), mime = o.optString("mime"),
                            date = o.optLong("date"), w = o.optInt("w"), h = o.optInt("h"), dur = o.optLong("dur"),
                            tags = strings(o.optJSONArray("tags")), auto = o.optBoolean("auto"), folder = o.optString("folder"),
                            suggest = o.optBoolean("suggest"), status = status, error = o.optString("error"),
                            hash = o.optString("hash"), total = o.optLong("total"), thumbRef = o.optString("thumb"),
                            partRefs = strings(o.optJSONArray("parts")), attempts = o.optInt("attempts"),
                            retryAt = o.optLong("retryAt"),
                        )
                    )
                }
            }
        }
        items.value = list
        if (kick && list.any { it.status == UploadItem.QUEUED }) start()
    }

    fun close() {
        WorkManager.getInstance(appContext).cancelUniqueWork(WORK)
        owner = ""
        items.value = emptyList()
    }

    @Synchronized
    private fun persist() {
        if (owner.isEmpty()) return
        runCatching {
            val a = JSONArray()
            items.value.forEach { i ->
                a.put(
                    JSONObject().put("id", i.id).put("uri", i.uri).put("name", i.name).put("size", i.size)
                        .put("video", i.isVideo).put("mime", i.mime).put("date", i.date).put("w", i.w)
                        .put("h", i.h).put("dur", i.dur).put("tags", JSONArray(i.tags))
                        .put("auto", i.auto).put("folder", i.folder).put("suggest", i.suggest)
                        .put("status", i.status).put("error", i.error)
                        .put("hash", i.hash).put("total", i.total).put("thumb", i.thumbRef)
                        .put("parts", JSONArray(i.partRefs)).put("attempts", i.attempts).put("retryAt", i.retryAt)
                )
            }
            val tmp = File(appContext.filesDir, "queue_$owner.tmp")
            tmp.writeText(a.toString())
            tmp.renameTo(file())
        }
    }

    @Synchronized
    fun set(id: String, save: Boolean = true, change: (UploadItem) -> UploadItem) {
        items.value = items.value.map { if (it.id == id) change(it) else it }
        if (save) persist()
    }

    fun get(id: String): UploadItem? = items.value.firstOrNull { it.id == id }

    fun enqueue(
        list: List<LocalItem>,
        tags: List<String>,
        auto: Boolean = false,
        folder: String = "",
        suggest: Boolean = false,
    ) {
        if (list.isEmpty()) return
        val waiting = items.value.filter { it.status == UploadItem.QUEUED || it.status == UploadItem.RUNNING }
            .map { it.uri }.toHashSet()
        val fresh = list.filter { it.uri.toString() !in waiting }.map {
            UploadItem(
                id = newId(), uri = it.uri.toString(), name = it.name, size = it.size, isVideo = it.isVideo,
                mime = it.mime, date = it.date, w = it.w, h = it.h, dur = it.duration, tags = tags,
                auto = auto, folder = folder.ifEmpty { it.bucketName }, suggest = suggest,
            )
        }
        synchronized(this) {
            items.value = items.value + fresh
            persist()
        }
        start()
    }

    /** Reintenta ya mismo lo que falló o estaba esperando su próximo intento. */
    fun retryFailed() {
        synchronized(this) {
            items.value = items.value.map {
                if (it.status == UploadItem.ERROR || it.waitingRetry) {
                    it.copy(status = UploadItem.QUEUED, error = "", progress = 0f, attempts = 0, retryAt = 0)
                } else it
            }
            persist()
        }
        start(now = true)
    }

    fun clearFinished() {
        synchronized(this) {
            items.value = items.value.filter {
                it.status == UploadItem.QUEUED || it.status == UploadItem.RUNNING
            }
            persist()
        }
    }

    /** El próximo archivo listo para subir (los que esperan reintento se saltan hasta su hora). */
    fun next(): UploadItem? {
        val now = System.currentTimeMillis()
        return items.value.firstOrNull { it.status == UploadItem.QUEUED && it.retryAt <= now }
    }

    val pending: Int get() = items.value.count { it.status == UploadItem.QUEUED || it.status == UploadItem.RUNNING }

    /** Milisegundos hasta que algún archivo en espera pueda reintentarse; null si no queda nada. */
    fun nextRetryIn(): Long? {
        val now = System.currentTimeMillis()
        return items.value.filter { it.status == UploadItem.QUEUED }.minOfOrNull { (it.retryAt - now).coerceAtLeast(0) }
    }

    /**
     * Pone a trabajar la subida en segundo plano.
     * Si ya está subiendo, no la interrumpe; si estaba esperando un reintento y [now] es true, arranca ya.
     */
    fun start(now: Boolean = false, delayMs: Long = 0) {
        val wm = WorkManager.getInstance(appContext)
        Store.scope.launch(Dispatchers.IO) {
            val running = runCatching {
                wm.getWorkInfosForUniqueWork(WORK).get().any { it.state == WorkInfo.State.RUNNING }
            }.getOrDefault(false)
            val req = request(delayMs)
            val policy = when {
                // Si ya está subiendo, se encadena otra vuelta detrás para no perder lo recién agregado.
                running -> ExistingWorkPolicy.APPEND_OR_REPLACE
                now || delayMs == 0L -> ExistingWorkPolicy.REPLACE
                else -> ExistingWorkPolicy.KEEP
            }
            wm.enqueueUniqueWork(WORK, policy, req)
        }
    }

    private fun request(delayMs: Long) = OneTimeWorkRequestBuilder<UploadWorker>()
        .setConstraints(
            Constraints.Builder()
                .setRequiredNetworkType(if (Prefs.wifiOnly.value) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
        )
        .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
        .apply { if (delayMs > 0) setInitialDelay(delayMs, TimeUnit.MILLISECONDS) }
        .build()

    /** Desde el propio trabajo de subida: deja programada la próxima vuelta para los reintentos pendientes. */
    fun scheduleNext(delayMs: Long) {
        WorkManager.getInstance(appContext)
            .enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request(delayMs))
    }
}

/** Errores que no se arreglan reintentando: el archivo ya no existe, es muy grande, la cuenta no está activa… */
private fun isPermanent(e: Throwable): Boolean = when (e) {
    is java.io.FileNotFoundException, is SecurityException, is IllegalStateException, is AuthError -> true
    is HttpError -> e.code in listOf(400, 402, 403, 404, 413)
    else -> false
}

private fun backoffFor(attempts: Int): Long = when (attempts) {
    1 -> 20_000L
    2 -> 60_000L
    3 -> 3 * 60_000L
    4 -> 10 * 60_000L
    else -> 30 * 60_000L
}

private fun hasInternet(ctx: Context): Boolean {
    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

class UploadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    private fun notification(text: String, done: Int, total: Int): Notification =
        NotificationCompat.Builder(applicationContext, UploadQueue.CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("T-Pics · respaldando")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total.coerceAtLeast(1), done, total == 0)
            .build()

    private fun info(text: String, done: Int, total: Int): ForegroundInfo {
        val n = notification(text, done, total)
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(41, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(41, n)
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = info("Preparando…", 0, 0)

    override suspend fun doWork(): Result {
        // Si Android reinició la app en segundo plano, primero se carga lo ya respaldado.
        if (!ensureOpen(kick = false)) return Result.success()
        runCatching { setForeground(info("Preparando…", 0, 0)) }
        var done = 0
        while (true) {
            val item = UploadQueue.next() ?: break
            val total = done + UploadQueue.pending
            runCatching { setForeground(info(item.name, done, total)) }
            UploadQueue.set(item.id) { it.copy(status = UploadItem.RUNNING, progress = 0f) }
            try {
                val newId = uploadOne(item.id)
                UploadQueue.set(item.id) {
                    it.copy(
                        status = if (newId == null) UploadItem.DUPLICATE else UploadItem.DONE,
                        progress = 1f, error = "", partRefs = emptyList(), attempts = 0, retryAt = 0,
                    )
                }
            } catch (e: CancellationException) {
                // Android detuvo el trabajo (batería, cambio de red, límite de tiempo): no es un error.
                // Se guarda lo avanzado y sigue en la próxima vuelta.
                UploadQueue.set(item.id) { it.copy(status = UploadItem.QUEUED, progress = 0f) }
                throw e
            } catch (e: Exception) {
                when {
                    isPermanent(e) -> UploadQueue.set(item.id) {
                        it.copy(status = UploadItem.ERROR, error = e.friendly(), progress = 0f)
                    }
                    e is java.io.IOException && !hasInternet(applicationContext) -> {
                        // Sin internet: se espera a que vuelva la conexión, sin gastar intentos.
                        UploadQueue.set(item.id) { it.copy(status = UploadItem.QUEUED, progress = 0f, error = "Esperando conexión") }
                        return Result.retry()
                    }
                    else -> UploadQueue.set(item.id) {
                        // Fallo pasajero (servidor o Telegram): se reintenta solo, más tarde, sin frenar la cola.
                        val n = it.attempts + 1
                        it.copy(
                            status = UploadItem.QUEUED, progress = 0f, error = e.friendly(),
                            attempts = n, retryAt = System.currentTimeMillis() + backoffFor(n),
                        )
                    }
                }
            }
            done++
        }
        val wait = UploadQueue.nextRetryIn() ?: return Result.success()
        // Quedan archivos esperando su reintento: se programa la próxima vuelta.
        UploadQueue.scheduleNext(wait.coerceAtLeast(5_000))
        return Result.success()
    }

    /** Sube un trozo, con reintentos inmediatos ante fallos breves de red o del servidor. */
    private suspend fun sendPart(bytes: ByteArray, length: Int, name: String): String {
        var attempt = 0
        var freshToken = false
        while (true) {
            try {
                return Api.upload(bytes, length, name, freshToken)
            } catch (e: HttpError) {
                attempt++
                when {
                    e.code == 429 && attempt <= 10 -> {
                        val wait = runCatching { JSONObject(e.body).optLong("retryAfter", 5) }.getOrDefault(5L)
                        delay((wait + 1) * 1000)
                    }
                    e.code == 401 && !freshToken -> freshToken = true
                    (e.code >= 500 || e.code == 408) && attempt <= 4 -> delay(3000L * (1 shl (attempt - 1)))
                    else -> throw e
                }
            } catch (e: java.io.IOException) {
                attempt++
                if (attempt > 3 || !hasInternet(applicationContext)) throw e
                delay(3000L * attempt)
            }
        }
    }

    private fun readFull(input: InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return n
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        val scratch = ByteArray(256 * 1024)
        while (left > 0) {
            val s = input.skip(left)
            if (s > 0) { left -= s; continue }
            val r = input.read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
            if (r < 0) throw IllegalStateException("El archivo cambió mientras se subía")
            left -= r
        }
    }

    /** Guarda el registro en la nube, reintentando si la base de datos no responde. */
    private suspend fun saveRecord(media: Media) {
        var attempt = 0
        while (true) {
            try {
                Store.saveNew(media)
                return
            } catch (e: HttpError) {
                attempt++
                if (e.code < 500 || attempt > 4) throw e
                delay(2000L * attempt)
            } catch (e: java.io.IOException) {
                attempt++
                if (attempt > 3) throw e
                delay(3000L * attempt)
            }
        }
    }

    /** @return el id de la foto nueva, o null si ya estaba respaldada (no se subió de nuevo). */
    private suspend fun uploadOne(itemId: String): String? = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        var item = UploadQueue.get(itemId) ?: return@withContext null
        val uri = Uri.parse(item.uri)
        val resolver = ctx.contentResolver

        // 1) Huella del contenido, para no subir dos veces el mismo archivo (se calcula una sola vez).
        if (item.hash.isEmpty() || item.total <= 0) {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            (resolver.openInputStream(uri) ?: throw java.io.FileNotFoundException("El archivo ya no existe")).use { input ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    digest.update(buf, 0, r)
                    total += r
                }
            }
            if (total == 0L) throw IllegalStateException("Archivo vacío")
            if (total > UploadQueue.MAX_FILE) throw IllegalStateException("Supera el máximo de 400 MB")
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            UploadQueue.set(itemId) { it.copy(hash = hash, total = total, partRefs = emptyList()) }
            item = UploadQueue.get(itemId) ?: return@withContext null
        }
        val total = item.total
        val hash = item.hash

        Store.backedHashes[hash]?.let { existing ->
            if (item.tags.isNotEmpty()) Store.addTags(listOf(existing), item.tags)
            return@withContext null
        }

        // 2) Miniatura (se reutiliza si ya se había subido en un intento anterior)
        val thumbBytes = Thumbs.fromUri(ctx, uri, item.isVideo)
        var thumbRef = item.thumbRef
        if (thumbRef.isEmpty() && thumbBytes != null) {
            thumbRef = sendPart(thumbBytes, thumbBytes.size, "mini_${item.name}.jpg")
            UploadQueue.set(itemId) { it.copy(thumbRef = thumbRef) }
        }

        // 3) Archivo original, en trozos si es grande. Si se cortó antes, sigue desde el trozo pendiente.
        val refs = ArrayList(item.partRefs)
        val parts = ((total + UploadQueue.PART_SIZE - 1) / UploadQueue.PART_SIZE).toInt()
        UploadQueue.set(itemId, save = false) { it.copy(progress = 0.05f + 0.95f * refs.size / parts) }
        if (refs.size < parts) {
            (resolver.openInputStream(uri) ?: throw java.io.FileNotFoundException("El archivo ya no existe")).use { input ->
                skipFully(input, refs.size.toLong() * UploadQueue.PART_SIZE)
                val buf = ByteArray(minOf(total, UploadQueue.PART_SIZE.toLong()).toInt())
                while (refs.size < parts) {
                    val n = readFull(input, buf)
                    if (n <= 0) throw IllegalStateException("El archivo cambió mientras se subía")
                    val partName = if (parts == 1) item.name else "${item.name}.part${refs.size + 1}"
                    refs.add(sendPart(buf, n, partName))
                    val saved = ArrayList(refs)
                    UploadQueue.set(itemId) {
                        it.copy(partRefs = saved, progress = 0.05f + 0.95f * saved.size / parts)
                    }
                }
            }
        }

        // 4) Registro en la nube. El id es el de la subida, así un reintento no crea duplicados.
        val media = Media(
            id = itemId,
            ref = if (refs.size == 1) refs[0] else "",
            parts = if (refs.size > 1) refs else emptyList(),
            partSize = if (refs.size > 1) UploadQueue.PART_SIZE.toLong() else 0,
            thumb = thumbRef,
            kind = if (item.isVideo) "v" else "i",
            name = item.name,
            mime = item.mime,
            size = total,
            date = if (item.date > 0) item.date else System.currentTimeMillis(),
            w = item.w,
            h = item.h,
            dur = item.dur,
            tags = item.tags,
            hash = hash,
            updated = System.currentTimeMillis(),
        )
        saveRecord(media)

        // 5) Etiquetas sugeridas: la foto ya está a salvo; las etiquetas esperan tu aprobación.
        if (item.suggest) {
            val labels = runCatching { Labeler.suggest(ctx, uri, item, thumbBytes) }.getOrDefault(emptyList())
            Suggestions.put(Suggestion(media.id, item.folder, labels))
        }
        media.id
    }
}

/* ─────────────── Miniaturas para fotos antiguas (importadas) ─────────────── */

object ThumbBackfill {
    @Volatile private var running = false

    /** Crea miniaturas para fotos que no tienen, poco a poco, mientras la app está abierta. */
    suspend fun run(limit: Int = 40) {
        if (running || Store.apiUrl.value.isEmpty() || !Store.canUpload) return
        running = true
        try {
            val todo = Store.media.value
                .filter { it.thumb.isEmpty() && !it.isVideo && it.ref.isNotEmpty() && it.trashedAt == 0L }
                .take(limit)
            for (m in todo) {
                try {
                    val bytes = Api.bytes(Store.fileUrl(m.ref))
                    val thumb = Thumbs.fromBytes(bytes) ?: continue
                    val ref = Api.upload(thumb, thumb.size, "mini_${m.id}.jpg")
                    Store.setThumb(m.id, ref)
                    delay(1200)
                } catch (e: HttpError) {
                    if (e.code == 429 || e.code == 402) break
                } catch (_: Exception) {
                }
            }
        } finally {
            running = false
        }
    }
}
