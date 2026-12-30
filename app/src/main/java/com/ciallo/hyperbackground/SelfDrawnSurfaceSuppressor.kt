package com.ciallo.hyperbackground

import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import com.ciallo.hyperbackground.util.hookMethod
import java.util.Collections
import java.util.WeakHashMap

/**
 * 关掉「自己在 onDraw 里画不透明底」的列表控件的自绘。
 *
 * diag16~diag20 的像素取证已经把白底锁死在一处：
 * 设置首页任意一行在屏幕上都是 `#FFFFFF`，而视图树里这一行是 `bg=null / fg=null`
 * 的普通 LinearLayout —— 白不在任何 View 自己的 background / foreground 上，
 * 只能来自它「后面」那一层用 Canvas 自己画出来的东西
 * （RecyclerView 的 ItemDecoration，或 MIUIX 子类 onDraw 里铺的整块卡片底）。
 *
 * 这类绘制在视图树里永远看不见，改 bg / fg / alpha / colorFilter / saveLayer 全部无效——
 * 这也是 diag9 ~ diag17 连着九个版本都没打中的原因。
 *
 * 做法：只针对设置页的列表容器（类名含 RecyclerView，或 id 是 scroll_headers /
 * preference_recyclerview / recycler_view / list_container），沿类继承链找出真正实现
 * `onDraw(Canvas)` 的类，逐个 hook 成「对登记的这几个实例直接跳过」。
 *
 * 影响面严格受限：
 *  · 只跳过被登记的实例，同进程其它 RecyclerView 完全不受影响；
 *  · 只跳过 onDraw，子 View 仍由 dispatchDraw 正常绘制，列表内容、滚动、点击都在；
 *  · 不重建控件、不改布局、不碰主题。
 */
internal object SelfDrawnSurfaceSuppressor {

    /** 需要跳过自绘的实例（弱引用，页面销毁自动回收）。 */
    private val targets: MutableSet<View> =
        Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    /** 已 hook 的方法签名，避免同一方法被反复挂钩子。 */
    private val hookedMethods = HashSet<String>()

    /** 登记过的自绘行/整屏容器（诊断用，最多留 16 条）。 */
    private val registeredRows = ArrayList<String>()

    /**
     * 整屏级「自己画白底」的容器类名线索。
     *
     * diag32 的主题壁纸日志（PersonalizeActivity）把白底锁到了这一层：
     * `#content → #root_container → RecommendListView → SpringBackLayout#refreshLayout
     *  → ChildScrollSupportRecyclerView#recyclerView` 一路全部采样为纯 `#FFFFFFFF`，
     * 而这几个节点在视图树里 `bg=null / fg=null`。
     * 数学上 0.6 透明度的图叠在 `#FFF3F3F3` 窗底上最亮只到 `#FAFAFA`，**到不了 FF**，
     * 所以白只能是它们自己 onDraw 里铺的（MIUI 的整屏列表底板）。
     *
     * 这几个类都是 1200x2608 整屏，被行级判据的「高度 80~700」窗口排除，diag32 没登记到。
     */
    private val FULLSCREEN_WHITE_HINTS = listOf(
        "recommendlistview",
        "springbacklayout",
        "childscrollsupportrecyclerview",
    )

    /**
     * 「我的设备」页的自绘白卡片（fix6）。
     *
     * 2026-12-30 fix5 日志里同一页 78/90 纯白，权重最大的全是这一类：
     * `MiuiDeviceNameCard#device_name_card_view [1128x152]`、`MiuiVersionNameCard`、
     * `MiuiMemoryCard`、`MiuiGuaranteeCard`、`BaseDeviceCardItem` —— 视图树里 `bg=null / fg=null`，
     * 却采到 `#FFFFFFFF`。数学上 0.6 的图叠在 `#FFF3F3F3` 窗底最高只到 `#FAFAFA`，
     * 所以纯白只能是它们自己 onDraw 里铺的。
     *
     * 这些类不在设置首页那条「剥 ItemDecoration + 清底」的覆盖范围内
     * （它们不是 HyperCellLayout，也没有可剥的装饰器），只能走行级 onDraw 跳过。
     */
    private val DEVICE_CARD_HINTS = listOf(
        "miuidevicenamecard",
        "miuiversionnamecard",
        "miuimemorycard",
        "miuiguaranteecard",
        "basedevicecarditem",
    )

    @Volatile
    var suppressedTargets = 0
        private set

    @Volatile
    var suppressedClasses = 0
        private set

    private val TARGET_IDS = setOf(
        "scroll_headers",
        "preference_recyclerview",
        "recycler_view",
        "list_container",
    )

    /** 从 [root] 开始登记列表容器，返回本次新增的数量。 */
    fun attach(activity: android.app.Activity, root: View?): Int {
        if (root == null) return 0
        var added = 0
        fun walk(view: View, depth: Int) {
            // 二级页（SubSettings / WifiSettings）的层级比首页深，14 层会漏登记，放到 24 层。
            if (depth > 24) return
            if (isTarget(activity, view) && register(view)) added++
            if (relaxScrimOverlay(activity, view)) added++
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
            }
        }
        runCatching { walk(root, 0) }
        suppressedTargets = targets.size
        return added
    }

    /**
     * fix12：**自绘白色遮罩层（scrim）单独处理，不挂 onDraw。**
     *
     * fix11 日志直接证据（系统个性化 PersonalizeActivity）：
     * `View#time_accessibility_overlay [1200x313]` 在 63 帧里持续出现，126 次落在 WHITE 行，
     * 采样 `#FFF5F4F3` / `#FFD3D4D8` —— 宽 100% 屏宽、面积 12%，正是用户说的「长白条」。
     * 它在视图树里 **既没有 bg 也没有 fg**（`bg=null / fg=null`），白是它自己 onDraw 里画的。
     *
     * 为什么不用行级 onDraw 抑制：
     *  · 它是**纯 android.view.View**，`register()` 沿类层次找 onDraw 时会在 View 之前停下
     *    （`type != View::class.java`），装不上；
     *  · 就算硬 hook `android.view.View.onDraw`，那是进程内**每个 View 每次绘制**都过的
     *    全局方法，1 核机器上代价不可接受。
     *
     * 所以改用**实例级半透明**：这类遮罩本身是装饰（accessibility overlay 只是视觉镜像），
     * 把 alpha 压到 0.18 即可让背景图透出来，功能保留、可逆、零全局 hook。
     *
     * 判据收得极紧，只打「整屏宽 + 矮 + 无背景 + 类名是纯 View + id 像遮罩」：
     *  · 必须**不是** ViewGroup（有子内容的一律不动）；
     *  · bg 与 fg 都为空；
     *  · 宽 ≥ 92% 屏宽，高 120~600；
     *  · 类名就是 android.view.View（或 id 含 overlay/scrim/mask）。
     */
    private fun relaxScrimOverlay(activity: android.app.Activity, view: View): Boolean {
        if (view is ViewGroup) return false
        if (view.background != null || view.foreground != null) return false
        val screenW = activity.resources.displayMetrics.widthPixels
        if (screenW <= 0) return false
        if (view.width < (screenW * 0.92f).toInt()) return false
        if (view.height < 120 || view.height > 600) return false
        val id = resourceEntryName(activity, view)
        val cls = view.javaClass.name
        val looksLikeScrim = cls == "android.view.View" ||
            id.contains("overlay") || id.contains("scrim") || id.contains("mask")
        if (!looksLikeScrim) return false
        val alpha = view.alpha
        if (alpha <= SCRIM_ALPHA) return false
        view.alpha = SCRIM_ALPHA
        noteRegistered(view, "SCRIM")
        scrimRelaxedCount++
        return true
    }

    /** fix12：scrim 压到的不透明度（保留轮廓，背景图透出来）。 */
    // fix13：0.18 实测**还不够**。fix12 日志（系统个性化）里这条遮罩在屏幕上采到
    // `#FFF5F4F3`，而它底下正是窗口底 `#FFF3F3F3` ——
    // 0xF3 + 0.18×(0xFF−0xF3) = 0xF5，数字完全对得上，说明「长白条」就是它自己的 18% 白。
    // 这类 accessibility overlay 只是视觉镜像，不需要可见度，压到 0.04 等于看不见。
    private val SCRIM_ALPHA = 0.04f

    /**
     * fix13：**行背景已经被包成半透明壳的行，仍要关掉它自己的 onDraw。**
     *
     * fix12 日志（移动网络 MultiSimInfoEditorActivity）里最刺眼的一批是纯 `#FFFFFFFF`：
     * `HyperCellLayout [1128x167]` 在 [600,1908] / [976,2075] / [600,2242] 连续四行全白。
     * 这些行的 `bg` 已经被 [BackgroundApplier] 包成 AlphaForegroundDrawable、
     * `fg` 已被摘掉，可屏幕还是纯白 —— 白只能是控件自己在 onDraw 里画的，
     * 而且**画在 background 之上**，把我们那层壳完全盖住。
     *
     * 原来 [isSelfDrawnRow] 要求 `background == null`，包过壳的行因此永远进不来。
     * 这里给调用方一个显式入口：确认「这一行是被我们包过的整行卡片」后直接登记，
     * 不做背景判空（壳是我们自己加的，不代表宿主没在 onDraw 里铺白）。
     */
    fun suppressRowDraw(view: View?): Boolean {
        if (view == null || view !is ViewGroup) return false
        if (view.width <= 0 || view.height <= 0) return false
        noteRegistered(view, "ROWX")
        return register(view)
    }

    /**
     * fix14：**只挂「宿主自己声明的 onDraw」，绝不挂 android.widget / android.view 的。**
     *
     * 场景：移动网络 SIM 能力条 `RatioSimImageView#sim1 [516x96]`。
     * 它的 `bg` 是 `SmoothContainerDrawable #6BFFFFFF`（42% 白），但屏幕上该点采到纯 `#FFFFFFFF` ——
     * 42% 白叠在浅灰底图上最多到 #EA，到不了 FF，说明**控件自己在 onDraw 里又铺了一层不透明白**。
     * 它只包了一小块装饰（信号格 / 运营商名），不需要不透明底板。
     *
     * 为什么不能直接用 [register]：它会沿类层次一直挂到 `ImageView.onDraw` / `View.onDraw`，
     * 那是进程内**所有** ImageView 每次绘制都要过一遍的方法，1 核机器上代价不可接受。
     * 这里只在「非 android.* 的厂商子类」上挂（RatioSimImageView / MiuiXxxView 这类，
     * 实例数极少），框架类一律跳过。
     */
    fun suppressOwnDrawOnly(view: View?): Boolean {
        if (view == null) return false
        if (view.width <= 0 || view.height <= 0) return false
        synchronized(targets) {
            if (view in targets) return false
            targets.add(view)
        }
        var type: Class<*>? = view.javaClass
        var hooked = 0
        while (type != null && type != View::class.java && type != ViewGroup::class.java) {
            val name = type.name
            if (name.startsWith("android.")) break
            val declared = runCatching {
                type!!.getDeclaredMethod("onDraw", Canvas::class.java)
            }.getOrNull()
            if (declared != null) {
                hookOnce(declared.declaringClass.name, declared)
                hooked++
            }
            type = type.superclass
        }
        if (hooked > 0) {
            suppressedClasses = hookedMethods.size
            noteRegistered(view, "OWN")
            return true
        }
        return false
    }

    @Volatile
    var scrimRelaxedCount = 0
        private set

    private fun isTarget(activity: android.app.Activity, view: View): Boolean {
        // 模块自己的背景层绝不能关：它就是背景图本体。
        val cls = view.javaClass.name
        if (cls.contains("BackgroundMediaView") || cls.contains("SettingsBackgroundView")) return false
        // 二级页的列表类名不一定是 *RecyclerView 结尾（MIUIX 会包一层），改成包含判断。
        if (cls.contains("RecyclerView")) return true
        val id = resourceEntryName(activity, view)
        if (id.isNotEmpty() &&
            (TARGET_IDS.contains(id) || id.contains("recycler") || id.contains("list_container"))
        ) return true
        // 设置包的白底已经在 diag21~diag24 通过「剥 ItemDecoration + 清底」解决，
        // 不要再叠加行级 onDraw 抑制（那会把卡片轮廓和按压态一起抹掉）。
        //
        // fix6：但设置包里的「我的设备」页是个例外 —— 它的白卡片是 MiuiDeviceNameCard /
        // MiuiVersionNameCard 这类专用类，不是 HyperCellLayout，剥装饰器管不到；
        // fix5 日志里这一页 78/90 纯白就是这个原因。所以这里不再一律 return false，
        // 而是只放行 [DEVICE_CARD_HINTS] 这个很窄的白名单（仍要求 bg/fg 都为空）。
        if (activity.packageName == BackgroundContract.PACKAGE_SETTINGS) {
            return isDeviceCardRow(activity, view)
        }
        return isSelfDrawnRow(activity, view) || isSelfDrawnFullScreenContainer(activity, view)
    }

    /** 「我的设备」页的专用白卡片：类名命中白名单 + 无背景 + 整行尺寸。 */
    private fun isDeviceCardRow(activity: android.app.Activity, view: View): Boolean {
        if (view !is ViewGroup) return false
        if (view.background != null || view.foreground != null) return false
        val screenW = activity.resources.displayMetrics.widthPixels
        if (screenW <= 0) return false
        if (view.width < (screenW * 0.60f).toInt()) return false
        if (view.height < 40 || view.height > 1200) return false
        val cls = view.javaClass.name.lowercase()
        if (DEVICE_CARD_HINTS.none { cls.contains(it) }) return false
        noteRegistered(view, "DEV")
        return true
    }

    /**
     * 「自己画白底的整屏容器」。
     *
     * 判据同样收得很紧，只为了打中主题壁纸那一类（diag32 实测）而不再外扩：
     *  · 必须是 ViewGroup，且 bg 与 fg 都为空（有背景的已由清底通道处理）；
     *  · 面积 ≥ 屏幕 85%（整屏列表底板，不是某个条目）；
     *  · 类名命中 [FULLSCREEN_WHITE_HINTS]（不按 id，宿主页面 id 各不相同）；
     *  · 显式排除 ViewPager（翻页容器的 onDraw 关掉会连带页内容闪烁）。
     */
    private fun isSelfDrawnFullScreenContainer(activity: android.app.Activity, view: View): Boolean {
        if (view !is ViewGroup) return false
        if (view.background != null || view.foreground != null) return false
        val metrics = activity.resources.displayMetrics
        val screen = metrics.widthPixels.toLong() * metrics.heightPixels.toLong()
        if (screen <= 0L) return false
        if (view.width.toLong() * view.height.toLong() < screen * 85L / 100L) return false
        val cls = view.javaClass.name.lowercase()
        if (cls.contains("viewpager")) return false
        if (FULLSCREEN_WHITE_HINTS.none { cls.contains(it) }) return false
        noteRegistered(view, "FS")
        return true
    }

    private fun noteRegistered(view: View, prefix: String) {
        if (registeredRows.size >= 16) return
        val entry = prefix + ":" + view.javaClass.name.substringAfterLast('.') +
            "[" + view.width + "x" + view.height + "]"
        if (entry !in registeredRows) registeredRows.add(entry)
    }

    /**
     * 「自己画白底的整行容器」。
     *
     * diag31 的安全中心日志（AppManagerMainActivity）里 13 个 `HyperCellLayout [1128x204]`
     * 全是 `#FFFFFFFF`，而视图树里它们 `bg=null / fg=null` —— 白只能是它们自己在 onDraw 里画的。
     * 设置包的同型结构是「一行一个 RecyclerView item」，那边靠剥 ItemDecoration 解决；
     * 这里没有可剥的装饰器，只能直接跳过这类行容器的 onDraw（子 View 由 dispatchDraw 继续画）。
     *
     * 判据刻意定得很紧，避免误伤其它自绘 ViewGroup：
     *  · 必须是 ViewGroup（TextView / ImageView 这类自己画内容的一律排除）；
     *  · bg 与 fg 都为空（有背景的交给 clearSettingsPageSurfaces 处理，不走这条）；
     *  · 宽度 ≥ 屏幕 92%、高度 80~700（列表行；整页容器高度远超 700）。
     */
    private fun isSelfDrawnRow(activity: android.app.Activity, view: View): Boolean {
        if (view !is ViewGroup) return false
        if (view.background != null || view.foreground != null) return false
        val screenW = activity.resources.displayMetrics.widthPixels
        if (screenW <= 0) return false
        if (view.width < (screenW * 0.92f).toInt()) return false
        if (view.height < 80 || view.height > 700) return false
        val cls = view.javaClass.name.lowercase()
        if (cls.contains("imageview") || cls.contains("textview") || cls.contains("button") ||
            cls.contains("recyclerview") || cls.contains("viewpager") || cls.contains("webview")
        ) return false
        noteRegistered(view, "ROW")
        return true
    }

    private fun register(view: View): Boolean {
        synchronized(targets) {
            if (view in targets) return false
            targets.add(view)
        }
        var type: Class<*>? = view.javaClass
        var hooked = 0
        while (type != null && type != View::class.java && type != ViewGroup::class.java) {
            val declared = runCatching {
                type!!.getDeclaredMethod("onDraw", Canvas::class.java)
            }.getOrNull()
            if (declared != null) {
                hookOnce(declared.declaringClass.name, declared)
                hooked++
            }
            type = type.superclass
        }
        if (hooked > 0) suppressedClasses = hookedMethods.size
        return true
    }

    private fun hookOnce(key: String, method: java.lang.reflect.Method) {
        synchronized(hookedMethods) {
            if (!hookedMethods.add(key)) return
        }
        runCatching {
            hookMethod(method, before = {
                val target = thisObject as? View
                if (target != null && synchronized(targets) { target in targets }) {
                    // 跳过原实现：不画背景、不画 ItemDecoration。
                    setResult(null)
                }
            })
        }.onFailure {
            synchronized(hookedMethods) { hookedMethods.remove(key) }
        }
    }

    private fun resourceEntryName(activity: android.app.Activity, view: View): String {
        if (view.id == View.NO_ID || view.id == 0) return ""
        return try {
            activity.resources.getResourceEntryName(view.id).lowercase()
        } catch (_: Throwable) {
            ""
        }
    }

    fun debugStats(): String = "onDrawSuppressed=$suppressedTargets/$suppressedClasses" +
        " scrimRelaxed=$scrimRelaxedCount" +
        (if (registeredRows.isEmpty()) "" else " rows=" + registeredRows.joinToString(","))
}
