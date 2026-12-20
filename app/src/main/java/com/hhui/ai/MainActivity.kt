package com.hhui.ai

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.ConnectionPool
import okhttp3.Call
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = if (result.resultCode == RESULT_OK && result.data != null) {
            val clipData = result.data?.clipData
            if (clipData != null) {
                Array(clipData.itemCount) { i -> clipData.getItemAt(i).uri }
            } else {
                result.data?.data?.let { arrayOf(it) }
            }
        } else null
        filePathCallback?.onReceiveValue(uris)
        filePathCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#F7F7F5"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = true
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mediaPlaybackRequiresUserGesture = false
            }
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    view: WebView?,
                    callback: ValueCallback<Array<Uri>>?,
                    params: FileChooserParams?
                ): Boolean {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = callback
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "image/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    fileChooserLauncher.launch(Intent.createChooser(intent, "选择参考图片"))
                    return true
                }
            }
            addJavascriptInterface(HhuiNativeBridge(this@MainActivity, this, scope), "HhuiNative")
        }

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#F7F7F5"))
            addView(
                webView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }

        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        ViewCompat.setOnApplyWindowInsetsListener(container) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars()
                    or WindowInsetsCompat.Type.displayCutout()
                    or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            WindowInsetsCompat.CONSUMED
        }

        setContentView(container)
        ViewCompat.requestApplyInsets(container)

        TaskStore.listener = { stateJson ->
            val quoted = JSONObject.quote(stateJson)
            webView.post {
                webView.evaluateJavascript(
                    "window.__hhuiTaskUpdate && window.__hhuiTaskUpdate($quoted);",
                    null
                )
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onResume() {
        super.onResume()
        val allJson = JSONObject.quote(TaskStore.getAllJson(applicationContext))
        webView.post {
            webView.evaluateJavascript(
                "try { JSON.parse($allJson).forEach(function(u){ window.__hhuiTaskUpdate && window.__hhuiTaskUpdate(u); }); } catch(e) {}",
                null
            )
        }
    }

    override fun onDestroy() {
        TaskStore.listener = null
        scope.cancel()
        webView.destroy()
        super.onDestroy()
    }
}

class HhuiNativeBridge(
    private val context: Context,
    private val webView: WebView,
    private val scope: CoroutineScope
) {
    private val client = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()


    private val prefs by lazy {
        context.getSharedPreferences("hhui_ai_prefs", Context.MODE_PRIVATE)
    }

    @JavascriptInterface
    fun saveSettings(json: String) {
        prefs.edit().putString("settings", json).apply()
    }

    @JavascriptInterface
    fun loadSettings(): String {
        return prefs.getString("settings", "") ?: ""
    }

    @JavascriptInterface
    fun saveRefAsset(base64: String, mime: String, name: String): String {
        return try {
            val cacheDir = File(context.applicationContext.filesDir, "ref_cache")
            if (!cacheDir.exists()) cacheDir.mkdirs()
            // Auto-prune ref cache files older than 24h
            val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
            cacheDir.listFiles()?.forEach { f ->
                if (f.lastModified() < cutoff) runCatching { f.delete() }
            }
            val cleanB64 = if (base64.contains(",")) base64.substringAfter(",") else base64
            var bytes = Base64.decode(cleanB64, Base64.DEFAULT)
            var outMime = mime.ifBlank { "image/jpeg" }
            // Native safety downscale if still > 3.5MB
            if (bytes.size > 3_500_000) {
                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                val maxEdge = maxOf(opts.outWidth, opts.outHeight)
                var sample = 1
                while (maxEdge / sample > 2048) sample *= 2
                val decOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decOpts)
                if (bmp != null) {
                    val baos = java.io.ByteArrayOutputStream()
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, baos)
                    bmp.recycle()
                    bytes = baos.toByteArray()
                    outMime = "image/jpeg"
                }
            }
            val ext = if (outMime.contains("png", ignoreCase = true)) "png" else "jpg"
            val outFile = File(cacheDir, "ref_${System.currentTimeMillis()}_${(1000..9999).random()}.$ext")
            outFile.writeBytes(bytes)
            JSONObject().apply {
                put("localPath", outFile.absolutePath)
                put("sizeBytes", bytes.size)
                put("mime", outMime)
            }.toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "参考图缓存失败").toString()
        }
    }

    @JavascriptInterface
    fun startGenerationTask(taskClientId: String, specJson: String) {
        GenerationService.enqueue(context.applicationContext, taskClientId, specJson)
    }

    @JavascriptInterface
    fun getAllTaskStates(): String {
        return TaskStore.getAllJson(context.applicationContext)
    }

    @JavascriptInterface
    fun httpGet(reqId: String, url: String, headersJson: String) {
        scope.launch {
            try {
                val reqBuilder = Request.Builder().url(url).get()
                val headers = JSONObject(headersJson)
                headers.keys().forEach { k ->
                    reqBuilder.addHeader(k, headers.getString(k))
                }
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val bodyStr = resp.body?.string() ?: ""
                    val out = JSONObject().apply {
                        put("status", resp.code)
                        put("body", bodyStr)
                        if (!resp.isSuccessful) put("error", "HTTP ${resp.code}: ${bodyStr.take(160)}")
                    }
                    deliverCallback(reqId, out.toString())
                }
            } catch (e: Exception) {
                val err = JSONObject().put("error", e.message ?: "网络请求失败")
                deliverCallback(reqId, err.toString())
            }
        }
    }

    @JavascriptInterface
    fun httpRequest(reqId: String, payloadJson: String) {
        scope.launch {
            try {
                val spec = JSONObject(payloadJson)
                val url = spec.getString("url")
                val headers = spec.optJSONObject("headers") ?: JSONObject()
                val isMultipart = spec.optBoolean("isMultipart", false)
                val refField = spec.optString("refField", "images")
                val bodyObj = spec.optJSONObject("body") ?: JSONObject()

                val requestBody = if (isMultipart) {
                    val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
                    bodyObj.keys().forEach { k ->
                        if (k != "image" && k != "images" && !bodyObj.isNull(k)) {
                            mb.addFormDataPart(k, bodyObj.get(k).toString())
                        }
                    }
                    val files = spec.optJSONArray("files")
                    if (files != null) {
                        for (i in 0 until files.length()) {
                            val f = files.getJSONObject(i)
                            val b64 = f.optString("base64", "")
                            val mime = f.optString("mime", "image/png")
                            val name = f.optString("name", "ref_$i.png")
                            val bytes = Base64.decode(b64, Base64.DEFAULT)
                            mb.addFormDataPart(refField, name, bytes.toRequestBody(mime.toMediaType()))
                        }
                    }
                    mb.build()
                } else {
                    bodyObj.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                }

                val reqBuilder = Request.Builder().url(url).post(requestBody)
                headers.keys().forEach { k ->
                    if (!isMultipart || !k.equals("Content-Type", ignoreCase = true)) {
                        reqBuilder.addHeader(k, headers.getString(k))
                    }
                }

                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val respText = resp.body?.string() ?: ""
                    val out = JSONObject().apply {
                        put("status", resp.code)
                        put("body", respText)
                        if (!resp.isSuccessful) {
                            put("error", "HTTP ${resp.code}: ${respText.take(200)}")
                        }
                    }
                    deliverCallback(reqId, out.toString())
                }
            } catch (e: Exception) {
                val err = JSONObject().put("error", e.message ?: "请求异常")
                deliverCallback(reqId, err.toString())
            }
        }
    }

    private fun resolveMimeAndName(source: String, requestedName: String): Pair<String, String> {
        val cleanSrc = source.substringBefore("?").lowercase()
        val (ext, mime) = when {
            cleanSrc.startsWith("data:image/jpeg") || cleanSrc.startsWith("data:image/jpg") ||
                cleanSrc.endsWith(".jpg") || cleanSrc.endsWith(".jpeg") -> "jpg" to "image/jpeg"
            cleanSrc.startsWith("data:image/webp") || cleanSrc.endsWith(".webp") -> "webp" to "image/webp"
            cleanSrc.startsWith("data:image/gif") || cleanSrc.endsWith(".gif") -> "gif" to "image/gif"
            else -> "png" to "image/png"
        }
        val base = requestedName.substringBeforeLast(".", requestedName)
        return mime to "$base.$ext"
    }

    private fun saveSingleImageBlocking(source: String, requestedName: String): Boolean {
        return try {
            val (mime, finalName) = resolveMimeAndName(source, requestedName)
            val writeToStream: (java.io.OutputStream) -> Boolean = { out ->
                when {
                    source.startsWith("data:") -> {
                        val b64 = source.substringAfter("base64,", "")
                        val bytes = Base64.decode(b64, Base64.DEFAULT)
                        if (bytes.isNotEmpty()) {
                            out.write(bytes)
                            true
                        } else false
                    }
                    source.startsWith("file://") -> {
                        val path = Uri.parse(source).path ?: ""
                        val f = File(path)
                        if (f.exists() && f.length() > 0L) {
                            f.inputStream().use { ins -> ins.copyTo(out, 32 * 1024) }
                            true
                        } else false
                    }
                    else -> {
                        val req = Request.Builder().url(source).header("Connection", "close").get().build()
                        client.newCall(req).execute().use { resp ->
                            val body = resp.body
                            if (resp.isSuccessful && body != null) {
                                body.byteStream().use { ins -> ins.copyTo(out, 32 * 1024) }
                                true
                            } else false
                        }
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, finalName)
                    put(MediaStore.Images.Media.MIME_TYPE, mime)
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/H辉Ai")
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    val ok = context.contentResolver.openOutputStream(uri)?.use { writeToStream(it) } ?: false
                    if (!ok) runCatching { context.contentResolver.delete(uri, null, null) }
                    ok
                } else false
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "H辉Ai")
                dir.mkdirs()
                val outFile = File(dir, finalName)
                val ok = FileOutputStream(outFile).use { writeToStream(it) }
                if (!ok) runCatching { outFile.delete() }
                ok
            }
        } catch (_: Exception) {
            false
        }
    }

    @JavascriptInterface
    fun saveImage(source: String, filename: String) {
        scope.launch {
            saveSingleImageBlocking(source, filename)
        }
    }

    @JavascriptInterface
    fun saveVideo(url: String, filename: String) {
        scope.launch {
            try {
                if (url.isBlank()) return@launch
                val safeName = if (filename.endsWith(".mp4", ignoreCase = true)) filename else "${filename}.mp4"
                val req = Request.Builder().url(url).get().build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@launch
                    val bodyStream = resp.body?.byteStream() ?: return@launch
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val cv = ContentValues().apply {
                            put(MediaStore.Video.Media.DISPLAY_NAME, safeName)
                            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/H辉Ai")
                            put(MediaStore.Video.Media.IS_PENDING, 1)
                        }
                        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: return@launch
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            bodyStream.copyTo(out)
                        }
                        cv.clear()
                        cv.put(MediaStore.Video.Media.IS_PENDING, 0)
                        context.contentResolver.update(uri, cv, null, null)
                    } else {
                        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "H辉Ai")
                        if (!dir.exists()) dir.mkdirs()
                        val outFile = File(dir, safeName)
                        FileOutputStream(outFile).use { out -> bodyStream.copyTo(out) }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    @JavascriptInterface
    fun saveImagesBatch(itemsJson: String) {
        scope.launch {
            try {
                val arr = org.json.JSONArray(itemsJson)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url", "")
                    val fname = obj.optString("filename", "H辉Ai_${System.currentTimeMillis()}_${i + 1}.png")
                    if (url.isNotEmpty()) {
                        saveSingleImageBlocking(url, fname)
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun fusionDir(): File {
        return File(context.applicationContext.filesDir, "fusion_assets").apply { mkdirs() }
    }

    @JavascriptInterface
    fun prepareSelectionSource(reqId: String, imageSource: String) {
        scope.launch {
            try {
                val cleanSrc = imageSource.substringBefore("?")
                val targetFile: File = when {
                    cleanSrc.startsWith("file://") -> {
                        val p = Uri.parse(cleanSrc).path ?: ""
                        val f = File(p)
                        if (!f.exists()) throw IllegalStateException("本地原图文件不存在")
                        f
                    }
                    imageSource.startsWith("data:") -> {
                        val b64 = imageSource.substringAfter("base64,", "")
                        val bytes = Base64.decode(b64, Base64.DEFAULT)
                        val out = File(fusionDir(), "src_${System.currentTimeMillis()}.png")
                        out.writeBytes(bytes)
                        out
                    }
                    else -> {
                        val req = Request.Builder().url(imageSource).get().build()
                        val bytes = client.newCall(req).execute().use { r ->
                            if (!r.isSuccessful) throw IllegalStateException("下载原图失败 (HTTP ${r.code})")
                            r.body?.bytes() ?: ByteArray(0)
                        }
                        if (bytes.isEmpty()) throw IllegalStateException("下载原图为空")
                        val out = File(fusionDir(), "src_${System.currentTimeMillis()}.png")
                        out.writeBytes(bytes)
                        out
                    }
                }
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(targetFile.absolutePath, boundsOpts)
                if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) {
                    throw IllegalStateException("无法解析原图尺寸")
                }
                val res = JSONObject().apply {
                    put("ok", true)
                    put("sourcePath", targetFile.absolutePath)
                    put("sourceUrl", Uri.fromFile(targetFile).toString())
                    put("width", boundsOpts.outWidth)
                    put("height", boundsOpts.outHeight)
                }
                deliverCallback(reqId, res.toString())
            } catch (e: Exception) {
                deliverCallback(reqId, JSONObject().put("ok", false).put("error", e.message ?: "准备原图失败").toString())
            }
        }
    }

    @JavascriptInterface
    fun extractSelectionNative(reqId: String, payloadJson: String) {
        scope.launch {
            try {
                val p = JSONObject(payloadJson)
                val sourcePath = p.getString("sourcePath")
                val rectObj = p.getJSONObject("rect")
                val rawRect = SelectionFusionEngine.PixelRect.fromJson(rectObj)
                val ratioLabel = p.optString("ratioLabel", "").takeIf { it.isNotBlank() }
                val paddingRatio = p.optDouble("paddingRatio", SelectionFusionEngine.FUSION_PADDING_RATIO.toDouble()).toFloat()
                val outFile = File(fusionDir(), "crop_${System.currentTimeMillis()}.png")

                val extracted = SelectionFusionEngine.extractSelection(
                    sourceFile = File(sourcePath),
                    rawRect = rawRect,
                    ratioLabel = ratioLabel,
                    paddingRatio = paddingRatio,
                    outputFile = outFile
                )
                val cropBytes = outFile.readBytes()
                val cropB64 = Base64.encodeToString(cropBytes, Base64.NO_WRAP)
                val res = JSONObject().apply {
                    put("ok", true)
                    put("cropPath", extracted.cropPath)
                    put("cropUrl", Uri.fromFile(outFile).toString())
                    put("cropBase64", cropB64)
                    put("cropDataUrl", "data:image/png;base64,$cropB64")
                    put("context", extracted.context.toJson())
                }
                deliverCallback(reqId, res.toString())
            } catch (e: Exception) {
                deliverCallback(reqId, JSONObject().put("ok", false).put("error", e.message ?: "提取选区失败").toString())
            }
        }
    }

    @JavascriptInterface
    fun refuseTaskNative(reqId: String, payloadJson: String) {
        scope.launch {
            try {
                val p = JSONObject(payloadJson)
                val ctx = SelectionFusionEngine.SelectionContext.fromJson(p.getJSONObject("selectionContext"))
                val rawPatchPath = p.getString("patchPath").substringBefore("?")
                val patchPath = if (rawPatchPath.startsWith("file://")) (Uri.parse(rawPatchPath).path ?: rawPatchPath) else rawPatchPath
                val colorMatch = p.optBoolean("colorMatch", true)
                val outFile = File(fusionDir(), "fused_${System.currentTimeMillis()}_cm${if (colorMatch) 1 else 0}.png")

                val fused = SelectionFusionEngine.fusePatches(
                    sourceFile = File(ctx.sourcePath),
                    patches = listOf(ctx to File(patchPath)),
                    outputFile = outFile,
                    colorMatch = colorMatch
                )
                val res = JSONObject().apply {
                    put("ok", true)
                    put("fusedPath", fused.outputPath)
                    put("fusedUrl", Uri.fromFile(outFile).toString() + "?t=" + System.currentTimeMillis())
                    put("colorMatch", fused.colorMatchApplied)
                    put("offset", fused.appliedOffset.toJson())
                }
                deliverCallback(reqId, res.toString())
            } catch (e: Exception) {
                deliverCallback(reqId, JSONObject().put("ok", false).put("error", e.message ?: "本地重算融合失败").toString())
            }
        }
    }

    private fun formatBytesHuman(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L * 1024L -> String.format(java.util.Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0)
            else -> "${bytes} B"
        }
    }

    @JavascriptInterface
    fun getGenCacheInfo(): String {
        return try {
            val dir = File(context.applicationContext.filesDir, "gen_cache")
            var totalBytes = 0L
            var count = 0
            if (dir.exists()) {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile) {
                        totalBytes += f.length()
                        if (!f.name.endsWith("_thumb.jpg")) count++
                    }
                }
            }
            JSONObject()
                .put("count", count)
                .put("totalBytes", totalBytes)
                .put("humanSize", formatBytesHuman(totalBytes))
                .toString()
        } catch (e: Exception) {
            JSONObject().put("count", 0).put("totalBytes", 0).put("humanSize", "0 MB").toString()
        }
    }

    @JavascriptInterface
    fun clearGenCache(): String {
        return try {
            val dir = File(context.applicationContext.filesDir, "gen_cache")
            var freed = 0L
            if (dir.exists()) {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile) {
                        freed += f.length()
                        runCatching { f.delete() }
                    }
                }
            }
            JSONObject()
                .put("ok", true)
                .put("freedBytes", freed)
                .put("freedHuman", formatBytesHuman(freed))
                .toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "清理失败").toString()
        }
    }

    private val activeTalkCalls = ConcurrentHashMap<String, Call>()

    @JavascriptInterface
    fun cancelTalkChat(reqId: String) {
        activeTalkCalls.remove(reqId)?.cancel()
    }

    @JavascriptInterface
    fun startTalkChat(reqId: String, payloadJson: String) {
        scope.launch(Dispatchers.IO) {
            var call: Call? = null
            try {
                val p = JSONObject(payloadJson)
                val endpoint = p.getString("endpoint")
                val apiKey = p.getString("apiKey")
                val channelGroup = p.optString("channelGroup", "")
                val requestModel = p.optString("requestModel", "")
                val bodyJson = p.getString("bodyJson")

                val mediaType = "application/json; charset=utf-8".toMediaType()
                val reqBuilder = Request.Builder()
                    .url(endpoint)
                    .header("Authorization", "Bearer $apiKey")
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream, application/json")
                    .header("Connection", "close")
                    .post(bodyJson.toRequestBody(mediaType))

                if (channelGroup.isNotBlank()) {
                    reqBuilder.header("x-studio-channel-group", channelGroup)
                }
                if (requestModel.isNotBlank()) {
                    reqBuilder.header("x-studio-request-model", requestModel)
                }

                call = client.newCall(reqBuilder.build())
                activeTalkCalls[reqId] = call

                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val errBody = resp.body?.string()?.take(300) ?: resp.message
                        deliverTalkEvent(reqId, JSONObject().put("type", "error").put("error", "HTTP ${resp.code}: $errBody"))
                        return@launch
                    }

                    val ct = (resp.header("Content-Type") ?: "").lowercase()
                    val body = resp.body
                    if (body == null) {
                        deliverTalkEvent(reqId, JSONObject().put("type", "error").put("error", "服务器未返回响应体"))
                        return@launch
                    }

                    if (ct.contains("text/event-stream")) {
                        body.charStream().buffered().use { reader ->
                            var line: String?
                            while (reader.readLine().also { line = it } != null) {
                                val trimmed = line!!.trim()
                                if (trimmed.isEmpty() || !trimmed.startsWith("data:")) continue
                                val dataStr = trimmed.removePrefix("data:").trim()
                                if (dataStr == "[DONE]") break
                                try {
                                    val obj = JSONObject(dataStr)
                                    val choices = obj.optJSONArray("choices")
                                    if (choices != null && choices.length() > 0) {
                                        val delta = choices.getJSONObject(0).optJSONObject("delta")
                                        if (delta != null) {
                                            val content = if (delta.isNull("content")) "" else delta.optString("content", "")
                                            val thinking = if (delta.isNull("reasoning_content")) "" else delta.optString("reasoning_content", "")
                                            if (content.isNotEmpty() || thinking.isNotEmpty()) {
                                                deliverTalkEvent(
                                                    reqId,
                                                    JSONObject()
                                                        .put("type", "delta")
                                                        .put("content", content)
                                                        .put("thinking", thinking)
                                                )
                                            }
                                        }
                                    }
                                } catch (_: Exception) {
                                }
                            }
                        }
                        deliverTalkEvent(reqId, JSONObject().put("type", "done"))
                    } else {
                        val raw = body.string()
                        val obj = JSONObject(raw)
                        val choices = obj.optJSONArray("choices")
                        if (choices != null && choices.length() > 0) {
                            val msg = choices.getJSONObject(0).optJSONObject("message")
                            val content = if (msg != null && !msg.isNull("content")) msg.optString("content", "") else ""
                            val thinking = if (msg != null && !msg.isNull("reasoning_content")) msg.optString("reasoning_content", "") else ""
                            deliverTalkEvent(
                                reqId,
                                JSONObject()
                                    .put("type", "delta")
                                    .put("content", content)
                                    .put("thinking", thinking)
                            )
                            deliverTalkEvent(reqId, JSONObject().put("type", "done"))
                        } else {
                            val errMsg = obj.optJSONObject("error")?.optString("message") ?: "接口未返回有效回复"
                            deliverTalkEvent(reqId, JSONObject().put("type", "error").put("error", errMsg))
                        }
                    }
                }
            } catch (e: Exception) {
                if (call?.isCanceled() == true) {
                    deliverTalkEvent(reqId, JSONObject().put("type", "aborted"))
                } else {
                    deliverTalkEvent(reqId, JSONObject().put("type", "error").put("error", e.message ?: "对话请求失败"))
                }
            } finally {
                activeTalkCalls.remove(reqId)
            }
        }
    }

    private fun deliverTalkEvent(reqId: String, payload: JSONObject) {
        payload.put("reqId", reqId)
        val quoted = JSONObject.quote(payload.toString())
        webView.post {
            webView.evaluateJavascript(
                "window.__hhuiTalkEvent && window.__hhuiTalkEvent($quoted);",
                null
            )
        }
    }

    private fun deliverCallback(reqId: String, jsonString: String) {
        val quoted = JSONObject.quote(jsonString)
        webView.post {
            webView.evaluateJavascript(
                "window.__hhuiCallbacks && window.__hhuiCallbacks['$reqId'] && window.__hhuiCallbacks['$reqId']($quoted);",
                null
            )
        }
    }
}
