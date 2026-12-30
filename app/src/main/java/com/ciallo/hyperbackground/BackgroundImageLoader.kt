package com.ciallo.hyperbackground

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import com.ciallo.hyperbackground.util.backgroundDecodeSize
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Decode off the UI thread; share pixels, never a mutable/animated Drawable between views. */
internal object BackgroundImageLoader {
    private val executor = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "HyperBackground-Decode").apply { isDaemon = true }
    }
    private val bitmaps = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    private fun maxEdge(resources: Resources, zoom: Int): Int {
        val metrics = resources.displayMetrics
        return (maxOf(metrics.widthPixels, metrics.heightPixels) *
            zoom.coerceIn(100, 200) / 100f).toInt().coerceAtLeast(1)
    }

    private fun key(resources: Resources, mediaKey: String, zoom: Int) =
        "$mediaKey:${maxEdge(resources, zoom)}"

    fun cached(resources: Resources, mediaKey: String, zoom: Int = 100): Drawable? =
        bitmaps.get(key(resources, mediaKey, zoom))?.let { BitmapDrawable(resources, it) }

    /**
     * fix3：**先出一张缩略图，再出原图**。
     *
     * 这才是「首帧白闪」的通用解法，不再逐页清底、也不动窗口底色：
     * 背景图解码要几百毫秒，这段时间屏幕上什么都没有，用户看到的就是窗口白。
     * 把同一张图先以 64px 解出来垫上（它走的是同一条 opacity 通道，
     * 60% 的用户依旧是 60%），颜色与最终画面一致，白闪自然消失。
     * 缩略图解码只有几毫秒，远快于原图。
     */
    private val previews = object : LruCache<String, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    fun loadPreview(
        mediaKey: String,
        source: () -> ImageDecoder.Source,
        onResult: (Result<Bitmap>) -> Unit,
    ): Future<*> = executor.submit {
        val result = runCatching {
            previews.get(mediaKey) ?: ImageDecoder.decodeBitmap(source()) { decoder, info, _ ->
                val w = info.size.width.coerceAtLeast(1)
                val h = info.size.height.coerceAtLeast(1)
                val scale = 64f / maxOf(w, h).toFloat()
                decoder.setTargetSize(
                    (w * scale).toInt().coerceAtLeast(1),
                    (h * scale).toInt().coerceAtLeast(1),
                )
                // 软件位图：缩略图会被反复 draw，硬件位图在部分页面上不支持直接绘制。
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }.also { previews.put(mediaKey, it) }
        }
        if (!Thread.currentThread().isInterrupted) onResult(result)
    }

    fun load(
        resources: Resources,
        mediaKey: String,
        zoom: Int = 100,
        source: () -> ImageDecoder.Source,
        onResult: (Result<Drawable>) -> Unit,
    ): Future<*> = executor.submit {
        val result = runCatching {
            cached(resources, mediaKey, zoom) ?: ImageDecoder.decodeDrawable(source()) { decoder, info, _ ->
                val (width, height) = backgroundDecodeSize(info.size.width, info.size.height, maxEdge(resources, zoom))
                decoder.setTargetSize(width, height)
            }.also { drawable ->
                // AnimatedImageDrawable carries playback/callback state and must stay view-local.
                if (drawable is BitmapDrawable) bitmaps.put(key(resources, mediaKey, zoom), drawable.bitmap)
            }
        }
        if (!Thread.currentThread().isInterrupted) onResult(result)
    }
}
