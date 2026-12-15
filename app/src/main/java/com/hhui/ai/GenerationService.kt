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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.ConnectionPool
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
import java.util.concurrent.atomic.AtomicInteger

object TaskStore {
    private val states = ConcurrentHashMap<String, JSONObject>()
    @Volatile
    var listener: ((String) -> Unit)? = null

    fun put(context: Context, taskClientId: String, stateObj: JSONObject) {
        stateObj.put("taskClientId", taskClientId)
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
        try {
            val prefs = context.getSharedPreferences("hhui_tasks_v1", Context.MODE_PRIVATE)
            val arr = JSONArray()
            states.values.take(30).forEach { arr.put(it) }
            prefs.edit().putString("tasks", arr.toString()).apply()
        } catch (_: Exception) {}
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

    private val client = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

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
                    return client.newCall(builtReq).execute().use { resp ->
                        Triple(resp.isSuccessful, resp.code, resp.body?.string() ?: "")
                    }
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
        val is65536 = (protocol == "65536-task")
        val protoPrefs = applicationContext.getSharedPreferences("hhui_edit_proto_v1", Context.MODE_PRIVATE)
        var ok = false
        var code = 0
        var text = ""

        if (is65536) {
            val payload = JSONObject(bodyObj.toString())
            val inputObj = payload.optJSONObject("input") ?: JSONObject().also { payload.put("input", it) }
            if (resolvedFiles.size == 1) {
                inputObj.put("image", resolvedFiles[0].dataUrl)
            } else if (resolvedFiles.size > 1) {
                val arr = JSONArray()
                resolvedFiles.forEach { arr.put(it.dataUrl) }
                inputObj.put("image_urls", arr)
            }
            val rb = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
            val reqBuilder = Request.Builder().url(url).post(rb)
            headers.keys().forEach { k ->
                reqBuilder.addHeader(k, headers.getString(k))
            }
            val r65 = executeWithRetry(reqBuilder, hasIdempotencyKey = true)
            ok = r65.first; code = r65.second; text = r65.third
        } else if (resolvedFiles.isEmpty()) {
            val r = executePost("json_plain")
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
                val r = executePost(mode)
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

        var images = extractImages(postJson, outputFormat)
        val taskId = postJson.optString("task_id").takeIf { it.isNotEmpty() }
            ?: postJson.optString("id").takeIf { it.isNotEmpty() }
            ?: postJson.optJSONObject("data")?.optString("task_id")?.takeIf { it.isNotEmpty() }

        if (images.isEmpty() && !taskId.isNullOrEmpty()) {
            val cleanBase = base.trimEnd('/').removeSuffix("/v1")
            val encodedId = URLEncoder.encode(taskId, "UTF-8").replace("+", "%20")
            val pollUrl = if (is65536) "$cleanBase/v1/tasks/$encodedId" else "$cleanBase/v1/images/tasks/$encodedId"
            val baseDelayMs = if (is65536) 2000L else 2500L
            var currentDelayMs = baseDelayMs
            for (attempt in 1..150) {
                val statusLabel = "后台渲染中 · 查询任务 #$attempt"
                updateProgressNotification(statusLabel)
                TaskStore.put(
                    applicationContext,
                    taskClientId,
                    JSONObject().apply {
                        put("status", "running")
                        put("statusText", statusLabel)
                    }
                )
                delay(currentDelayMs)

                val getBuilder = Request.Builder()
                    .url(pollUrl)
                    .get()
                    .addHeader("Authorization", headers.optString("Authorization", ""))
                if (!is65536) {
                    getBuilder
                        .addHeader("x-studio-channel-group", headers.optString("x-studio-channel-group", "default"))
                        .addHeader("x-studio-request-model", modelId)
                }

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
                images = extractImages(pollJson, outputFormat)
                if (st == "DONE" || st == "SUCCESS" || st == "SUCCEEDED" || st == "COMPLETED" || images.isNotEmpty()) {
                    break
                }
                if (st == "FAILURE" || st == "FAILED" || st == "CANCELED" || st == "CANCELLED" || st == "ERROR") {
                    val errCode = pollJson.optString("error_code").takeIf { it.isNotEmpty() }
                    val errMsg = pollJson.optString("error_message").takeIf { it.isNotEmpty() }
                    val combined65536 = listOfNotNull(errCode, errMsg).joinToString("：").takeIf { it.isNotEmpty() }
                    val reason = combined65536
                        ?: pollJson.optString("fail_reason").takeIf { it.isNotEmpty() }
                        ?: pollJson.optJSONObject("error")?.optString("message")?.takeIf { it.isNotEmpty() }
                        ?: pollJson.optString("message").takeIf { it.isNotEmpty() }
                        ?: "任务执行失败"
                    throw IllegalStateException(reason)
                }
            }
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
        }

        TaskStore.put(applicationContext, taskClientId, resultObj)
    }

    private fun cacheGeneratedImages(
        taskClientId: String,
        images: List<String>,
        outputFormat: String
    ): Pair<List<String>, List<String>> {
        val cacheDir = File(applicationContext.filesDir, "gen_cache")
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val safeId = taskClientId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val fullList = mutableListOf<String>()
        val thumbList = mutableListOf<String>()

        images.forEachIndexed { idx, srcUrl ->
            var localFull = srcUrl
            var localThumb = srcUrl
            try {
                var bytes: ByteArray? = null
                var ext = when (outputFormat.lowercase()) {
                    "jpeg", "jpg" -> "jpg"
                    "webp" -> "webp"
                    "gif" -> "gif"
                    else -> "png"
                }

                if (srcUrl.startsWith("data:", ignoreCase = true) && srcUrl.contains(",")) {
                    val header = srcUrl.substringBefore(",").lowercase()
                    if (header.contains("jpeg") || header.contains("jpg")) ext = "jpg"
                    else if (header.contains("webp")) ext = "webp"
                    else if (header.contains("gif")) ext = "gif"
                    bytes = android.util.Base64.decode(srcUrl.substringAfter(","), android.util.Base64.DEFAULT)
                } else if (srcUrl.startsWith("http://", ignoreCase = true) || srcUrl.startsWith("https://", ignoreCase = true)) {
                    val req = Request.Builder()
                        .url(srcUrl)
                        .header("Connection", "close")
                        .get()
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val ct = (resp.header("Content-Type") ?: "").lowercase()
                            if (ct.contains("jpeg") || ct.contains("jpg")) ext = "jpg"
                            else if (ct.contains("webp")) ext = "webp"
                            else if (ct.contains("gif")) ext = "gif"
                            else if (ct.contains("png")) ext = "png"
                            bytes = resp.body?.bytes()
                        }
                    }
                }

                val data = bytes
                if (data != null && data.isNotEmpty()) {
                    val fullFile = File(cacheDir, "${safeId}_${idx}.${ext}")
                    fullFile.writeBytes(data)
                    localFull = Uri.fromFile(fullFile).toString()
                    localThumb = localFull

                    // Generate lightweight 600px JPEG thumbnail for smooth list scrolling (skip animated gif)
                    if (ext != "gif") {
                        runCatching {
                            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                            val maxEdge = maxOf(bounds.outWidth, bounds.outHeight)
                            if (maxEdge > 0) {
                                var sample = 1
                                while (maxEdge / (sample * 2) >= 600) sample *= 2
                                val decOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                                val bmp = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, decOpts)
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
            fullList.add(localFull)
            thumbList.add(localThumb)
        }

        // Enforce 1 GB LRU cap (oldest files pruned only when total exceeds 1 GB)
        runCatching { pruneGenCache(cacheDir, 1024L * 1024L * 1024L) }
        return Pair(fullList, thumbList)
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
