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

    /** 登记过的自绘行容器（诊断用，最多留 8 条）。 */
    private val registeredRows = ArrayList<String>()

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
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
            }
        }
        runCatching { walk(root, 0) }
        suppressedTargets = targets.size
        return added
    }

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
        // 行级抑制只给安全中心 / 主题壁纸这类「没有可剥装饰器」的同型页面用。
        if (activity.packageName == BackgroundContract.PACKAGE_SETTINGS) return false
        return isSelfDrawnRow(activity, view)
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
        if (registeredRows.size < 8) {
            registeredRows.add(view.javaClass.name.substringAfterLast('.') +
                "[" + view.width + "x" + view.height + "]")
        }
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
        (if (registeredRows.isEmpty()) "" else " rows=" + registeredRows.joinToString(","))
}
