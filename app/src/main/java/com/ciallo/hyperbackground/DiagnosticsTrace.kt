package com.ciallo.hyperbackground

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import com.ciallo.hyperbackground.util.RootShell
import com.ciallo.hyperbackground.util.hookMethod
import java.io.File
import android.widget.TextView
import java.util.WeakHashMap

/**
 * 诊断追踪（仅本 fork 使用）。
 *
 * 目的：浅色模式下自定义背景被不透明/半透明层遮挡时，需要知道「到底是谁盖住了」。
 * 做法：在 Activity resume 后延迟若干次快照，把整棵视图树逐层 dump 成文本，
 * 记录 id、类名、尺寸、可见性、alpha、z 轴、background 的真实 ARGB（采样自 drawable 副本），
 * 再通过 root 落盘到 /sdcard/HyperBG/，由用户回传分析。
 *
 * 只在开关 `diag_trace_enabled` 打开时生效，默认打开；关闭后不产生任何额外开销。
 */
internal object DiagnosticsTrace {
    // 触发 CI 重建标记，诊断逻辑不变。

    /** 模块自身偏好里的开关；与背景通道同一份 SharedPreferences。 */
    private const val KEY_ENABLED = "diag_trace_enabled"

    /**
     * 候选输出目录，按顺序尝试。
     * HyperOS 上 /sdcard 是 FUSE 挂载，某些 root 方案写不进去，因此多备几个落点；
     * /data/local/tmp 一定可写，可用 adb pull 取回。
     */
    private val OUT_DIRS = listOf(
        // Download 优先：Android 11+ 的文件管理器基本看不到 /sdcard 根目录下的自建文件夹，
        // 但 Download 是标准目录，一定可见。
        "/sdcard/Download/HyperBG",
        "/sdcard/HyperBG",
        "/storage/emulated/0/Download/HyperBG",
        "/data/local/tmp/HyperBG",
    )

    /**
     * 单文件追加日志：全进程只产出一个文件，心跳与每份 trace 都是文件里的一段，
     * 用户导出时不用再拼 6 个 txt（diag9 现场就是 2 个心跳 + 4 份 trace）。
     */
    /**
     * 日志文件名按「包名」分开。
     *
     * 原先是全进程共用一个 `HyperBG-log-<版本>.txt`，这是 diag12 丢掉所有页面的元凶：
     * 每个被注入的 app 进程各有一份内存缓冲，写盘时先按同名删旧文件再整份重写，
     * 于是「最后写盘的那个进程」把别的进程记录整个覆盖掉——
     * 用户明明开了十几个页面，文件里只剩最后停留的那一页。
     *
     * MediaStore 里跨 app 读写别人的文件是不允许的（本 fork 的 su 通道也不可用），
     * 所以「一个文件装所有 app」在无 root 前提下做不到。改为一个 app 一个文件，
     * 设置相关页面通常只会产出 1~2 个文件，且每个都完整。
     */
    private fun logFile(): String {
        val pkg = runCatching { HookRuntime.targetPackage }.getOrNull() ?: "unknown"
        return "HyperBG-log-${BuildConfig.VERSION_NAME}-$pkg.txt"
    }

    /**
     * 「只放我要的内容」的那份日志。
     *
     * 用户提了很合理的一句：既然我只要 ablate 段，为什么让他去几万字里翻。
     * 所以另起一个小文件，全程只写：版本号 / 三个采样点的颜色 / 消融实验结果。
     * 几百字节，一眼看完，不用找、不用复制。
     */
    private fun compactFile(): String {
        val pkg = runCatching { HookRuntime.targetPackage }.getOrNull() ?: "unknown"
        return "HyperBG-ablate-${BuildConfig.VERSION_NAME}-$pkg.txt"
    }

    /** 每个进程只在文件开头写一次会话信息。 */
    private val sessionOpened = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 每次 resume 后采样的延迟（毫秒）：先抓首帧，再抓稳定态。 */
    private val SNAPSHOT_DELAYS = longArrayOf(0L, 350L, 1200L)

    /** 单文件上限，避免图形/视频页把日志刷到几十 MB。 */
    private const val MAX_LINES = 4000

    private const val MAX_DEPTH = 40

    /** 同一个 Activity 最多记录几轮（换页会消耗一轮）。 */
    private const val MAX_ROUNDS_PER_ACTIVITY = 12

    private var installed = false

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * 去重键从「Activity 实例」改成「页面内容签名」。
     *
     * 原实现按实例去重，结果 `SubSettings` 这种「一个实例承载多个设置页」的容器
     * 只记录第一次停留的页面，之后在同一 Activity 里换页一律被当成重复跳过。
     * 现在按可见文字组成的签名判断是否同一页，换页就重新记。
     */
    private val lastSignature = WeakHashMap<Activity, String>()

    /** 每个 Activity 最多记几轮，防止滚动/动态文案把日志刷爆。 */
    private val dumpRounds = HashMap<String, Int>()

    /** 页面内容变化检测的节流时间。 */
    private var lastWatchAt = 0L

    private val sampled = HashMap<String, Int>()

    fun install() {
        if (installed) return
        installed = true
        runCatching {
            hookMethod(Activity::class.java, "onPostResume") {
                val activity = thisObject as? Activity ?: return@hookMethod
                schedule(activity)
            }
        }.onFailure { HookRuntime.log("[HyperBG-trace] onPostResume hook failed: $it") }
        // onNewIntent / 页面内切换 Fragment 不重建 Activity 时补一次。
        runCatching {
            hookMethod(Activity::class.java, "onNewIntent", android.content.Intent::class.java) {
                val activity = thisObject as? Activity ?: return@hookMethod
                schedule(activity)
            }
        }
        HookRuntime.log("[HyperBG-trace] installed")
        // su 可能弹授权框阻塞主线程，心跳放后台；一个进程只写一次。
        kotlin.concurrent.thread(start = true, isDaemon = true, name = "hyperbg-trace-hb") {
            // 注入时机早于 Application.onCreate，currentApplication() 可能还是 null，
            // 因此重试几次，等到进程真正起来再写。
            for (attempt in 0 until 6) {
                val done = runCatching { heartbeat() }.getOrDefault(false)
                if (done) return@thread
                Thread.sleep(1500)
            }
            HookRuntime.log("[HyperBG-trace] heartbeat gave up after retries")
        }
    }

    /**
     * 安装时立刻写一个心跳文件，用来区分「模块根本没注入」和「注入了但页面没抓到」。
     * 同时把 su 探测结果写进文件，方便判断 root 通道是否可用。
     * 返回 true 表示已写入成功。
     */
    private fun heartbeat(): Boolean {
        val pkg = HookRuntime.targetPackage ?: "unknown"
        val section = buildString {
            appendLine()
            appendLine("===== section: heartbeat ($pkg) ${now()} =====")
            val probe = runCatching { RootShell.run("id") }
            val result = probe.getOrNull()
            appendLine("suExit=${result?.exitCode ?: -999}")
            appendLine("suStdout=${result?.stdout?.replace("\n", " ") ?: probe.exceptionOrNull()}")
            appendLine("suStderr=${result?.stderr?.replace("\n", " ") ?: ""}")
            appendLine("===== end section =====")
        }
        val ctx = appContext()
        if (ctx == null) {
            HookRuntime.log("[HyperBG-trace] heartbeat: no application context yet")
            return false
        }
        return appendSection(ctx, section)
    }

    private fun enabled(): Boolean = try {
        HookRuntime.preferences().getBoolean(KEY_ENABLED, true)
    } catch (_: Throwable) {
        true
    }

    private fun schedule(activity: Activity) {
        if (!enabled()) return
        val sig = quickSignature(activity)
        if (lastSignature[activity] == sig) return
        if (isFinishing(activity)) return
        val key = activity.javaClass.name
        val rounds = dumpRounds[key] ?: 0
        if (rounds >= MAX_ROUNDS_PER_ACTIVITY) return
        dumpRounds[key] = rounds + 1
        lastSignature[activity] = sig
        watchContentChange(activity)
        val packageName = activity.packageName
        val activityName = activity.javaClass.name
        for (delay in SNAPSHOT_DELAYS) {
            mainHandler.postDelayed({
                runCatching { dump(activity, packageName, activityName, delay) }
                    .onFailure { HookRuntime.log("[HyperBG-trace] dump failed: $it") }
            }, delay)
        }
    }

    private fun isFinishing(activity: Activity): Boolean =
        activity.isFinishing || activity.isDestroyed

    /**
     * 监听页面内换页。
     *
     * 设置类 app 的「列表页 → 二级页」多数发生在同一个 Activity 内（Fragment 事务），
     * 不会触发 Activity.onResume，所以只挂 onPostResume 会漏掉绝大部分页面。
     * 这里挂一个全局布局监听，用内容签名判断是否换了页，换了就补记一轮。
     */
    private fun watchContentChange(activity: Activity) {
        // 每个 Activity 只挂一个监听器：schedule() 会在每次换页时被调用，
        // 若在此处无条件 addOnGlobalLayoutListener，监听器会不断堆积。
        if (watchedActivities.containsKey(activity)) return
        val root = activity.window?.decorView as? ViewGroup ?: return
        val observer = root.viewTreeObserver
        if (!observer.isAlive) return
        watchedActivities[activity] = true
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            val now = SystemClock.uptimeMillis()
            if (now - lastWatchAt < 800L) return@OnGlobalLayoutListener
            lastWatchAt = now
            if (isFinishing(activity)) return@OnGlobalLayoutListener
            if (!enabled()) return@OnGlobalLayoutListener
            val sig = quickSignature(activity)
            if (lastSignature[activity] != sig) schedule(activity)
        }
        observer.addOnGlobalLayoutListener(listener)
        watchers.add(listener to root)
    }

    /** 已挂监听器的 Activity，避免重复挂载。 */
    private val watchedActivities = WeakHashMap<Activity, Boolean>()

    /** 监听器需要留引用，否则可能被回收；Activity 销毁后统一摘掉。 */
    private val watchers = ArrayList<Pair<ViewTreeObserver.OnGlobalLayoutListener, ViewGroup>>()

    /**
     * 页面内容签名：取若干条短文本拼起来。
     * 设置页面的标题、条目文案各不相同，足够区分「列表页 / 二级页 / 弹窗」。
     */
    private fun quickSignature(activity: Activity): String {
        val root = activity.window?.decorView as? ViewGroup ?: return "?"
        val sb = StringBuilder()
        var visited = 0
        fun walk(view: View, depth: Int) {
            if (visited >= 400 || sb.length >= 300) return
            visited++
            if (view is TextView) {
                val t = view.text?.toString()?.trim()
                if (!t.isNullOrEmpty() && t.length < 30) sb.append(t).append('|')
            }
            if (view is ViewGroup && depth < 12) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
            }
        }
        walk(root, 0)
        return sb.toString()
    }

    private fun dump(activity: Activity, packageName: String, activityName: String, delay: Long) {
        if (activity.isFinishing || activity.isDestroyed) return
        val window: Window = activity.window ?: return
        val decor = window.decorView ?: return
        sampled.clear()

        val lines = ArrayList<String>(1024)
        val config = activity.resources.configuration
        lines.add("# HyperBackground diagnostics trace")
        lines.add("package=$packageName")
        lines.add("activity=$activityName")
        lines.add("delayMs=$delay")
        lines.add("sdk=${android.os.Build.VERSION.SDK_INT}")
        lines.add("uiModeNight=${config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES}")
        lines.add("themeMode=${readThemeMode(activity)}")
        lines.add("bgConfig=${readBackgroundConfig()}")
        lines.add("screen=${activity.resources.displayMetrics.widthPixels}x" +
            "${activity.resources.displayMetrics.heightPixels} density=${activity.resources.displayMetrics.density}")
        lines.add("windowBackground=${describe(window.decorView.background)}")
        // 代码到底跑到没有：前几版一直在猜「改了但没生效」还是「压根没跑到」，
        // 这行把累加计数直接写进 trace，一看就知道。
        lines.add("debugStats=${BackgroundApplier.debugStats()}")
        lines.add("decor=${describeView(decor, 0, "0")}")
        lines.add("")
        // 不再整棵树全量 dump：前十几版证明白不在任何 View 的 bg/fg 上，
        // 全量树一次几万字，用户还得自己翻。这里只列「真的带背景或前景」的层，
        // 以及大面积层，够定位就行。
        collectInteresting(decor, lines, 0, "0")

        logSummary(packageName, activityName, delay, lines)

        val body = buildString {
            appendLine()
            appendLine(
                "===== section: trace $packageName/${activityName.substringAfterLast('.')} " +
                    "delay=${delay}ms ${now()} =====",
            )
            appendLine(lines.joinToString("\n"))
            appendLine("===== end section =====")
        }
        // 写盘走 su，可能阻塞，放后台线程
        kotlin.concurrent.thread(start = true, isDaemon = true, name = "hyperbg-trace-w") {
            runCatching { appendSection(activity, body) }
                .onFailure { HookRuntime.log("[HyperBG-trace] write failed: $it") }
        }
        // 同一时刻抓一次真实像素，和视图树配对看：树说不白、屏幕白 = 白来自背后的合成。
        runCatching { dumpPixels(activity, packageName, activityName, delay, collectSamplePoints(activity)) }
            .onFailure { HookRuntime.log("[HyperBG-trace] pixels failed: $it") }
        // 稳定态（1200ms）做一次消融实验，直接测出「谁在画白」。
        if (delay >= 1200L) {
            runCatching { startAblation(activity, packageName, activityName) }
                .onFailure { HookRuntime.log("[HyperBG-trace] ablate failed: $it") }
            // 平面消融之后紧接着往下钻，答案直接落到叶子。
            mainHandler.postDelayed({
                runCatching { startDescent(activity, packageName, activityName) }
                    .onFailure { HookRuntime.log("[HyperBG-trace] descent failed: $it") }
            }, 6000L)
        }
    }

    /** 一个待采样的屏幕点。 */
    private class SamplePoint(val x: Int, val y: Int, val label: String)

    /**
     * 逐像素取证：把窗口真实画面抓成位图，在若干代表点上读颜色。
     *
     * 为什么需要它：视图树的 bg/fg 只能说明「这一层自己画什么」，说明不了
     * 「屏幕上这一块看起来是什么颜色」。浅色下条目既没有 bg 也没有 fg，
     * 却仍然是白的——那白一定来自「它后面」的合成结果，光看树永远看不出来。
     * 这里直接读屏幕像素，白色区域一次点名，不用再猜。
     */
    private fun dumpPixels(
        activity: Activity,
        packageName: String,
        activityName: String,
        delay: Long,
        points: List<SamplePoint>,
    ) {
        if (points.isEmpty()) return
        if (android.os.Build.VERSION.SDK_INT < 26) return
        val window = activity.window ?: return
        val decor = window.decorView
        val w = decor.width
        val h = decor.height
        if (w <= 0 || h <= 0) return
        val bmp = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            return
        }
        try {
            android.view.PixelCopy.request(window, bmp, { result ->
                try {
                    if (result != android.view.PixelCopy.SUCCESS) return@request
                    val sb = StringBuilder()
                    sb.appendLine()
                    sb.appendLine(
                        "===== section: pixels $packageName/${activityName.substringAfterLast('.')} " +
                            "delay=${delay}ms ${now()} =====",
                    )
                    var white = 0
                    val compact = StringBuilder()
                    for (p in points) {
                        if (p.x < 0 || p.y < 0 || p.x >= w || p.y >= h) continue
                        val c = bmp.getPixel(p.x, p.y)
                        val a = Color.alpha(c)
                        val r = Color.red(c)
                        val g = Color.green(c)
                        val b = Color.blue(c)
                        val isWhite = a > 200 && minOf(r, g, b) > 205
                        if (isWhite) white++
                        val hex = String.format("#%08X", c)
                        sb.appendLine("px [${p.x},${p.y}] $hex white=$isWhite ${p.label}")
                        // 紧凑版只留「文字描述里没有尺寸信息」的纯颜色行，且只取每层第一处
                        if (p.label.isNotEmpty()) compact.appendLine("$hex ${p.label}")
                    }
                    sb.appendLine("pxWhiteCount=$white/${points.size}")
                    sb.appendLine("===== end section =====")
                    val ctx = activity.applicationContext ?: return@request
                    kotlin.concurrent.thread(start = true, isDaemon = true, name = "hyperbg-trace-px") {
                        runCatching { appendSection(ctx, sb.toString()) }
                        runCatching {
                            appendCompact(
                                ctx,
                                "pxWhiteCount=$white/${points.size}\n" +
                                    compact.toString().lines().distinct().take(20).joinToString("\n"),
                            )
                        }
                    }
                } finally {
                    bmp.recycle()
                }
            }, mainHandler)
        } catch (_: Throwable) {
            bmp.recycle()
        }
    }

    /**
     * 采样点选取：整宽容器（可能是白底来源）+ 每个可见条目的中心。
     * 只取中心点，避免采样点爆炸；条目中心恰好是用户看到「白条」的位置。
     */
    private fun collectSamplePoints(activity: Activity): List<SamplePoint> {
        val root = activity.window?.decorView as? ViewGroup ?: return emptyList()
        val dm = activity.resources.displayMetrics
        val screenW = dm.widthPixels
        val out = ArrayList<SamplePoint>(64)
        var visited = 0
        fun walk(view: View, depth: Int) {
            if (out.size >= 90 || visited >= 600) return
            visited++
            if (view.visibility == View.VISIBLE && view.width > 0 && view.height > 0) {
                val name = idName(view)
                val cls = view.javaClass.name.substringAfterLast('.')
                val loc = IntArray(2)
                view.getLocationInWindow(loc)
                val cx = loc[0] + view.width / 2
                val cy = loc[1] + view.height / 2
                val label = "$cls${if (name.isEmpty()) "" else "#$name"}" +
                    " [${view.width}x${view.height}] a=${String.format("%.2f", view.alpha)}"
                val wide = view.width >= screenW * 0.5f
                val rowLike = view.width >= screenW * 0.5f && view.height in 100..400
                if (wide && depth <= 30) out.add(SamplePoint(cx, cy, label))
                if (rowLike && depth > 6) {
                    // 条目再取左右三分之一处，避免中心被图标/文字干扰
                    out.add(SamplePoint(loc[0] + view.width / 6, cy, "$label L"))
                    out.add(SamplePoint(loc[0] + view.width * 5 / 6, cy, "$label R"))
                }
            }
            if (view is ViewGroup && depth < 34) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
            }
        }
        runCatching { walk(root, 0) }
        return out
    }

    // ================= 消融实验（ablation）=================
    //
    // 前九版失败的共同原因：我在"猜"谁画白。视图树只能枚举 View，
    // ItemDecoration / onDraw 自绘的东西树里看不见，猜一百次也是赌。
    //
    // 换成实验：把候选层逐个 alpha=0 藏掉，每藏一个就读一次屏幕像素。
    // 哪一层藏掉后白色消失，它就一定是画白的那一层——不需要任何先验知识。
    // 一次安装就能得到答案，不再消耗用户装第十版。

    private class AblationTarget(val label: String, val view: View)

    @Volatile private var ablationStarted = false

    private val ABLATE_POINTS = listOf(600 to 1304, 600 to 1961, 224 to 774)

    private fun collectAblationTargets(root: ViewGroup, out: MutableList<AblationTarget>) {
        fun walk(v: View) {
            if (v is ViewGroup && out.size < 6) {
                val cls = v.javaClass.simpleName
                val id = idName(v)
                val label = when {
                    cls.contains("SpringBackLayout") -> "SpringBackLayout"
                    cls.contains("NestedHeaderLayout") -> "NestedHeaderLayout"
                    id == "scroll_headers" -> "RecyclerView#scroll_headers"
                    id == "main_content_scrollable_container" -> "main_content_scrollable_container"
                    id == "search_result_ll" -> "search_result_ll"
                    else -> null
                }
                if (label != null && v.width > 0 && v.height > 0) {
                    out.add(AblationTarget(label, v))
                }
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        runCatching { walk(root) }
    }

    private fun startAblation(activity: Activity, packageName: String, activityName: String) {
        if (ablationStarted || !enabled()) return
        if (android.os.Build.VERSION.SDK_INT < 26) return
        val decor = activity.window?.decorView as? ViewGroup ?: return
        val targets = ArrayList<AblationTarget>()
        collectAblationTargets(decor, targets)
        if (targets.isEmpty()) return
        ablationStarted = true
        val lines = StringBuilder()
        lines.appendLine()
        lines.appendLine(
            "===== section: ablate $packageName/${activityName.substringAfterLast('.')} ${now()} =====",
        )
        lines.appendLine("targets=" + targets.joinToString(";") { it.label })
        readPixels(activity) { baseline ->
            lines.appendLine("baseline=$baseline")
            stepAblation(activity, targets, 0, lines)
        }
    }

    private fun stepAblation(
        activity: Activity,
        targets: List<AblationTarget>,
        index: Int,
        lines: StringBuilder,
    ) {
        if (index >= targets.size) {
            lines.appendLine("===== end section =====")
            val ctx = activity.applicationContext
            if (ctx != null) {
                kotlin.concurrent.thread(start = true, isDaemon = true, name = "hyperbg-trace-ab") {
                    runCatching { appendSection(ctx, lines.toString()) }
                    // 这一份才是要给用户看的：只有结论，没有树。
                    runCatching { appendCompact(ctx, lines.toString()) }
                }
            }
            return
        }
        val target = targets[index]
        val old = target.view.alpha
        target.view.alpha = 0f
        mainHandler.postDelayed({
            val done = runCatching {
                readPixels(activity) { hex ->
                    lines.appendLine("ablate[${target.label}] after=$hex")
                    target.view.alpha = old
                    stepAblation(activity, targets, index + 1, lines)
                }
                true
            }.getOrDefault(false)
            if (!done) {
                target.view.alpha = old
                stepAblation(activity, targets, index + 1, lines)
            }
        }, 420L)
    }

    private fun readPixels(activity: Activity, callback: (String) -> Unit) {
        val window = activity.window ?: return
        val decor = window.decorView
        val w = decor.width
        val h = decor.height
        if (w <= 0 || h <= 0) return
        val bmp = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            return
        }
        runCatching {
            android.view.PixelCopy.request(window, bmp, { result ->
                val text = if (result == android.view.PixelCopy.SUCCESS) {
                    ABLATE_POINTS.joinToString(",") { (x, y) ->
                        if (x < w && y < h) String.format("#%08X", bmp.getPixel(x, y)) else "?"
                    }
                } else {
                    "ERR$result"
                }
                bmp.recycle()
                callback(text)
            }, mainHandler)
        }.onFailure { bmp.recycle() }
    }

    // ============ 逐层下降搜索（descent）============
    //
    // 平面消融已给出确定结论：藏掉列表白就消失，说明白色是列表内部画的；
    // 而列表项 bg/fg 全空、ItemDecoration 也为 0，剩下唯一可能是某个子 View
    // 在自己的 onDraw 里画了白。
    //
    // 所以不再枚举候选：从 RecyclerView 开始，逐个藏掉子 View，读像素判断白色
    // 是否消失；消失了就往那一支继续钻，直到叶子。答案由实验给出，不由我猜。

    private val descentStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun startDescent(activity: Activity, packageName: String, activityName: String) {
        if (descentStarted.get() || !enabled()) return
        if (android.os.Build.VERSION.SDK_INT < 26) return
        val decor = activity.window?.decorView as? ViewGroup ?: return
        val root = findById(decor, "scroll_headers") ?: return
        descentStarted.set(true)
        val lines = StringBuilder()
        lines.appendLine()
        lines.appendLine(
            "===== section: descent $packageName/${activityName.substringAfterLast('.')} ${now()} =====",
        )
        // 上一版 strippedDecorations=0 可能是「字段名不对」而不是「没有装饰」。
        // 这里把类层次里所有 List 型字段与公共装饰方法一并写出来，作为确定证据。
        lines.appendLine("decoReport=" + decorationReport(root))
        descend(activity, root, lines, 0, "RecyclerView#scroll_headers") {
            lines.appendLine("===== end section =====")
            val ctx = activity.applicationContext
            if (ctx != null) {
                kotlin.concurrent.thread(start = true, isDaemon = true, name = "hyperbg-trace-ds") {
                    runCatching { appendSection(ctx, lines.toString()) }
                    runCatching { appendCompact(ctx, lines.toString()) }
                }
            }
        }
    }

    /**
     * 把根节点类层次里「像 ItemDecoration 的东西」全部抖出来：
     * 字段名/类型/当前元素个数，以及公共方法的返回值。
     * 目的：区分「没有装饰」和「找不到字段」——上一版正是两种可能分不清。
     */
    private fun decorationReport(root: View): String {
        val sb = StringBuilder()
        var cls: Class<*>? = root.javaClass
        var depth = 0
        while (cls != null && depth < 8) {
            for (field in runCatching { cls.declaredFields }.getOrDefault(emptyArray())) {
                val name = field.name
                val typeName = field.type.name
                val looksLikeDecor = name.contains("ecorat", ignoreCase = true) ||
                    typeName.contains("ItemDecoration", ignoreCase = true)
                if (!looksLikeDecor) continue
                field.isAccessible = true
                val value = runCatching { field.get(root) }.getOrNull()
                val size = runCatching { (value as? Collection<*>)?.size }.getOrNull()
                sb.append(field.declaringClass.simpleName).append('.').append(name)
                    .append(':').append(field.type.simpleName)
                if (size != null) sb.append('[').append(size).append(']')
                sb.append(' ')
            }
            for (m in runCatching { cls.declaredMethods }.getOrDefault(emptyArray())) {
                if (!m.name.contains("ecoration", ignoreCase = true)) continue
                if (m.parameterCount != 0) continue
                val ret = runCatching {
                    m.isAccessible = true
                    m.invoke(root)
                }.getOrNull()
                sb.append("m:").append(m.name).append("()=").append(ret).append(' ')
            }
            cls = cls.superclass
            depth++
        }
        return if (sb.isEmpty()) "none" else sb.toString().trim()
    }

    private fun findById(view: View, targetId: String): View? {
        if (idName(view) == targetId) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findById(view.getChildAt(i), targetId)?.let { return it }
            }
        }
        return null
    }

    private fun descend(
        activity: Activity,
        view: View,
        lines: StringBuilder,
        depth: Int,
        path: String,
        done: () -> Unit,
    ) {
        if (depth > 7) {
            lines.appendLine("$path: 到达深度上限，停止")
            done()
            return
        }
        val pts = pointsFor(view)
        if (pts.isEmpty()) {
            lines.appendLine("$path: 无有效采样点")
            done()
            return
        }
        readPixelsAt(activity, pts) { hexes ->
            if (!hexes.any { isWhiteHex(it) }) {
                lines.appendLine("$path: 不白 $hexes → 排除")
                done()
                return@readPixelsAt
            }
            lines.appendLine("$path: 白 $hexes ${className(view)}")
            val group = view as? ViewGroup
            if (group == null || group.childCount == 0) {
                lines.appendLine("$path: **元凶**（叶子节点，自身绘制白色）")
                done()
                return@readPixelsAt
            }
            tryChildren(activity, group, lines, depth, path, 0, done)
        }
    }

    private fun tryChildren(
        activity: Activity,
        group: ViewGroup,
        lines: StringBuilder,
        depth: Int,
        path: String,
        index: Int,
        done: () -> Unit,
    ) {
        if (index >= group.childCount) {
            lines.appendLine("$path: 藏掉全部子 View 仍白 → **元凶**（该层自身绘制白色）")
            done()
            return
        }
        val child = group.getChildAt(index)
        val pts = pointsFor(child)
        if (pts.isEmpty()) {
            tryChildren(activity, group, lines, depth, path, index + 1, done)
            return
        }
        val old = child.alpha
        child.alpha = 0f
        mainHandler.postDelayed({
            readPixelsAt(activity, pts) { hexes ->
                child.alpha = old
                if (!hexes.any { isWhiteHex(it) }) {
                    val childPath = "$path/$index ${className(child)}"
                    lines.appendLine("$childPath: 藏掉后不白 $hexes → 进入该支")
                    mainHandler.postDelayed({
                        descend(activity, child, lines, depth + 1, childPath, done)
                    }, 260L)
                } else {
                    tryChildren(activity, group, lines, depth, path, index + 1, done)
                }
            }
        }, 380L)
    }

    /** 三个采样点：水平居中、靠上/中/下，避开文字密集的左右两端。 */
    private fun pointsFor(view: View): List<Pair<Int, Int>> {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val w = view.width
        val h = view.height
        if (w <= 8 || h <= 8) return emptyList()
        val cx = loc[0] + w / 2
        return listOf(h / 4, h / 2, h * 3 / 4).map { frac -> cx to (loc[1] + frac) }
            .filter { (x, y) -> x > 0 && y > 0 }
    }

    private fun readPixelsAt(activity: Activity, pts: List<Pair<Int, Int>>, cb: (List<String>) -> Unit) {
        val window = activity.window ?: return
        val decor = window.decorView
        val w = decor.width
        val h = decor.height
        if (w <= 0 || h <= 0) return
        val bmp = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            return
        }
        runCatching {
            android.view.PixelCopy.request(window, bmp, { result ->
                val out = if (result == android.view.PixelCopy.SUCCESS) {
                    pts.map { (x, y) ->
                        if (x in 0 until w && y in 0 until h) {
                            String.format("#%08X", bmp.getPixel(x, y))
                        } else {
                            "?"
                        }
                    }
                } else {
                    listOf("ERR$result")
                }
                bmp.recycle()
                cb(out)
            }, mainHandler)
        }.onFailure { bmp.recycle() }
    }

    private fun isWhiteHex(hex: String): Boolean {
        if (hex.length != 9 || hex[0] != '#') return false
        val v = runCatching { hex.substring(1).toLong(16) }.getOrNull() ?: return false
        val r = ((v shr 16) and 0xFF).toInt()
        val g = ((v shr 8) and 0xFF).toInt()
        val b = (v and 0xFF).toInt()
        return r > 240 && g > 240 && b > 240
    }

    private fun className(view: View): String = view.javaClass.simpleName

    private fun now(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())

    /**
     * 把「带背景/前景的层」摘要写进模块日志（LSPosed → 日志 → 筛选 HyperBackground）。
     * 这是文件落盘失败时的兜底取证通道：LSPosed 日志页可直接复制文本。
     */
    private fun logSummary(packageName: String, activityName: String, delay: Long, lines: List<String>) {
        runCatching {
            val key = lines.filter { it.contains(" bg=") || it.contains(" fg=") }
            HookRuntime.log(
                "[HyperBG-trace] ==== $packageName/${activityName.substringAfterLast('.')} delay=${delay}ms " +
                    "layers=${key.size} ====",
            )
            key.take(80).forEach { HookRuntime.log("[HyperBG-trace] $it") }
            if (key.size > 80) HookRuntime.log("[HyperBG-trace] ... 还有 ${key.size - 80} 层未打印")
        }
    }

    private fun readThemeMode(activity: Activity): String = try {
        val prefs = HookRuntime.preferences()
        prefs.getInt(BackgroundContract.SETTINGS_THEME_MODE, -1).toString()
    } catch (_: Throwable) {
        "?"
    }

    /**
     * 背景配置快照：用来验证「同一槽位两条 trace 的 alpha 不一致」到底是 prefs 未就绪
     * 还 是别的原因。只读不写，任何异常都降级成字符串，不影响 trace 主体。
     */
    private fun readBackgroundConfig(): String = try {
        val prefs = HookRuntime.preferences()
        val keys = listOf(
            BackgroundContract.GLOBAL,
            BackgroundContract.HOME,
            BackgroundContract.DEVICE,
            BackgroundContract.CONTACTS,
            BackgroundContract.MMS,
        )
        val opacity = keys.joinToString(",") {
            it + "=" + prefs.getInt(BackgroundContract.OPACITY_PREFIX + it, -1)
        }
        val sizes = keys.joinToString(",") {
            it + "=" + prefs.getLong(BackgroundContract.SIZE_PREFIX + it, -1L)
        }
        val randomOn = prefs.getBoolean(BackgroundContract.UI_RANDOM_BG_ENABLED, false)
        "opacity[$opacity] size[$sizes] random=$randomOn"
    } catch (error: Throwable) {
        "error=" + error.javaClass.simpleName + ":" + error.message
    }

    /**
     * 只挑「有背景 / 有前景 / 占屏面积大」的层，最多 60 行。
     * 目的：日志从几万字压到几百字，用户不用翻。
     */
    private fun collectInteresting(view: View, lines: MutableList<String>, depth: Int, path: String) {
        if (lines.size >= 60 || depth > MAX_DEPTH) return
        val hasBg = view.background != null
        val hasFg = view.foreground != null
        val big = view.width >= 1000 && view.height >= 400
        if (hasBg || hasFg || big) {
            lines.add(describeView(view, depth, path))
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectInteresting(view.getChildAt(i), lines, depth + 1, "$path/$i")
            }
        }
    }

    private fun walk(view: View, lines: MutableList<String>, depth: Int, path: String) {
        if (lines.size >= MAX_LINES) return
        if (depth > MAX_DEPTH) return
        lines.add(describeView(view, depth, path))
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                walk(view.getChildAt(i), lines, depth + 1, "$path/$i")
            }
        }
    }

    private fun describeView(view: View, depth: Int, path: String): String {
        val idName = idName(view)
        val cls = view.javaClass.name
        val bounds = "${view.left},${view.top},${view.width}x${view.height}"
        val vis = when (view.visibility) {
            View.VISIBLE -> "V"
            View.INVISIBLE -> "I"
            else -> "G"
        }
        val pad = "  ".repeat(minOf(depth, 20))
        val sb = StringBuilder()
        sb.append(pad).append(path).append(' ')
        sb.append(cls.substringAfterLast('.'))
        if (idName.isNotEmpty()) sb.append(" #").append(idName)
        sb.append(" [").append(bounds).append(']').append(vis)
        if (view.alpha != 1f) sb.append(" a=").append(String.format("%.2f", view.alpha))
        val z = view.elevation + view.translationZ
        if (z > 0f) sb.append(" z=").append(String.format("%.1f", z))
        if (view is android.widget.TextView) {
            val t = view.text?.toString()?.replace("\n", " ")?.take(28)
            if (!t.isNullOrEmpty()) sb.append(" txt=\"").append(t).append('"')
        }
        val bg = view.background
        if (bg != null) {
            sb.append(" bg=").append(describe(bg))
        }
        val fg = view.foreground
        if (fg != null) {
            // fga 是 drawable 实例自身的 alpha（不是 constantState 采样色），
            // 用来确认卡片底板是否真的被降到半透明——采样走的是 newDrawable() 副本，永远是 255。
            sb.append(" fg=").append(describe(fg))
                .append(" fga=").append(String.format("%.2f", fg.alpha))
        }
        return sb.toString()
    }

    private fun idName(view: View): String {
        val id = view.id
        if (id == View.NO_ID || id == 0) return ""
        return try {
            view.resources.getResourceEntryName(id)
        } catch (_: Throwable) {
            "0x${Integer.toHexString(id)}"
        }
    }

    /** 描述 drawable：类名 + 采样到的 ARGB（#AARRGGBB）+ 是否全不透明。 */
    private fun describe(drawable: Drawable?): String {
        if (drawable == null) return "null"
        val name = drawable.javaClass.name.substringAfterLast('.')
        val argb = sample(drawable)
        if (argb == null) return name
        val a = Color.alpha(argb)
        val hex = String.format("#%08X", argb)
        val extra = if (drawable is ColorDrawable) "" else " cs=" + boundsHint(drawable)
        return "$name$extra argb=$hex alpha=$a opaque=${a == 255}"
    }

    private fun boundsHint(drawable: Drawable): String {
        // 仅用于区分「同色不同用途」，不修改原 drawable 状态。
        val cs = drawable.constantState?.javaClass?.simpleName ?: "?"
        return cs
    }

    /** 采样色：复制一份 1x1 渲染，避免影响原 drawable 的 bounds。 */
    private fun sample(drawable: Drawable): Int? {
        if (drawable is ColorDrawable) return drawable.color
        val key = System.identityHashCode(drawable.constantState ?: drawable).toString() + "@" +
            drawable.javaClass.name + "@" + drawable.bounds.width() + "x" + drawable.bounds.height()
        sampled[key]?.let { return it }
        return try {
            val copy = (drawable.constantState?.newDrawable() ?: drawable).mutate()
            val bmp = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            copy.setBounds(0, 0, 1, 1)
            copy.draw(Canvas(bmp))
            val color = bmp.getPixel(0, 0)
            bmp.recycle()
            sampled[key] = color
            color
        } catch (_: Throwable) {
            null
        }
    }

    /** 单文件累积缓冲：MediaStore 只能整文件重写，所以每段追加后整份重写一次。 */
    private val fileBuffer = StringBuilder()
    private val fileLock = Any()

    /**
     * 追加一段到唯一的日志文件（Download/HyperBG/HyperBG-log-<version>.txt）。
     * 同一个进程的所有心跳与 trace 都靠这个入口累积，用户只需导出/回传一个文件。
     * MediaStore 不支持 append，因此每段都整份重写——单段几百 KB，开销可接受。
     */
    private fun appendSection(context: Context, section: String): Boolean =
        appendTo(context, logFile(), section)

    /**
     * 只写结论的小文件：独立缓冲、整份重写。
     *
     * 必须累积而不是每次覆盖：像素段和消融段分几次产生，
     * 后写的会把先写的整份抹掉（第一版就是这么丢的）。
     */
    private val compactBuffer = StringBuilder()
    private val compactLock = Any()

    private fun appendCompact(context: Context, section: String): Boolean {
        val text = synchronized(compactLock) {
            if (compactBuffer.isEmpty()) {
                compactBuffer.append("# HyperBG 诊断结论（只含结论，无需翻找）\n")
                compactBuffer.append("moduleVersion=").append(BuildConfig.VERSION_NAME).append('\n')
                compactBuffer.append("package=").append(HookRuntime.targetPackage ?: "unknown").append('\n')
                compactBuffer.append("sdk=").append(android.os.Build.VERSION.SDK_INT).append('\n')
                compactBuffer.append('\n')
            }
            compactBuffer.append("----- ").append(now()).append(" -----").append('\n')
            compactBuffer.append(section)
            if (!section.endsWith("\n")) compactBuffer.append('\n')
            compactBuffer.append('\n')
            compactBuffer.toString()
        }
        return writeViaMediaStore(context, compactFile(), text.toByteArray())
    }

    private fun appendTo(context: Context, fileName: String, section: String): Boolean {
        val snapshot = synchronized(fileLock) {
            if (!sessionOpened.getAndSet(true)) {
                fileBuffer.append("# HyperBackground diagnostics log").append('\n')
                fileBuffer.append("package=").append(HookRuntime.targetPackage ?: "unknown").append('\n')
                fileBuffer.append("moduleVersion=").append(BuildConfig.VERSION_NAME).append('\n')
                fileBuffer.append("sessionStart=").append(now()).append('\n')
                fileBuffer.append("sdk=").append(android.os.Build.VERSION.SDK_INT).append('\n')
            }
            fileBuffer.append(section)
            // 兜底上限：超 4 MB 截掉前半，避免长时间挂着把文件撑爆。
            if (fileBuffer.length > 4 * 1024 * 1024) {
                fileBuffer.delete(0, fileBuffer.length - 2 * 1024 * 1024)
                fileBuffer.insert(0, "# ... 前段已截断 ...\n")
            }
            fileBuffer.toString()
        }
        val name = fileName
        if (writeViaMediaStore(context, name, snapshot.toByteArray())) {
            HookRuntime.log("[HyperBG-trace] appended -> Download/HyperBG/$name (${snapshot.length} chars)")
            return true
        }
        // MediaStore 不可用时退回 root 直写（内容 base64 传，避免引号/换行炸开 shell）。
        var ok = 0
        for (dir in OUT_DIRS) {
            if (writeViaRootRaw(snapshot, name, dir)) ok++
        }
        HookRuntime.log("[HyperBG-trace] append fallback: rootDirs=$ok/${OUT_DIRS.size}")
        return ok > 0
    }

    /**
     * 通过 MediaStore 写入「下载/HyperBG」，全程不需要 root 与运行时权限。
     * 同名旧文件先删掉，避免生成 "xxx (1).txt" 堆积。
     */
    private fun writeViaMediaStore(context: Context, fileName: String, bytes: ByteArray): Boolean = try {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        runCatching {
            resolver.delete(
                collection,
                MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " +
                    MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                arrayOf(fileName, "Download/HyperBG/"),
            )
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/HyperBG")
        }
        val uri = resolver.insert(collection, values) ?: return false
        resolver.openOutputStream(uri)?.use { it.write(bytes) } != null
    } catch (error: Throwable) {
        HookRuntime.log("[HyperBG-trace] media store write failed: $error")
        false
    }

    /** 注入进程里拿 Application（心跳没有 Activity 可用）。 */
    private fun appContext(): Context? = try {
        val clazz = Class.forName("android.app.ActivityThread")
        clazz.getMethod("currentApplication").invoke(null) as? Context
    } catch (_: Throwable) {
        null
    }

    private fun writeViaRoot(source: File, fileName: String, dir: String): Boolean {
        val result = runRoot(
            "mkdir -p '$dir'; cp '${source.absolutePath}' '$dir/$fileName'; " +
                "chmod 644 '$dir/$fileName'; " + scanCommand("$dir/$fileName"),
        )
        HookRuntime.log(
            "[HyperBG-trace] wrote $dir/$fileName exit=${result.exitCode} ${result.stderr.take(160)}",
        )
        return result.success && source.exists()
    }

    /**
     * 直接写字符串（心跳用，没有 cache 中转）。
     * 用 base64 传输内容，避免正文里的引号/换行在 shell 单引号里炸开。
     */
    private fun writeViaRootRaw(body: String, fileName: String, dir: String): Boolean {
        val encoded = android.util.Base64.encodeToString(
            body.toByteArray(), android.util.Base64.NO_WRAP,
        )
        val result = runRoot(
            "mkdir -p '$dir'; echo '$encoded' | base64 -d > '$dir/$fileName'; " +
                "chmod 644 '$dir/$fileName'; " + scanCommand("$dir/$fileName"),
        )
        return result.success
    }

    /**
     * 通知媒体库扫描。
     * root 直接 cp 到 /sdcard 的文件不会自动出现在文件管理器里，必须广播一次
     * MEDIA_SCANNER_SCAN_FILE，否则用户在 /sdcard 下根本看不到 HyperBG 目录。
     */
    private fun scanCommand(path: String): String =
        "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d 'file://$path' >/dev/null 2>&1 || true"

    private fun runRoot(command: String): RootShell.CommandResult = try {
        RootShell.run(command)
    } catch (error: Throwable) {
        RootShell.CommandResult("", error.toString(), -1)
    }
}
