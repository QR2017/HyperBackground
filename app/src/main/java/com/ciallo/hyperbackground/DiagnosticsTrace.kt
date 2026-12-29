package com.ciallo.hyperbackground

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.Window
import com.ciallo.hyperbackground.util.RootShell
import com.ciallo.hyperbackground.util.hookMethod
import java.io.File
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

    /** 输出目录（root 权限写入）。 */
    private const val OUT_DIR = "/sdcard/HyperBG"

    /** 每次 resume 后采样的延迟（毫秒）：先抓首帧，再抓稳定态。 */
    private val SNAPSHOT_DELAYS = longArrayOf(0L, 350L, 1200L)

    /** 单文件上限，避免图形/视频页把日志刷到几十 MB。 */
    private const val MAX_LINES = 4000

    private const val MAX_DEPTH = 40

    private var installed = false

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** 每个 Activity 只记录一次 resume 序列，避免来回切页重复写盘。 */
    private val dumped = WeakHashMap<Activity, Boolean>()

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
    }

    private fun enabled(): Boolean = try {
        HookRuntime.preferences().getBoolean(KEY_ENABLED, true)
    } catch (_: Throwable) {
        true
    }

    private fun schedule(activity: Activity) {
        if (!enabled()) return
        if (dumped.containsKey(activity)) return
        dumped[activity] = true
        val packageName = activity.packageName
        val activityName = activity.javaClass.name
        for (delay in SNAPSHOT_DELAYS) {
            mainHandler.postDelayed({
                runCatching { dump(activity, packageName, activityName, delay) }
                    .onFailure { HookRuntime.log("[HyperBG-trace] dump failed: $it") }
            }, delay)
        }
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
        lines.add("screen=${activity.resources.displayMetrics.widthPixels}x" +
            "${activity.resources.displayMetrics.heightPixels} density=${activity.resources.displayMetrics.density}")
        lines.add("windowBackground=${describe(window.decorView.background)}")
        lines.add("decor=${describeView(decor, 0, "0")}")
        lines.add("")
        walk(decor, lines, 0, "0")

        val body = lines.joinToString("\n")
        val slug = activityName.substringAfterLast('.').ifEmpty { "Activity" }
        val tag = "trace-$packageName-$slug-${delay}ms.txt"
        write(activity, body, tag)
    }

    private fun readThemeMode(activity: Activity): String = try {
        val prefs = HookRuntime.preferences()
        prefs.getInt(BackgroundContract.SETTINGS_THEME_MODE, -1).toString()
    } catch (_: Throwable) {
        "?"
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
            sb.append(" fg=").append(describe(fg))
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

    /**
     * 先写进目标进程自己的 cache 目录（无需权限），再用 root 复制到 /sdcard。
     * 注入进程没有应用级 Context，所以目录从 Activity 取。
     */
    private fun write(activity: Activity, body: String, fileName: String) {
        val dir = try {
            File(activity.cacheDir, "hyperbg-trace").also { it.mkdirs() }
        } catch (error: Throwable) {
            HookRuntime.log("[HyperBG-trace] cache dir failed: $error")
            return
        }
        val tmp = File(dir, fileName)
        if (!runCatching { tmp.writeText(body) }.isSuccess) {
            HookRuntime.log("[HyperBG-trace] write temp failed: $tmp")
            return
        }
        if (writeViaRoot(tmp, fileName)) return
        // root 不可用时退回 /data/local/tmp（部分设备 shell 可读）。
        writeViaRoot(tmp, fileName, "/data/local/tmp/HyperBG")
    }

    private fun writeViaRoot(source: File, fileName: String, dir: String = OUT_DIR): Boolean {
        val result = try {
            RootShell.run("mkdir -p '$dir'; cp '${source.absolutePath}' '$dir/$fileName'; chmod 644 '$dir/$fileName'")
        } catch (error: Throwable) {
            RootShell.CommandResult("", error.toString(), -1)
        }
        HookRuntime.log(
            "[HyperBG-trace] wrote $dir/$fileName exit=${result.exitCode} ${result.stderr.take(120)}",
        )
        return result.success
    }
}
