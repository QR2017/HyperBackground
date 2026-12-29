package com.ciallo.hyperbackground

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.media.MediaPlayer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import com.ciallo.hyperbackground.util.FirstFrameCallback
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Future

internal class BackgroundMediaView(
    context: Context,
    private val source: BackgroundContract.Source,
) : FrameLayout(context), TextureView.SurfaceTextureListener {

    private var imageView: ImageView? = null

    /**
     * 底图：同一张图片压暗后铺满，作为不透明衬底。
     *
     * 解决的问题：`alpha = opacity/100` 作用在图上，而图下面是不透明的窗口底色
     * （浅色主题下是 #FFF3F3F3）。于是「60% 图 + 40% 白」把照片漂成一片惨白；
     * 深色主题底色是黑的，「60% 图 + 40% 黑」只是变暗，所以只有深色看着正常。
     *
     * 加这一层之后，透明度叠的是「压暗的同图」，永远不会露出窗口底色。
     * 压暗系数随透明度联动：opacity=100 时系数 1.0（完全被上层盖住），
     * opacity 越低系数越低 —— 滑块仍然表现为「越低越淡」，但淡的是图自己，不是白。
     */
    private var baseView: ImageView? = null
    private var baseDrawable: Drawable? = null
    private var textureView: TextureView? = null
    private var imageDrawable: Drawable? = null
    private var mediaPlayer: MediaPlayer? = null
    private var dataDescriptor: ParcelFileDescriptor? = null
    private var imageLayoutListener: View.OnLayoutChangeListener? = null
    private var lastImageDisplayBounds: RectF? = null
    private var lastImageDisplayScale = 1f
    private var videoWidth = 0
    private var videoHeight = 0
    private var hostResumed = true
    private var disposed = false
    val isDisposed: Boolean get() = disposed
    private var imageTask: Future<*>? = null
    private var videoFrameAvailable = false
    private var videoBrightnessMask: View? = null
    private val firstFrame = FirstFrameCallback(this)
    val hasRenderedFrame: Boolean get() = firstFrame.isReady
    var onFirstFrame: (() -> Unit)?
        get() = firstFrame.onReady
        set(value) { firstFrame.onReady = value }
    var isReady = false
        private set
    var loadFailed = false
        private set
    var onImageDisplayBoundsChanged: ((RectF, Float) -> Unit)? = null
        set(value) {
            field = value
            val bounds = lastImageDisplayBounds
            if (value != null && bounds != null && !disposed) {
                value(RectF(bounds), lastImageDisplayScale)
            }
        }
    var onReady: (() -> Unit)? = null
        set(value) {
            field = value
            if (isReady && !disposed) value?.invoke()
        }

    init {
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO)
        isClickable = false
        isFocusable = false
        // 图片走「双层」方案（见 baseView 注释）：容器必须保持不透明，透明度下沉到图层。
        // 视频无法复制一层纹理，仍沿用容器 alpha。
        alpha = if (source.isVideo()) source.opacity / 100f else 1f
        if (Build.VERSION.SDK_INT >= 31 && source.blurEnabled && source.blurRadius > 0) {
            val radius = source.blurRadius.toFloat()
            setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP))
        } else if (Build.VERSION.SDK_INT >= 31) {
            setRenderEffect(null)
        }
        if (source.isVideo()) {
            createVideoView()
        } else {
            createImageView()
        }
    }

    fun sourceKey(): String = source.cacheKey()

    fun onHostResume() {
        hostResumed = true
        (imageDrawable as? AnimatedImageDrawable)?.start()
        mediaPlayer?.let { player ->
            try {
                player.start()
            } catch (_: IllegalStateException) {
                // The asynchronous prepare callback will start it later.
            }
        }
    }

    fun onHostStop() {
        hostResumed = false
        (imageDrawable as? AnimatedImageDrawable)?.stop()
        mediaPlayer?.let { player ->
            try {
                if (player.isPlaying) player.pause()
            } catch (_: IllegalStateException) {
                // Already released or still preparing.
            }
        }
    }

    fun dispose() {
        disposed = true
        baseView?.setImageDrawable(null)
        baseDrawable = null
        onReady = null
        onImageDisplayBoundsChanged = null
        lastImageDisplayBounds = null
        firstFrame.dispose()
        imageTask?.cancel(true)
        imageTask = null
        (imageDrawable as? AnimatedImageDrawable)?.stop()
        releasePlayer()
        textureView?.setSurfaceTextureListener(null)
        imageLayoutListener?.let { listener ->
            imageView?.removeOnLayoutChangeListener(listener)
        }
        imageLayoutListener = null
        removeAllViews()
    }

    private fun createImageView() {
        val view = object : ImageView(context) {
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                if (drawable != null && !loadFailed) firstFrame.afterDraw()
            }
        }
        imageView = view
        view.adjustViewBounds = false
        // 底图先加，保证绘制顺序在下（后加的在上）。
        val base = ImageView(context)
        base.adjustViewBounds = false
        base.isClickable = false
        base.isFocusable = false
        baseView = base
        addView(
            base, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        )
        addView(
            view, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        )
        val mediaKey = "remote:${source.slot}:${source.random}:${source.mime}:${source.size}:${source.modified}"
        val cached = BackgroundImageLoader.cached(resources, mediaKey, source.zoom)
        if (cached != null) {
            bindImage(cached)
            return
        }
        imageTask = BackgroundImageLoader.load(resources, mediaKey, source.zoom, source = {
            ImageDecoder.createSource(Callable {
                AssetFileDescriptor(source.openFile(), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
            })
        }) { result ->
            post {
                if (!disposed) result.fold(::bindImage) {
                    loadFailed = true
                    Log.e(TAG, "Cannot decode background", it)
                }
            }
        }
    }

    private fun bindImage(drawable: Drawable) {
        imageDrawable = drawable
        imageView?.setImageDrawable(drawable)
        // 动态图（GIF/WebP 动图）不复制第二份：AnimatedImageDrawable 两实例共享底层帧序列，
        // 互相 stop/start 会打架。这类图退回旧行为（容器 alpha + 不垫底图）。
        val animated = drawable is AnimatedImageDrawable
        val copy = if (animated) {
            null
        } else {
            try {
                drawable.constantState?.newDrawable(resources)?.mutate()
            } catch (_: Throwable) {
                null
            }
        }
        baseDrawable = copy
        baseView?.setImageDrawable(copy)
        applyBaseDim()
        // 静态图：透明度下沉到上层，容器保持不透明，底下永远有同图衬底。
        // 动态图/副本失败：退回容器 alpha（原来的行为）。
        alpha = if (copy == null) source.opacity.coerceIn(0, 100) / 100f else 1f
        imageView?.alpha = if (copy == null) 1f else source.opacity.coerceIn(0, 100) / 100f
        applyImageBrightness()
        applyImageScale()
        (drawable as? AnimatedImageDrawable)?.let {
            it.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
            if (hostResumed) it.start()
        }
        markReady()
    }

    private fun markReady() {
        if (disposed || isReady || loadFailed) return
        isReady = true
        onReady?.invoke()
    }

    // 背景亮度：对图片用 ColorMatrix 缩放 RGB 通道实现（100=原图，<100 变暗，>100 提亮），
    // 不改动原始 Drawable，GPU 处理、仅创建时设一次，无逐帧开销。
    private fun applyImageBrightness() {
        val view = imageView ?: return
        val b = source.brightness
        if (b == BackgroundContract.BRIGHTNESS_DEFAULT) {
            view.colorFilter = null
            return
        }
        val s = b / 100f
        val cm = ColorMatrix()
        cm.setScale(s, s, s, 1f)
        view.colorFilter = ColorMatrixColorFilter(cm)
    }

    /**
     * 底图压暗系数随透明度联动：
     *   result = o + (1-o)*baseScale，baseScale = 0.25 + 0.75*o
     * o=1.0 → 1.00（上层全不透明，底图不可见）
     * o=0.6 → 0.915（几乎原亮度，只是不再被白底漂白）
     * o=0.2 → 0.55（明显变暗，但仍是图自己的颜色）
     * o=0.0 → 0.25（只剩暗衬底，不会出现纯白）
     * 亮度参数另行叠加，保持与上层一致。
     */
    private fun applyBaseDim() {
        val view = baseView ?: return
        if (baseDrawable == null) {
            view.alpha = 0f
            return
        }
        val o = source.opacity.coerceIn(0, 100) / 100f
        val dim = 0.25f + 0.75f * o
        val brightness = source.brightness / 100f
        val scale = (dim * brightness).coerceIn(0f, 1f)
        val cm = ColorMatrix()
        cm.setScale(scale, scale, scale, 1f)
        view.colorFilter = ColorMatrixColorFilter(cm)
        view.alpha = 1f
    }

    // 仅首页（HOME）与拨号盘（CONTACTS_DIALPAD）提供缩放/定位滑块，用 MATRIX 微调；
    // 其它通道（全局二级页 GLOBAL、通讯录整页 CONTACTS 等）无缩放参数（zoom 恒 100、
    // focus 恒 50），直接用系统 CENTER_CROP 等比铺满并居中，既不出现矩阵错位，也不挂
    // layout 监听，省去逐帧布局回调开销。
    private fun applyImageScale() {
        val view = imageView ?: return
        imageLayoutListener?.let { view.removeOnLayoutChangeListener(it) }
        imageLayoutListener = null
        val matrixScaled = BackgroundContract.HOME == source.slot ||
            BackgroundContract.CONTACTS_DIALPAD == source.slot
        if (!matrixScaled) {
            view.scaleType = ImageView.ScaleType.CENTER_CROP
            view.imageMatrix = null
            baseView?.let {
                it.scaleType = ImageView.ScaleType.CENTER_CROP
                it.imageMatrix = null
            }
            return
        }
        // MATRIX 定位依赖 media 的屏幕坐标（getLocationOnScreen），需在布局后（进入视图树、位置确定）计算，
        // 故注册 layout 监听并兜底 post 到下一帧，确保定位一定落地。
        view.scaleType = ImageView.ScaleType.MATRIX
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateImageCropMatrix()
        }
        imageLayoutListener = listener
        view.addOnLayoutChangeListener(listener)
        updateImageCropMatrix()
        view.post { updateImageCropMatrix() }
    }

    // HOME：以自身视口为参照，scale=max(vw/dw,vh/dh)*zoom；100/50/50 与系统
    // CENTER_CROP 一致。拨号盘（CONTACTS_DIALPAD）沿用整屏宽度基准做纵向定位。
    private fun updateImageCropMatrix() {
        val view = imageView ?: return
        val drawable = imageDrawable ?: return
        if (view.scaleType != ImageView.ScaleType.MATRIX) return
        val dw = drawable.intrinsicWidth
        val dh = drawable.intrinsicHeight
        if (dw <= 0 || dh <= 0) return
        val vh = view.height
        if (vh <= 0) return // 视口高度未就绪，等布局监听 / post 回调再算
        val zoom = source.zoom.coerceIn(1, 200) / 100f

        if (BackgroundContract.HOME == source.slot) {
            val vw = view.width
            if (vw <= 0) return
            val baseScale = maxOf(vw.toFloat() / dw, vh.toFloat() / dh)
            val scale = baseScale * zoom
            val scaledW = dw * scale
            val scaledH = dh * scale
            val fx = source.focusX.coerceIn(0, 100) / 100f
            val fy = source.focusY.coerceIn(0, 100) / 100f
            val dx = (vw - scaledW) * fx
            val dy = (vh - scaledH) * fy
            val matrix = Matrix()
            matrix.setScale(scale, scale)
            matrix.postTranslate(Math.round(dx).toFloat(), Math.round(dy).toFloat())
            view.imageMatrix = matrix
            baseView?.imageMatrix = matrix
            publishImageDisplayBounds(matrix, dw, dh, zoom)
            return
        }

        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        if (screenW <= 0) return
        val scale = screenW.toFloat() / dw * zoom
        val scaledW = dw * scale
        val scaledH = dh * scale
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val dx = (screenW - scaledW) / 2f - loc[0]
        val fy = source.focusY.coerceIn(0, 100) / 100f
        val dy = (vh - scaledH) * fy
        val matrix = Matrix()
        matrix.setScale(scale, scale)
        matrix.postTranslate(Math.round(dx).toFloat(), Math.round(dy).toFloat())
        view.imageMatrix = matrix
        baseView?.imageMatrix = matrix
        publishImageDisplayBounds(matrix, dw, dh, zoom)
    }

    private fun publishImageDisplayBounds(matrix: Matrix, width: Int, height: Int, zoom: Float) {
        if (BackgroundContract.CONTACTS_DIALPAD != source.slot) return
        val bounds = RectF(0f, 0f, width.toFloat(), height.toFloat())
        matrix.mapRect(bounds)
        lastImageDisplayBounds = RectF(bounds)
        lastImageDisplayScale = zoom
        onImageDisplayBoundsChanged?.invoke(RectF(bounds), zoom)
    }

    private fun createVideoView() {
        val view = TextureView(context)
        textureView = view
        view.isOpaque = false
        view.surfaceTextureListener = this
        addView(
            view, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        )
        applyVideoBrightness()
    }

    // 视频亮度：TextureView 无法用 colorFilter，故用叠加半透明遮罩近似——变暗叠黑、提亮叠白（封顶
    // 0.5 防过曝）。遮罩仅创建时加一次，随内容通道透明度自然生效。
    private fun applyVideoBrightness() {
        val b = source.brightness
        if (b == BackgroundContract.BRIGHTNESS_DEFAULT) return
        val overlayColor: Int
        val overlayAlpha: Float
        if (b < BackgroundContract.BRIGHTNESS_DEFAULT) {
            overlayColor = 0xFF000000.toInt()
            overlayAlpha = 1f - b / 100f // 0..1（越暗越黑）
        } else {
            overlayColor = 0xFFFFFFFF.toInt()
            overlayAlpha = minOf(0.5f, b / 100f - 1f) // 0..0.5（越亮越白，封顶）
        }
        val mask = View(context)
        videoBrightnessMask = mask
        // An empty TextureView must not darken the system background while video is preparing.
        mask.visibility = View.INVISIBLE
        mask.setBackgroundColor(overlayColor)
        mask.alpha = overlayAlpha
        mask.isClickable = false
        mask.isFocusable = false
        addView(
            mask, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        )
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        startPlayer(surface)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        updateVideoTransform()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        releasePlayer()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (disposed || loadFailed) return
        firstFrame.afterDraw()
        if (videoFrameAvailable) return
        videoFrameAvailable = true
        videoBrightnessMask?.visibility = View.VISIBLE
        post { markReady() }
    }

    private fun startPlayer(surfaceTexture: SurfaceTexture) {
        releasePlayer()
        try {
            val descriptor = source.openFile()
            dataDescriptor = descriptor

            val player = MediaPlayer()
            mediaPlayer = player
            player.setDataSource(descriptor.fileDescriptor)
            val surface = Surface(surfaceTexture)
            player.setSurface(surface)
            surface.release()
            player.isLooping = true
            player.setVolume(0f, 0f)
            player.setOnVideoSizeChangedListener { _, width, height ->
                videoWidth = width
                videoHeight = height
                updateVideoTransform()
            }
            player.setOnPreparedListener { mp ->
                closeDescriptor()
                videoWidth = mp.videoWidth
                videoHeight = mp.videoHeight
                updateVideoTransform()
                if (hostResumed) mp.start()
            }
            player.setOnErrorListener { _, what, extra ->
                loadFailed = true
                Log.e(TAG, "Video background failed: $what/$extra")
                closeDescriptor()
                true
            }
            player.prepareAsync()
        } catch (error: Throwable) {
            loadFailed = true
            Log.e(TAG, "Cannot start video background", error)
            releasePlayer()
        }
    }

    private fun updateVideoTransform() {
        val view = textureView ?: return
        if (videoWidth <= 0 || videoHeight <= 0) return
        val viewWidth = view.width
        val viewHeight = view.height
        if (viewWidth <= 0 || viewHeight <= 0) return

        // 单一缩放模式（与图片一致）：TextureView 默认 FIT_XY 铺满，先以贴满基准(cover)×zoom 得到目标尺寸，
        // 再用矩阵把默认铺满还原成该尺寸，最后按横纵向焦点定位。
        // 缩放大小 1-200 → 倍数 0.01-2.0（100=贴满基准，>100 放大溢出、<100 缩小留边）。
        val zoom = source.zoom / 100f
        val baseScale = maxOf(
            viewWidth.toFloat() / videoWidth,
            viewHeight.toFloat() / videoHeight,
        ) // cover 基准
        val scaledWidth = videoWidth * baseScale * zoom
        val scaledHeight = videoHeight * baseScale * zoom
        // 相对「默认铺满」的缩放系数（默认铺满 = viewW×viewH）。
        val scaleX = scaledWidth / viewWidth
        val scaleY = scaledHeight / viewHeight
        val fx = source.focusX.coerceIn(0, 100) / 100f
        val fy = source.focusY.coerceIn(0, 100) / 100f

        val matrix = Matrix()
        // 绕左上角缩放，再按焦点平移定位：(view - scaled) * focus，放大/缩小都成立，默认 0.5 居中。
        matrix.setScale(scaleX, scaleY, 0f, 0f)
        matrix.postTranslate((viewWidth - scaledWidth) * fx, (viewHeight - scaledHeight) * fy)
        view.setTransform(matrix)
    }

    private fun releasePlayer() {
        closeDescriptor()
        val player = mediaPlayer
        mediaPlayer = null
        if (player != null) {
            try {
                player.setSurface(null)
                player.reset()
            } catch (_: Throwable) {
                // Ignore stale player state.
            }
            try {
                player.release()
            } catch (_: Throwable) {
                // Ignore stale player state.
            }
        }
    }

    private fun closeDescriptor() {
        val descriptor = dataDescriptor
        dataDescriptor = null
        if (descriptor != null) {
            try {
                descriptor.close()
            } catch (_: IOException) {
                // Nothing else to do.
            }
        }
    }

    override fun onDetachedFromWindow() {
        dispose()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val TAG = "HyperBackground"
    }
}
