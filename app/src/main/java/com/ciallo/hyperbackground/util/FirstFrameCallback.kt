package com.ciallo.hyperbackground.util

import android.view.View
import android.view.ViewTreeObserver

/** Keeps the previous background alive until a frame containing its replacement is submitted. */
internal class FirstFrameCallback(private val view: View) {
    var isReady = false
        private set
    var onReady: (() -> Unit)? = null
        set(value) {
            field = value
            if (disposed) return
            if (isReady) {
                value?.invoke()
            } else if (value != null) {
                // onReady 通常是在 addView 之后才赋值：首次绘制时它是 null，
                // afterDraw 会直接返回，而之后没有任何东西保证会再画一次。
                // 于是在这里就把兜底计时器点着，不依赖「下次重绘」这种运气。
                armFallback()
            }
        }

    private var disposed = false
    private var pending = false
    private var fallbackArmed = false
    private var observer: ViewTreeObserver? = null
    private val complete = Runnable {
        pending = false
        fallbackArmed = false
        observer = null
        view.removeCallbacks(fallback)
        if (!disposed && view.isAttachedToWindow && view.isShown) {
            isReady = true
            onReady?.invoke()
        }
    }
    // Finish on the UI queue, outside the traversal that drew the replacement.
    private val frameCommitted = Runnable { view.post(complete) }

    /**
     * 兜底：帧提交回调不保证一定来。
     *
     * 现场证据（diag27 日志）：设置二级页 `isReady=true` 但 `rendered=false`，
     * 说明 `registerFrameCommitCallback` 挂上了、图片也画了，**回调却始终没到**。
     * 而所有「清掉原生白底」的动作都挂在 onReady 上 —— 回调不来，清底就一次都不跑，
     * 用户看到的就是原始白页面（与「看不到背景图，就是原始画面」完全对上）。
     *
     * 所以补一个超时：只要图层确实挂在窗口上，500ms 后仍然算就绪。
     * 这里只检查 isAttachedToWindow，不放 isShown —— 帧提交没来本身就可能是
     * 因为某种可见性判定抖动造成的，再卡 isShown 就会永远等不到。
     */
    private val fallback: Runnable = Runnable {
        if (disposed || isReady || !fallbackArmed) return@Runnable
        if (!view.isAttachedToWindow) {
            // 还没挂上窗口就再等一轮，最多重试有限次数，避免无限重投。
            if (fallbackRetries < 6) {
                fallbackRetries++
                view.postDelayed(fallback, 300L)
            } else {
                fallbackArmed = false
            }
            return@Runnable
        }
        fallbackArmed = false
        pending = false
        observer = null
        isReady = true
        onReady?.invoke()
    }

    private var fallbackRetries = 0

    private fun armFallback() {
        if (disposed || isReady || fallbackArmed) return
        fallbackArmed = true
        fallbackRetries = 0
        view.postDelayed(fallback, 500L)
    }

    /** Call after drawing real image content or a video texture with an available frame. */
    fun afterDraw() {
        if (disposed || isReady || pending || onReady == null ||
            !view.isAttachedToWindow || !view.isShown || view.width <= 0 || view.height <= 0) return
        pending = true
        armFallback()
        if (view.isHardwareAccelerated) {
            val tree = view.viewTreeObserver
            if (tree.isAlive) {
                observer = tree
                tree.registerFrameCommitCallback(frameCommitted)
            } else {
                pending = false
            }
        } else {
            // Software rendering has no frame-commit callback; the draw has already completed.
            view.post(complete)
        }
    }

    fun dispose() {
        disposed = true
        isReady = false
        fallbackArmed = false
        onReady = null
        view.removeCallbacks(fallback)
        observer?.takeIf { it.isAlive }?.unregisterFrameCommitCallback(frameCommitted)
        observer = null
        view.removeCallbacks(complete)
    }
}
