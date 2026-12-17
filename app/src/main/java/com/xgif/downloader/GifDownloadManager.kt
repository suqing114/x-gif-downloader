package com.xgif.downloader

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import de.robv.android.xposed.XposedBridge
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

object GifDownloadManager {
    private const val TAG = "XGifDownloader"
    private const val MAX_GIF_DIMENSION = 480
    private const val MIN_FPS = 8.0
    private const val MAX_FPS = 15.0
    private const val MAX_FRAMES = 150

    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "XGifDownloader-Worker").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    data class GifMediaInfo(
        val mediaId: String,
        val mp4Url: String
    )

    fun extractGifInfo(gifObj: Any, variantClass: Class<*>): GifMediaInfo? {
        var mediaId: String? = null
        var bestUrl: String? = null
        var bestBitrate = -1
        var fallbackUrl: String? = null

        var cls: Class<*>? = gifObj.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                try {
                    field.isAccessible = true
                    val value = field.get(gifObj) ?: continue
                    if (value is String) {
                        // First non-URL, non-empty string field is typically mediaId
                        if (mediaId == null && value.isNotEmpty() && !value.startsWith("http")) {
                            mediaId = value
                        }
                    } else if (value is Iterable<*>) {
                        for (item in value) {
                            if (item != null && variantClass.isInstance(item)) {
                                val (url, bitRate, contentType) = extractVariant(item)
                                if (url != null) {
                                    if (fallbackUrl == null) fallbackUrl = url
                                    val isMp4 = (contentType?.contains("mp4", ignoreCase = true) == true) ||
                                        url.contains(".mp4", ignoreCase = true)
                                    val score = if (isMp4) (bitRate ?: 0) else -1
                                    if (isMp4 && score >= bestBitrate) {
                                        bestBitrate = score
                                        bestUrl = url
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            cls = cls.superclass
        }

        val finalUrl = bestUrl ?: fallbackUrl ?: return null
        val safeId = (mediaId ?: System.currentTimeMillis().toString())
            .replace(Regex("[^A-Za-z0-9_-]"), "_")
            .take(40)
        return GifMediaInfo(safeId, finalUrl)
    }

    private fun extractVariant(variantObj: Any): Triple<String?, Int?, String?> {
        var url: String? = null
        var bitRate: Int? = null
        var contentType: String? = null
        var cls: Class<*>? = variantObj.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                try {
                    field.isAccessible = true
                    val v = field.get(variantObj) ?: continue
                    when (v) {
                        is String -> {
                            if (v.startsWith("http://") || v.startsWith("https://")) {
                                url = v
                            } else if (v.contains("/")) {
                                contentType = v
                            }
                        }
                        is Int -> bitRate = v
                    }
                } catch (_: Throwable) {
                }
            }
            cls = cls.superclass
        }
        return Triple(url, bitRate, contentType)
    }

    fun downloadAndSaveAsGif(context: Context, gifObj: Any, variantClass: Class<*>) {
        val appContext = context.applicationContext ?: context
        val info = extractGifInfo(gifObj, variantClass)
        if (info == null) {
            XposedBridge.log("$TAG: Failed to extract MP4 URL from $gifObj")
            showToast(appContext, msg(zh = "無法取得 GIF 連結", en = "Failed to get GIF URL"))
            return
        }

        if (!inFlight.add(info.mp4Url)) {
            showToast(appContext, msg(zh = "正在轉換此 GIF，請稍候…", en = "Already converting this GIF…"))
            return
        }

        XposedBridge.log("$TAG: Starting GIF download id=${info.mediaId} url=${info.mp4Url}")
        showToast(appContext, msg(zh = "正在下載並轉換 GIF…", en = "Downloading & converting GIF…"))

        executor.execute {
            val ts = System.currentTimeMillis()
            val mp4File = File(appContext.cacheDir, "xgif_${info.mediaId}_$ts.mp4")
            val gifFile = File(appContext.cacheDir, "xgif_${info.mediaId}_$ts.gif")
            try {
                downloadFile(info.mp4Url, mp4File)
                convertMp4ToGif(mp4File, gifFile)
                val sizeKb = (gifFile.length() / 1024L).coerceAtLeast(1L)
                val displayName = "X_GIF_${info.mediaId}_$ts.gif"
                saveGifToMediaStore(appContext, gifFile, displayName)
                val sizeText = if (sizeKb >= 1024L) {
                    String.format(Locale.US, "%.1f MB", sizeKb / 1024.0)
                } else {
                    "$sizeKb KB"
                }
                XposedBridge.log("$TAG: Saved GIF successfully: $displayName ($sizeText)")
                showToast(
                    appContext,
                    msg(
                        zh = "GIF 已保存到相冊 ($sizeText)",
                        en = "GIF saved to Gallery ($sizeText)"
                    )
                )
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: Error downloading/converting GIF: ${t.message}")
                XposedBridge.log(t)
                showToast(
                    appContext,
                    msg(
                        zh = "GIF 保存失敗: ${t.message ?: t.javaClass.simpleName}",
                        en = "GIF save failed: ${t.message ?: t.javaClass.simpleName}"
                    )
                )
            } finally {
                inFlight.remove(info.mp4Url)
                runCatching { mp4File.delete() }
                runCatching { gifFile.delete() }
            }
        }
    }

    private fun downloadFile(urlStr: String, destFile: File) {
        var currentUrl = urlStr
        var redirects = 0
        while (redirects < 5) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: throw IllegalStateException("HTTP $code without Location")
                    currentUrl = URL(URL(currentUrl), loc).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                conn.inputStream.use { input ->
                    FileOutputStream(destFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                        }
                    }
                }
                if (destFile.length() <= 0L) {
                    throw IllegalStateException("Downloaded empty file")
                }
                return
            } finally {
                conn.disconnect()
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun convertMp4ToGif(mp4File: File, gifFile: File) {
        val decoded = Mp4VideoDecoder.decodeFrames(
            mp4File = mp4File,
            maxDimension = MAX_GIF_DIMENSION,
            maxFps = MAX_FPS,
            maxFrames = MAX_FRAMES
        )
        val frames = decoded.frames
        if (frames.isEmpty()) {
            throw IllegalStateException("Decoded 0 frames from MP4")
        }

        val fallbackDelayMs = (decoded.durationMs.toDouble() / frames.size).roundToInt().coerceIn(30, 1000)
        XposedBridge.log(
            "$TAG: Encoding MP4 (${decoded.width}x${decoded.height}, ${decoded.durationMs}ms) -> " +
                "GIF (${decoded.targetWidth}x${decoded.targetHeight}, ${frames.size} frames, ~${fallbackDelayMs}ms/frame)"
        )

        BufferedOutputStream(FileOutputStream(gifFile), 64 * 1024).use { bos ->
            val encoder = AnimatedGifEncoder()
            encoder.setRepeat(0)
            encoder.setQuality(10)
            encoder.setSize(decoded.targetWidth, decoded.targetHeight)
            if (!encoder.start(bos)) {
                throw IllegalStateException("Failed to initialize GIF encoder")
            }

            var encodedCount = 0
            for (i in frames.indices) {
                val frame = frames[i]
                val delayMs = if (i + 1 < frames.size) {
                    val deltaMs = ((frames[i + 1].ptsUs - frame.ptsUs) / 1000L).toInt()
                    if (deltaMs in 20..2000) deltaMs else fallbackDelayMs
                } else {
                    fallbackDelayMs
                }
                if (encoder.addRgbFrame(frame.rgb, frame.width, frame.height, delayMs)) {
                    encodedCount++
                }
            }

            if (!encoder.finish() || encodedCount == 0 || gifFile.length() <= 0L) {
                throw IllegalStateException("GIF encoding produced no frames")
            }
        }
    }

    private fun saveGifToMediaStore(context: Context, gifFile: File, displayName: String) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/gif")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/X")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore insert returned null")

        try {
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(gifFile).use { input ->
                    input.copyTo(out, 32 * 1024)
                }
            } ?: throw IllegalStateException("Failed to open MediaStore OutputStream")

            val doneValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    private fun showToast(context: Context, text: String) {
        mainHandler.post {
            runCatching {
                Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun msg(zh: String, en: String): String {
        val lang = Locale.getDefault().language
        return if (lang.startsWith("zh", ignoreCase = true)) zh else en
    }
}
