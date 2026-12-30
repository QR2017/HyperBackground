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
    /**
     * 当前进程名（去掉包名前缀后的部分）。
     *
     * diag31：这是连续十几版都在读「错的文件」的真凶。
     * `com.android.settings` 是**多进程**应用（首页与部分二级页跑在不同进程），
     * 而日志文件名之前只用包名 ⇒ 两个进程都写同一个文件，
     * 各自持有**独立内存缓冲并整份重写**，于是总有一个进程的记录被另一个整个抹掉。
     * 表现就是：我看到的永远是「最后写盘那个进程」的页面，其余全丢。
     * 一次排查本该看到多个进程，却永远只有一份——那不是页面没打开，是我把它覆盖了。
     */
    private fun processTag(): String {
        val raw = runCatching { android.app.Application.getProcessName() }.getOrNull()
            ?: return "main"
        val short = raw.substringAfterLast(':')
        if (short.isEmpty() || short == raw) return "main"
        return short.replace(Regex("[^A-Za-z0-9_-]"), "_").take(24)
    }

    private fun logFile(): String {
        val pkg = runCatching { HookRuntime.targetPackage }.getOrNull() ?: "unknown"
        return "HyperBG-log-${BuildConfig.VERSION_NAME}-$pkg-${processTag()}.txt"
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
        return "HyperBG-ablate-${BuildConfig.VERSION_NAME}-$pkg-${processTag()}.txt"
    }

    /** 每个进程只在文件开头写一次会话信息。 */
    private val sessionOpened = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 每次 resume 后采样的延迟（毫秒）。
     *
     * diag30：原来只到 1200ms，设置二级页的列表常在 1.5~3 秒后才 inflate 完，
     * 于是最后一张快照拍到的还是“空壳白页”，看上去像“背景没生效”。
     * 现在补 3000ms，把“真正稳定态”也留一份。
     */
    private val SNAPSHOT_DELAYS = longArrayOf(0L, 400L, 1200L, 3000L)

    /** 单文件上限，避免图形/视频页把日志刷到几十 MB。 */
    private const val MAX_LINES = 4000

    private const val MAX_DEPTH = 40

    /** 同一个页面（内容签名）最多记几次，避免滚动/动态文案把日志刷爆。 */
    private const val MAX_ROUNDS_PER_SIGNATURE = 4

    /**
     * 诊断白名单（2026-12-30 用户要求：已经改好的界面不要再输出 log）。
     *
     * 之前是无条件 dump 每个注入到的页面，好处是「页面有没有被看到」永远不会缺证据，
     * 代价是设置首页 / 安全中心 / 主题壁纸 / 应用信息这些已经修好的页面反复刷屏，
     * 用户每次回传都要在几十段里找那一页。
     *
     * 现在只有下列界面产出日志：
     * 小米账号 / 我的设备 / 移动网络 / 设备互联 / 通知与状态栏 / 桌面 / 声音与触感 / 隐私与安全 / 小米澎湃AI。
     * 判据两层：① 整包命中（桌面、小米设置、设备互联服务、账号、电话）；
     * ② 包内按 Activity 全名 + 当前 Fragment 类名做大小写不敏感子串匹配。
     * 设置首页（MiuiSettings + SettingsFragment）不命中任何 token，自然不出日志。
     */
    private val WATCHED_PACKAGES = setOf(
        "com.miui.home",        // 桌面
        "com.xiaomi.misettings", // 小米设置：移动网络 / 设备互联 / 通知与状态栏
        "com.milink.service",   // 设备互联
        "com.xiaomi.account",   // 小米账号
        "com.android.phone",    // 移动网络运营商
        "com.android.thememanager", // 系统个性化 / 在线主题（fix8：用户反馈的两处都不在旧白名单里）
    )

    private val WATCHED_PAGE_TOKENS = listOf(
        // 小米账号
        "account",
        // 我的设备
        "mydevice", "deviceinfo", "devicefragment", "devicedashboard",
        // 移动网络
        "mobilenetwork", "simsettings", "simcard", "networkmode", "mobilenet",
        // 设备互联
        "interconnect", "crossdevice", "milink", "devicelink",
        // 通知与状态栏
        "notification", "statusbar", "statusbaricon",
        // 桌面
        "launcher", "desktop", "homepage",
        // 声音与触感
        "sound", "haptic", "vibrat",
        // 隐私与安全（含「权限使用记录」PermissionUsageRecordActivity）
        "privacy", "permission", "usage",
        // 系统个性化 / 在线主题
        "personalize", "online", "theme",
        // 小米澎湃AI
        "hyperai", "superassistant", "aiassistant", "xiaoi", "aihome",
    )

    /** 当前页面是否在诊断白名单内（大小写不敏感）。 */
    private fun isWatchedPage(activity: Activity): Boolean = try {
        if (activity.packageName in WATCHED_PACKAGES) return true
        val names = activity.javaClass.name + "|" + fragmentNames(activity)
        WATCHED_PAGE_TOKENS.any { names.contains(it, ignoreCase = true) }
    } catch (_: Throwable) {
        false
    }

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

    /**
     * 每个「页面」最多记几轮。
     *
     * 原按 Activity 类名计数（上限 12），但设置类 app 的所有二级页共用同一个
     * `SubSettings` 类，四次换页就把额度用光，**后面的页面一律不再记录** ——
     * 这就是最近两份日志里全是设置首页、找不到应用设置/隐私安全证据的原因：
     * 不是它们没问题，是它们没被写进文件。
     * 现在按「内容签名」计数，一页一额度，翻多少页都不会互相挤掉。
     */
    private val dumpedRounds = WeakHashMap<Activity, HashMap<String, Int>>()

    /** 页面内容变化检测的节流时间。 */
    private var lastWatchAt = 0L

    /**
     * 快照归属校验（diag38）。
     *
     * diag37 日志里「小米账号 / 设备互联 / 通知与状态栏」只有 PAGE 行、一份 trace 都没有：
     * 这些页在 1~2 秒内就切走了，而旧实现把 `isFinishing` 当成「别拍了」，
     * 0ms/400ms 两次延迟快照全撞在切页瞬间被丢掉 —— 用户明明打开了页，日志里却是空的。
     * 现在改成：只要窗口还在就拍，但每个延迟点先校验页面还是不是当初那一页（内容签名不变），
     * 变了就不落盘 —— 既补上了被切页吞掉的证据，也不会把旧页的快照挂到新页名下。
     */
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
        // 2026-12-30：只诊断用户点名的界面。已改好的页面（设置首页 / 安全中心 / 主题壁纸 /
        // 应用信息等）连账本行都不写，日志里只剩待修的页，不用再翻。
        if (!isWatchedPage(activity)) return
        // 无条件记账：这一行不参与任何去重，只要代码看到过这一页就一定留下痕迹。
        // 有了它，「日志里没有应用设置」就只能有两种解释：页面没打开，或记账代码没跑到，
        // 不再是我靠层栈形状去猜（前几版猜错过）。
        ledger(activity)
        if (activity.isDestroyed) return
        val sig = quickSignature(activity)
        // diag39：换页判定改用 pageKey（Fragment + 文字，**不含尺寸**）。
        // diag38 的日志证明我自己新加的「签名变了就不拍」把页面全挡掉了：
        // schedule() 在 decor=0x0（刚 resume 还没布局）时执行，尺寸 0x0 进了签名，
        // 400ms 后变 1200x2608 ⇒ 永远"变页"⇒ 四个包只有 PAGE 行、零 trace。
        // diag40：pageKey 只用于写进 trace 头（归属），**不再参与放行判断**。
        // diag30：删掉 `if (lastSignature[activity] == sig) return` 这个静默门。
        // 它配合旧版「只按文字取签名」，让同一 Activity 内换页的签名全是空串，
        // 第二页起一律被当成重复直接 return —— 这就是连续几份日志只有第一页的真因。
        // 现在改由「每签名最多 MAX_ROUNDS 次」这支唯一预算来限量。
        val perActivity = dumpedRounds.getOrPut(activity) { HashMap() }
        val rounds = perActivity[sig] ?: 0
        if (rounds >= MAX_ROUNDS_PER_SIGNATURE) return
        perActivity[sig] = rounds + 1
        // 同一个 Activity 里翻过很多页时别把表撑爆（40 页足够覆盖一次排查）。
        if (perActivity.size > 40) perActivity.clear()
        lastSignature[activity] = sig
        watchContentChange(activity)
        val packageName = activity.packageName
        val activityName = activity.javaClass.name
        // diag40：**不再拿 pageKey 当「不拍」的门**。
        //
        // diag39 的日志又抓到了同一个坑的第三次形态：pageKey 在 `decor=0x0`
        // （页面刚 resume、文字还没 inflate 完）时就取了一次，等 postDelayed 回调真跑时
        // 布局已完成、pageKey 自然不一样 ⇒ 每次快照都被「换页了」挡掉。
        // 铁证：`com.android.phone` 的 MobileNetworkSettings 有 2 条 PAGE（decor 0x0 → 1200x2608）
        // 却零 trace；`com.xiaomi.account` 的 AccountSettingsActivity 同样 3 条 PAGE 零 trace。
        //
        // 根本原因是我把「证据归属」错当成了「要不要拍」。归属问题其实早就解决了：
        // trace 头部有 pageKey= 与 activity=，我自己读日志时能看出这是哪一页。
        // 诊断代码宁肯多拍几张、也不该再把证据掐掉。
        //
        // diag41：门拆掉了（diag40），**account / milink / phone 依旧零 trace**，
        // 而 settings / securitycenter 正常。这说明问题不在「该不该拍」，而在
        // 「拍了但没落盘」或「这段 lambda 压根没跑」。再猜一轮毫无意义——
        // 现在每一步失败都写成一行结论进 ablate 文件：
        //   `[skip] <Activity> delay=Xms <原因>` / `[fail] ... <异常>` / `[ok] ...`
        // 下次日志就能直接指认断点，不需要我再假设。
        val ctx = appContext()
        for (delay in SNAPSHOT_DELAYS) {
            mainHandler.postDelayed({
                val why = when {
                    activity.isDestroyed -> "destroyed"
                    activity.window?.decorView == null -> "no-decor"
                    else -> null
                }
                if (why != null) {
                    note(ctx, "[skip] $activityName delay=${delay}ms $why")
                    return@postDelayed
                }
                try {
                    dump(activity, packageName, activityName, delay)
                } catch (error: Throwable) {
                    note(
                        ctx,
                        "[fail] $activityName delay=${delay}ms " +
                            error.javaClass.name + ": " + error.message,
                    )
                }
            }, delay)
        }
    }

    /**
     * diag41：诊断代码自己的失败也必须留痕。
     *
     * 前几轮的教训：「日志里没有 trace」我一直往「没拍到」方向猜，连猜三次，
     * 实际可能是「扫了但落了空」或「这段代码压根没跑到」。只要失败是静默的，
     * 我就只能靠猜，而猜错的代价是用户再装一次包、再走一遍界面。
     * 所以每一步失败都同步写进 ablate 结论文件（心跳已证明 MediaStore 通道可用）。
     */
    private fun note(ctx: Context?, text: String) {
        HookRuntime.log("[HyperBG-trace] $text")
        val c = ctx ?: return
        kotlin.concurrent.thread(start = true, isDaemon = true, name = "hyperbg-note") {
            runCatching { appendCompact(c, text + "\n") }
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
            // diag39：这里原先是 isFinishing —— 与 dump 同一个毛病：切页瞬间旧 Activity
            // 正在 finish，但新页已经画好了，那正是最该拍的一刻。
            if (activity.isDestroyed) return@OnGlobalLayoutListener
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
    /**
     * 页面身份（diag39）：**不含尺寸**，只看 Fragment 名 + 可见文字。
     *
     * diag38 的日志暴露了上一个修法自己造成的门：`schedule()` 常在 `decor=0x0`
     * （刚 resume、还没布局）时跑，`quickSignature()` 把 `0x0` 写进了签名；
     * 到 400ms 页面已是 `1200x2608`，签名自然不同 ⇒ 我自己加的「签名变了就不拍」
     * 把**每一个刚从 0x0 起步的页面全部挡掉**。
     * 铁证：settings / account / milink / misettings 四份日志都只有 PAGE 行、零 trace，
     * 而 securitycenter 只在「PAGE 已经是 1200x2608」之后才有 trace。
     *
     * 现在换页判定只看 Fragment 名 + 文字；两者都为空（页面还没 inflate）时返回空串，
     * 调用方会把空串当成「不判」，一律放行。
     */
    private fun pageKey(activity: Activity): String {
        val root = activity.window?.decorView as? ViewGroup ?: return ""
        val text = StringBuilder()
        var visited = 0
        fun walk(view: View, depth: Int) {
            if (visited >= 400 || text.length >= 400) return
            visited++
            if (view is TextView) {
                val t = view.text?.toString()?.trim()
                if (!t.isNullOrEmpty()) text.append(t.replace('\n', ' ').take(24)).append('|')
            }
            if (view is ViewGroup && depth < 16) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
            }
        }
        runCatching { walk(root, 0) }
        val frags = fragmentNames(activity)
        if (text.isEmpty() && frags.isEmpty()) return ""
        return frags + "#" + text
    }

    private fun quickSignature(activity: Activity): String {
        val root = activity.window?.decorView as? ViewGroup ?: return "?"
        val sb = StringBuilder()
        var visited = 0
        fun walk(view: View, depth: Int) {
            if (visited >= 1200 || sb.length >= 700) return
            visited++
            if (view is TextView) {
                val t = view.text?.toString()?.trim()
                if (!t.isNullOrEmpty()) sb.append(t.replace('\n', ' ').take(24)).append('|')
            }
            // diag30：结构兜底。设置页大量容器没有任何 TextView 文字，
            // 旧版只按文字取签名 → 不同页面得到同一个空串 → 换页永远检测不到。
            // 这里同时把层名与尺寸计入，滚动不影响（尺寸不变），换页一定变。
            sb.append(view.javaClass.simpleName).append(':')
                .append(view.width).append('x').append(view.height).append(',')
            if (view is ViewGroup && depth < 20) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
            }
        }
        walk(root, 0)
        return fragmentNames(activity) + "#" + sb
    }

    /**
     * 当前 Activity 里的 Fragment 类名。
     *
     * 设置二级页极可能是在同一个 Activity 里换 Fragment，不靠这个字段就无法区分
     * 「同一个 MiuiSettings 的两个页面」。androidx 的 FragmentManager 只能反射取。
     */
    private fun fragmentNames(activity: Activity): String = runCatching {
        val getter = activity.javaClass.methods.firstOrNull {
            it.name == "getSupportFragmentManager" && it.parameterTypes.isEmpty()
        } ?: return@runCatching ""
        val fm = getter.invoke(activity) ?: return@runCatching ""
        val list = fm.javaClass.getMethod("getFragments").invoke(fm) as? List<*> ?: return@runCatching ""
        list.filterIsInstance<Any>().joinToString(",") { it.javaClass.simpleName }
    }.getOrDefault("")

    /** 账本节流时间戳：同一 Activity 250ms 内只记一次，避免刷爆文件。 */
    private val ledgerAt = WeakHashMap<Activity, Long>()

    /**
     * 页面事件账本（不参与去重）。
     *
     * 只回答一个问题：**这份日志到底“看到”过哪些页面**。
     * 写成 `PAGE resume=<Activity> frags=[...] decor=WxH`，一条一行。
     */
    private fun ledger(activity: Activity) {
        val now = SystemClock.uptimeMillis()
        if (now - (ledgerAt[activity] ?: 0L) < 250L) return
        ledgerAt[activity] = now
        val ctx = activity.applicationContext ?: return
        val decor = activity.window?.decorView
        val line = "PAGE resume=" + activity.javaClass.name.substringAfterLast('.') +
            " frags=[" + fragmentNames(activity) + "]" +
            " decor=" + (if (decor == null) "none" else decor.width.toString() + "x" + decor.height) +
            "\n"
        kotlin.concurrent.thread(start = true, isDaemon = true, name = "hyperbg-ledger") {
            runCatching { appendCompact(ctx, line) }
        }
    }

    private fun dump(activity: Activity, packageName: String, activityName: String, delay: Long) {
        // diag38：`isFinishing` 不再当停放条件。切页时 Activity 正在 finish，但窗口、
        // 视图树、像素都还没有消失，这正是最值得拍的一刻（白闪全发生在这里）。
        if (activity.isDestroyed) return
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
        // diag39：把页面身份写进 trace。设置类 app 所有二级页共用 SubSettings，
        // 光看 activity= 无法确认拍到的是哪一页。
        lines.add("pageKey=${pageKey(activity).take(160)}")
        lines.add("bgConfig=${readBackgroundConfig()}")
        lines.add("screen=${activity.resources.displayMetrics.widthPixels}x" +
            "${activity.resources.displayMetrics.heightPixels} density=${activity.resources.displayMetrics.density}")
        lines.add("windowBackground=${describe(window.decorView.background)}")
        // 代码到底跑到没有：前几版一直在猜「改了但没生效」还是「压根没跑到」，
        // 这行把累加计数直接写进 trace，一看就知道。
        lines.add("debugStats=${BackgroundApplier.debugStats()}")
        // 背景通道到底挂上了没有：release 开了 R8，类名被改成两字母，
        // 所以在层栈里“看不到 BackgroundMediaView”不能当成“没挂上”。
        lines.add("layerState=${BackgroundApplier.describeLayer(activity)}")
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
        // 写盘走 su，可能阻塞，放后台线程。
        // diag41：**写失败也要出声**。前几轮「PAGE 有、trace 没有」一直被我当成「没拍到」，
        // 其实还可能是「拍了但没落盘」（MediaStore 失败、文件被同名覆盖、缓冲区丢了）。
        // 以后写失败会直接写进 ablate 结论文件，下次一看就知道断在哪一步。
        kotlin.concurrent.thread(start = true, isDaemon = true, name = "hyperbg-trace-w") {
            try {
                val ok = appendSection(activity, body)
                if (!ok) note(appContext(), "[fail] write $activityName delay=${delay}ms appendSection=false")
            } catch (error: Throwable) {
                note(
                    appContext(),
                    "[fail] write $activityName delay=${delay}ms " +
                        error.javaClass.name + ": " + error.message,
                )
            }
        }
        // 同一时刻抓一次真实像素，和视图树配对看：树说不白、屏幕白 = 白来自背后的合成。
        runCatching { dumpPixels(activity, packageName, activityName, delay, collectSamplePoints(activity)) }
            .onFailure { HookRuntime.log("[HyperBG-trace] pixels failed: $it") }
        // 消融 / 逐层下降实验已撤下（diag21）。
        //
        // 它们靠把候选层 alpha 置 0 再读像素来定位画白的层，答案已经拿到：
        // 白由列表容器自己（onDraw / ItemDecoration）画，不在任何 View 的 bg/fg 上。
        // 但这套手法有严重副作用——用户实测「滚动时整页消失」：
        //   · 置 alpha=0 后要等一次 PixelCopy 回调才恢复，任何一步提前返回（取位图失败、
        //     页面被 RecyclerView 换掉、Activity 重建）都会把那层永久留在 alpha=0；
        //   · 滚动手势本身会改变页面内容签名，触发新的 schedule()，实验与用户在抢同一批 View。
        // 诊断不该改变界面状态。现在只保留只读的像素采样与像素树摘要，一行控件都不动。
    }

    /** 一个待采样的屏幕点。 */
    private class SamplePoint(val x: Int, val y: Int, val label: String)

    /**
     * 从底到顶列出「包含该屏幕点」的所有可见层。
     *
     * 采样点只告诉我们「这个位置是白的」，不告诉我们「谁盖在上面」。
     * 实际上一整块白往往是一层大面积不透明面板盖下去，底下所有层都跟着变白，
     * 于是日志里每一行都是 `#FFFFFFFF`，反而看不出真凶。按绘制顺序打印层栈后，
     * **最后一个带不透明背景的层** 就是元凶。此函数只读，不改任何控件状态。
     */
    private fun stackAt(root: View, x: Int, y: Int, media: View? = null): List<String> {
        val out = ArrayList<String>(24)
        val loc = IntArray(2)
        fun walk(view: View, depth: Int) {
            if (depth > 40 || out.size >= 26) return
            if (view.visibility != View.VISIBLE) return
            view.getLocationInWindow(loc)
            val left = loc[0]
            val top = loc[1]
            if (x < left || y < top || x >= left + view.width || y >= top + view.height) return
            val name = idName(view)
            val cls = view.javaClass.name.substringAfterLast('.')
            out.add(
                (if (view === media) "*MEDIA* " else "") +
                    "$cls${if (name.isEmpty()) "" else "#$name"} " +
                    "[${left},${top} ${view.width}x${view.height}] " +
                    "a=${String.format("%.2f", view.alpha)} " +
                    "z=${String.format("%.1f", view.elevation + view.translationZ)} " +
                    "bg=${describe(view.background)}",
            )
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
            }
        }
        runCatching { walk(root, 0) }
        return out
    }

    /**
     * 逐像素取证：把窗口真实画面抓成位图，在若干代表点上读颜色。
     *
     * 为什么需要它：视图树的 bg/fg 只能说明「这一层自己画什么」，说明不了
     * 「屏幕上这一块看起来是什么颜色」。浅色下条目既没有 bg 也没有 fg，
     * 却仍然是白的——那白一定来自「它后面」的合成结果，光看树永远看不出来。
     * 这里直接读屏幕像素，白色区域一次点名，不用再猜。
     */
    /** 窗口底层颜色（取不到就当白色）。用于算「背景图应该混出什么颜色」。 */
    private fun windowColorOf(decor: View): Int {
        val bg = decor.background
        if (bg is ColorDrawable) return bg.color
        return Color.WHITE
    }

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
                    val whites = StringBuilder()
                    // 白点不止一处时，用户看到的是一整块白，光知道「哪些层的采样点白」
                    // 还分不清「是谁盖在上面」。这里对前 3 个不同位置的白点各打一条
                    // 「从底到顶的完整层栈」：绘制顺序在后的那层就是真正盖住背景的层。
                    val stacks = StringBuilder()
                    val stackPoints = ArrayList<SamplePoint>()
                    for (p in points) {
                        if (p.x < 0 || p.y < 0 || p.x >= w || p.y >= h) continue
                        val c = bmp.getPixel(p.x, p.y)
                        val a = Color.alpha(c)
                        val r = Color.red(c)
                        val g = Color.green(c)
                        val b = Color.blue(c)
                        val isWhite = a > 200 && minOf(r, g, b) > 205
                        if (isWhite) {
                            white++
                            if (stackPoints.size < 3 && stackPoints.none { it.x == p.x && it.y == p.y }) {
                                stackPoints.add(p)
                            }
                        }
                        val hex = String.format("#%08X", c)
                        sb.appendLine("px [${p.x},${p.y}] $hex white=$isWhite ${p.label}")
                        // 白点单独成行：用户看到哪儿白，日志就直接点名那一层，不用去 92 行里找。
                        if (isWhite) whites.appendLine("WHITE $hex @[${p.x},${p.y}] ${p.label}")
                        // 紧凑版只留「文字描述里没有尺寸信息」的纯颜色行，且只取每层第一处
                        if (p.label.isNotEmpty()) compact.appendLine("$hex ${p.label}")
                    }
                    for (p in stackPoints) {
                        sb.appendLine("STACK @[${p.x},${p.y}] ${p.label}")
                        stacks.appendLine("STACK @[${p.x},${p.y}]")
                        val media = BackgroundApplier.mediaView(activity)
                        for (line in stackAt(decor, p.x, p.y, media)) {
                            sb.appendLine("  | $line")
                            stacks.appendLine("  | $line")
                        }
                    }
                    sb.appendLine("windowBg=${describe(decor.background)}")
                    sb.appendLine("pxWhiteCount=$white/${points.size}")
                    sb.appendLine("===== end section =====")
                    val ctx = activity.applicationContext ?: return@request
                    kotlin.concurrent.thread(start = true, isDaemon = true, name = "hyperbg-trace-px") {
                        runCatching { appendSection(ctx, sb.toString()) }
                        runCatching {
                            appendCompact(
                                ctx,
                                "pxWhiteCount=$white/${points.size}\n" +
                                    // 精简日志里必须有页名：最近两份回传全是设置首页，
                                    // 缺这一行时我只能靠层栈形状猜，猜错过一次。
                                    "activity=" + activityName.substringAfterLast('.') + "\n" +
                                    "layerState=" + BackgroundApplier.describeLayer(activity) + "\n" +
                                    "comp=" + BackgroundApplier.compositeExpectation(activity, windowColorOf(decor)) + "\n" +
                                    "windowBg=${describe(decor.background)}\n" +
                                    (if (whites.isEmpty()) "(无白点)\n" else
                                        whites.toString().lines().distinct().take(24)
                                            .joinToString("\n") + "\n") +
                                    (if (stacks.isEmpty()) "" else stacks.toString()),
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

    // 消融 / 逐层下降实验的代码已整体删除（diag21）。
    //
    // 为什么删而不是留着：这套实验会「为了取证而改界面」——把某层 alpha 置 0、
    // 读一次像素、再恢复。只要有一步提前返回，那层就永久停在 alpha=0。
    // 用户实测「滚动时整页消失」就是它：滚动手势改变了页面内容签名 → 触发新一轮实验
    // → 与上一轮未恢复的 alpha=0 重叠。诊断不能改变用户看到的东西，宁可少一份证据。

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
                // fix5：`Drawable.getAlpha()` 返回 **Int**，用 "%.2f" 会抛
                // IllegalFormatConversionException: f != java.lang.Integer。
                // 这个异常在 dump() 里抛出 → 从 diag41 起**所有带 foreground 的页面（MIUIX 卡片全部走 fg）**
                // 都变成一行 `[fail] ... f != Integer`、零 trace。这次账号/移动网络/设备互联日志里
                // 满屏这行就是这个 bug，与「白控件」无关。除以 255f 转成 0..1。
                .append(" fga=").append(String.format("%.2f", fg.alpha / 255f))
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
                // diag31：把进程名与 pid 写在文件头。之前同包多进程互相覆盖，
                // 用户手里的「唯一一份」其实是两个进程里活下来的那一个，我无从判断读到的是谁。
                compactBuffer.append("process=").append(processTag())
                    .append(" pid=").append(android.os.Process.myPid()).append('\n')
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
