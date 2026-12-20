package com.hhui.ai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

object TaskStore {
    private val states = ConcurrentHashMap<String, JSONObject>()
    private val persistLock = Any()
    @Volatile
    var listener: ((String) -> Unit)? = null

    fun put(context: Context, taskClientId: String, stateObj: JSONObject) {
        stateObj.put("taskClientId", taskClientId)
        stateObj.put("updatedAt", System.currentTimeMillis())
        states[taskClientId] = stateObj
        persist(context)
        listener?.invoke(stateObj.toString())
    }

    fun getAllJson(context: Context): String {
        if (states.isEmpty()) load(context)
        val arr = JSONArray()
        states.values.forEach { arr.put(it) }
        return arr.toString()
    }

    private fun persist(context: Context) {
        synchronized(persistLock) {
            try {
                val prefs = context.getSharedPreferences("hhui_tasks_v1", Context.MODE_PRIVATE)
                val arr = JSONArray()
                states.values
                    .sortedByDescending { it.optLong("updatedAt", 0L) }
                    .take(80)
                    .forEach { arr.put(it) }
                prefs.edit().putString("tasks", arr.toString()).apply()
            } catch (_: Exception) {}
        }
    }

    private fun load(context: Context) {
        try {
            val prefs = context.getSharedPreferences("hhui_tasks_v1", Context.MODE_PRIVATE)
            val raw = prefs.getString("tasks", null) ?: return
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val id = obj.optString("taskClientId", "")
                if (id.isNotEmpty()) states[id] = obj
            }
        } catch (_: Exception) {}
    }
}

class GenerationService : Service() {

    companion object {
        private const val CHANNEL_ID = "hhui_gen_channel"
        private const val NOTIF_ID = 1001
        private const val DONE_NOTIF_ID = 1002
        private const val EXTRA_TASK_ID = "task_client_id"
        private const val EXTRA_SPEC_FILE = "spec_file_path"

        fun enqueue(context: Context, taskClientId: String, specJson: String) {
            try {
                val safeId = taskClientId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
                val specFile = File(context.cacheDir, "hhui_spec_${safeId}.json")
                specFile.writeText(specJson, Charsets.UTF_8)
                val intent = Intent(context, GenerationService::class.java).apply {
                    putExtra(EXTRA_TASK_ID, taskClientId)
                    putExtra(EXTRA_SPEC_FILE, specFile.absolutePath)
                }
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                TaskStore.put(
                    context,
                    taskClientId,
                    JSONObject().apply {
                        put("status", "error")
                        put("error", "启动后台任务失败: ${e.message ?: e.javaClass.simpleName}")
                    }
                )
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeCount = AtomicInteger(0)
    private var wakeLock: PowerManager.WakeLock? = null

    private val apiDispatcher = Dispatcher().apply {
        maxRequests = 32
        maxRequestsPerHost = 6
    }

    private val client = OkHttpClient.Builder()
        .dispatcher(apiDispatcher)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // Dedicated image download client: 25s readTimeout detects stalled sockets without killing slow-but-alive streams
    private val downloadClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private fun reportRunningStatus(taskClientId: String, label: String) {
        updateProgressNotification(label)
        TaskStore.put(
            applicationContext,
            taskClientId,
            JSONObject().apply {
                put("status", "running")
                put("statusText", label)
            }
        )
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 10.0) String.format("%.1f MB", mb) else String.format("%.2f MB", mb)
    }

    private fun splitRequestedCount(total: Int, allowedN: List<Int>): List<Int> {
        val valid = allowedN.filter { it >= 1 }.sortedDescending().ifEmpty { listOf(1) }
        val chunks = mutableListOf<Int>()
        var remain = total.coerceIn(1, 10)
        while (remain > 0) {
            val pick = valid.firstOrNull { it <= remain } ?: 1
            chunks.add(pick)
            remain -= pick
        }
        return chunks
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val taskClientId = intent?.getStringExtra(EXTRA_TASK_ID)
        val specFilePath = intent?.getStringExtra(EXTRA_SPEC_FILE)

        startForegroundSafely("正在后台生成图片，切出应用不会中断…")

        if (taskClientId.isNullOrEmpty() || specFilePath.isNullOrEmpty()) {
            if (activeCount.get() <= 0) stopSelfSafely()
            return START_NOT_STICKY
        }

        acquireWakeLock()
        activeCount.incrementAndGet()

        scope.launch {
            val specFile = File(specFilePath)
            try {
                if (!specFile.exists()) {
                    throw IllegalStateException("任务参数缓存文件不存在，请重试")
                }
                val specText = specFile.readText(Charsets.UTF_8)
                runCatching { specFile.delete() }
                runGeneration(taskClientId, JSONObject(specText))
            } catch (e: Exception) {
                TaskStore.put(
                    applicationContext,
                    taskClientId,
                    JSONObject().apply {
                        put("status", "error")
                        put("error", e.message ?: "后台生成异常")
                    }
                )
            } finally {
                val left = activeCount.decrementAndGet()
                if (left <= 0) {
                    releaseWakeLock()
                    showDoneNotification()
                    stopSelfSafely()
                } else {
                    updateProgressNotification("还有 $left 个生图任务正在后台运行…")
                }
            }
        }

        return START_NOT_STICKY
    }

    private suspend fun runGeneration(taskClientId: String, spec: JSONObject) {
        val startTs = spec.optLong("startTs", System.currentTimeMillis())
        val base = spec.getString("base")
        val url = spec.getString("url")
        val headers = spec.optJSONObject("headers") ?: JSONObject()
        val bodyObj = spec.optJSONObject("body") ?: JSONObject()
        val isMultipart = spec.optBoolean("isMultipart", false)
        val refField = spec.optString("refField", "images")
        val outputFormat = spec.optString("outputFormat", "png")
        val modelId = spec.optString("modelId", "")
        val startDelayMs = spec.optLong("startDelayMs", 0L).coerceIn(0L, 10_000L)
        if (startDelayMs > 0L) {
            reportRunningStatus(taskClientId, "排队错峰提交中...")
            delay(startDelayMs)
        }

        TaskStore.put(
            applicationContext,
            taskClientId,
            JSONObject().apply {
                put("status", "running")
                put("statusText", "后台提交任务中...")
            }
        )

        data class RefFileData(val name: String, val mime: String, val bytes: ByteArray, val rawB64: String, val dataUrl: String)

        fun ensureSafeImageBytes(rawBytes: ByteArray, rawMime: String): Pair<ByteArray, String> {
            if (rawBytes.size <= 3_500_000) return Pair(rawBytes, rawMime)
            return try {
                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts)
                val maxEdge = maxOf(opts.outWidth, opts.outHeight)
                var sample = 1
                while (maxEdge / sample > 2048) sample *= 2
                val decOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = android.graphics.BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decOpts)
                if (bmp != null) {
                    val baos = java.io.ByteArrayOutputStream()
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, baos)
                    bmp.recycle()
                    Pair(baos.toByteArray(), "image/jpeg")
                } else {
                    Pair(rawBytes, rawMime)
                }
            } catch (_: Exception) {
                Pair(rawBytes, rawMime)
            }
        }

        val resolvedFiles = mutableListOf<RefFileData>()
        val files = spec.optJSONArray("files")
        if (files != null && files.length() > 0) {
            for (i in 0 until files.length()) {
                val f = files.getJSONObject(i)
                val localPath = f.optString("localPath", "")
                val b64 = f.optString("base64", "")
                val refUrl = f.optString("url", "")
                var mime = f.optString("mime", "image/jpeg").ifBlank { "image/jpeg" }
                val name = f.optString("name", "ref_$i.jpg").ifBlank { "ref_$i.jpg" }
                val rawBytes: ByteArray = when {
                    localPath.isNotEmpty() && File(localPath).exists() -> File(localPath).readBytes()
                    b64.isNotEmpty() -> Base64.decode(b64, Base64.DEFAULT)
                    refUrl.startsWith("http://") || refUrl.startsWith("https://") -> {
                        client.newCall(Request.Builder().url(refUrl).get().build()).execute().use { r ->
                            if (!r.isSuccessful) throw IllegalStateException("参考图下载失败 (HTTP ${r.code})")
                            val ct = r.header("Content-Type")?.substringBefore(";")?.trim()
                            if (!ct.isNullOrEmpty() && ct.startsWith("image/")) mime = ct
                            r.body?.bytes() ?: ByteArray(0)
                        }
                    }
                    else -> ByteArray(0)
                }
                if (rawBytes.isNotEmpty()) {
                    val (safeBytes, safeMime) = ensureSafeImageBytes(rawBytes, mime)
                    val cleanB64 = Base64.encodeToString(safeBytes, Base64.NO_WRAP)
                    resolvedFiles.add(RefFileData(name, safeMime, safeBytes, cleanB64, "data:$safeMime;base64,$cleanB64"))
                }
            }
            if (resolvedFiles.isEmpty()) {
                throw IllegalStateException("参考图读取为空，请重新选择图片")
            }
        }

        fun isPreSendConnectFailure(e: java.io.IOException, elapsedMs: Long): Boolean {
            if (e is java.net.ConnectException ||
                e is java.net.UnknownHostException ||
                e is java.net.NoRouteToHostException ||
                e is javax.net.ssl.SSLHandshakeException
            ) {
                return true
            }
            val msg = (e.message ?: "").lowercase()
            if (e is java.net.SocketTimeoutException) {
                return msg.contains("connect")
            }
            if (e is javax.net.ssl.SSLException && elapsedMs < 5000L) {
                return true
            }
            return elapsedMs < 4000L && (
                msg.contains("connection closed") ||
                msg.contains("reset") ||
                msg.contains("broken pipe") ||
                msg.contains("eof")
            )
        }

        suspend fun executeWithRetry(
            reqBuilder: Request.Builder,
            hasIdempotencyKey: Boolean = false
        ): Triple<Boolean, Int, String> {
            reqBuilder.header("Connection", "close")
            val builtReq = reqBuilder.build()
            var lastErr: Exception? = null
            for (attempt in 0..2) {
                val waitLabel = if (attempt == 0) "已发送请求，等待服务器出图中..." else "重连已发出，等待服务器出图中..."
                updateProgressNotification(waitLabel)
                TaskStore.put(
                    applicationContext,
                    taskClientId,
                    JSONObject().apply {
                        put("status", "running")
                        put("statusText", waitLabel)
                    }
                )
                val callStartMs = System.currentTimeMillis()
                try {
                    val result = client.newCall(builtReq).execute().use { resp ->
                        val retryAfterSec = resp.header("Retry-After")?.trim()?.toLongOrNull()
                        Triple(resp.isSuccessful, resp.code, resp.body?.string() ?: "") to retryAfterSec
                    }
                    val triple = result.first
                    val retryAfterSec = result.second
                    val code = triple.second
                    val isTransientHttp = (code == 429 || code == 502 || code == 503 || code == 529)
                    if (!triple.first && isTransientHttp && attempt < 2) {
                        val backoffMs = if (retryAfterSec != null && retryAfterSec in 1L..15L) {
                            retryAfterSec * 1000L
                        } else {
                            2000L * (attempt + 1)
                        }
                        val busyLabel = if (code == 429) {
                            "接口限流 (429)，${backoffMs / 1000}s 后重试 (${attempt + 1}/2)..."
                        } else {
                            "服务繁忙 ($code)，${backoffMs / 1000}s 后重试 (${attempt + 1}/2)..."
                        }
                        reportRunningStatus(taskClientId, busyLabel)
                        delay(backoffMs)
                        continue
                    }
                    return triple
                } catch (e: java.io.IOException) {
                    lastErr = e
                    val elapsedMs = System.currentTimeMillis() - callStartMs
                    val isPreSend = isPreSendConnectFailure(e, elapsedMs)
                    val canRetry = (attempt < 2) && (isPreSend || hasIdempotencyKey)
                    if (!canRetry) {
                        if (!isPreSend && !hasIdempotencyKey) {
                            throw IllegalStateException("等待服务器出图超时或连接中断（${e.message ?: "connection closed"}），为防重复扣费已停止自动重试，请手动确认或重试")
                        }
                        throw e
                    }
                    val retryLabel = if (isPreSend) {
                        "建连波动，自动重连中 (${attempt + 1}/2)..."
                    } else {
                        "网络波动，幂等重连中 (${attempt + 1}/2)..."
                    }
                    updateProgressNotification(retryLabel)
                    TaskStore.put(
                        applicationContext,
                        taskClientId,
                        JSONObject().apply {
                            put("status", "running")
                            put("statusText", retryLabel)
                        }
                    )
                    delay(1200L * (attempt + 1))
                }
            }
            throw (lastErr ?: java.io.IOException("网络连接已关闭，请重试"))
        }

        suspend fun executePost(mode: String): Triple<Boolean, Int, String> {
            val useMultipart = mode.startsWith("mp_")
            val rb = if (useMultipart) {
                val fieldName = when (mode) {
                    "mp_image" -> "image"
                    "mp_image_arr" -> "image[]"
                    else -> "images"
                }
                val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
                bodyObj.keys().forEach { k ->
                    if (k != "image" && k != "images" && k != "image_urls" && !bodyObj.isNull(k)) {
                        mb.addFormDataPart(k, bodyObj.get(k).toString())
                    }
                }
                resolvedFiles.forEach { rf ->
                    mb.addFormDataPart(fieldName, rf.name, rf.bytes.toRequestBody(rf.mime.toMediaType()))
                }
                mb.build()
            } else {
                val jsonCopy = JSONObject(bodyObj.toString())
                jsonCopy.remove("image")
                jsonCopy.remove("images")
                jsonCopy.remove("image_urls")
                if (resolvedFiles.isNotEmpty()) {
                    val useRawB64 = (mode == "json_raw_b64")
                    val arr = JSONArray()
                    resolvedFiles.forEach { arr.put(if (useRawB64) it.rawB64 else it.dataUrl) }
                    if (mode == "json_image_urls") {
                        jsonCopy.put("image_urls", arr)
                    } else {
                        jsonCopy.put("image", if (resolvedFiles.size == 1) arr.get(0) else arr)
                        jsonCopy.put("images", arr)
                    }
                }
                jsonCopy.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
            }
            val reqBuilder = Request.Builder().url(url).post(rb)
            headers.keys().forEach { k ->
                if (!useMultipart || !k.equals("Content-Type", ignoreCase = true)) {
                    reqBuilder.addHeader(k, headers.getString(k))
                }
            }
            return executeWithRetry(reqBuilder)
        }

        fun isImageFieldError(code: Int, text: String): Boolean {
            if (code !in listOf(400, 413, 415, 422)) return false
            val low = text.lowercase()
            return low.contains("input image") || low.contains("at least one") ||
                low.contains("missing image") || low.contains("multipart") ||
                low.contains("content-type") || low.contains("image is required") ||
                low.contains("invalid image") || low.contains("base64") ||
                low.contains("image_urls") || low.contains("unsupported") ||
                low.contains("unknown parameter") || low.contains("unexpected field") ||
                low.contains("must be") || low.contains("file")
        }

        val protocol = spec.optString("protocol", "soonstudio").lowercase()
        val isAgnesImage = (protocol == "agnes-image")
        val isAgnesVideo = (protocol == "agnes-video")
        val protoPrefs = applicationContext.getSharedPreferences("hhui_edit_proto_v1", Context.MODE_PRIVATE)

        // ===== Dedicated Agnes Video (2.5 / 2.5 Flash / 3.0 Preview) async create + /agnesapi poll =====
        if (isAgnesVideo) {
            reportRunningStatus(taskClientId, "正在提交 Agnes 视频生成任务...")
            val payload = JSONObject(bodyObj.toString())
            val isFlash25 = modelId.equals("agnes-video-2.5-flash", ignoreCase = true)
            val isV30 = modelId.equals("agnes-video-3.0-preview", ignoreCase = true)
            val vMode = if (isV30) "text" else payload.optString("mode", "text").lowercase()
            payload.put("mode", vMode)
            if (isFlash25) payload.put("size", "720P")
            when (vMode) {
                "text" -> {
                    payload.remove("first_frame"); payload.remove("last_frame")
                    payload.remove("images"); payload.remove("audios"); payload.remove("videos")
                }
                "keyframe" -> {
                    payload.remove("images"); payload.remove("audios"); payload.remove("videos")
                    if (!payload.has("first_frame") && resolvedFiles.isNotEmpty()) {
                        payload.put("first_frame", resolvedFiles[0].dataUrl)
                    }
                    if (!payload.has("last_frame") && resolvedFiles.size >= 2) {
                        payload.put("last_frame", resolvedFiles[1].dataUrl)
                    }
                }
                "reference" -> {
                    payload.remove("first_frame"); payload.remove("last_frame")
                    if (isFlash25) payload.remove("videos")
                    val maxImgs = if (isFlash25) 5 else 8
                    val imgArr = payload.optJSONArray("images") ?: JSONArray()
                    for (rf in resolvedFiles) {
                        if (imgArr.length() >= maxImgs) break
                        imgArr.put(rf.dataUrl)
                    }
                    if (imgArr.length() > 0) payload.put("images", imgArr) else payload.remove("images")
                }
            }
            val rb = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
            val reqBuilder = Request.Builder().url(url).post(rb)
            headers.keys().forEach { k ->
                reqBuilder.addHeader(k, headers.getString(k))
            }
            val (ok, code, text) = executeWithRetry(reqBuilder, hasIdempotencyKey = false)
            val postJson = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
            if (!ok) {
                val errMsg = postJson.optJSONObject("error")?.optString("message")?.takeIf { it.isNotEmpty() }
                    ?: postJson.optString("detail").takeIf { it.isNotEmpty() }
                    ?: postJson.optString("error_message").takeIf { it.isNotEmpty() }
                    ?: postJson.optString("message").takeIf { it.isNotEmpty() }
                    ?: if (code == 402) "账户余额不足 (402)" else "HTTP $code: ${text.take(180)}"
                throw IllegalStateException(errMsg)
            }

            var finalVideoUrl = postJson.optString("url").takeIf { it.startsWith("http") }
            val videoId = postJson.optString("video_id").takeIf { it.isNotEmpty() }
            if (finalVideoUrl.isNullOrEmpty()) {
                if (videoId.isNullOrEmpty()) {
                    throw IllegalStateException("未返回 video_id，无法查询视频结果")
                }
                val cleanBase = base.trimEnd('/').removeSuffix("/v1")
                val encodedVid = URLEncoder.encode(videoId, "UTF-8").replace("+", "%20")
                val encodedModel = URLEncoder.encode(modelId.ifBlank { "agnes-video-3.0-preview" }, "UTF-8").replace("+", "%20")
                // Official Agnes Video polling endpoint has NO /v1 prefix
                val pollUrl = "$cleanBase/agnesapi?video_id=$encodedVid&model_name=$encodedModel"
                var delayMs = if (isV30) 10_000L else 3_000L
                for (attempt in 1..360) {
                    val initProg = postJson.optInt("progress", 0)
                    if (attempt == 1) {
                        reportRunningStatus(taskClientId, "视频排队渲染中 (${initProg}%) · video_id 已保存")
                    }
                    delay(delayMs)
                    val getReq = Request.Builder()
                        .url(pollUrl)
                        .get()
                        .addHeader("Authorization", headers.optString("Authorization", ""))
                        .build()
                    val pollRes: Pair<Int, JSONObject> = try {
                        client.newCall(getReq).execute().use { r ->
                            val t = r.body?.string() ?: "{}"
                            val j = try { JSONObject(t) } catch (_: Exception) { JSONObject() }
                            r.code to j
                        }
                    } catch (_: Exception) {
                        reportRunningStatus(taskClientId, "查询网络波动，继续轮询同一视频 #$attempt...")
                        continue
                    }
                    val httpStatus = pollRes.first
                    val pollJson = pollRes.second
                    if (httpStatus == 429) {
                        delayMs = (delayMs * 2).coerceAtMost(30_000L)
                        reportRunningStatus(taskClientId, "查询限流 (429)，延迟后继续查询 #$attempt...")
                        continue
                    }
                    if (httpStatus >= 500) {
                        delayMs = 10_000L
                        reportRunningStatus(taskClientId, "服务临时繁忙 ($httpStatus)，继续查询 #$attempt...")
                        continue
                    }
                    if (httpStatus !in 200..299) {
                        val errMsg = pollJson.optJSONObject("error")?.optString("message")?.takeIf { it.isNotEmpty() }
                            ?: pollJson.optString("error").takeIf { it.isNotEmpty() && it != "null" }
                            ?: pollJson.optString("message").takeIf { it.isNotEmpty() }
                            ?: "查询失败 (HTTP $httpStatus)"
                        throw IllegalStateException(errMsg)
                    }
                    delayMs = 10_000L
                    val st = pollJson.optString("status", "").lowercase()
                    val prog = pollJson.optInt("progress", 0)
                    if (st == "completed") {
                        finalVideoUrl = pollJson.optString("url").takeIf { it.startsWith("http") }
                        if (finalVideoUrl.isNullOrEmpty()) {
                            throw IllegalStateException("视频任务已完成，但未返回顶层 url")
                        }
                        break
                    }
                    if (st == "failed") {
                        val errObj = pollJson.optJSONObject("error")
                        val reason = errObj?.optString("message")?.takeIf { it.isNotEmpty() }
                            ?: pollJson.optString("error").takeIf { it.isNotEmpty() && it != "null" }
                            ?: pollJson.optString("message").takeIf { it.isNotEmpty() }
                            ?: "视频生成失败"
                        throw IllegalStateException(reason)
                    }
                    reportRunningStatus(taskClientId, "视频生成中 (${prog}%) · 查询 #$attempt")
                }
            }
            if (finalVideoUrl.isNullOrEmpty()) {
                throw IllegalStateException("视频生成等待超时（video_id=${videoId ?: "-"}），请稍后在控制台核对")
            }
            val elapsedSec = String.format("%.1fs", (System.currentTimeMillis() - startTs) / 1000.0)
            TaskStore.put(
                applicationContext,
                taskClientId,
                JSONObject().apply {
                    put("status", "done")
                    put("mediaType", "video")
                    put("videoUrl", finalVideoUrl)
                    put("videoId", videoId ?: "")
                    put("elapsed", elapsedSec)
                }
            )
            return
        }

        val requestedCount = spec.optInt("requestedCount", bodyObj.optInt("n", 1)).coerceIn(1, 10)
        val allowedNArr = spec.optJSONArray("apiAllowedN")
        val allowedNList = mutableListOf<Int>()
        if (allowedNArr != null) {
            for (i in 0 until allowedNArr.length()) {
                val v = allowedNArr.optInt(i, 0)
                if (v >= 1) allowedNList.add(v)
            }
        }
        val chunks = if (spec.optJSONObject("selectionContext") != null) {
            listOf(1)
        } else {
            splitRequestedCount(requestedCount, allowedNList)
        }

        suspend fun runSingleChunk(chunkN: Int, chunkIndex: Int, totalChunks: Int): List<String> {
            val chunkBody = JSONObject(bodyObj.toString())
            if (!isAgnesImage) {
                chunkBody.put("n", chunkN)
            }

            suspend fun executeChunkPost(mode: String): Triple<Boolean, Int, String> {
                val useMultipart = mode.startsWith("mp_")
                val rb = if (useMultipart) {
                    val fieldName = when (mode) {
                        "mp_image" -> "image"
                        "mp_image_arr" -> "image[]"
                        else -> "images"
                    }
                    val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
                    chunkBody.keys().forEach { k ->
                        if (k != "image" && k != "images" && k != "image_urls" && !chunkBody.isNull(k)) {
                            mb.addFormDataPart(k, chunkBody.get(k).toString())
                        }
                    }
                    resolvedFiles.forEach { rf ->
                        mb.addFormDataPart(fieldName, rf.name, rf.bytes.toRequestBody(rf.mime.toMediaType()))
                    }
                    mb.build()
                } else {
                    val jsonCopy = JSONObject(chunkBody.toString())
                    jsonCopy.remove("image")
                    jsonCopy.remove("images")
                    jsonCopy.remove("image_urls")
                    if (resolvedFiles.isNotEmpty()) {
                        val useRawB64 = (mode == "json_raw_b64")
                        val arr = JSONArray()
                        resolvedFiles.forEach { arr.put(if (useRawB64) it.rawB64 else it.dataUrl) }
                        if (mode == "json_image_urls") {
                            jsonCopy.put("image_urls", arr)
                        } else {
                            jsonCopy.put("image", if (resolvedFiles.size == 1) arr.get(0) else arr)
                            jsonCopy.put("images", arr)
                        }
                    }
                    jsonCopy.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                }
                val reqBuilder = Request.Builder().url(url).post(rb)
                headers.keys().forEach { k ->
                    if (!useMultipart || !k.equals("Content-Type", ignoreCase = true)) {
                        reqBuilder.addHeader(k, headers.getString(k))
                    }
                }
                return executeWithRetry(reqBuilder)
            }

            var ok = false
            var code = 0
            var text = ""
            if (isAgnesImage) {
                // Agnes Image 2.5 Flash: POST /v1/images/generations, extra_body.response_format="url", extra_body.image=[...]
                val payload = JSONObject(chunkBody.toString())
                payload.remove("response_format")
                payload.remove("tags")
                payload.remove("n")
                val extra = payload.optJSONObject("extra_body") ?: JSONObject().also { payload.put("extra_body", it) }
                if (!extra.has("response_format")) extra.put("response_format", "url")
                if (resolvedFiles.isNotEmpty()) {
                    val arr = JSONArray()
                    resolvedFiles.forEach { arr.put(it.dataUrl) }
                    extra.put("image", arr)
                }
                val rb = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                val reqBuilder = Request.Builder().url(url).post(rb)
                headers.keys().forEach { k ->
                    reqBuilder.addHeader(k, headers.getString(k))
                }
                val rAg = executeWithRetry(reqBuilder, hasIdempotencyKey = false)
                ok = rAg.first; code = rAg.second; text = rAg.third
            } else if (resolvedFiles.isEmpty()) {
                val r = executeChunkPost("json_plain")
                ok = r.first; code = r.second; text = r.third
            } else {
                val defaultModes = when {
                    modelId.contains("grok", ignoreCase = true) ->
                        listOf("json_image_urls", "mp_image", "mp_images", "json_dataurl", "json_raw_b64")
                    modelId.contains("gemini", ignoreCase = true) ->
                        listOf("json_dataurl", "json_raw_b64", "json_image_urls", "mp_image", "mp_image_arr", "mp_images")
                    else ->
                        listOf("mp_image", "mp_image_arr", "mp_images", "json_image_urls", "json_dataurl", "json_raw_b64")
                }
                val cachedMode = protoPrefs.getString(modelId, null)
                val tryOrder = if (!cachedMode.isNullOrEmpty() && cachedMode in defaultModes) {
                    listOf(cachedMode) + defaultModes.filter { it != cachedMode }
                } else {
                    defaultModes
                }
                for (mode in tryOrder) {
                    val r = executeChunkPost(mode)
                    ok = r.first; code = r.second; text = r.third
                    if (ok) {
                        protoPrefs.edit().putString(modelId, mode).apply()
                        break
                    }
                    if (!isImageFieldError(code, text)) {
                        break
                    }
                }
            }

            val postJson: JSONObject = run {
                val parsed = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
                if (!ok) {
                    val errMsg = parsed.optJSONObject("error")?.optString("message")
                        ?.takeIf { it.isNotEmpty() }
                        ?: parsed.optString("error_message").takeIf { it.isNotEmpty() }
                        ?: parsed.optString("message").takeIf { it.isNotEmpty() }
                        ?: if (code == 402) "账户余额不足 (402)" else "HTTP $code: ${text.take(180)}"
                    throw IllegalStateException(errMsg)
                }
                parsed
            }

            var chunkImages = extractImages(postJson, outputFormat)
            val taskId = postJson.optString("task_id").takeIf { it.isNotEmpty() }
                ?: postJson.optString("id").takeIf { it.isNotEmpty() }
                ?: postJson.optJSONObject("data")?.optString("task_id")?.takeIf { it.isNotEmpty() }

            if (chunkImages.isEmpty() && !taskId.isNullOrEmpty() && !isAgnesImage) {
                val cleanBase = base.trimEnd('/').removeSuffix("/v1")
                val encodedId = URLEncoder.encode(taskId, "UTF-8").replace("+", "%20")
                val pollUrl = "$cleanBase/v1/images/tasks/$encodedId"
                val baseDelayMs = 2500L
                var currentDelayMs = baseDelayMs
                for (attempt in 1..150) {
                    if (totalChunks == 1) {
                        reportRunningStatus(taskClientId, "后台渲染中 · 查询任务 #$attempt")
                    }
                    delay(currentDelayMs)

                    val getBuilder = Request.Builder()
                        .url(pollUrl)
                        .get()
                        .addHeader("Authorization", headers.optString("Authorization", ""))
                        .addHeader("x-studio-channel-group", headers.optString("x-studio-channel-group", "default"))
                        .addHeader("x-studio-request-model", modelId)

                    val pollRes: Pair<Int, JSONObject> = try {
                        client.newCall(getBuilder.build()).execute().use { r ->
                            val t = r.body?.string() ?: "{}"
                            val j = try { JSONObject(t) } catch (_: Exception) { JSONObject() }
                            r.code to j
                        }
                    } catch (_: Exception) {
                        continue
                    }

                    val httpStatus = pollRes.first
                    val pollJson = pollRes.second
                    if (httpStatus == 402) {
                        throw IllegalStateException("账户余额不足 (402)")
                    }
                    if (httpStatus == 429) {
                        currentDelayMs = (currentDelayMs * 2).coerceAtMost(30_000L)
                        continue
                    }
                    if (httpStatus >= 500) {
                        currentDelayMs = baseDelayMs
                        continue
                    }
                    currentDelayMs = baseDelayMs

                    val st = (pollJson.optString("status").takeIf { it.isNotEmpty() }
                        ?: pollJson.optJSONObject("data")?.optString("status")
                        ?: "").uppercase()
                    chunkImages = extractImages(pollJson, outputFormat)
                    if (st == "DONE" || st == "SUCCESS" || st == "SUCCEEDED" || st == "COMPLETED" || chunkImages.isNotEmpty()) {
                        break
                    }
                    if (st == "FAILURE" || st == "FAILED" || st == "CANCELED" || st == "CANCELLED" || st == "ERROR") {
                        val reason = pollJson.optString("fail_reason").takeIf { it.isNotEmpty() }
                            ?: pollJson.optJSONObject("error")?.optString("message")?.takeIf { it.isNotEmpty() }
                            ?: pollJson.optString("message").takeIf { it.isNotEmpty() }
                            ?: "任务执行失败"
                        throw IllegalStateException(reason)
                    }
                }
            }
            return chunkImages
        }

        var partialWarning: String? = null
        val images: List<String> = if (chunks.size == 1) {
            runSingleChunk(chunks[0], 0, 1)
        } else {
            reportRunningStatus(taskClientId, "并发拆单渲染中 · 目标 $requestedCount 张 (0/$requestedCount)")
            val sem = Semaphore(4)
            val doneImgs = AtomicInteger(0)
            val failedCount = AtomicInteger(0)
            val firstError = AtomicReference<String?>(null)
            val collected = coroutineScope {
                chunks.mapIndexed { idx, cn ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            try {
                                val res = runSingleChunk(cn, idx, chunks.size)
                                if (res.isEmpty()) {
                                    failedCount.incrementAndGet()
                                    firstError.compareAndSet(null, "部分子任务未返回图片")
                                } else {
                                    val cur = doneImgs.addAndGet(res.size)
                                    reportRunningStatus(taskClientId, "并发拆单渲染中 · 已出图 $cur/$requestedCount 张")
                                }
                                res
                            } catch (e: Exception) {
                                failedCount.incrementAndGet()
                                firstError.compareAndSet(null, e.message ?: "子任务执行失败")
                                emptyList()
                            }
                        }
                    }
                }.awaitAll().flatten()
            }
            if (collected.isEmpty()) {
                throw IllegalStateException(firstError.get() ?: "接口未返回图片，请检查密钥余额或模型状态")
            }
            val fc = failedCount.get()
            if (fc > 0) {
                partialWarning = "已完成 ${collected.size}/$requestedCount 张（$fc 路子任务失败：${firstError.get() ?: "请重试"}）"
            }
            collected
        }

        if (images.isEmpty()) {
            throw IllegalStateException("接口未返回图片，请检查密钥余额或模型状态")
        }

        val selCtxJson = spec.optJSONObject("selectionContext")
        val elapsedSec = String.format("%.1fs", (System.currentTimeMillis() - startTs) / 1000.0)
        val resultObj = JSONObject().apply {
            put("status", "done")
            put("elapsed", elapsedSec)
        }

        if (selCtxJson != null && images.isNotEmpty()) {
            val statusLabel = "局部图已生成，正在本地无损融合回原图..."
            updateProgressNotification(statusLabel)
            TaskStore.put(
                applicationContext,
                taskClientId,
                JSONObject().apply {
                    put("status", "running")
                    put("statusText", statusLabel)
                }
            )
            val selCtx = SelectionFusionEngine.SelectionContext.fromJson(selCtxJson)
            val fusionDir = File(applicationContext.filesDir, "fusion_assets").apply { mkdirs() }
            val safeId = taskClientId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
            val patchFile = File(fusionDir, "patch_${safeId}.png")
            val firstImg = images[0]
            val patchBytes: ByteArray = if (firstImg.startsWith("data:")) {
                Base64.decode(firstImg.substringAfter("base64,", ""), Base64.DEFAULT)
            } else {
                client.newCall(Request.Builder().url(firstImg).get().build()).execute().use { r ->
                    if (!r.isSuccessful) throw IllegalStateException("下载局部生成图失败 (HTTP ${r.code})")
                    r.body?.bytes() ?: ByteArray(0)
                }
            }
            if (patchBytes.isEmpty()) throw IllegalStateException("局部生成图字节为空，无法融合")
            patchFile.writeBytes(patchBytes)

            val fusedFile = File(fusionDir, "fused_${safeId}_cm1.png")
            val fusedRes = SelectionFusionEngine.fusePatches(
                sourceFile = File(selCtx.sourcePath),
                patches = listOf(selCtx to patchFile),
                outputFile = fusedFile,
                colorMatch = true
            )
            val fusedUrl = Uri.fromFile(fusedFile).toString() + "?t=" + System.currentTimeMillis()
            val sourceUrl = Uri.fromFile(File(selCtx.sourcePath)).toString()
            val arr = JSONArray().apply { put(fusedUrl) }
            resultObj.put("images", arr)
            resultObj.put("isFused", true)
            resultObj.put("sourceImage", sourceUrl)
            resultObj.put("patchPath", patchFile.absolutePath)
            resultObj.put("selectionContext", selCtx.toJson())
            resultObj.put("colorMatch", true)
            resultObj.put("colorOffset", fusedRes.appliedOffset.toJson())
        } else {
            val (cachedFull, cachedThumbs) = cacheGeneratedImages(taskClientId, images, outputFormat)
            val arr = JSONArray()
            cachedFull.forEach { arr.put(it) }
            val tArr = JSONArray()
            cachedThumbs.forEach { tArr.put(it) }
            resultObj.put("images", arr)
            resultObj.put("thumbUrls", tArr)
            if (!partialWarning.isNullOrEmpty()) {
                resultObj.put("partialWarning", partialWarning)
            }
        }

        TaskStore.put(applicationContext, taskClientId, resultObj)
    }

    private suspend fun cacheGeneratedImages(
        taskClientId: String,
        images: List<String>,
        outputFormat: String
    ): Pair<List<String>, List<String>> = coroutineScope {
        val cacheDir = File(applicationContext.filesDir, "gen_cache")
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val safeId = taskClientId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val totalCount = images.size
        val doneCount = AtomicInteger(0)
        val totalBytesDown = AtomicLong(0L)
        val singleExpectedBytes = AtomicLong(-1L)
        val lastReportAt = AtomicLong(0L)
        val dlSem = Semaphore(3)

        fun maybeReportDownload(force: Boolean = false) {
            val now = System.currentTimeMillis()
            val prev = lastReportAt.get()
            if (!force && now - prev < 850L) return
            if (!force && !lastReportAt.compareAndSet(prev, now)) return
            val down = totalBytesDown.get()
            val done = doneCount.get()
            val label = if (totalCount == 1) {
                val exp = singleExpectedBytes.get()
                if (exp > 0L) "已出图，正在拉取原图 (${formatMb(down)} / ${formatMb(exp)})"
                else if (down > 0L) "已出图，正在拉取原图 (已收 ${formatMb(down)})"
                else "已出图，正在连接图床拉取原图..."
            } else {
                if (down > 0L) "已出图，正在拉取原图 $done/$totalCount 张 · 已收 ${formatMb(down)}"
                else "已出图，正在并发拉取原图 (0/$totalCount 张)..."
            }
            reportRunningStatus(taskClientId, label)
        }

        maybeReportDownload(force = true)

        val results = images.mapIndexed { idx, srcUrl ->
            async(Dispatchers.IO) {
                dlSem.withPermit {
                    var localFull = srcUrl
                    var localThumb = srcUrl
                    var savedFile: File? = null
                    var ext = when (outputFormat.lowercase()) {
                        "jpeg", "jpg" -> "jpg"
                        "webp" -> "webp"
                        "gif" -> "gif"
                        else -> "png"
                    }

                    try {
                        if (srcUrl.startsWith("data:", ignoreCase = true) && srcUrl.contains(",")) {
                            val header = srcUrl.substringBefore(",").lowercase()
                            if (header.contains("jpeg") || header.contains("jpg")) ext = "jpg"
                            else if (header.contains("webp")) ext = "webp"
                            else if (header.contains("gif")) ext = "gif"
                            val decoded = android.util.Base64.decode(srcUrl.substringAfter(","), android.util.Base64.DEFAULT)
                            if (decoded.isNotEmpty()) {
                                val f = File(cacheDir, "${safeId}_${idx}.${ext}")
                                f.writeBytes(decoded)
                                savedFile = f
                                totalBytesDown.addAndGet(decoded.size.toLong())
                            }
                        } else if (srcUrl.startsWith("http://", ignoreCase = true) || srcUrl.startsWith("https://", ignoreCase = true)) {
                            val tmpFile = File(cacheDir, "${safeId}_${idx}.part")
                            var downloaded = false
                            for (attempt in 0..1) {
                                var attemptRead = 0L
                                try {
                                    if (tmpFile.exists()) tmpFile.delete()
                                    val req = Request.Builder()
                                        .url(srcUrl)
                                        .header("Connection", "close")
                                        .get()
                                        .build()
                                    downloadClient.newCall(req).execute().use { resp ->
                                        if (resp.isSuccessful) {
                                            val ct = (resp.header("Content-Type") ?: "").lowercase()
                                            if (ct.contains("jpeg") || ct.contains("jpg")) ext = "jpg"
                                            else if (ct.contains("webp")) ext = "webp"
                                            else if (ct.contains("gif")) ext = "gif"
                                            else if (ct.contains("png")) ext = "png"
                                            val body = resp.body
                                            if (body != null) {
                                                val cl = body.contentLength()
                                                if (totalCount == 1 && cl > 0L) singleExpectedBytes.set(cl)
                                                val buf = ByteArray(16 * 1024)
                                                FileOutputStream(tmpFile).use { fos ->
                                                    body.byteStream().use { ins ->
                                                        while (true) {
                                                            val n = ins.read(buf)
                                                            if (n <= 0) break
                                                            fos.write(buf, 0, n)
                                                            attemptRead += n
                                                            totalBytesDown.addAndGet(n.toLong())
                                                            maybeReportDownload(false)
                                                        }
                                                    }
                                                }
                                                if (tmpFile.exists() && tmpFile.length() > 0L) {
                                                    downloaded = true
                                                }
                                            }
                                        }
                                    }
                                } catch (_: Exception) {
                                    if (attemptRead > 0L) totalBytesDown.addAndGet(-attemptRead)
                                }
                                if (downloaded) break
                                if (attempt == 0) delay(800L)
                            }
                            if (downloaded) {
                                val finalFile = File(cacheDir, "${safeId}_${idx}.${ext}")
                                if (finalFile.exists()) finalFile.delete()
                                if (tmpFile.renameTo(finalFile)) {
                                    savedFile = finalFile
                                } else {
                                    tmpFile.copyTo(finalFile, overwrite = true)
                                    tmpFile.delete()
                                    savedFile = finalFile
                                }
                            } else {
                                runCatching { if (tmpFile.exists()) tmpFile.delete() }
                            }
                        }

                        val fullFile = savedFile
                        if (fullFile != null && fullFile.exists() && fullFile.length() > 0L) {
                            localFull = Uri.fromFile(fullFile).toString()
                            localThumb = localFull
                            if (ext != "gif") {
                                runCatching {
                                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                    android.graphics.BitmapFactory.decodeFile(fullFile.absolutePath, bounds)
                                    val maxEdge = maxOf(bounds.outWidth, bounds.outHeight)
                                    if (maxEdge > 0) {
                                        var sample = 1
                                        while (maxEdge / (sample * 2) >= 600) sample *= 2
                                        val decOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                                        val bmp = android.graphics.BitmapFactory.decodeFile(fullFile.absolutePath, decOpts)
                                        if (bmp != null) {
                                            val bw = bmp.width
                                            val bh = bmp.height
                                            val targetBmp = if (maxOf(bw, bh) > 600) {
                                                val scale = 600f / maxOf(bw, bh).toFloat()
                                                val nw = maxOf(1, (bw * scale).toInt())
                                                val nh = maxOf(1, (bh * scale).toInt())
                                                android.graphics.Bitmap.createScaledBitmap(bmp, nw, nh, true).also {
                                                    if (it !== bmp) bmp.recycle()
                                                }
                                            } else bmp
                                            val thumbFile = File(cacheDir, "${safeId}_${idx}_thumb.jpg")
                                            thumbFile.outputStream().use { os ->
                                                targetBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, os)
                                            }
                                            targetBmp.recycle()
                                            localThumb = Uri.fromFile(thumbFile).toString()
                                        }
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // Gracefully fall back to original URL if download fails
                    }
                    doneCount.incrementAndGet()
                    maybeReportDownload(true)
                    Pair(localFull, localThumb)
                }
            }
        }.awaitAll()

        val fullList = results.map { it.first }
        val thumbList = results.map { it.second }
        runCatching { pruneGenCache(cacheDir, 1024L * 1024L * 1024L) }
        Pair(fullList, thumbList)
    }

    private fun pruneGenCache(cacheDir: File, maxBytes: Long) {
        val files = cacheDir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (f in files) {
            if (total <= maxBytes) break
            val len = f.length()
            if (f.delete()) {
                total -= len
            }
        }
    }

    private fun extractImages(json: JSONObject, outputFormat: String): List<String> {
        val out = LinkedHashSet<String>()
        val mime = when (outputFormat.lowercase()) {
            "jpeg", "jpg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            else -> "image/png"
        }
        fun inspectArray(arr: JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)
                when (item) {
                    is String -> if (item.startsWith("http") || item.startsWith("data:")) out.add(item)
                    is JSONObject -> {
                        val u = item.optString("url")
                        val b64 = item.optString("b64_json")
                        if (u.isNotEmpty()) out.add(u)
                        else if (b64.isNotEmpty()) out.add("data:$mime;base64,$b64")
                    }
                }
            }
        }
        inspectArray(json.optJSONArray("result_urls"))
        inspectArray(json.optJSONArray("output_urls"))
        inspectArray(json.optJSONObject("result")?.optJSONArray("urls"))
        inspectArray(json.optJSONArray("data"))
        inspectArray(json.optJSONArray("output"))
        inspectArray(json.optJSONArray("images"))
        inspectArray(json.optJSONObject("result")?.optJSONArray("data"))
        inspectArray(json.optJSONObject("data")?.optJSONArray("images"))
        inspectArray(json.optJSONObject("data")?.optJSONArray("data"))
        json.optString("image_url").takeIf { it.startsWith("http") || it.startsWith("data:") }?.let { out.add(it) }
        json.optJSONObject("result")?.optString("url")?.takeIf { it.startsWith("http") || it.startsWith("data:") }?.let { out.add(it) }
        json.optString("url").takeIf { it.startsWith("http") || it.startsWith("data:") }?.let { out.add(it) }
        json.optJSONObject("data")?.optString("url")?.takeIf { it.startsWith("http") || it.startsWith("data:") }?.let { out.add(it) }
        return out.toList()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(CHANNEL_ID, "H辉Ai 后台生图任务", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String, ongoing: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("H辉Ai")
            .setContentText(text)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setContentIntent(pi)
            .build()
    }

    private fun startForegroundSafely(text: String) {
        val notif = buildNotification(text, ongoing = true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateProgressNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text, ongoing = true))
    }

    private fun showDoneNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(DONE_NOTIF_ID, buildNotification("图片生成任务已完成，点击返回查看", ongoing = false))
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HhuiAi::GenLock")
            }
            if (wakeLock?.isHeld == false) wakeLock?.acquire(5 * 60 * 1000L)
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
    }

    private fun stopSelfSafely() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }
}
