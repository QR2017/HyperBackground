package com.ciallo.hyperbackground

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.res.TypedArray
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.ciallo.hyperbackground.appearance.ComponentKeys
import com.ciallo.hyperbackground.appearance.KEY_APP_COMPONENT_DISABLED
import com.ciallo.hyperbackground.appearance.KEY_APP_SCOPE_DISABLED
import com.ciallo.hyperbackground.appearance.KEY_COMPONENT_GLOBAL_WALLPAPER
import com.ciallo.hyperbackground.appearance.KEY_COMPONENT_LAYOUT_CLEANUP
import com.ciallo.hyperbackground.appearance.SETTINGS_APPEARANCE_PREFERENCES
import com.ciallo.hyperbackground.dialpad.DialpadBackgroundController
import com.ciallo.hyperbackground.dialpad.DialpadBackdropView
import com.ciallo.hyperbackground.util.callMethod
import com.ciallo.hyperbackground.util.getAdditionalInstanceField
import com.ciallo.hyperbackground.util.getObjectField
import com.ciallo.hyperbackground.util.removeAdditionalInstanceField
import com.ciallo.hyperbackground.util.setAdditionalInstanceField
import java.util.ArrayList
import java.util.IdentityHashMap

/**
 * 把一个 drawable 整体画进「带 alpha 的离屏图层」再合成回去。
 *
 * 为什么需要它：MIUIX 的 `CardStateDrawable` 是自绘 drawable，
 * `setAlpha()` 它不实现，`colorFilter` 也未必用（diag8 采样到 #FF000000，与肉眼白色不符），
 * 而 `PorterDuff.SRC_ATOP` 的公式是「结果 alpha = 目标 alpha」，对不透明底根本不降——
 * diag10/diag11 就是这么白改的。
 * `Canvas.saveLayerAlpha()` 是画布级操作，画进去的任何东西都会被乘上这个 alpha，
 * 与 drawable 自己怎么实现无关，所以一定能透。
 * 圆角、分组（首行圆上角/末行圆下角）、按下态全部由原 drawable 继续负责，形状不变。
 */
private class AlphaForegroundDrawable(
    val inner: Drawable,
    var layerAlpha: Int,
) : Drawable() {
    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        @Suppress("DEPRECATION")
        val checkpoint = canvas.saveLayerAlpha(
            b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), layerAlpha,
        )
        try {
            inner.setBounds(b.left, b.top, b.right, b.bottom)
            inner.draw(canvas)
        } finally {
            canvas.restoreToCount(checkpoint)
        }
    }

    override fun setBounds(left: Int, top: Int, right: Int, bottom: Int) {
        super.setBounds(left, top, right, bottom)
        inner.setBounds(left, top, right, bottom)
    }

    override fun setAlpha(alpha: Int) {
        layerAlpha = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        inner.colorFilter = colorFilter
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT

    override fun isStateful(): Boolean = inner.isStateful

    override fun setState(state: IntArray): Boolean = inner.setState(state)

    override fun jumpToCurrentState() {
        inner.jumpToCurrentState()
    }
}

object BackgroundApplier {
    // ---- 运行计数（排障用，仅 debug 构建可见）----
    @Volatile private var cardAdaptCount = 0
    @Volatile private var surfaceClearCount = 0
    @Volatile private var lastSkipReason = ""
    @Volatile private var decorationStripCount = 0
    @Volatile private var whiteRowWrapCount = 0
    // diag36：View.setBackground 回调实际清掉的白色底板数（用于下次日志证明 hook 真的生效）。
    @Volatile private var bgHookClearCount = 0
    // fix10：**行背景通道原来完全不计入 debugStats**，于是「hook 到底跑没跑」在日志里看不出来。
    // fix9 日志就是因此卡住：`bgHookCleared=0` 但 `wrappedRowBg=44`，无法判断是回调没进来
    // 还是进来后走了 wrap 分支（wrap 只加 whiteRowWrapCount，不清零 bgHookClearCount）。
    // 这里把回调的每一道门都计数，下次日志一眼能看出停在哪一步。
    @Volatile private var hookVisits = 0
    @Volatile private var hookNoActivity = 0
    @Volatile private var hookNoSession = 0
    @Volatile private var hookRowWraps = 0
    @Volatile private var hookPending = 0
    // fix12：纯白窗口底被归一化成 #FFF3F3F3 的次数（隐私与安全页专用通道）。
    @Volatile private var windowNormalizedCount = 0
    // fix13：胶囊通道命中率。fix12 日志里 `pill:` 一次都没出现，无法判断是
    // 「采样拿不到色」还是「几何/类名被挡」——分开计数后下一份日志直接给出答案。
    @Volatile private var pillTriedCount = 0
    @Volatile private var pillHitCount = 0
    // fix15：**光有「试了几次、中了几次」还是判不出卡在哪一道门。**
    // fix14 日志实测：移动网络 `pillTest=11 pillHit=0`，个性化 `pillTest=0`，
    // 但日志里没有「谁被哪道门挡回去」的信息，只能再猜一轮。
    // 这里记下最近一次落选的原因（几何 / 类名 / 采样色 / 有子 View），
    // 下一份日志直接给出答案。
    @Volatile private var pillMissCount = 0
    @Volatile private var lastPillMiss = "?"
    // fix18：**`rowWrapLog` 是会被循环清空的，命中记录一条也活不下来。**
    // fix16 日志里 `pillTest=1 pillHit=1` 确实命中过一次，但 `rowBg=` 里连一个 `pill:` 都没有 ——
    // 因为 rowWrapLog 超过 900 字就 setLength(0)，候选行把命中行挤没了。
    // 命中记录单独存，只留最近 16 条，永不被候选行冲掉。
    private val pillHitLog = ArrayList<String>()
    private val rowWrapLog = StringBuilder()
    @Volatile private var lastHostState = "?"

    /** 一行文本，写进 trace 头部。 */
    fun debugStats(): String =
        "adaptedCards=$cardAdaptCount clearedSurfaces=$surfaceClearCount " +
            "strippedDecorations=$decorationStripCount wrappedRowBg=$whiteRowWrapCount " +
            "bgHookCleared=$bgHookClearCount " +
            "hookIn=$hookVisits noAct=$hookNoActivity noSess=$hookNoSession " +
            "rowWrap=$hookRowWraps pending=$hookPending " +
            "winFixed=$windowNormalizedCount " +
            "pillTest=$pillTriedCount pillHit=$pillHitCount " +
            "pillMiss=$pillMissCount lastMiss=$lastPillMiss " +
            (if (pillHitLog.isEmpty()) "" else "\npillLog=" + pillHitLog.joinToString(" | ") + "\n") +
            SelfDrawnSurfaceSuppressor.debugStats() + " skip=$lastSkipReason" +
            (if (rowWrapLog.isEmpty()) "" else "\nrowBg=" + rowWrapLog.toString().trim())

    // Namespace Xposed additional fields with the stable application id so sessions cannot
    // collide with another module using similar field names inside the hooked process.
    private val FIELD_PREFIX = BuildConfig.APPLICATION_ID + ".hook."
    private val HOME_SESSION = FIELD_PREFIX + "home.session"
    private val GLOBAL_SESSION = FIELD_PREFIX + "global.session"
    private val DEVICE_SESSION = FIELD_PREFIX + "device.session"
    private val CONTACTS_SESSION = FIELD_PREFIX + "contacts.session"
    private val MMS_SESSION = FIELD_PREFIX + "mms.session"
    private val MMS_CHAT_SESSION = FIELD_PREFIX + "mms.chat.session"
    private val CONTACTS_RESCAN = FIELD_PREFIX + "contacts.rescan"
    private val CONTACTS_ADAPT_AT = FIELD_PREFIX + "contacts.adapt.at"
    private val CONTACTS_ADAPT_DIRTY = FIELD_PREFIX + "contacts.adapt.dirty"
    private val MMS_RESCAN = FIELD_PREFIX + "mms.rescan"
    private val MMS_ADAPT_AT = FIELD_PREFIX + "mms.adapt.at"
    private val MMS_ADAPT_DIRTY = FIELD_PREFIX + "mms.adapt.dirty"
    // 联系人详情页容器背景的原值。
    private val CONTACTS_BG_SAVED = FIELD_PREFIX + "contacts.bg.saved"
    // 缓存联系人进程内的资源 id（进程内固定），避免每次布局回调都走 getIdentifier 慢查询。-1=未解析。
    private var contactsBgViewId = -1
    private val DEVICE_ACTIVE = FIELD_PREFIX + "device.active"
    private val ORIGINAL_TEXT_COLOR = FIELD_PREFIX + "original.text.color"
    private val GLOBAL_DIAGNOSTIC = FIELD_PREFIX + "global.diagnostic"

    /**
     * 「全局壁纸」通道的开关快照：组件作用域的总开关 + 软件作用域的整包/按组件禁用集合。
     * 读的是 settings_appearance 的远端 SharedPreferences，跨进程读取开销大，所以进程内缓存，
     * 并挂变更监听刷新（与动态材质同一套键）。
     */
    private data class GlobalWallpaperConfig(
        val enabled: Boolean = true,
        val cleanupEnabled: Boolean = false,
        val disabledPackages: Set<String> = emptySet(),
        val disabledComponents: Set<String> = emptySet(),
    )

    @Volatile
    private var globalWallpaperCache: GlobalWallpaperConfig? = null
    private var globalWallpaperPrefs: SharedPreferences? = null

    private val globalWallpaperListener =
        SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (key == null || key == KEY_COMPONENT_GLOBAL_WALLPAPER ||
                key == KEY_COMPONENT_LAYOUT_CLEANUP ||
                key == KEY_APP_SCOPE_DISABLED || key == KEY_APP_COMPONENT_DISABLED
            ) {
                globalWallpaperCache = readGlobalWallpaper(prefs)
            }
        }

    private fun readGlobalWallpaper(prefs: SharedPreferences) = GlobalWallpaperConfig(
        enabled = prefs.getBoolean(KEY_COMPONENT_GLOBAL_WALLPAPER, true),
        cleanupEnabled = prefs.getBoolean(KEY_COMPONENT_LAYOUT_CLEANUP, false),
        disabledPackages = prefs.getStringSet(KEY_APP_SCOPE_DISABLED, emptySet())
            ?.toSet().orEmpty(),
        disabledComponents = prefs.getStringSet(KEY_APP_COMPONENT_DISABLED, emptySet())
            ?.toSet().orEmpty(),
    )

    private fun globalWallpaperConfig(): GlobalWallpaperConfig {
        globalWallpaperCache?.let { return it }
        val prefs = HookRuntime.remotePreferences(SETTINGS_APPEARANCE_PREFERENCES)
            ?: return GlobalWallpaperConfig()
        val loaded = readGlobalWallpaper(prefs)
        if (globalWallpaperPrefs == null) {
            globalWallpaperPrefs = prefs
            prefs.registerOnSharedPreferenceChangeListener(globalWallpaperListener)
        }
        globalWallpaperCache = loaded
        return loaded
    }

    /**
     * 「全局壁纸」是否对该进程生效：组件作用域总开关 → 软件作用域整包开关 → 该包该组件的单独开关。
     * 包名为空（框架进程未上报）时只受总开关约束。
     */
    private fun globalWallpaperAllowedFor(packageName: String?): Boolean {
        val config = globalWallpaperConfig()
        if (!config.enabled) return false
        val pkg = packageName ?: return true
        if (pkg in config.disabledPackages) return false
        return ComponentKeys.encode(ComponentKeys.GLOBAL_WALLPAPER, pkg) !in config.disabledComponents
    }

    private fun layoutCleanupAllowedFor(packageName: String): Boolean {
        val config = globalWallpaperConfig()
        return config.cleanupEnabled && config.enabled && packageName !in config.disabledPackages &&
            ComponentKeys.encode(ComponentKeys.GLOBAL_WALLPAPER, packageName) !in config.disabledComponents &&
            ComponentKeys.encode(ComponentKeys.LAYOUT_CLEANUP, packageName) !in config.disabledComponents
    }

    // 设置页（com.android.settings）的清底开关：不受 layout_cleanup 总开关约束。
    // 浅色下 MIUIX 给整页铺 #F3F3F3 不透明底，把 60~100% 的背景图彻底压成一片惨白——
    // 这是缺陷而不是可选的"清理美化"，所以只要该包仍启用全局壁纸就执行；
    // 用户想关掉时仍可通过「布局清理」这一组件作用域单独禁用 com.android.settings。
    private fun settingsCleanupAllowedFor(packageName: String): Boolean {
        val config = globalWallpaperConfig()
        if (!config.enabled) return false
        if (packageName in config.disabledPackages) return false
        if (ComponentKeys.encode(ComponentKeys.GLOBAL_WALLPAPER, packageName) in config.disabledComponents) {
            return false
        }
        if (ComponentKeys.encode(ComponentKeys.LAYOUT_CLEANUP, packageName) in config.disabledComponents) {
            return false
        }
        // 第三方「设置类」包（安全中心 / 主题壁纸 / 小米设置）另外尊重「布局清理」总开关：
        // 设置包本身是缺陷修复，必须无条件执行；其它包跟随用户的美化开关。
        if (packageName != BackgroundContract.PACKAGE_SETTINGS && !config.cleanupEnabled) return false
        return true
    }

    /**
     * 「设置类页面」= 用 MIUIX 卡片 + 列表自绘白底的系统设置风格页面。
     *
     * diag31 的日志证明安全中心（`com.miui.securitycenter`）已经被注入，
     * 其 AppManagerMainActivity / PrivacySafetyActivity 的像素取证与设置首页
     * 完全同型：首行能透出背景图、其余行整片 `#FFFFFFFF`、视图树里 bg/fg 全空、
     * `onDrawSuppressed=0/0`（从没登记过自绘抑制）。
     *
     * 根因是这里被写死成 `packageName == com.android.settings`：
     * 安全中心走通用 clearPageSurfaces（只清 ≥72% 宽的大页面），
     * 1128x204 的列表行全部漏掉，也永远拿不到 SelfDrawnSurfaceSuppressor。
     * 所以三个同型包统一按设置类处理。
     */
    private fun isSettingsStylePackage(packageName: String?): Boolean =
        packageName == BackgroundContract.PACKAGE_SETTINGS ||
            packageName == BackgroundContract.PACKAGE_SECURITY_CENTER ||
            packageName == BackgroundContract.PACKAGE_THEME_MANAGER ||
            packageName == BackgroundContract.PACKAGE_MI_SETTINGS

    /**
     * fix4：**这些进程里的白块，与设置首页是同一个问题**——白色控件（卡片底板 / 白面板 /
     * 列表自绘底）盖在背景图上。用户 2026-12-30 一句话点明：不是「首帧白闪」，是「白控件挡着」。
     *
     * diag36 早就把设置首页那一套解法做完了（hook View.setBackground 设完立刻清 +
     * 布局回扫按「大面积中性白」判据清），但门禁写的是 `isSettingsStylePackage`，
     * 于是账号 / 移动网络 / 设备互联 / 桌面 / 电量这些包**根本没装这个 hook**，
     * 只能走通用 isPageSurface，而通用判据按控件尺寸设计，对这种大块白面板会放过。
     *
     * 所以：把已经验证过的解法原样扩到这些包，不改判据、不加新逻辑。
     */
    private val WASH_EXTRA_PACKAGES = setOf(
        BackgroundContract.PACKAGE_PHONE,
        BackgroundContract.PACKAGE_ACCOUNT,
        BackgroundContract.PACKAGE_MILINK,
        BackgroundContract.PACKAGE_HOME,
        BackgroundContract.PACKAGE_POWER_KEEPER,
    )

    internal fun isWashCleanupPackage(packageName: String?): Boolean =
        isSettingsStylePackage(packageName) || packageName in WASH_EXTRA_PACKAGES

    /** HookEntry 用：本进程要不要装「设完立刻清」的 setBackground 回调。 */
    fun isWashCleanupPackageName(packageName: String?): Boolean =
        isWashCleanupPackage(packageName)

    /** HookEntry 用：本进程是否走「设置类」清理通道（据此决定要不要装 setBackground 回调）。 */
    fun isSettingsStylePackageName(packageName: String?): Boolean =
        isSettingsStylePackage(packageName)

    /**
     * diag36：设置类页面的白色底板会在 RecyclerView 回收重绑时被重新设回去。
     *
     * diag35 日志是直接证据：主题壁纸 `PersonalizeActivity` 在同一页面上来回跳——
     * `3/15 pure=0`（container bg=null，我们清掉了）→ `15/15 pure=14`（container bg=#FFFFFFFF，宿主又设回来了）
     * → `2/14 pure=0` → `15/15 pure=14`……反复四轮。
     * 因为我们唯一的清理入口是 OnGlobalLayoutListener（200ms 节流），
     * 宿主重绑不受我们控制，两次清理之间必然留下白屏窗口，用户看到的就是「白一下、清一下」的闪。
     *
     * 联系人 / 短信通道早就解决过同型问题：hook View.setBackground，设完立刻清（见 HookEntry）。
     * 这里把同一手法扩到设置类包。只处理「整屏级白色底板」——几何与配色判据与
     * [isSettingsWashSurface] 完全一致，因此不会碰开关 / 滑块 / 图标这类控件。
     */
    fun onSettingsViewBackgroundChanged(view: View?) {
        if (view == null) return
        hookVisits++
        try {
            val activity = findActivity(view.context) ?: run { hookNoActivity++; return }
            if (!isWashCleanupPackage(activity.packageName)) return
            if (!settingsCleanupAllowedFor(activity.packageName)) return
            if (!hasGlobalBackground(activity)) return
            if (!isLightModeActivity(activity)) return
            val content = activity.findViewById<View>(android.R.id.content) ?: return
            if (view === content || !isDescendant(view, content)) return
            if (isTransientPopup(view)) return
            // 首次 bind 时 setBackground 往往发生在测量之前，view 宽高还是 0，
            // 几何判据必然不成立。这种情况推迟到下一帧（那时宽高已知），
            // 用 pending 去重防止反复 post 成循环。
            if (view.width <= 0 || view.height <= 0) {
                hookPending++
                if (washPendingViews.put(view, true) == null) {
                    view.post {
                        washPendingViews.remove(view)
                        if (view.background != null) onSettingsViewBackgroundChanged(view)
                    }
                }
                return
            }
            val session = (activity.getAdditionalInstanceField(GLOBAL_SESSION) as? LayerSession)
                ?: (activity.getAdditionalInstanceField(HOME_SESSION) as? LayerSession)
                ?: run { hookNoSession++; return }
            if (!isSettingsWashSurface(activity, view)) {
                // fix9：**整页级白面板走 wash 通道，列表行走行背景通道。**
                // RecyclerView 换行/滚动重绑时 setBackground 会逐行触发，而 1128x215 的行
                // 面积只有 7.7%，永远过不了 wash 判据（14% 起）→ 换行后每张卡片先白一帧，
                // 200ms 后布局回扫才补上。用户看到的就是「滑动时列表白一下」。
                // 这里直接复用行背景通道（自带浅色门、尺寸门、去重），把窗口压到 0。
                hookRowWraps++
                session.wrapRowSurface(activity, view)
                return
            }
            session.clear(view)
            bgHookClearCount++
            view.invalidate()
        } catch (_: Throwable) {
        }
    }

    private fun isLightModeActivity(activity: Activity): Boolean {
        val mode = activity.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return mode != android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    /**
     * fix22：**「权限使用记录」滚动时新绑上来的行，底不经过 `setBackground()`。**
     *
     * 1.4.9-diag-usage 日志（用户 2026-12-31 回传，37 文件）直接证据：
     *  · 稳定态末帧 `pxWhiteCount=9~13/57`，纯白 **0**，行底已是 `bg=z2 argb=#14FFFFFF alpha=20`
     *    —— 判据没问题，清底通道也没问题；
     *  · 滚动瞬间的三帧（14:11:54 / 14:12:04 / 14:12:06）`36/57`、`30/57`、`15/57`，
     *    行是 `bg=StateListDrawable argb=#FFFFFFFF alpha=255` 且 `fg=CardStateDrawable` 都在；
     *  · 计数器 `hookIn=389 / rowWrap=120 / bgHookCleared=0 / noSess=0` ——
     *    **setBackground hook 大量进来，一次都没清成**，因为这些行的底是 XML inflate
     *    时按主题属性直接挂上的 `StateListDrawable`，压根不走 `setBackground()`。
     *    剩下唯一补扫路径是 200ms 的 OnGlobalLayout → 白窗正好 200ms，用户看到「滑一下白一下」。
     *
     * 修法：attach 到窗口后 post 一帧，用现成的行背景通道补一次。白窗 200ms → 1 帧（约 16ms）。
     * 判据一行不改（`wrapRowSurface` / `adaptSettingsOpaqueRowSurface` 原样复用）。
     *
     * **作用域刻意收窄到一页**（用户 2026-12-31 明确要求）：
     * 安装侧只装给 `com.miui.securitycenter`（见 HookEntry.hookSettingsViewAttached），
     * 这里再用 Activity 类名判一次 —— 同包的应用管理 / 隐私与安全不会跑新逻辑。
     */
    fun onSettingsViewAttached(view: View?) {
        if (view == null) return
        try {
            val activity = findActivity(view.context) ?: return
            // 第二道门：只认「权限使用记录」。其它页 attach 一次就 return，几乎零成本。
            if (!activity.javaClass.name.contains(PERMISSION_USAGE_ACTIVITY, ignoreCase = true)) return
            if (!isWashCleanupPackage(activity.packageName)) return
            if (!settingsCleanupAllowedFor(activity.packageName)) return
            if (!hasGlobalBackground(activity)) return
            if (!isLightModeActivity(activity)) return
            val content = activity.findViewById<View>(android.R.id.content) ?: return
            if (view === content || !isDescendant(view, content)) return
            if (isTransientPopup(view)) return
            // attach 时还没测量，宽高必然是 0 —— 几何判据这时候一定不成立。
            // 推迟到下一帧并复用 washPendingViews 去重，避免 RecyclerView 连续 attach 时排成一串。
            val pendingKey = view
            if (washPendingViews.put(pendingKey, true) == null) {
                view.post {
                    washPendingViews.remove(pendingKey)
                    if (view.width <= 0 || view.height <= 0) return@post
                    val act = findActivity(view.context) ?: return@post
                    val session = (act.getAdditionalInstanceField(GLOBAL_SESSION) as? LayerSession)
                        ?: (act.getAdditionalInstanceField(HOME_SESSION) as? LayerSession)
                        ?: return@post
                    hookRowWraps++
                    session.wrapRowSurface(act, view)
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** 「权限使用记录」Activity 类名（attach 通道的作用域门）。 */
    private const val PERMISSION_USAGE_ACTIVITY = "PermissionUsageRecord"

    /**
     * 设置类页面「整屏级白色底板」的统一判据（diag35 定阈值，diag36 提成公共函数）。
     *
     * 主题壁纸实测是「三块 558x1198 纯白 ColorDrawable 竖排铺满整屏」：
     * 宽度只占屏宽 46%（过不了 isSettingsTransparentSurface 的 94% 宽），
     * 面积 21.4%（过不了原先写死的 28%）——两道判据同时漏掉，整屏因此全白。
     * 所以设置包维持 28%（那边行 / 面板密度高，降阈值会误清正常面板），
     * 主题壁纸 / 安全中心这类「大块预览卡片」降到 18%。
     */
    private fun isSettingsWashSurface(activity: Activity, view: View): Boolean {
        val bg = view.background ?: return false
        val metrics = activity.resources.displayMetrics
        val screen = metrics.widthPixels.toLong() * metrics.heightPixels.toLong()
        if (screen <= 0L) return false
        val screenW = metrics.widthPixels
        if (screenW <= 0) return false
        // fix10：**窄而高的半透明白插图卡片也要算。**
        // fix9 日志（通知与状态栏子页 SubSettings）里剩的唯一一块纯白：
        // 外层 `LinearLayout [1200x487] bg=RippleDrawable #00000000`（alpha=0，采不到色），
        // 内层 `LinearLayout#float_notification_card [352x451] bg=GradientDrawable #C0FFFFFF alpha=192`。
        // 内层宽 352 比 30% 门槛（360px）只差 8px，面积又只有 5% → 两道门槛同时漏掉。
        // 75% 白的插图蒙版不是控件（控件不会铺这么白的底遮自己内容），单立一条窄而高判据。
        val narrowTall = view.width >= (screenW * 0.25f).toInt() && view.height >= 360
        if (view.width < screenW * 0.30f && !narrowTall) return false
        val areaPercent = view.width.toLong() * view.height.toLong() * 100L / screen
        // 不透明白面板：设置包 28%（那边行/面板密度高，降门槛会误清正常面板），其它设置类包 18%。
        val opaqueMinArea =
            if (activity.packageName == BackgroundContract.PACKAGE_SETTINGS) 28L else 18L
        // fix7：**半透明白蒙版按更低门槛认。**
        // 实测样本（fix6 日志反复出现）：「我的设备」页
        // `LinearLayout#device_basic_layout [1128x608] bg=GradientDrawable #C0FFFFFF alpha=192`，
        // 面积 21.9%，够不到设置包的 28%，于是整块 75% 白一直盖在背景图上。
        // 依据：半透明白是**蒙版**不是控件——控件要让内容看得清，不会铺 75% 的白。
        // fix11：**贴近整屏宽的矮白条也要算。**
        // fix10 日志（系统个性化 PersonalizeActivity）末帧唯一一条整屏宽纯白：
        // `WHITE #FFF5F4F3 View#time_accessibility_overlay [1200x313]`，
        // 宽 1200 = 100% 屏宽（过得了 30% 门槛），但面积只有 12.0%，
        // 既低于 translucentMinArea=14%、也低于主题包的 opaqueMinArea=18% → 两道同时漏。
        // 控件不会横跨整屏铺一层白，这类「宽而矮」的横条按更低面积门槛认（10%）。
        val wideShort = view.width >= (screenW * 0.95f).toInt() && view.height >= 200
        val translucentMinArea = 14L
        val minArea = when {
            narrowTall -> 4L
            wideShort -> 10L
            else -> translucentMinArea
        }
        if (areaPercent < minArea) return false
        val color = sampleWashColor(bg) ?: return false
        val bgAlpha = Color.alpha(color)
        if (bgAlpha < 100) return false
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        if (maxOf(r, g, b) - minOf(r, g, b) > 12) return false
        if (minOf(r, g, b) < 200) return false
        val effectiveMin = when {
            narrowTall || wideShort -> minArea
            bgAlpha < 255 -> translucentMinArea
            else -> opaqueMinArea
        }
        return areaPercent >= effectiveMin
    }

    // 待下一帧重查的 view（首次 bind 时宽高为 0），同时充当去重标记。
    private val washPendingViews =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<View, Boolean>())

    // setBackground 回调可能每帧来很多次，采样结果按 ConstantState 缓存；上限 256 条避免长跑累积。
    private val washSampledColors =
        java.util.IdentityHashMap<android.graphics.drawable.Drawable.ConstantState, Int>()

    private fun sampleWashColor(bg: Drawable): Int? = try {
        if (bg is android.graphics.drawable.ColorDrawable) {
            bg.color
        } else {
            val state = bg.constantState
            if (state == null) null else washSampledColors[state] ?: run {
                val copy = state.newDrawable().mutate()
                val bmp = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                copy.setBounds(0, 0, 8, 8)
                copy.draw(canvas)
                val sampled = bmp.getPixel(4, 4)
                bmp.recycle()
                if (washSampledColors.size < 256) washSampledColors[state] = sampled
                sampled
            }
        }
    } catch (_: Throwable) {
        null
    }

    fun applyHome(activity: Activity?) {
        if (activity == null) return
        applyLayer(activity, BackgroundContract.HOME, HOME_SESSION, true)
        applyFontMode(activity)
    }

    fun stopHome(activity: Activity?) {
        stopLayer(activity, HOME_SESSION)
    }

    fun applyGlobal(activity: Activity?) {
        if (activity == null) return
        if (shouldSkipGlobal(activity)) {
            lastSkipReason = activity.javaClass.name.substringAfterLast('.')
            diagnostic(activity, "skip " + activity.javaClass.name)
            removeGlobal(activity)
            return
        }
        lastSkipReason = ""
        applyLayer(activity, BackgroundContract.GLOBAL, GLOBAL_SESSION, false)
    }

    /**
     * 诊断用（只读）：当前 Activity 各背景通道到底挂上了没有。
     *
     * 为什么要这个：release 开了 R8，我们的类名会被改成两字母（日志里出现过 hf/gf/ff），
     * 所以「层栈里看不到 BackgroundMediaView」不能当成「没挂上」。
     * 这里直接按 Xposed 实例字段取 session，报父容器、可见性、alpha、是否就绪。
     */
    fun describeLayer(activity: Activity?): String {
        if (activity == null) return "no-activity"
        val sb = StringBuilder()
        val slots = arrayOf(
            "home" to HOME_SESSION,
            "global" to GLOBAL_SESSION,
            "device" to DEVICE_SESSION,
        )
        for ((name, key) in slots) {
            val session = activity.getAdditionalInstanceField(key) as? LayerSession ?: continue
            val media = session.media
            val host = media.parent as? ViewGroup
            sb.append(name).append('{')
                .append("host=").append(host?.javaClass?.name?.substringAfterLast('.') ?: "none")
                .append(" idx=").append(if (host == null) -1 else host.indexOfChild(media))
                .append(" vis=").append(media.visibility)
                .append(" w=").append(media.width).append('x').append(media.height)
                .append(" alpha=").append(String.format("%.2f", media.alpha))
                .append(" ready=").append(media.isReady)
                .append(" rendered=").append(media.hasRenderedFrame)
                .append(" failed=").append(media.loadFailed)
                .append(" kids=").append(media.childCount)
            // 关键：层挂上了但看不见，最常见的两种原因是「子 View 没有 drawable」
            // 和「子 View 被算出零/越界的显示区域」。这里把每个子 View 的
            // 类名、是否有 drawable、实际尺寸、alpha 全列出来，一次就能分辨。
            for (i in 0 until media.childCount) {
                val kid = media.getChildAt(i)
                sb.append(" kid").append(i).append('=')
                    .append(kid.javaClass.name.substringAfterLast('.'))
                    .append(":").append(kid.width).append('x').append(kid.height)
                    .append(":a=").append(String.format("%.2f", kid.alpha))
                    .append(":vis=").append(kid.visibility)
                if (kid is android.widget.ImageView) {
                    sb.append(":drawable=").append(kid.drawable != null)
                    val d = kid.drawable
                    if (d != null) {
                        sb.append(":db=").append(d.bounds.width()).append('x')
                            .append(d.bounds.height())
                        // 背景图自己到底是什么颜色：有了它就能算
                        // 「alpha × 图色 + (1-alpha) × 窗口底色」应该等于多少，
                        // 再与真实像素比 —— 数字就能回答「背景图到底画没画」，
                        // 不用再靠“我看不到”这种无法验证的描述反复试。
                        sb.append(":src=").append(sampleDrawableCenter(d))
                    }
                }
            }
            sb.append("} ")
        }
        if (sb.isEmpty()) sb.append("no-session ")
        sb.append("skip=").append(if (lastSkipReason.isEmpty()) "-" else lastSkipReason)
        return sb.toString()
    }

    /** 诊断用（只读）：把一个 drawable 画进 64x64 位图，取中心像素，用于推算合成色。 */
    private fun sampleDrawableCenter(drawable: Drawable): String {
        return try {
            val copy = (drawable.constantState ?: return "no-state").newDrawable().mutate()
            val size = 64
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            copy.setBounds(0, 0, size, size)
            copy.draw(Canvas(bmp))
            val c = bmp.getPixel(size / 2, size / 2)
            bmp.recycle()
            String.format("#%08X", c)
        } catch (e: Throwable) {
            // AnimatedImageDrawable（动图壁纸）是硬件位图，画到软件画布上必抛
            // IllegalArgumentException —— 这不是错误，是「图是动图、采不到静帧色」。
            if (e is IllegalArgumentException) "animated" else "err:" + e.javaClass.simpleName
        }
    }

    /**
     * 诊断用（只读）：算出「背景图若真画上去了，屏幕应该是多少」。——
     * 这是本轮最关键的一步：前十几版都卡在「我看看日志 / 你说看不到」，
     * 两边都无法验证背景图到底绘没有绘。
     * 把「图色 × alpha + 窗口底色 × (1-alpha)」算出来，再和 PixelCopy 的真实像素比：
     *  · 算出来接近真像素 → **背景图已经画上去了**，用户看到的就是 60% 混合后的样子，
     *    接下来的方向就不是“修不显示”而是“提高不透明度/换图”；
     *  · 算出来明显偏暗/偏色，真像素偏白 → 背景层被压在某个不透明层下面，继续找层次；
     *  · 算不出来（src=no-session/no-drawable）→ 图根本没加载。
     */
    fun compositeExpectation(activity: Activity?, windowColor: Int): String {
        if (activity == null) return "no-activity"
        for (key in arrayOf(GLOBAL_SESSION, HOME_SESSION, DEVICE_SESSION)) {
            val session = activity.getAdditionalInstanceField(key) as? LayerSession ?: continue
            val media = session.media
            val img = (0 until media.childCount)
                .map { media.getChildAt(it) }
                .filterIsInstance<android.widget.ImageView>()
                .firstOrNull() ?: return "no-imageview"
            val d = img.drawable ?: return "no-drawable"
            // 动图壁纸是硬件位图，软件画布采样必失败：如实标出，不要把「采不到」
            // 说成「没画」。这两件事在排查里是相反结论。
            val src = sampleDrawableColorInt(d) ?: return if (d is android.graphics.drawable.AnimatedImageDrawable) {
                "src=animated(no-sw-sample) ready=" + media.isReady + " rendered=" + media.hasRenderedFrame
            } else {
                "no-sample"
            }
            val a = media.alpha * (Color.alpha(src) / 255f)
            fun blend(s: Int, w: Int) = (s * a + w * (1 - a)).toInt().coerceIn(0, 255)
            val out = Color.argb(
                255,
                blend(Color.red(src), Color.red(windowColor)),
                blend(Color.green(src), Color.green(windowColor)),
                blend(Color.blue(src), Color.blue(windowColor)),
            )
            return String.format(
                "src=#%08X a=%.2f win=#%08X expect=#%08X",
                src, a, windowColor, out,
            )
        }
        return "no-session"
    }

    /** 诊断用（只读）：把一个 drawable 画进 64x64 位图，取中心像素。 */
    private fun sampleDrawableColorInt(drawable: Drawable): Int? = try {
        val copy = (drawable.constantState ?: return null).newDrawable().mutate()
        val size = 64
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        copy.setBounds(0, 0, size, size)
        copy.draw(Canvas(bmp))
        val c = bmp.getPixel(size / 2, size / 2)
        bmp.recycle()
        if (Color.alpha(c) == 0) null else c
    } catch (_: Throwable) {
        null
    }

    /** 诊断用：当前 Activity 的背景层实例（用来在层栈里认人，不依赖 class 名）。 */
    fun mediaView(activity: Activity?): View? {
        if (activity == null) return null
        for (key in arrayOf(GLOBAL_SESSION, HOME_SESSION, DEVICE_SESSION)) {
            val session = activity.getAdditionalInstanceField(key) as? LayerSession ?: continue
            return session.media
        }
        return null
    }

    /** True when this Activity is actually rendered by the generic/global background channel. */
    fun usesGlobalBackground(activity: Activity?): Boolean =
        activity != null && !shouldSkipGlobal(activity)

    /** Fast path used after the first frame to avoid repeating structural page detection. */
    fun hasGlobalBackground(activity: Activity?): Boolean {
        if (activity == null) return false
        val session = activity.getAdditionalInstanceField(GLOBAL_SESSION) as? LayerSession
            ?: return false
        return !session.media.isDisposed && session.media.parent != null
    }

    fun stopGlobal(activity: Activity?) {
        stopLayer(activity, GLOBAL_SESSION)
    }

    fun destroyGlobal(activity: Activity?) {
        removeGlobal(activity)
    }

    // 通讯录与拨号主界面（PeopleActivity，拨号盘/联系人共用同一 Activity）独立背景通道。
    fun applyContacts(activity: Activity?) {
        if (activity == null) return
        if (!matchesContactsSettings(activity.javaClass.name)) {
            removeContacts(activity)
            return
        }
        applyLayer(activity, BackgroundContract.CONTACTS, CONTACTS_SESSION, false)
        DialpadBackgroundController.refresh(activity)
        adaptContactsSurfaces(activity, false)
        installContactsSurfaceRescan(activity)
    }

    // 拨号盘 / 列表适配：
    //  1) 拨号盘背景板（dialer_background_view，背景是 dialer_background_new 9-patch，浅/深色都不透明）
    //     整体设 alpha 让背景透出，同时不碰装数字键的 dialpad_container，保证按键清晰可读。
    //  2) 联系人列表遮挡背景的不透明中性色（黑/白/灰）背景层——深色下现有逻辑已透出，但浅色下列表
    //     条目（HyperCellLayout content_layout）、列表容器（drawer_layout）等会铺满不透明白，挡住背景。
    //     遍历视图树，对「不透明中性色」背景的 View 清除背景（深浅通吃），保留半透明卡片/渐变遮罩不动。
    //     列表条目随 RecyclerView 滚动复用重建，靠常驻布局监听持续补清。
    // throttled=true 时对高频布局回调做 200ms 节流，避免滚动列表时反复无谓执行。
    private fun adaptContactsSurfaces(activity: Activity, throttled: Boolean) {
        try {
            if (throttled) {
                val last = activity.getAdditionalInstanceField(CONTACTS_ADAPT_AT) as? Long
                val now = SystemClock.uptimeMillis()
                if (last != null && now - last < 200L) return
                activity.setAdditionalInstanceField(CONTACTS_ADAPT_AT, now)
            }
            contactsSampledColors.clear()

            val enabled = HookRuntime.preferences().getBoolean(BackgroundContract.CONTACTS_SURFACE_ADAPT, true)

            // 资源 id 进程内固定，只解析一次后缓存复用。
            if (contactsBgViewId == -1) contactsBgViewId = resolveId(activity, "dialer_background_view")

            // 拨号盘的透明度 / 自定义背景全部由 DialpadBackgroundController（Hook DialpadLayout.onFinishInflate）
            // 在首帧前一次性处理，这里不再逐帧 setAlpha——否则会与 inflate 时的设置反复抢夺、造成闪屏，
            // 且逐帧 setAlpha 也会把自定义模式下归零的原生底又冒出来盖住自定义图。此处仅取 bgView 句柄用于
            // 下面遍历清除时跳过它及其整棵子树（含自定义 media / 9-patch 原生底）。
            val bgView = if (contactsBgViewId == 0) null else activity.findViewById<View>(contactsBgViewId)

            // 只从内容层（android.R.id.content）往下清，绝不碰 DecorView / content_parent 等窗口级
            // 顶层容器——那些不透明中性底是整个窗口的“实底”，抹成透明会让多任务缩放动画时穿透看到
            // 底层桌面/上个应用（频闪），且破坏页面明度层次（观感变暗变平）。
            // 同时跳过拨号盘背景板 bgView 及其子树：它由上面的 setAlpha 专门调透明度，若被通用中性底
            // 清除逻辑把背景换成透明，setAlpha 滑块就再无视觉效果（键盘恒定透明），即透明度调节失效。
            val content = activity.findViewById<View>(android.R.id.content)
            if (content != null) adaptContactsOpaqueSurfaces(content, enabled, content, bgView)

            // 联系人详情页（PeopleDetailActivity）的头像虚化底 / 滚动 / 内容容器背景是非中性色
            // （头像模糊或主题色），通用中性底扫描清不掉；这里随重扫描一并清成透明，让模块背景透出。
            if (enabled) {
                clearContactsDetailSurface(activity, "container_layout")
                clearContactsDetailSurface(activity, "zoom_scrollview")
                clearContactsDetailSurface(activity, "content_container")
            }

            // 搜索是 Miuix SearchActionMode 拉起的覆盖层（ContactsSearchFragment 的 DispatchFrameLayout），
            // 挂在 DecorView 下、android.R.id.content 之外，故上面按 content 收窄的遍历扫不到它——搜索后
            // 结果列表里某层不透明白容器会挡住背景（上半白、下半透出的分界即源于此）。这里按 Miuix 框架
            // id search_mask 从 DecorView 定位该覆盖层，只清其内部子树（跳过 mask 自身：那是设计用的搜索
            // 遮罩层，且清它无意义），把搜索结果列表里的不透明中性底一并透出。search_mask 未出现时（未进入
            // 搜索）findViewById 返回 null，直接跳过。
            val decor = activity.window?.decorView
            if (decor != null) {
                val maskId = resolveFrameworkId(activity, "search_mask")
                val searchMask = if (maskId == 0) null else decor.findViewById<View>(maskId)
                if (searchMask is ViewGroup) {
                    for (i in 0 until searchMask.childCount) {
                        adaptContactsOpaqueSurfaces(searchMask.getChildAt(i), enabled, null, bgView)
                    }
                }
            }
        } catch (error: Throwable) {
            log("adaptContactsSurfaces", error)
        }
    }

    // 解析 Miuix / 框架层的资源 id（如 search_mask）。这些 id 定义在 miuix appcompat 库里，运行期在
    // 联系人进程内以其包名注册，用 getIdentifier 查询；查不到返回 0。
    private fun resolveFrameworkId(activity: Activity, name: String): Int {
        return try {
            val id = activity.resources.getIdentifier(name, "id", activity.packageName)
            if (id != 0) id else activity.resources.getIdentifier(name, "id", "android")
        } catch (_: Throwable) {
            0
        }
    }

    // 递归遍历：enabled 时把采样为「不透明中性色（黑/白/灰）」的背景替换为透明占位（清前把原背景存到
    // 该 View 的 Xposed 附加字段以便还原），disabled 时还原。只处理不透明中性色，半透明卡片/渐变遮罩
    // （如 #b3000000 输入框、#80ffffff 渐变、#cc000000）不动，保留其层次；全透明背景（#0）本就不挡，跳过。
    // contentRoot 是 android.R.id.content 本身——它是内容层实底，透明化会让整页失去底色、动画时穿透，
    // 故跳过其自身背景，只清它内部的列表条目/容器等中间层。
    // skip 是拨号盘背景板 dialer_background_view——由 setAlpha 专门处理，跳过其自身及整棵子树，
    // 避免其 9-patch 背景被清成透明导致透明度滑块失效。
    // 关键：用透明 ColorDrawable 占位而非 setBackground(null)——列表条目随 RecyclerView 复用滚动，
    // 若清成 null 会失去覆盖整块区域的背景，硬件加速脏区重绘无法擦除上一帧内容而留下残影/拖拽；
    // 保留一个铺满的透明背景即可让绘制系统正常重绘，同时背景仍透出。
    private fun adaptContactsOpaqueSurfaces(view: View?, enabled: Boolean, contentRoot: View?, skip: View?) {
        if (view == null || view === skip ||
            view.getAdditionalInstanceField(DialpadBackdropView.OWNED_VIEW_FIELD) == true ||
            isTransientPopup(view)) return
        if (view !== contentRoot) {
            try {
                if (enabled) {
                    val bg = view.background
                    if (bg != null && isOpaqueNeutralSurface(bg)) {
                        makeTransparent(bg)
                    }
                } else {
                    restoreTransparent(view.background)
                }
            } catch (_: Throwable) {
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                adaptContactsOpaqueSurfaces(view.getChildAt(i), enabled, contentRoot, skip)
            }
        }
    }

    // StickyRecyclerHeadersDecoration 将字母分组标题缓存为独立 View，直接绘制到
    // BaseRecyclerView 的 Canvas；它不是列表子 View，常规递归和 setBackground 回调都找不到。
    fun adaptContactsPinnedHeader(header: View) {
        if (header.javaClass.name != "com.android.contacts.list.ContactListPinnedHeaderView") return
        val activity = findActivity(header.context) ?: return
        if (activity.packageName != BackgroundContract.PACKAGE_CONTACTS ||
            !matchesContactsSettings(activity.javaClass.name)) return
        val enabled = HookRuntime.preferences().getBoolean(BackgroundContract.CONTACTS_SURFACE_ADAPT, true)
        // 只处理该标题自身及其文字底色，不触及 RecyclerView 或其它悬浮窗。
        adaptContactsOpaqueSurfaces(header, enabled, null, null)
    }

    // 供 View.setBackground hook 回调调用：item 重绑时一定会 setBackground，在调用后立即清除
    // 不透明中性色底色，避免等全局布局/绘制前扫描的延迟白块。只处理联系人 content 子树内、且非
    // 拨号盘背景板的 view；它由独立的拨号盘控制器管理，不参与列表背景透明化。
    fun onViewBackgroundChanged(view: View?) {
        if (view == null || view.getAdditionalInstanceField(DialpadBackdropView.OWNED_VIEW_FIELD) == true) return
        try {
            if (!HookRuntime.preferences().getBoolean(BackgroundContract.CONTACTS_SURFACE_ADAPT, true)) return
            val activity = findActivity(view.context) ?: return
            if (!matchesContactsSettings(activity.javaClass.name)) return
            val content = activity.findViewById<View>(android.R.id.content) ?: return
            if (!isDescendant(view, content) || isTransientPopup(view)) return
            // 跳过拨号盘背景板及其子树（由 setAlpha 专门处理）。
            val bgViewId = resolveId(activity, "dialer_background_view")
            if (bgViewId != 0) {
                val bgView = activity.findViewById<View>(bgViewId)
                if (bgView != null && isDescendant(view, bgView)) return
            }
            val bg = view.background
            if (bg != null && isOpaqueNeutralSurface(bg)) {
                makeTransparent(bg)
                view.invalidate()
            }
        } catch (_: Throwable) {
        }
    }

    // 把 drawable 设为完全透明：给 StateListDrawable 的所有状态、LayerDrawable 的所有层都套上
    // colorFilter。只设当前状态的 colorFilter/alpha 会在状态切换后失效（滑动时 pressed 态显示原色）。
    private val transparentFilter = android.graphics.PorterDuffColorFilter(
        0, android.graphics.PorterDuff.Mode.SRC_OUT)

    private fun makeTransparent(bg: android.graphics.drawable.Drawable) {
        try {
            bg.mutate().colorFilter = transparentFilter
            when (bg) {
                is android.graphics.drawable.StateListDrawable -> {
                    for (i in 0 until bg.stateCount) {
                        bg.getStateDrawable(i)?.let { makeTransparent(it) }
                    }
                }
                is android.graphics.drawable.LayerDrawable -> {
                    for (i in 0 until bg.numberOfLayers) {
                        bg.getDrawable(i)?.let { makeTransparent(it) }
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun restoreTransparent(bg: android.graphics.drawable.Drawable?) {
        if (bg == null) return
        try {
            bg.mutate().clearColorFilter()
            when (bg) {
                is android.graphics.drawable.StateListDrawable -> {
                    for (i in 0 until bg.stateCount) {
                        restoreTransparent(bg.getStateDrawable(i))
                    }
                }
                is android.graphics.drawable.LayerDrawable -> {
                    for (i in 0 until bg.numberOfLayers) {
                        restoreTransparent(bg.getDrawable(i))
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun findActivity(ctx: android.content.Context?): Activity? {
        var c = ctx
        var depth = 0
        while (c is android.content.ContextWrapper && depth < 10) {
            if (c is Activity) return c
            c = c.baseContext
            depth++
        }
        return null
    }

    private fun isDescendant(child: View, ancestor: View): Boolean {
        var v: View? = child
        while (v != null) {
            if (v === ancestor) return true
            v = v.parent as? View
        }
        return false
    }

    // 联系人详情页（SubActivity / PeopleDetailActivity）的头像虚化底、滚动容器、内容容器，
    // 其背景往往是头像虚化或主题色而非中性色，通用中性底扫描清不掉；按 id 定位后强制置透明，
    // 首次记录原始背景供适配关闭时还原。
    private fun clearContactsDetailSurface(activity: Activity, name: String) {
        val id = activity.resources.getIdentifier(name, "id", activity.packageName)
        if (id == 0) return
        val view = activity.findViewById<View>(id) ?: return
        val bg = view.background
        if (bg == null) return
        val saved = view.getAdditionalInstanceField(CONTACTS_BG_SAVED + "_" + name)
        if (saved == null) view.setAdditionalInstanceField(CONTACTS_BG_SAVED + "_" + name, bg)
        view.background = ColorDrawable(Color.TRANSPARENT)
    }

    // 缓存联系人进程内 drawable 采样色，避免同一次扫描内对同一 ConstantState 反复创建 8x8 bitmap。
    private val contactsSampledColors = IdentityHashMap<Drawable.ConstantState, Int>()

    // 背景采样为完全不透明（alpha=255）且中性（R≈G≈B，无明显色相）：黑 / 白 / 灰。
    // ColorDrawable 直接读色；其它（GradientDrawable/StateListDrawable/LayerDrawable/9-patch）
    // 渲染 COPY 到 8x8 bitmap 采其合成色，绝不改动原 drawable。
    private fun isOpaqueNeutralSurface(bg: Drawable?): Boolean {
        if (bg == null) return false
        val color: Int
        if (bg is ColorDrawable) {
            color = bg.color
        } else {
            val state = bg.constantState
            val cached = if (state == null) null else contactsSampledColors[state]
            if (cached != null) {
                color = cached
            } else {
                try {
                    if (state == null) return false
                    val copy = state.newDrawable().mutate()
                    val bmp = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    copy.setBounds(0, 0, 8, 8)
                    copy.draw(canvas)
                    color = bmp.getPixel(4, 4)
                    bmp.recycle()
                    contactsSampledColors[state] = color
                } catch (_: Throwable) {
                    return false
                }
            }
        }
        if (Color.alpha(color) != 255) return false
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        return maxOf(r, maxOf(g, b)) - minOf(r, minOf(g, b)) <= 24
    }

    // 拨号盘键盘是点击后异步 inflate 的，Activity 生命周期回调抓不到它出现的那一刻；需要在其出现后
    // 补设 alpha / 清一次列表底。列表项随 RecyclerView 回收重绑会恢复不透明底色，必须在绘制前清除
    // 否则会闪白块；但每帧遍历整棵树又会卡。
    //
    // 双监听器配合：
    //   OnGlobalLayoutListener：布局变化时只设一个 dirty 标记（极轻量，带 16ms 节流防抖）。
    //   OnPreDrawListener：每帧只检查 dirty 标记，为 true 才真正遍历清除，并在绘制前一帧生效
    //   （无闪烁），随后重置标记——没有布局变化时每帧只做一次 boolean 判断，几乎零开销。
    private fun installContactsSurfaceRescan(activity: Activity) {
        try {
            if (activity.getAdditionalInstanceField(CONTACTS_RESCAN) == true) return
            val decor = activity.window?.decorView
            if (decor !is ViewGroup) return
            val observer = decor.viewTreeObserver
            if (!observer.isAlive) return

            val globalLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
                if (activity.isFinishing || activity.isDestroyed) return@OnGlobalLayoutListener
                val now = SystemClock.uptimeMillis()
                val last = activity.getAdditionalInstanceField(CONTACTS_ADAPT_AT) as? Long ?: 0L
                if (now - last >= 16L) {
                    activity.setAdditionalInstanceField(CONTACTS_ADAPT_AT, now)
                    activity.setAdditionalInstanceField(CONTACTS_ADAPT_DIRTY, true)
                }
            }
            val preDrawListener = ViewTreeObserver.OnPreDrawListener {
                if (activity.isFinishing || activity.isDestroyed) return@OnPreDrawListener true
                val dirty = activity.getAdditionalInstanceField(CONTACTS_ADAPT_DIRTY) == true
                if (dirty) {
                    activity.setAdditionalInstanceField(CONTACTS_ADAPT_DIRTY, false)
                    adaptContactsSurfaces(activity, false)
                }
                true
            }
            observer.addOnGlobalLayoutListener(globalLayoutListener)
            observer.addOnPreDrawListener(preDrawListener)
            // 用数组保存两个监听器引用，便于销毁时一并摘除。
            activity.setAdditionalInstanceField(CONTACTS_RESCAN, arrayOf(globalLayoutListener, preDrawListener))
        } catch (error: Throwable) {
            log("installContactsSurfaceRescan", error)
        }
    }

    private fun removeContactsSurfaceRescan(activity: Activity) {
        try {
            val saved = activity.getAdditionalInstanceField(CONTACTS_RESCAN)
            if (saved !is Array<*>) return
            val decor = activity.window?.decorView
            if (decor != null) {
                val observer = decor.viewTreeObserver
                if (observer.isAlive) {
                    saved.forEach {
                        when (it) {
                            is ViewTreeObserver.OnGlobalLayoutListener -> observer.removeOnGlobalLayoutListener(it)
                            is ViewTreeObserver.OnPreDrawListener -> observer.removeOnPreDrawListener(it)
                        }
                    }
                }
            }
            activity.setAdditionalInstanceField(CONTACTS_RESCAN, null)
            activity.setAdditionalInstanceField(CONTACTS_ADAPT_DIRTY, null)
        } catch (_: Throwable) {
        }
    }

    private fun resolveId(activity: Activity, name: String): Int {
        return try {
            activity.resources.getIdentifier(name, "id", activity.packageName)
        } catch (_: Throwable) {
            0
        }
    }

    fun stopContacts(activity: Activity?) {
        stopLayer(activity, CONTACTS_SESSION)
    }

    fun destroyContacts(activity: Activity?) {
        removeContacts(activity)
    }

    // 短信（com.android.mms）两条背景通道：
    // 主页 MMS：会话列表、验证码/推广分类列表、短信内部各设置页共用；
    // 聊天 MMS_CHAT：会话详情页（单/多收件人、RCS 机器人、拦截会话）与新建短信页独立。
    fun applyMmsHome(activity: Activity?) {
        if (activity == null) return
        removeMmsChat(activity)
        applyLayer(activity, BackgroundContract.MMS, MMS_SESSION, false)
        if (isMmsListActivity(activity.javaClass.name)) {
            adaptMmsListSurfaces(activity, false)
            installMmsSurfaceRescan(activity)
        }
    }

    fun applyMmsChat(activity: Activity?) {
        if (activity == null) return
        removeMmsHome(activity)
        // 聊天页未单独设置背景时跟随短信主页图（主页也无图则 applyLayer 不渲染）。
        val slot = if (BackgroundContract.query(activity, BackgroundContract.MMS_CHAT).exists) {
            BackgroundContract.MMS_CHAT
        } else {
            BackgroundContract.MMS
        }
        applyLayer(activity, slot, MMS_CHAT_SESSION, false)
    }

    // 列表类主页：列表项 selector 是纯白实底，需要中性色递归清除 + 重扫监听。
    private fun isMmsListActivity(className: String?) = className in MMS_LIST_ACTIVITIES

    private val MMS_LIST_ACTIVITIES = hashSetOf(
        "com.android.mms.ui.MmsTabActivity",
        // 验证码/推广/通知分类列表（y2 Fragment 宿主），列表项同为白底 ConversationListItem。
        "com.android.mms.ui.FlatMessageListActivity",
    )

    // 会话列表页：ConversationListItem 的 selector 底是纯白实底（miuix_appcompat_white），
    // 复用联系人的不透明中性色递归清除方案（colorFilter 透明，不替换 background 保留 selector/padding），
    // 但跳过 FAB 子树。仅作用于列表页；聊天页绝不走这里——收件气泡本身就是中性白（#ffffff/#f2f2f2）。
    private fun adaptMmsListSurfaces(activity: Activity, throttled: Boolean) {
        try {
            if (throttled) {
                val last = activity.getAdditionalInstanceField(MMS_ADAPT_AT) as? Long
                val now = SystemClock.uptimeMillis()
                if (last != null && now - last < 200L) return
                activity.setAdditionalInstanceField(MMS_ADAPT_AT, now)
            }
            contactsSampledColors.clear()
            val content = activity.findViewById<View>(android.R.id.content) ?: return
            val fabId = resolveId(activity, "fab")
            val fab = if (fabId == 0) null else activity.findViewById<View>(fabId)
            adaptContactsOpaqueSurfaces(content, true, content, fab)
        } catch (error: Throwable) {
            log("adaptMmsListSurfaces", error)
        }
    }

    // 与 installContactsSurfaceRescan 同构：OnGlobalLayout 只打 dirty 标，OnPreDraw 为 true
    // 才真正遍历清除（绘制前一帧生效，无闪白），无布局变化时每帧只有一次 boolean 判断。
    private fun installMmsSurfaceRescan(activity: Activity) {
        try {
            if (activity.getAdditionalInstanceField(MMS_RESCAN) == true) return
            val decor = activity.window?.decorView
            if (decor !is ViewGroup) return
            val observer = decor.viewTreeObserver
            if (!observer.isAlive) return

            val globalLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
                if (activity.isFinishing || activity.isDestroyed) return@OnGlobalLayoutListener
                val now = SystemClock.uptimeMillis()
                val last = activity.getAdditionalInstanceField(MMS_ADAPT_AT) as? Long ?: 0L
                if (now - last >= 16L) {
                    activity.setAdditionalInstanceField(MMS_ADAPT_AT, now)
                    activity.setAdditionalInstanceField(MMS_ADAPT_DIRTY, true)
                }
            }
            val preDrawListener = ViewTreeObserver.OnPreDrawListener {
                if (activity.isFinishing || activity.isDestroyed) return@OnPreDrawListener true
                if (activity.getAdditionalInstanceField(MMS_ADAPT_DIRTY) == true) {
                    activity.setAdditionalInstanceField(MMS_ADAPT_DIRTY, false)
                    adaptMmsListSurfaces(activity, false)
                }
                true
            }
            observer.addOnGlobalLayoutListener(globalLayoutListener)
            observer.addOnPreDrawListener(preDrawListener)
            activity.setAdditionalInstanceField(MMS_RESCAN, arrayOf(globalLayoutListener, preDrawListener))
        } catch (error: Throwable) {
            log("installMmsSurfaceRescan", error)
        }
    }

    private fun removeMmsSurfaceRescan(activity: Activity) {
        try {
            val saved = activity.getAdditionalInstanceField(MMS_RESCAN)
            if (saved !is Array<*>) return
            val decor = activity.window?.decorView
            if (decor != null) {
                val observer = decor.viewTreeObserver
                if (observer.isAlive) {
                    saved.forEach {
                        when (it) {
                            is ViewTreeObserver.OnGlobalLayoutListener -> observer.removeOnGlobalLayoutListener(it)
                            is ViewTreeObserver.OnPreDrawListener -> observer.removeOnPreDrawListener(it)
                        }
                    }
                }
            }
            activity.setAdditionalInstanceField(MMS_RESCAN, null)
            activity.setAdditionalInstanceField(MMS_ADAPT_DIRTY, null)
        } catch (_: Throwable) {
        }
    }

    fun stopMmsHome(activity: Activity?) {
        stopLayer(activity, MMS_SESSION)
    }

    fun stopMmsChat(activity: Activity?) {
        stopLayer(activity, MMS_CHAT_SESSION)
    }

    fun destroyMmsHome(activity: Activity?) {
        removeMmsHome(activity)
    }

    fun destroyMmsChat(activity: Activity?) {
        removeMmsChat(activity)
    }

    private fun removeMmsHome(activity: Activity?) {
        if (activity == null) return
        try {
            removeMmsSurfaceRescan(activity)
            val old = activity.getAdditionalInstanceField(MMS_SESSION) as? LayerSession
            if (old != null) removeLayer(activity, MMS_SESSION, old)
        } catch (error: Throwable) {
            log("removeMmsHome", error)
        }
    }

    private fun removeMmsChat(activity: Activity?) {
        if (activity == null) return
        try {
            val old = activity.getAdditionalInstanceField(MMS_CHAT_SESSION) as? LayerSession
            if (old != null) removeLayer(activity, MMS_CHAT_SESSION, old)
        } catch (error: Throwable) {
            log("removeMmsChat", error)
        }
    }

    // View.setBackground hook 回调（短信进程）：列表项随 RecyclerView 回收重绑会恢复 selector
    // 纯白底，在 setBackground 后立即清除，避免等绘制前扫描的延迟白块。
    fun onMmsViewBackgroundChanged(view: View?) {
        if (view == null) return
        try {
            val activity = findActivity(view.context) ?: return
            if (!isMmsListActivity(activity.javaClass.name)) return
            val content = activity.findViewById<View>(android.R.id.content) ?: return
            if (!isDescendant(view, content) || isTransientPopup(view)) return
            val bg = view.background
            if (bg != null && isOpaqueNeutralSurface(bg)) {
                makeTransparent(bg)
                view.invalidate()
            }
        } catch (_: Throwable) {
        }
    }

    private fun isTransientPopup(view: View): Boolean {
        // PopupWindow and Dialog have their own window, but can share the Activity Context.
        // Some MIUIX panels are hosted in the Activity window instead; exclude those too.
        var node: View? = view
        while (node != null) {
            val type = node.javaClass.name
            if (type == "miuix.appcompat.internal.widget.DialogParentPanel2" ||
                type == "miuix.popupwidget.widget.PopupView" ||
                type == "android.widget.PopupWindow\$PopupDecorView" ||
                (type == "miuix.smooth.SmoothFrameLayout2" && isMmsListPopup(node))
            ) return true
            node = node.parent as? View
        }
        return false
    }

    private fun isMmsListPopup(frame: View): Boolean {
        val group = frame as? ViewGroup ?: return false
        for (i in 0 until group.childCount) {
            val spring = group.getChildAt(i) as? ViewGroup ?: continue
            if (spring.javaClass.name != "miuix.springback.view.SpringBackLayout") continue
            for (j in 0 until spring.childCount) {
                if (spring.getChildAt(j) is android.widget.ListView) return true
            }
        }
        return false
    }

    private fun removeContacts(activity: Activity?) {
        if (activity == null) return
        try {
            removeContactsSurfaceRescan(activity)
            val old = activity.getAdditionalInstanceField(CONTACTS_SESSION) as? LayerSession
            if (old != null) removeLayer(activity, CONTACTS_SESSION, old)
        } catch (error: Throwable) {
            log("removeContacts", error)
        }
    }

    fun enterDevice(activity: Activity?) {
        if (activity == null) return
        activity.setAdditionalInstanceField(DEVICE_ACTIVE, true)
        removeGlobal(activity)
    }

    fun leaveDevice(activity: Activity?) {
        if (activity == null) return
        activity.removeAdditionalInstanceField(DEVICE_ACTIVE)
        try {
            val decor = activity.window?.decorView
            if (decor != null && !activity.isFinishing) decor.post { applyGlobal(activity) }
        } catch (_: Throwable) {
        }
    }

    private fun shouldSkipGlobal(activity: Activity): Boolean {
        val packageName = activity.packageName
        val className = activity.javaClass.name

        // Keep permission / authorization / transient confirmation windows fully native.
        if (isSensitiveTransientActivity(className) || isSensitiveTransientWindow(activity)) return true

        // 「全局壁纸」总控整条 GLOBAL 通道：组件作用域一处（全局）、软件作用域每包一处。
        // 关闭即该包所有大页面退回原生底；默认开启，所以默认行为与之前一致。
        if (!globalWallpaperAllowedFor(packageName)) return true

        if (BackgroundContract.PACKAGE_SETTINGS == packageName) {
            // MiuiSettings 首页走 home 通道（applyHome），global 一律跳过。
            if ("com.android.settings.MiuiSettings" == className) return true
            // 「我的设备」流程有自己的 device 通道。
            if (activity.getAdditionalInstanceField(DEVICE_ACTIVE) == true) return true
            // 其余设置页（SubSettings / Settings$XxxActivity / 应用信息 / 应用设置 …）放开全局背景。
            // 原实现这里直接 return true 跳过整个包，导致应用设置这类二级页根本没有背景图，
            // 于是不论怎么清白色底都只看到灰底——这才是「浅色下永远是白」的最后一块。
            // 仍排除解锁/凭据/指纹/向导这类不该出现自定义背景的页面。
            return isSettingsSystemOnlyPage(className)
        }

        // Only known full-screen settings surfaces are accepted in cross-package processes.
        // Pairing, login, permission, payment and other transient/sensitive windows stay native.
        if (BackgroundContract.PACKAGE_MILINK == packageName) {
            return !(className.contains(".ui.connectivitysettings.")
                || className == "com.milink.ui.setting.SettingActivity"
                || className.endsWith(".NetWorkingActivity"))
        }

        if (BackgroundContract.PACKAGE_PHONE == packageName) {
            // fix9：**移动网络页此前被这条 `contains("setting")` 通配整包跳过 ——
            // 页面根本没有任何背景**（fix8 日志：com.android.phone 只有 31 条 PAGE，零条 trace/WHITE，
            // 说明 applyGlobal 在 shouldSkipGlobal 就 return 了）。白控件直接压在窗口灰底上，
            // 用户看到的「移动网络页面的控件发白」就是它。
            // 只放行移动网络这一族（含 SIM / 网络模式），通话设置等仍保持原生不动。
            val pn = className.lowercase()
            if (pn.contains("mobilenetwork") || pn.contains("networkmode") ||
                pn.contains("simsetting")
            ) {
                return false
            }
            return !matchesPhoneSettings(className)
        }

        if (BackgroundContract.PACKAGE_ACCOUNT == packageName) {
            return !matchesAccountSettings(className)
        }

        if (BackgroundContract.PACKAGE_THEME_MANAGER == packageName) {
            return !matchesThemeSettings(className)
        }

        if (BackgroundContract.PACKAGE_HOME == packageName) {
            return !matchesHomeSettings(className)
        }

        if (BackgroundContract.PACKAGE_SECURITY_CENTER == packageName) {
            return !matchesSecurityCenterSettings(className)
        }

        if (BackgroundContract.PACKAGE_POWER_KEEPER == packageName) {
            // PowerKeeper is scoped only after the full-screen/transient-window checks above.
            return false
        }

        if (BackgroundContract.PACKAGE_MI_SETTINGS == packageName) {
            return !matchesMiSettings(className)
        }

        // 通讯录与拨号由独立的 contacts 通道处理，global 一律跳过。
        if (BackgroundContract.PACKAGE_CONTACTS == packageName) {
            return true
        }

        // 短信由独立的 mms 通道处理，global 一律跳过。
        if (BackgroundContract.PACKAGE_MMS == packageName) {
            return true
        }

        // 通用通道：以上「单独适配过规则」的进程之外，一律交给结构判定——只要当前窗口是
        // 全屏且已承载内容的大页面就套用全局背景（见 isGenericFullScreenPage）。
        // 这是 dynamic 那套「不看包名、只看结构」的思路在背景通道上的落地：新增一个应用
        // 不必再往这里补关键词表，把它加进 LSPosed 作用域即可。
        return !isGenericFullScreenPage(activity)
    }

    /**
     * 通用页面判定：与 dynamic 的 CardSurfaceDetector 同源——不看包名、不看资源 id，
     * 只看窗口结构本身。这里判的是「当前 Activity 是不是一个全屏、已承载内容的大页面」：
     *
     *  1. 窗口必须是不透明的全屏窗口（宽高均为 MATCH_PARENT）。浮窗、半透明、对话框形态
     *     （权限 / 支付 / 登录 / 凭据 / 选择器）在 [isSensitiveTransientWindow] 里已排除，
     *     这里再兜一次，保证本判定自成闭环、可独立复用。
     *  2. 内容层 android.R.id.content 存在，且至少有一个可见子视图——空窗口、纯骨架、
     *     无内容的中转 Activity 不挂。
     *
     * 刻意不卡「内容量出来多大」：onContentChanged 时尺寸还是 0，卡尺寸会让首帧挂不上、
     * 退化成 post 异步补挂，于是先绘制原生底色再补背景、闪一下。宁可让空页面也挂上背景
     * （随后 inflate 的内容会盖住它，无副作用），也不牺牲首帧无闪。
     */
    private fun isGenericFullScreenPage(activity: Activity?): Boolean {
        if (activity == null) return false
        try {
            val lp = activity.window?.attributes ?: return false
            if (lp.width != WindowManager.LayoutParams.MATCH_PARENT
                || lp.height != WindowManager.LayoutParams.MATCH_PARENT
            ) {
                return false
            }
        } catch (_: Throwable) {
            return false
        }
        val content = activity.findViewById<View>(android.R.id.content) as? ViewGroup ?: return false
        for (i in 0 until content.childCount) {
            if (content.getChildAt(i).visibility == View.VISIBLE) return true
        }
        return false
    }

    private fun isSensitiveTransientWindow(activity: Activity?): Boolean {
        if (activity == null) return false
        var a: TypedArray? = null
        try {
            val attrs = intArrayOf(android.R.attr.windowIsTranslucent, android.R.attr.windowIsFloating)
            a = activity.obtainStyledAttributes(attrs)
            if (a.getBoolean(0, false) || a.getBoolean(1, false)) return true
        } catch (_: Throwable) {
        } finally {
            try {
                a?.recycle()
            } catch (_: Throwable) {
            }
        }
        try {
            val w: Window? = activity.window
            if (w != null) {
                val lp = w.attributes
                if (lp != null && (lp.width != WindowManager.LayoutParams.MATCH_PARENT
                        || lp.height != WindowManager.LayoutParams.MATCH_PARENT)
                    && lp.width > 0 && lp.height > 0
                ) return true
            }
        } catch (_: Throwable) {
        }
        return false
    }

    private fun isSensitiveTransientActivity(className: String?): Boolean {
        if (className == null) return false
        val n = className.lowercase()
        return n.contains("permissionactivity")
            || n.contains("requirepermission")
            || n.contains("permissiondialog")
            || n.contains("authorization")
            || n.contains("authorize")
            || n.contains("accesscheckactivity")
            || n.contains("confirmcredential")
            || n.contains("credential")
            || n.contains("password")
            || n.contains("pinactivity")
            || n.contains("payment")
            || n.contains("wallet")
            || n.contains("login")
            || n.contains("signin")
            || n.contains("oauth")
            || n.contains("passport")
            || n.contains("emergency")
            || n.contains("dialer")
            || n.contains("incall")
            || n.contains("confirmdialog")
            || n.contains("grant")
            || n.endsWith("ctaactivity")
            || n.contains("transparentactivity")
            || n.contains("dialogactivity")
    }

    private fun matchesPhoneSettings(className: String?): Boolean {
        val n = className?.lowercase() ?: ""
        return n.startsWith("com.android.phone.settings.")
            || n.contains("setting")
            || n.contains("calloptions")
            || n.contains("callbarringoptions")
            || n.contains("callfeaturessetting")
            || n.contains("callforwardtype")
            || n.contains("callforwardoptions")
            || n.contains("additionalcalloptions")
            || n.endsWith("fivegnrcasettingactivity")
            || n.endsWith("nrdisplayactivity")
    }

    private fun matchesAccountSettings(className: String?): Boolean {
        val n = className?.lowercase() ?: ""
        return n.contains(".settings.")
            || n.contains("accountsettings")
            || n.contains("accountsecurity")
            || n.contains("agreementandprivacy")
            || n.contains("systemadactivity")
            || n.contains("userdetailinfo")
            || n.contains("userphoneinfo")
            || n.contains("devicesettinglist")
            || n.contains("devicedetailinfo")
            || n.contains("snslistactivity")
            || n.contains("snsaccountactivity")
    }

    private fun matchesThemeSettings(className: String?): Boolean {
        val n = className?.lowercase() ?: ""
        return n.contains(".settings.")
            || n.contains("themesettings")
            || n.contains("themepreference")
            || n.contains("themeabout")
            || n.endsWith(".activity.themetabactivity")
            // fix9：**在线主题页（ThemeResourceProxyTabActivity）此前完全没有背景**。
            // fix8 日志直接证据：该页 `layerState=no-session`，整页只有窗口底色 #FFF3F3F3，
            // 50/89 采样点全是灰白 —— 不是「白色控件挡着」，是这一段 return true 把它整页跳过了。
            // 卡点：类名是 themeresourceproxytabactivity，既不含 .settings.，也不以
            // .activity.themetabactivity 结尾，上面所有 token 一条都不命中。
            || n.contains("themeresourceproxy")
            || n.contains("themeandwallpaper")
            || n.contains("wallpapersettings")
            || n.contains("wallpapersubsetting")
            || n.contains("wallpapertabactivity")
            || n.contains("wallpapermiuitab")
            || n.contains("privacysettings")
            || n.contains("authoritymanagement")
            || n.contains("supportthemeactivity")
            || n.contains("personalize")
            || n.contains("aifromsettings")
    }

    private fun matchesHomeSettings(className: String?): Boolean {
        val n = className?.lowercase() ?: ""
        return n.contains(".settings.")
            || n.contains("settingsactivity")
            || n.contains("homesettings")
            || n.contains("launchersettings")
    }

    private fun matchesSecurityCenterSettings(className: String?): Boolean {
        val n = className?.lowercase() ?: ""
        return n.contains(".settings.")
            || n.contains("setting")
            || n.contains("power")
            || n.contains("battery")
            || n.contains("autostart")
            || n.contains("appmanager")
            || n.contains("privacy")
            || n.contains("permission")
            || n.contains("networkassistant")
            || n.contains("garbage")
        // 优化加速（optimiz）有内存圆环、应用列表等自定义视觉，不注入全局背景。
    }

    private fun matchesMiSettings(className: String?): Boolean {
        val n = className?.lowercase() ?: ""
        return n.contains("healthy")
            || n.contains("usagestat")
            || n.contains("focusmode")
            || n.contains("devicelimit")
            || n.contains("appusage")
            || n.contains("screen")
            || n.contains("settings")
    }

    /**
     * 设置包里**不该**铺自定义背景的系统页面：解锁、凭据、生物识别、开机向导、恢复出厂。
     * 这些页面要么涉及安全输入，要么是全屏流程页，铺背景既无用又容易干扰。
     */
    private fun isSettingsSystemOnlyPage(className: String?): Boolean {
        if (className == null) return false
        val n = className.lowercase()
        return n.contains("confirm")
            || n.contains("lockpattern")
            || n.contains("lockpassword")
            || n.contains("chooselock")
            || n.contains("fingerprint")
            || n.contains("biometric")
            || n.contains("faceunlock")
            || n.contains("faceenroll")
            || n.contains("setupwizard")
            || n.contains("factoryreset")
            || n.contains("masterclear")
            || n.contains("cryptkeeper")
            || n.contains("simlock")
            || n.contains("localtests")
    }

    // 通讯录主界面（PeopleActivity）、联系人详情页（SubActivity 承载 ContactDetailAtyFragment /
    // PeopleDetailAtyFragment）以及 PeopleDetailActivity 共用同一 contacts 背景通道；
    // 来电、快速联系卡、权限弹窗等其它页面不在此列。
    private fun matchesContactsSettings(className: String?): Boolean {
        if (className == null) return false
        return className == "com.android.contacts.activities.PeopleActivity" ||
            className == "com.android.contacts.activities.SubActivity" ||
            className == "com.android.contacts.activities.PeopleDetailActivity"
    }

    private fun removeGlobal(activity: Activity?) {
        if (activity == null) return
        try {
            val old = activity.getAdditionalInstanceField(GLOBAL_SESSION) as? LayerSession
            if (old != null) removeLayer(activity, GLOBAL_SESSION, old)
        } catch (error: Throwable) {
            log("removeGlobal", error)
        }
    }

    private fun applyLayer(activity: Activity, slot: String, fieldKey: String, home: Boolean) {
        try {
            val source = BackgroundContract.query(activity, slot)
            val old = activity.getAdditionalInstanceField(fieldKey) as? LayerSession
            if (!source.exists) {
                if (BackgroundContract.GLOBAL == slot) {
                    diagnostic(activity, "source-missing remote-file=" + BackgroundContract.remoteMediaName(slot))
                }
                if (old != null) removeLayer(activity, fieldKey, old)
                return
            }

            val contentView = activity.findViewById<View>(android.R.id.content)
            if (contentView !is ViewGroup) return
            val content: ViewGroup = contentView
            // fix12：**纯白窗口底是「隐私与安全」页白底的直接来源**，先归一化再挂层。
            normalizePureWhiteWindow(activity)
            val host = selectLayerHost(activity, content, home)
            val transparentTopBar = host !== content

            // Keep the media in android.R.id.content. This is the path already verified on
            // device interconnection. Miuix secondary pages are the one deliberate exception:
            // their expanded action bar is a sibling of android.R.id.content, so the media must
            // sit one level higher in the known ActionBarOverlayLayout to continue behind the
            // status bar, back button and large title. We never promote to DecorView.
            if (old != null && !old.media.loadFailed && old.media.sourceKey() == source.cacheKey()
                && old.media.parent === host && old.observedRoot === host
            ) {
                old.media.onHostResume()
                old.refresh(activity, home)
                return
            }
            if (old != null) removeLayer(activity, fieldKey, old)
            val originalRoot = if (content.childCount > 0) content.getChildAt(0) else null
            val media = BackgroundMediaView(activity, source)
            val mediaParams: ViewGroup.LayoutParams = if (host is FrameLayout)
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            else
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

            val session = LayerSession(media)
            host.addView(media, 0, mediaParams)
            activity.setAdditionalInstanceField(fieldKey, session)

            // 「清掉原生白底」到底该不该等背景图首帧？—— 不等。
            //
            // diag20~diag28 连着九版都踩在同一个坑上：清底动作全挂在 onReady 回调里，
            // 而部分页面上「帧提交回调」根本不回来（现场日志：ready=true 但 rendered=false），
            // 于是清底一次都没跑，用户一直看到原始白页面。
            // 失败方向也选错了：等不到首帧就不清底 = 永远白屏；
            // 提前清底、图后又画上来 = 最多一闪，代价小得多。
            //
            // 所以现在三次机会：立即清一次、两帧后再清一次、300/900ms 再各清一次，
            // onReady 到了再清一次（新出现的卡片也能补上）。清底是幂等的，重复调用无副作用。
            val applyClears: () -> Unit = {
                if (!activity.isDestroyed && media.parent === host) {
                    if (host !== content) session.clear(host)
                    session.clear(content)
                    if (originalRoot != null) session.clear(originalRoot)
                    clearNamed(activity, session, "nestedheaderlayout")
                    clearNamed(activity, session, "nested_header_layout")
                    clearNamed(activity, session, "scroll_headers")
                    clearNamed(activity, session, "main_content")
                    if (!home) {
                        clearNamed(activity, session, "prefs_container")
                        clearNamed(activity, session, "preference_recyclerview")
                        clearNamed(activity, session, "recycler_view")
                        clearNamed(activity, session, "content")
                        clearNamed(activity, session, "content_view")
                        clearNamed(activity, session, "content_wrapper")
                        clearNamed(activity, session, "action_bar_activity_content")
                        clearNamed(activity, session, "area_content")
                        clearNamed(activity, session, "auto_content")
                        // 联系人详情页（PeopleDetailActivity）专用容器：头像模糊底 / 滚动容器 / 内容容器，
                        // 其背景可能是头像虚化或主题色而非中性色，通用中性底扫描清不掉，这里强制透明。
                        clearNamed(activity, session, "container_layout")
                        clearNamed(activity, session, "zoom_scrollview")
                        clearNamed(activity, session, "content_container")
                    }
                    session.attach(activity, host, home, transparentTopBar)
                }
            }
            media.onReady = { applyClears() }
            applyClears()
            // 宿主布局（页头/列表）往往在 addView 之后才落地，立即清那一次可能还扫不到，
            // 补两次延迟重扫。用 post 而不是 Timer，随视图一起销毁，不会泄漏。
            media.post { runCatching { applyClears() } }
            media.postDelayed({ runCatching { applyClears() } }, 300L)
            media.postDelayed({ runCatching { applyClears() } }, 900L)
            if (BackgroundContract.GLOBAL == slot) {
                diagnostic(activity, "applied host=" + host.javaClass.name
                    + " root=" + (if (originalRoot == null) "none" else originalRoot.javaClass.name)
                    + " topBar=" + (if (transparentTopBar) "transparent" else "content-only")
                    + " activity=" + activity.javaClass.name)
            }
        } catch (error: Throwable) {
            log("applyLayer/$slot", error)
        }
    }

    /**
     * fix12：**把「纯白窗口底」归一化成其它页统一用的浅灰 `#FFF3F3F3`。**
     *
     * fix11 日志直接证据（隐私与安全 PrivacySafetyActivity）：
     * `windowBg=ColorDrawable argb=#FFFFFFFF alpha=255 opaque=true`
     * 而同一次会话里移动网络 / 声音 / 个性化全都是 `#FFF3F3F3`。
     * 背景图只以 60% 不透明度盖在上面，叠在纯白上合成出来是 `#FFE6ECF2`、`#FFD5D3E5` 这类
     * 「很淡的纸色」—— 用户看到的「麦克风 / 相机白底」就是它，而不是某个行卡片。
     *
     * 做法：
     *  · 只在**宿主页面底色恰好是纯白**时动手（`#FFFFFFFF`），其它任何颜色一律不动 ——
     *    这样 #FFF3F3F3 的页、深色页、带主题色的页全部按原样保留，改动面最小；
     *  · 换成同一族页面已经在用的 #FFF3F3F3，而不是设成透明：
     *    窗口级透明会在多任务缩放时穿透看到下层（联系人通道的注释里已经写死过这个坑），
     *    换成浅灰既消除白底，又保留窗口该有的「实底」，观感与其它页一致；
     *  · 幂等：已经是 #FFF3F3F3 就直接返回，反复调用无副作用。
     */
    private fun normalizePureWhiteWindow(activity: Activity) {
        try {
            val decor = activity.window?.decorView ?: return
            val bg = decor.background
            if (bg !is android.graphics.drawable.ColorDrawable) return
            if (bg.color != Color.WHITE) return
            decor.setBackgroundColor(0xFFF3F3F3.toInt())
            windowNormalizedCount++
        } catch (_: Throwable) {
        }
    }

    private fun selectLayerHost(activity: Activity?, content: ViewGroup, home: Boolean): ViewGroup {
        // MobileNetworkSettings uses MIUIX ActionBarOverlayLayout for page animation.
        // Keep the custom background outside that animated container so it does not
        // slide together with the page and create a ghost/double-background frame.
        if (activity != null
            && "com.android.phone" == activity.packageName
            && "com.android.phone.settings.MobileNetworkSettings" == activity.javaClass.name
        ) {
            try {
                val windowContent = activity.findViewById<View>(android.R.id.content)
                if (windowContent is ViewGroup) {
                    val windowHost: ViewGroup = windowContent
                    val parent: ViewParent? = windowHost.parent

                    if (parent is ViewGroup
                        && parent.javaClass.name.contains("ActionBarOverlayLayout")
                    ) {
                        return parent
                    }
                    return windowHost
                }
            } catch (error: Throwable) {
                log("selectLayerHost/MobileNetworkSettings", error)
            }
        }

        if (home || activity == null) return content
        try {
            val parent = content.parent
            if (parent is ViewGroup && isMiuixActionBarHost(activity, parent)) {
                return parent
            }

            val id = activity.resources.getIdentifier(
                "action_bar_overlay_layout", "id", activity.packageName)
            val candidate = if (id == 0) null else activity.findViewById<View>(id)
            if (candidate is ViewGroup
                && candidate !== activity.window?.decorView
                && isAncestor(candidate, content)
                && isMiuixActionBarHost(activity, candidate)
            ) {
                return candidate
            }
        } catch (_: Throwable) {
        }
        return content
    }

    private fun isMiuixActionBarHost(activity: Activity?, view: ViewGroup?): Boolean {
        if (view == null) return false
        val cls = view.javaClass.name.lowercase()
        val idName = resourceEntryName(activity, view)
        return cls.contains("miuix.appcompat.internal.app.widget.actionbaroverlaylayout")
            || cls.contains("miuix.appcompat.internal.app.widget.actionbarmovablelayout")
            || "action_bar_overlay_layout" == idName
    }

    private fun isAncestor(ancestor: ViewGroup, child: View?): Boolean {
        var current: View? = child
        while (current != null) {
            if (current === ancestor) return true
            val parent: ViewParent? = current.parent
            current = if (parent is View) parent else null
        }
        return false
    }

    private fun resourceEntryName(activity: Activity?, view: View?): String {
        if (activity == null || view == null || view.id == View.NO_ID || view.id == 0) return ""
        return try {
            activity.resources.getResourceEntryName(view.id).lowercase()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun diagnostic(activity: Activity, message: String) {
        try {
            val previous = activity.getAdditionalInstanceField(GLOBAL_DIAGNOSTIC)
            if (message == previous) return
            activity.setAdditionalInstanceField(GLOBAL_DIAGNOSTIC, message)
            com.ciallo.hyperbackground.util.log("[HyperBackground] " + activity.packageName + " " + message)
            BackgroundContract.reportDiagnostic(activity, message)
        } catch (_: Throwable) {
        }
    }

    private fun stopLayer(activity: Activity?, fieldKey: String) {
        if (activity == null) return
        try {
            val s = activity.getAdditionalInstanceField(fieldKey) as? LayerSession
            if (s != null) s.media.onHostStop()
        } catch (error: Throwable) {
            log("stopLayer", error)
        }
    }

    private fun removeLayer(activity: Activity, fieldKey: String, session: LayerSession) {
        activity.removeAdditionalInstanceField(fieldKey)
        val parent = session.media.parent as? ViewGroup
        if (parent != null) parent.removeView(session.media)
        session.media.dispose()
        session.detach()
        session.restore()
    }

    fun shouldSuppressDeviceShader(fragment: Any?): Boolean {
        val session = fragment?.getAdditionalInstanceField(DEVICE_SESSION) as? DeviceSession ?: return false
        return session.media.hasRenderedFrame && !session.media.loadFailed &&
            session.media.isAttachedToWindow && session.media.parent === session.backgroundView.parent
    }

    fun applyDevice(fragment: Any?) {
        if (fragment == null) return
        try {
            val context = contextFromFragment(fragment) ?: return
            val activity = activityFromFragment(fragment)
            val source = BackgroundContract.query(context, BackgroundContract.DEVICE)
            val old = fragment.getAdditionalInstanceField(DEVICE_SESSION) as? DeviceSession
            if (!source.exists) {
                if (old != null) removeDevice(fragment, old, true)
                if (activity != null) applyFontMode(activity)
                return
            }
            if (old != null && !old.media.loadFailed && old.media.sourceKey() == source.cacheKey()
                && old.media.parent != null && old.media.parent === old.backgroundView.parent
                && fragment.getObjectField("mBgEffectView") === old.backgroundView
            ) {
                if (old.media.hasRenderedFrame) {
                    old.backgroundView.visibility = View.INVISIBLE
                    stopOriginalShader(fragment, old.backgroundView)
                }
                old.media.onHostResume()
                if (activity != null) applyFontMode(activity)
                return
            }
            val rememberedVisibility = old?.originalVisibility ?: Int.MIN_VALUE
            val field = fragment.getObjectField("mBgEffectView")
            if (field !is View) return
            val backgroundView: View = field
            if (backgroundView.parent !is ViewGroup) return
            val parent = backgroundView.parent as ViewGroup
            val media = BackgroundMediaView(context, source)
            if (old != null) removeDevice(fragment, old, false)
            if (rememberedVisibility != Int.MIN_VALUE) {
                backgroundView.visibility = rememberedVisibility
            }
            var index = parent.indexOfChild(backgroundView)
            if (index < 0) index = 0
            try {
                parent.addView(media, index + 1, ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            } catch (e: Throwable) {
                media.dispose()
                backgroundView.visibility =
                    if (rememberedVisibility != Int.MIN_VALUE) rememberedVisibility else View.VISIBLE
                throw e
            }
            val session = DeviceSession(
                backgroundView,
                if (rememberedVisibility != Int.MIN_VALUE) rememberedVisibility else backgroundView.visibility,
                media)
            fragment.setAdditionalInstanceField(DEVICE_SESSION, session)
            // fix6：**「我的设备」页从来没跑过任何白底清理。**
            // 它走 device 通道（只负责把图挂到 mBgEffectView 下面），
            // 而 clearSettingsPageSurfaces / 自绘抑制只在 global 通道的 refresh() 里跑，
            // 于是 fix5 日志里这一页 78/90 纯白，白全来自 MiuiDeviceNameCard /
            // MiuiVersionNameCard / device_params(#C0FFFFFF) / HyperCellLayout 的 CardStateDrawable。
            if (activity != null) attachDeviceCleanup(activity, session)
            media.onFirstFrame = {
                if (fragment.getAdditionalInstanceField(DEVICE_SESSION) === session &&
                    !media.loadFailed && media.parent === parent && backgroundView.parent === parent) {
                    backgroundView.visibility = View.INVISIBLE
                    stopOriginalShader(fragment, backgroundView)
                }
            }
            if (activity != null) applyFontMode(activity)
        } catch (error: Throwable) {
            log("applyDevice", error)
        }
    }

    fun stopDevice(fragment: Any?) {
        if (fragment == null) return
        try {
            val s = fragment.getAdditionalInstanceField(DEVICE_SESSION) as? DeviceSession
            if (s != null) s.media.onHostStop()
        } catch (error: Throwable) {
            log("stopDevice", error)
        }
    }

    fun destroyDevice(fragment: Any?) {
        if (fragment == null) return
        try {
            val session = fragment.removeAdditionalInstanceField(DEVICE_SESSION) as? DeviceSession
            if (session != null) removeDeviceView(session, false)
        } catch (error: Throwable) {
            log("destroyDevice", error)
        }
    }

    fun applyFontMode(activity: Activity?) {
        if (activity == null) return
        try {
            val s = BackgroundContract.query(activity, BackgroundContract.HOME)
            val root = activity.findViewById<View>(android.R.id.content) ?: return
            applyTextRecursive(root, s.fontMode)
        } catch (error: Throwable) {
            log("applyFontMode", error)
        }
    }

    private fun applyTextRecursive(view: View?, mode: Int) {
        if (view is TextView) {
            val saved = view.getAdditionalInstanceField(ORIGINAL_TEXT_COLOR)
            if (mode == BackgroundContract.FONT_FOLLOW) {
                if (saved is Int) {
                    view.setTextColor(saved)
                    view.removeAdditionalInstanceField(ORIGINAL_TEXT_COLOR)
                }
            } else {
                if (saved !is Int) view.setAdditionalInstanceField(ORIGINAL_TEXT_COLOR, view.currentTextColor)
                TextColorOverride.apply(view, mode)
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) applyTextRecursive(view.getChildAt(i), mode)
        }
    }

    private fun removeDevice(fragment: Any, session: DeviceSession, restoreBackground: Boolean) {
        fragment.removeAdditionalInstanceField(DEVICE_SESSION)
        removeDeviceView(session, restoreBackground)
    }

    private fun removeDeviceView(session: DeviceSession, restoreBackground: Boolean) {
        session.layoutListener?.let { listener ->
            try {
                session.observedRoot?.viewTreeObserver?.takeIf { it.isAlive }
                    ?.removeOnGlobalLayoutListener(listener)
            } catch (_: Throwable) {
            }
        }
        session.layoutListener = null
        for (i in session.clearedViews.indices) {
            try {
                session.clearedViews[i].background = session.clearedOriginal[i]
            } catch (_: Throwable) {
            }
        }
        session.clearedViews.clear()
        session.clearedOriginal.clear()
        for (i in session.cardViews.indices) {
            try {
                session.cardViews[i].foreground = session.cardOriginal[i]
            } catch (_: Throwable) {
            }
        }
        session.cardViews.clear()
        session.cardOriginal.clear()
        val parent = session.media.parent as? ViewGroup
        if (parent != null) parent.removeView(session.media)
        session.media.dispose()
        if (restoreBackground) session.backgroundView.visibility = session.originalVisibility
    }

    /**
     * device 通道的白底清理（fix6）。
     *
     * 只做三件已被 fix5 日志直接指认的事，不做通用外扩：
     *  ① 登记「我的设备」页的自绘白卡片（MiuiDeviceNameCard / MiuiVersionNameCard /
     *     MiuiMemoryCard / MiuiGuaranteeCard / BaseDeviceCardItem）到 SelfDrawnSurfaceSuppressor；
     *  ② 把大面积中性白面板（`device_params` 的 #C0FFFFFF 1128x1179）清成透明 ——
     *     判据直接用全局统一的 isSettingsWashSurface，不另定阈值；
     *  ③ 摘掉卡片 fg 底板（CardDrawable / CardStateDrawable 同族），与设置类路径同一原则。
     * 全部改动记在 DeviceSession 里，removeDeviceView 时整体还原。
     */
    private fun attachDeviceCleanup(activity: Activity, session: DeviceSession) {
        if (!isLightModeActivity(activity)) return
        val content = try {
            activity.findViewById<View>(android.R.id.content)
        } catch (_: Throwable) {
            null
        } ?: return
        session.observedRoot = content
        fun scan() {
            SelfDrawnSurfaceSuppressor.attach(activity, content)
            clearDeviceSurfaces(activity, content, session, 0)
            // 顶部 ActionBar 容器也是白条来源（`action_bar_container [1200x490] #FFE3E1DB`），
            // 与 global 通道保持同一处理：只清 action bar 自己的背景，不碰内容层。
            clearDeviceActionBars(activity, content, session, 0)
        }
        scan()
        try {
            val observer = content.viewTreeObserver
            if (observer.isAlive) {
                val listener = ViewTreeObserver.OnGlobalLayoutListener {
                    val now = SystemClock.uptimeMillis()
                    if (now - session.lastScanAt < 200L) return@OnGlobalLayoutListener
                    session.lastScanAt = now
                    scan()
                }
                session.layoutListener = listener
                observer.addOnGlobalLayoutListener(listener)
            }
        } catch (_: Throwable) {
        }
    }

    private fun clearDeviceSurfaces(
        activity: Activity,
        view: View?,
        session: DeviceSession,
        depth: Int,
    ) {
        if (view == null || depth > 32) return
        if (view.visibility != View.VISIBLE) return
        if (view === session.media) return
        val bg = view.background
        if (bg != null && bg !is AlphaForegroundDrawable && isSettingsWashSurface(activity, view)) {
            session.clearedViews.add(view)
            session.clearedOriginal.add(bg)
            view.background = null
        }
        val fg = view.foreground
        if (fg != null && fg !is AlphaForegroundDrawable) {
            val name = fg.javaClass.name.lowercase()
            if (name.contains("cardstatedrawable") || name.contains("carddrawable")) {
                session.cardViews.add(view)
                session.cardOriginal.add(fg)
                view.foreground = null
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                clearDeviceSurfaces(activity, view.getChildAt(i), session, depth + 1)
            }
        }
    }

    /**
     * device 通道的 ActionBar 清底（独立于 LayerSession.clearActionBarSurfaces）。
     *
     * 不能直接调后者：它在 LayerSession 里，依赖那一层的 `media` / `clear()` /
     * `actionBarSurfaces` 记账。这里只做 device 页需要的那一小部分。
     */
    private fun clearDeviceActionBars(
        activity: Activity,
        view: View?,
        session: DeviceSession,
        depth: Int,
    ) {
        if (view == null || depth > 8 || view === session.media) return
        val idName = resourceEntryName(activity, view)
        val cls = view.javaClass.name.lowercase()
        val isActionBar = idName.contains("action_bar") || idName.contains("app_bar") ||
            cls.contains("actionbaroverlaylayout") || cls.contains("actionbarmovablelayout") ||
            cls.contains("actionbarcontainer") || cls.contains("appbarlayout") ||
            cls.contains("collapsingtoolbarlayout")
        if (isActionBar && view.background != null) {
            session.clearedViews.add(view)
            session.clearedOriginal.add(view.background)
            view.background = null
        }
        // MIUIX 的 ActionBarContainer 还会在 primaryBackground 上画一层白。
        if (cls.contains("actionbarcontainer")) {
            try {
                val current = view.callMethod("getPrimaryBackground")
                if (current != null) {
                    view.callMethod("setPrimaryBackground", null)
                }
            } catch (_: Throwable) {
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                clearDeviceActionBars(activity, view.getChildAt(i), session, depth + 1)
            }
        }
    }

    private fun stopOriginalShader(fragment: Any?, backgroundView: View) {
        try {
            val controller = fragment?.getObjectField("mBgEffectController")
            if (controller != null) controller.callMethod("stop")
        } catch (_: Throwable) {
        }
        try {
            backgroundView.setRenderEffect(null)
        } catch (_: Throwable) {
        }
    }

    private fun contextFromFragment(fragment: Any?): Context? {
        val context = fragment?.callMethod("getContext")
        if (context is Context) return context
        val activity = fragment?.callMethod("getActivity")
        return if (activity is Context) activity else null
    }

    private fun activityFromFragment(fragment: Any?): Activity? {
        return try {
            fragment?.callMethod("getActivity") as? Activity
        } catch (_: Throwable) {
            null
        }
    }

    private fun clearNamed(activity: Activity, session: LayerSession, name: String) {
        val id = activity.resources.getIdentifier(name, "id", activity.packageName)
        if (id == 0) return
        val view = activity.findViewById<View>(id) ?: return
        session.clear(view)
    }

    private fun log(stage: String, error: Throwable) {
        com.ciallo.hyperbackground.util.log("[HyperBackground] " + stage + " failed: " + error)
        com.ciallo.hyperbackground.util.log(error)
    }

    private class LayerSession(val media: BackgroundMediaView) {
        private val clearedViews = ArrayList<View>()
        // fix19：**摘底过的胶囊要每次重摘。**
        //
        // fix18 日志（移动网络）铁证：两条 sim 都命中了（`pillHit=2`，`pillLog=` 里两条都在），
        // 但最后一帧。：
        //  · `RatioSimImageView#no_default [344x96] bg=null`       ← 摘掉了，保持住了
        //  · `RatioSimImageView#sim1 [84,1451 516x96] bg=SmoothContainerDrawable #6BFFFFFF` ← 底又回来了
        // 差异原因：`sim1` 每次状态刷新（插卡 / 信号变化）宿主都会重新 setBackground，
        // 而摘底后视图被记进 `bgWrappedViews`，下次直接 return false 不再处理 ——
        // 于是只摘了一次，之后一直是宿主新设的那个 42% 白。
        // 这里单独开一张表：只要它在里面，每次进来都重新摘一遍。
        private val clearedPillViews: MutableSet<View> =
            java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())
        private val originalBackgrounds = ArrayList<Drawable>()
        private val clearedImages = ArrayList<ImageView>()
        private val originalImages = ArrayList<Drawable>()
        private val actionBarSurfaces = ArrayList<ActionBarSurface>()
        var observedRoot: ViewGroup? = null
            private set
        private var homeMode = false
        private var transparentTopBar = false
        private var statusBarWindow: Window? = null
        private var originalStatusBarColor = 0
        private var statusBarColorSaved = false
        private var observedActivity: Activity? = null
        private var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
        private var rescanDeadline = 0L
        private var lastRescanAt = 0L
        private val sampledColors = IdentityHashMap<Drawable.ConstantState, Int>()
        private val cardSurfaces = ArrayList<View>()
        // diag23：条目自己的 background 是不透明白的，被换成半透明壳之后要能还原。
        private val bgWrappedViews = ArrayList<View>()
        private val bgWrappedOriginals = ArrayList<Drawable>()

        private companion object {
            const val RESCAN_WINDOW_MS = 2500L
            // 卡片底整体乘上这个 alpha（0~255）。60 ≈ 24% 不透明，背景从卡片里透出来，
            // 卡片圆角与分组轮廓仍由原 drawable 保留。
            const val SETTINGS_CARD_LAYER_ALPHA = 60
            // 条目背景不透明白整体乘这个 alpha（0~255），与卡片底板保持一致。
            // fix13：**60（23.5%）仍然偏白**。fix12 日志里被包过的行合成出来是
            // `#FFE1DEE6` / `#FFF6F2F9` 这种「看着还是白底」的浅色 —— 用户点名的
            // 「隐私与安全麦克风/相机」「移动网络 SIM 卡信息」就是这种壳。
            // 压到 42（16.5%）：轮廓仍由原 drawable 的圆角/描边保留，背景图多透 7 个百分点。
            const val SETTINGS_ROW_BG_LAYER_ALPHA = 42
            // fix12：大卡片（高 ≥ 240）不用 60 —— 23.5% 白本身就会让整块「看着像白底」。
            // 声音与触感三行铃声（HyperCellLayout#ringtone_settings_card [1200x568]）就是这个原因。
            // fix13：34（13.3%）实测仍偏白，再降到 20（7.8%）。
            const val SETTINGS_CARD_BG_LAYER_ALPHA = 20
            // fix12：半透明白胶囊 / 长条（按钮底板、SIM 能力条）。它们原本只有 40%~98% 白，
            // 再压一层会淡到看不见轮廓，所以只降到 30，保住圆角与描边。
            // fix13：18（7%）。它们本来就是半透明装饰条，压到 18 依然能看出形状。
            const val SETTINGS_PILL_BG_LAYER_ALPHA = 18
            const val SETTINGS_CARD_ORIGINAL = "hyperbg_settings_card_fg"
        }

        fun clear(view: View?) {
            if (view == null || view === media) return
            if (!clearedViews.contains(view)) {
                clearedViews.add(view)
                originalBackgrounds.add(view.background)
                surfaceClearCount++
            }
            if (view.background != null) view.background = null
        }

        fun attach(activity: Activity, root: ViewGroup, home: Boolean, transparentTopBar: Boolean) {
            observedRoot = root
            observedActivity = activity
            homeMode = home
            this.transparentTopBar = transparentTopBar
            if (transparentTopBar) prepareTransparentStatusBar(activity)
            refresh(activity, home)
        }

        fun refresh(activity: Activity, home: Boolean) {
            val root = observedRoot
            if (root == null) return
            // 设置包 + 安全中心 / 主题壁纸 / 小米设置 同型（MIUIX 卡片 + 列表自绘白底）。
            val settings = isSettingsStylePackage(activity.packageName)
            if (home) {
                // 首页（MiuiSettings 的 HOME 通道）不做容器清底：容器由宿主自己绘制，
                // 清掉会把页头/列表变成穿透的窟窿。首页遮白全部来自卡片底板，
                // 所以这里只把卡片降成半透明，并把浅色下不透光的页头容器一并处理。
                if (settings && settingsCleanupAllowedFor(activity.packageName)) {
                    sampledColors.clear()
                    // diag30：设置二级页有可能和首页共用同一个 Activity（MiuiSettings 内换
                    // Fragment）。那种情况下 global 通道被 shouldSkipGlobal 跳过，只会走到这里；
                    // 而这里原来一律按「首页」处理、从不清容器背景 —— 二级页因此永远是原始白底。
                    // 检出「当前不是首页 Fragment」时改走整套清底，并把 homeMode 关掉，
                    // 让后续的布局重扫也用清底逻辑。
                    val secondary = settingsSecondaryPageActive(activity)
                    homeMode = !secondary
                    if (secondary) {
                        clearSettingsPageSurfaces(activity, root, root, 0)
                        if (transparentTopBar) clearActionBarSurfaces(activity, root, 0)
                    } else {
                        adaptSettingsCardsOnly(activity, root)
                    }
                    // 首页是「白条」最重的一页：列表自己 onDraw 铺整块白底，
                    // 视图树里 bg/fg 全空，只能关掉它的自绘。
                    SelfDrawnSurfaceSuppressor.attach(activity, root)
                    observedActivity = activity
                    rescanDeadline = SystemClock.uptimeMillis() + RESCAN_WINDOW_MS
                    if (layoutListener == null) installLayoutRescan(root)
                }
                return
            }
            // fix6：**这里原来写的是 `settings`，而 `settings` 只包括四个设置类包。**
            // fix4 加了 WASH_EXTRA_PACKAGES（账号 / 移动网络 / 设备互联 / 桌面 / 电量），
            // 但只改了「装不装 setBackground hook」的门禁，没改这条分派 ——
            // 于是那些包虽然装上了 hook，主清理路径依旧是通用 clearPageSurfaces，
            // 永远走不到 clearSettingsPageSurfaces / 自绘抑制。
            // 日志是直接证据：账号与设备互联的 `adaptedCards=0 wrappedRowBg=0 onDrawSuppressed=0/0`，
            // 而安全中心（本来就在 isSettingsStylePackage 里）是 `adaptedCards=152 wrappedRowBg=23 onDrawSuppressed=19/3`。
            val washPkg = isWashCleanupPackage(activity.packageName)
            val allowed = if (washPkg) {
                settingsCleanupAllowedFor(activity.packageName)
            } else {
                layoutCleanupAllowedFor(activity.packageName)
            }
            if (!allowed) {
                removeLayoutRescan()
                return
            }
            sampledColors.clear()
            if (washPkg) {
                clearSettingsPageSurfaces(activity, root, root, 0)
                SelfDrawnSurfaceSuppressor.attach(activity, root)
            } else {
                clearPageSurfaces(activity, root, root, 0)
            }
            // fix5：**ActionBar 容器那层白不只在透明顶栏时才存在**。
            // 这次 SubSettings / 账号 / 设备互联的层栈里反复出现：
            // `ActionBarContainer#action_bar_container [1200x490] #FFE3E1DB`、
            // `ActionBarView#action_bar [1200x346] #FFEBEAE5` —— 都在 content 宿主路径上，
            // 而原来这条只在 transparentTopBar 才调，所以永远扫不到。
            // 该函数只清 action bar 自己的背景与 MIUIX primaryBackground，不碰内容层，全页面安全。
            clearActionBarSurfaces(activity, root, 0)
            observedActivity = activity
            rescanDeadline = SystemClock.uptimeMillis() + RESCAN_WINDOW_MS
            if (layoutListener == null) installLayoutRescan(root)
        }

        private fun adaptSettingsCardsOnly(activity: Activity, view: View) {
            adaptSettingsOpaqueRowSurface(activity, view)
            adaptSettingsCardSurface(activity, view)
            if (isLightMode(activity)) stripItemDecorations(view)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    adaptSettingsCardsOnly(activity, view.getChildAt(i))
                }
            }
        }

        /**
         * 当前 Activity 是否停在「设置二级页」而不是首页。
         *
         * 只在拿不到 Fragment 信息时保守返回 false（按首页处理），
         * 因为「首页被当成二级页」会把页头/列表清成窟窿，代价比「二级页没被当回事」大。
         */
        private fun settingsSecondaryPageActive(activity: Activity): Boolean = runCatching {
            val getter = activity.javaClass.methods.firstOrNull {
                it.name == "getSupportFragmentManager" && it.parameterTypes.isEmpty()
            } ?: return@runCatching false
            val fm = getter.invoke(activity) ?: return@runCatching false
            val list = fm.javaClass.getMethod("getFragments").invoke(fm) as? List<*>
                ?: return@runCatching false
            val names = list.filterIsInstance<Any>().map { it.javaClass.simpleName }
            if (names.isEmpty()) return@runCatching false
            // 首页 Fragment 的类名里一定带 home / homepage / dashboard；
            // 出现任何一个就按首页处理，一个都没有才认定是二级页。
            names.none { n ->
                val l = n.lowercase()
                l.contains("home") || l.contains("dashboard")
            }
        }.getOrDefault(false)

        /**
         * 剥掉 RecyclerView 的 ItemDecoration。
         *
         * diag16 的像素取证结论：账号行（第 0 项）能透出背景图，从第 1 项起整片纯白，
         * 且分界线正好落在列表项边界上。而树里每一项 bg=#00000000、foreground 已摘空，
         * RecyclerView 自身 background 也是 null —— 纯 androidx RecyclerView 只会画
         * 「背景 / 子 View / ItemDecoration」三样，前两样都已排除，白只能来自 ItemDecoration。
         *
         * MIUIX 用装饰器在 onDraw 里给列表铺整块白色圆角卡片，所以它的白在视图树上
         * 完全不可见，改 bg/fg/alpha 全部无效——这是前六版一直打不中的原因。
         *
         * 剥掉之后行间距由布局自身的 margin 维持（实测项间有 36px 间隔），不会挤在一起。
         * 用它自己的公开字段拿走列表，不调用 removeItemDecoration（没有公开的枚举接口）。
         */
        private fun stripItemDecorations(view: View) {
            var cls: Class<*>? = view.javaClass
            while (cls != null) {
                if (cls.name.endsWith("RecyclerView")) {
                    try {
                        val field = cls.getDeclaredField("mItemDecorations")
                        field.isAccessible = true
                        val list = field.get(view) as? MutableList<*>
                        if (list != null && list.isNotEmpty()) {
                            decorationStripCount += list.size
                            list.clear()
                            // 装饰被清掉后需要重新布局，否则旧的脏区会留在屏幕上。
                            view.invalidate()
                        }
                    } catch (_: Throwable) {
                    }
                    return
                }
                cls = cls.superclass
            }
        }

        private fun installLayoutRescan(root: ViewGroup) {
            val observer = root.viewTreeObserver
            if (!observer.isAlive) return
            val listener = ViewTreeObserver.OnGlobalLayoutListener {
                val observed = observedRoot
                val activity = observedActivity
                // fix6：与 refresh() 的分派保持一致，否则 200ms 重扫会把刚清掉的又按通用规则跳过。
                val settings = activity != null && isWashCleanupPackage(activity.packageName)
                // 设置首页只做卡片半透明化，不做容器清底（容器已由 clearNamed 处理）。
                val cardsOnly = settings && homeMode
                val cleanupAllowed = when {
                    activity == null -> false
                    cardsOnly -> true
                    settings -> settingsCleanupAllowedFor(activity.packageName)
                    else -> layoutCleanupAllowedFor(activity.packageName)
                }
                if (observed == null || activity == null || activity.isFinishing || activity.isDestroyed ||
                    !cleanupAllowed) {
                    removeLayoutRescan()
                    return@OnGlobalLayoutListener
                }
                val now = SystemClock.uptimeMillis()
                if (now - lastRescanAt < 200L) return@OnGlobalLayoutListener
                lastRescanAt = now
                sampledColors.clear()
                if (cardsOnly) {
                    adaptSettingsCardsOnly(activity, observed)
                    SelfDrawnSurfaceSuppressor.attach(activity, observed)
                } else if (settings) {
                    clearSettingsPageSurfaces(activity, observed, observed, 0)
                    SelfDrawnSurfaceSuppressor.attach(activity, observed)
                } else {
                    clearPageSurfaces(activity, observed, observed, 0)
                }
                if (!cardsOnly) clearActionBarSurfaces(activity, observed, 0)
                // 设置页常驻重扫：列表项与二级页内容常在 2.5 秒之后才 inflate，
                // 只在窗口期内扫的话，后来出现的行永远处理不到——diag9~diag12 就栽在这里。
                if (!settings && now > rescanDeadline) removeLayoutRescan()
            }
            layoutListener = listener
            observer.addOnGlobalLayoutListener(listener)
        }

        private fun removeLayoutRescan() {
            val listener = layoutListener ?: return
            val observer = observedRoot?.viewTreeObserver
            if (observer != null && observer.isAlive) observer.removeOnGlobalLayoutListener(listener)
            layoutListener = null
        }

        fun detach() {
            removeLayoutRescan()
            observedRoot = null
            observedActivity = null
        }

        fun restore() {
            for (i in clearedImages.indices) {
                try {
                    clearedImages[i].setImageDrawable(originalImages[i])
                } catch (_: Throwable) {
                }
            }
            clearedImages.clear()
            originalImages.clear()
            for (i in clearedViews.indices) {
                try {
                    clearedViews[i].background = originalBackgrounds[i]
                } catch (_: Throwable) {
                }
            }
            clearedViews.clear()
            originalBackgrounds.clear()
            // fix19：摘底胶囊表也要跟着清，否则跨页面会一直持有旧页面的 View。
            clearedPillViews.clear()
            restoreSettingsCards()
            restoreSettingsRowBackgrounds()
            for (state in actionBarSurfaces) {
                try {
                    state.view.callMethod("setPrimaryBackground", state.primaryBackground)
                } catch (_: Throwable) {
                }
            }
            actionBarSurfaces.clear()
            val window = statusBarWindow
            if (statusBarColorSaved && window != null) {
                try {
                    window.statusBarColor = originalStatusBarColor
                } catch (_: Throwable) {
                }
            }
            statusBarWindow = null
            statusBarColorSaved = false
        }

        private fun prepareTransparentStatusBar(activity: Activity) {
            try {
                val window: Window = activity.window ?: return
                if (!statusBarColorSaved) {
                    statusBarWindow = window
                    originalStatusBarColor = window.statusBarColor
                    statusBarColorSaved = true
                }
                window.statusBarColor = Color.TRANSPARENT
            } catch (_: Throwable) {
            }
        }

        private fun clearActionBarSurfaces(activity: Activity, view: View?, depth: Int) {
            if (view == null || view === media || depth > 8) return
            val idName = BackgroundApplier.resourceEntryName(activity, view)
            val cls = view.javaClass.name.lowercase()

            val actionBarView = containsAny(
                idName,
                "action_bar_overlay_layout", "action_bar_container", "action_bar", "app_bar",
                "collapsing_toolbar", "support_action_bar")
                || cls.contains("actionbaroverlaylayout")
                || cls.contains("actionbarmovablelayout")
                || cls.contains("actionbarcontainer")
                || cls.contains("appbarlayout")
                || cls.contains("collapsingtoolbarlayout")
            if (actionBarView) {
                clear(view)
                clearMiuixPrimaryBackground(view, cls)
            }

            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    clearActionBarSurfaces(activity, view.getChildAt(i), depth + 1)
                }
            }
        }

        private fun clearMiuixPrimaryBackground(view: View, className: String) {
            if (!className.contains("actionbarcontainer")) return
            var saved: ActionBarSurface? = null
            for (state in actionBarSurfaces) {
                if (state.view === view) {
                    saved = state
                    break
                }
            }
            try {
                val current = view.callMethod("getPrimaryBackground")
                if (saved == null) {
                    saved = ActionBarSurface(view, current as? Drawable)
                    actionBarSurfaces.add(saved)
                }
                if (current != null) view.callMethod("setPrimaryBackground", null)
            } catch (_: Throwable) {
            }
        }

        private fun clearPageSurfaces(activity: Activity, view: View?, root: View, depth: Int) {
            if (view == null || view === media ||
                view.getAdditionalInstanceField(DialpadBackdropView.OWNED_VIEW_FIELD) == true ||
                activity.packageName == BackgroundContract.PACKAGE_PHONE && isTransientPopup(view)) return
            if (activity.packageName == BackgroundContract.PACKAGE_MMS) {
                val idName = resourceEntryName(activity, view.id)
                if (idName == "message_list" || idName == "message_list_animator" ||
                    idName == "bottom_panel") return
            }
            if (view.visibility != View.VISIBLE) return
            if (view is ImageView && isPageImage(activity, view, root)) clearPageImage(view)
            // fix4：账号 / 移动网络 / 设备互联 / 桌面等包里的「大面积中性白面板」
            // 就用设置类包已经验证过的那套判据（面积 + 中性 + 亮），与 setBackground 回调
            // 共用 [isSettingsWashSurface]，不会两边阈值不一致。
            if (isSettingsWashSurface(activity, view)) {
                clear(view)
            } else if (isPageSurface(activity, view, root, depth)) {
                clear(view)
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    clearPageSurfaces(activity, view.getChildAt(i), root, depth + 1)
                }
            }
        }

        // 设置进程专用清底：只按「页面级容器」白名单+几何条件清，不跑通用 isPageSurface。
        // 理由：设置页控件密度极高（开关/滑块/卡片/选项 chip），通用规则按尺寸+中性色判定
        // 会把控件自身的底板一起抹掉，造成控件"消失"。这里只动承载整页内容的容器，
        // 以及浅色下不透光的卡片底板（改半透明，保留卡片轮廓）。
        private fun clearSettingsPageSurfaces(activity: Activity, view: View?, root: View, depth: Int) {
            if (view == null || view === media) return
            if (view.visibility != View.VISIBLE) return
            // fix16：**这两个页面的白不在任何 View 的 bg/fg 上，白在 RecyclerView 的 ItemDecoration 里。**
            //
            // fix14 日志（18:4x）层栈直接证据：
            //  · 隐私与安全 [976,1727]：`LinearLayout [36,1644 1128x167] bg=LayerDrawable argb=#00000000 alpha=0`
            //    → 子层 `LinearLayout [215,1651 818x152] bg=null`。**整行 bg 全透明**。
            //  · 声音与触感 [976,1722]：`LinearLayout [36,1580 1128x284] bg=ColorDrawable argb=#00000000 alpha=0`，同样全透明。
            // 两侧各留 36px 内缩、1128 宽 —— 这就是 MIUIX 的「圆角白卡片」形状，
            // 而卡片形状只可能由 ItemDecoration.onDraw 画出来（行 View 自己全透明）。
            //
            // 为什么以前没剥：`stripItemDecorations` 只在 `adaptSettingsCardsOnly`（首页分支）里调用，
            // 而这两个包走的是 `clearSettingsPageSurfaces`（二级页分支），**从来没剥过**。
            // 日志里 `strippedDecorations=0` 就是这条的写照。
            if (isLightMode(activity)) stripItemDecorations(view)
            val idName = resourceEntryName(activity, view.id)
            if (SETTINGS_PAGE_CONTAINERS.contains(idName)) {
                clear(view)
            } else if (!isSettingsCard(view)) {
                if (isSettingsLightWash(activity, view) ||
                    isSettingsTransparentSurface(activity, view, root, idName)) {
                    clear(view)
                }
            }
            // fix7：**卡片通道与行背景通道原来互斥，白底两头漏。**
            //
            // fix6 日志实测（安全中心 PermissionUsageRecordActivity、账号、设置二级页）：
            // 同一批 `HyperCellLayout [1128x215]` 里，`fg=CardStateDrawable` 的行会被
            // `isSettingsCard()` 判为卡片 → 走进 `adaptSettingsCardSurface` 摘掉前景白，
            // 但**同一行的 `bg=StateListDrawable argb=#FFFFFFFF alpha=255 opaque=true` 没人管**，
            // 因为唯一的 bg 处理入口 `adaptSettingsOpaqueRowSurface` 写在 `else if` 分支里，
            // 卡片分支根本走不到。于是摘了前景白，背景纯白还在，页面上依旧是白条。
            // 末帧残留为此：securitycenter 12 个、account 5~7 个纯白 HyperCellLayout。
            //
            // 修法：bg 通道**无条件**跑，与前景通道解耦 —— 两者处理的是不同图层，
            // 本来就不该互斥。`adaptSettingsOpaqueRowSurface` 内部自带
            // 「已包过就跳过」（bgWrappedViews 去重）与「非浅色模式不碰」两道门，
            // 重复调用是安全的。
            if (!SETTINGS_PAGE_CONTAINERS.contains(idName)) {
                adaptSettingsOpaqueRowSurface(activity, view)
            }
            adaptSettingsCardSurface(activity, view)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    clearSettingsPageSurfaces(activity, view.getChildAt(i), root, depth + 1)
                }
            }
        }

        // 浅色下大面积「白色蒙版」：不是卡片、也不是控件，只是块白色/半透明白面板。
        // 典型样本：SubSettings「在查找其他设置吗」推荐面板 #line_layout，
        // bg=GradientDrawable #C0FFFFFF alpha=192，1130x1837 几乎半个屏，75% 白把下半页压白。
        // 判据：面积 ≥ 屏幕 28%（设置包）/ 18%（其它设置类包）+ 采样色接近中性 +
        // 亮（minRGB ≥ 200）+ 有不透明度（alpha ≥ 100）。
        // diag36：判据提到 object 级 [isSettingsWashSurface]，与 setBackground 回调共用同一套，
        // 避免「布局扫描放行、回调拦下」这种两处阈值不一致的坑。
        private fun isSettingsLightWash(activity: Activity, view: View): Boolean =
            isSettingsWashSurface(activity, view)

        // 整页容器：清成透明后由模块背景接管（trace 实测这些 id 存在于设置各页）。
        private val SETTINGS_PAGE_CONTAINERS = listOf(
            "action_bar_overlay_layout",
            "main_content_scrollable_container",
            "content_parent",
            "nestedheaderlayout",
            "nested_header_layout",
            "scroll_headers",
            "main_content",
            "list_container",
            "prefs_container",
            "preference_recyclerview",
        )

        // MIUIX 卡片（HyperCellLayout / 列表条目 LinearLayout）拿 fg=CardStateDrawable 画底板，
        // 浅色下是不透明白，把整行内容变成白条，背景只在卡片缝里透出。
        // 处理方式：不改 bg、不改布局，只降 fg 自身 alpha，保住卡片轮廓与按压反馈。
        // 仅浅色模式执行：深色模式的卡片本来就是深色不透明，现在观感正常，不碰。
        private fun isSettingsCard(view: View): Boolean {
            val fg = view.foreground ?: return false
            // 已被包裹过的卡片仍算卡片：否则清底逻辑会把它当普通面板处理。
            if (fg is AlphaForegroundDrawable) return true
            // diag34：CardDrawable 与 CardStateDrawable 同族（安全中心卡片底板用前者），
            // 只认后者会让前者的前景白底逃过「卡片通道」，落进普通面板分支。
            val fgName = fg.javaClass.name
            if (!fgName.contains("CardStateDrawable") && !fgName.contains("CardDrawable")) return false
            val sampled = sampleDrawableColor(fg) ?: return false
            return Color.alpha(sampled) == 255
        }

        private fun isLightMode(activity: Activity): Boolean {
            val mode = activity.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK
            return mode != android.content.res.Configuration.UI_MODE_NIGHT_YES
        }

        /**
         * diag23：列表条目自己的 **background** 是不透明白。
         *
         * diag22 日志里 应用设置 / 隐私安全 / 系统个性化 等页整片 `#FFFFFFFF`：
         * 采样点上压着 `CardView#view_corner`、`LinearLayout#view_high_light_root`、
         * `RelativeLayout#recommendLayout`，全是 1128x212 左右的条目，
         * 白留在它们的 background 上（不是 foreground，所以 isSettingsCard 抓不到；
         * 名字带 card/corner 又被 isSettingsTransparentSurface 主动排除）。
         *
         * 处理：只把「整行宽 + 矮 + 不透明白」的条目背景换成 alpha=60 的壳，
         * 保留圆角与描边，背景图从条目里透出来；不改布局、不删条目。
         */
        private fun adaptSettingsOpaqueRowSurface(activity: Activity, view: View) {
            if (!isLightMode(activity)) return
            val bg = view.background ?: return
            if (bg is AlphaForegroundDrawable) return
            // fix12：**半透明白的「胶囊 / 长条」控件必须单独开口，不能落进下面的类名排除表。**
            //
            // fix11 日志实测两处（这是用户点的第②④项真身）：
            //  · 系统个性化底部「发现更多」长条：
            //    `Button#find_more_theme [1004x149] bg=GradientDrawable #C0FFFFFF alpha=192`
            //    宽 84% 屏宽、面积 4.8% —— wideShort 要 95% 宽+200 高，translucentMinArea 要 14%，
            //    三道门槛同时漏，而 Button 类名又被下面排除表直接 return。
            //  · 移动网络 SIM 卡能力胶囊：
            //    `RatioSimImageView#sim1 [516x96] bg=SmoothContainerDrawable #6BFFFFFF alpha=107`
            //    imageview 同样被排除，且 42% 白的胶囊底从来没人管。
            //
            // 这两处的共同点：**本身就是半透明白（alpha 40~250）的装饰条**，不是实心控件。
            // 实心按钮 / 图标 alpha=255，不会被这条命中（所以不会误伤原生按钮底板）。
            if (adaptTranslucentPillSurface(activity, view, bg)) return
            // fix23：**吸顶分组标题条（「今天」那一条）是 TextView + 不透明近白 ColorDrawable。**
            //
            // 1.4.9-diag-usage 日志实测（权限使用记录）：
            // `TextView#usage_item_float_title [48,0,1032x105] txt="今天" bg=ColorDrawable
            //  argb=#FFF3F3F3 alpha=255 opaque=true` —— 纯不透明近白，滚动时不透明，
            // 而它下面是半透明的行，视觉上「最上面一行不是透明的」。
            // 它落不进任何既有通道：bg 是 ColorDrawable 不是卡片类底板（不是 knownWhiteCard），
            // 类名是 textview 又被下面的排除表直接 return。
            if (adaptSectionTitleStrip(activity, view, bg)) return
            // fix14：**MIUIX 白卡底板也挂在 TextView 上，不能因为类名是 textview 就被挡。**
            // fix13 日志（系统个性化详情页）实测：
            // `TextView#detail_recommend_title [1116x166] bg=CardDrawable cs=CardState argb=#FF000000`
            // 屏幕上采样是纯 `#FFFFFFFF`，而 CardDrawable 采样永远给 #FF000000（自绘 drawable
            // 画不进采样位图，与 diag34 同一现象）。它被下面的 textview 排除表直接 return，
            // 于是这条白卡一直没人管。
            val miuixCardBg = bg.javaClass.name.lowercase().let {
                it.contains("carddrawable") || it.contains("cardstatedrawable")
            }
            val cls = view.javaClass.name.lowercase()
            if (!miuixCardBg && containsAny(cls, "imageview", "button", "switch", "checkbox", "radiobutton",
                    "seekbar", "edittext", "imagebutton", "webview", "surfaceview",
                    "textview")) return
            val screenW = activity.resources.displayMetrics.widthPixels
            if (screenW <= 0) return
            if (view.width <= 0) return
            if (view.height < 80 || view.height > 700) return
            // fix17：**两列布局的卡片根本不是「整行」，78% 屏宽这道门把它们全挡在门外。**
            //
            // fix16 日志（19:0x）的 `cand:` 计数是直接证据 —— 探测一条没漏，判据一次没过：
            //  · 隐私与安全 `LinearLayout#behavior_camera [546x256] kids=2 c=#FFFFFFFF bg=GradientDrawable`（85 次）
            //  · 隐私与安全 `LinearLayout#behavior_mic    [546x256] kids=2 c=#FFFFFFFF bg=GradientDrawable`（82 次）
            //  · 声音与触感 `HyperCellLayout [547x271] kids=3 c=#FFFFFFFF bg=GradientDrawable`（264 次）
            // 三者的层栈父级都是 `LinearLayout [1128x284] bg=ColorDrawable argb=#00000000 alpha=0`
            // —— **外层全透明，白全在内层这两列卡片上**。而 546/1200 = 45.5%，离 78% 差得远。
            //
            // 所以补一条「网格卡片」支路，条件同时满足才放行（比整行判据更严，不是放宽）：
            //  · 宽 ≥ 34% 屏宽（两列卡片下界）、高 ≥ 200（是卡片不是细条）；
            //  · bg 是卡片/圆角类底板（GradientDrawable / SmoothContainer / MIUIX Card）；
            //  · 必须是装着子 View 的 ViewGroup（真卡片才有内容，纯色块不算）。
            // 颜色判据（不透明 + 中性 + min≥225）照旧由下面统一把关，不在这里放松。
            val bgClsLower = bg.javaClass.name.lowercase()
            val cardLikeBg = containsAny(
                bgClsLower, "gradientdrawable", "smoothcontainer", "carddrawable", "cardstatedrawable")
            val wideRow = view.width >= screenW * 0.78f
            val gridCard = view.width >= (screenW * 0.34f).toInt() && view.height >= 200 &&
                cardLikeBg && view is ViewGroup && view.childCount > 0
            if (!wideRow && !gridCard) return
            val idName = resourceEntryName(activity, view.id)
            // diag23 实测：白卡片（CardView#view_corner / view_high_light_root /
            // recommendLayout / line_layout / l_highlight）连采样都没通过——
            // 它们的 background 是 MIUIX 自绘的 RoundRectDrawable，画进 1x1 位图
            // 往往采样不可靠（圆角大于画布时画不出来）。所以这类「已知白卡片容器」
            // 直接按 id/类名认定，不再依赖采样颜色。
            // diag34：MIUIX 自绘底板（CardDrawable / CardStateDrawable）画进 8x8 位图采样
            // 永远拿不到真实色（实测采样 #FF000000，而像素是纯 #FFFFFFFF）——
            // 安全中心「应用管理」首页的功能卡片区 `LinearLayout [1128x268] bg=CardDrawable`
            // 就是这么被采样判据整条漏掉的（diag32 日志：top_container 已清成 alpha=60，
            // 白由它的子层 CardDrawable 不透明底绘制）。所以按 drawable 类型直接认定，
            // 与 diag8/diag10 对 CardStateDrawable 的处理同一原则：自绘 drawable 不信采样。
            val miuixOpaqueCard = miuixCardBg
            // fix9：**HyperCellLayout 本身也是 MIUIX 白卡片容器**，必须按类型认定。
            // fix8 日志（权限使用记录 PermissionUsageRecordActivity）实测：滚动换行后新绑上来的
            // `HyperCellLayout [1128x215] bg=StateListDrawable argb=#FFFFFFFF alpha=255 opaque=true`
            // 采样拿不到白（StateListDrawable 不指定 state 时画不出当前项）→ 走不到下面的降透明，
            // 于是滚动时每一行新卡片都是纯白，这就是用户说的「滑动列表异常」。
            val knownWhiteCard = miuixOpaqueCard ||
                KNOWN_WHITE_CARD_IDS.contains(idName) || cls.contains("cardview") ||
                cls.contains("hypercell")
            if (!knownWhiteCard) {
                val color = sampleDrawableColor(bg) ?: return
                if (Color.alpha(color) != 255) return
                val r = Color.red(color)
                val g = Color.green(color)
                val b = Color.blue(color)
                if (maxOf(r, g, b) - minOf(r, g, b) > 14) return
                if (minOf(r, g, b) < 225) return
            }
            if (!bgWrappedViews.contains(view)) {
                bgWrappedViews.add(view)
                bgWrappedOriginals.add(bg)
                BackgroundApplier.whiteRowWrapCount++
                BackgroundApplier.rowWrapLog.append(cls.substringAfterLast('.'))
                    .append('#').append(resourceEntryName(activity, view.id))
                    .append('[').append(view.width).append('x').append(view.height).append("] ")
                    .append(if (knownWhiteCard) "known" else "sampled").append('\n')
                if (BackgroundApplier.rowWrapLog.length > 600) BackgroundApplier.rowWrapLog.setLength(0)
            }
            // fix12：**大卡片不能再套 23.5% 的白壳。**
            // 声音与触感 `HyperCellLayout#ringtone_settings_card [1200x568]` 壳已生效（日志 bg=z2），
            // 但 60/255 = 23.5% 白叠在 60% 背景图上，合成出来仍是 `#FFE7E1E8` 这种「看着像白底」的浅色，
            // 三行铃声整块发白 —— 用户说的「铃声还是白底」就是这个壳本身。
            // 大卡片（高 ≥ 240）说明是内容区而不是细行，白壳压到 34（13.3%）仍保留轮廓，背景图透出更多。
            //
            // fix20：**阈值 240 把「话费信息」卡分错了。**
            // fix19 日志（移动网络）实测同一页两种卡：
            //  · `HyperCellLayout [1128x262]` → 大卡片通道（20 / 7.8%），屏上 `#FFF2DED5`（mn 212~224）；
            //  · `HyperCellLayout [1128x208]` → **行通道（42 / 16.5%）**，屏上 `#FFF2DDD5`（mn 206~213）——
            //    208 差 32 像素没过 240，用错了档位，于是「SIM 卡下面的话费信息还是白的」。
            // 实测卡片高度只有 167 / 208 / 262 / 568 这几档，分界在 180：
            // 167 是细行（保留 42），208 起的都是内容卡（用 20）。
            val layerAlpha =
                if (view.height >= 180) SETTINGS_CARD_BG_LAYER_ALPHA else SETTINGS_ROW_BG_LAYER_ALPHA
            view.background = AlphaForegroundDrawable(bg, layerAlpha)
            // fix13：**包了壳还是纯白的行，白在它自己的 onDraw 里。**
            //
            // fix12 日志（移动网络 MultiSimInfoEditorActivity）末帧连片 `#FFFFFFFF`：
            // `HyperCellLayout [1128x167]` 在 [600,1908] / [976,2075] / [600,2242] / [600,2409]
            // 全是纯白，而它们的 bg 已经被包成半透明壳、fg 已经摘掉 ——
            // 白只能画在 background 之上。这类行交给自绘抑制通道（只跳 onDraw，
            // 子 View 由 dispatchDraw 继续画，内容与点击不受影响）。
            if (knownWhiteCard && view.height in 80..700) {
                SelfDrawnSurfaceSuppressor.suppressRowDraw(view)
            }
        }

        /**
         * fix12：半透明白的胶囊 / 长条装饰底（按钮底板、SIM 卡能力条一类）。
         *
         * 判据收得很紧，只打「本身就是半透明白」的装饰条：
         *  · 采样色 **alpha 在 40~250 之间**（实心控件是 255，一律不碰）；
         *  · 近白中性（minRGB ≥ 225、色差 ≤ 12）；
         *  · 有一定体量（宽 ≥ 35% 屏宽、高 40~200）——排除小图标和文字背景。
         *
         * 这些条件同时成立时，白不可能是「控件自身需要的不透明底」，只能是叠在背景图上的白色蒙版。
         * 处理方式与行背景通道一致：包成低 alpha 的壳，保留圆角 / 描边 / 按压态。
         *
         * @return true 表示已按胶囊通道处理过，调用方不必再走行 / 卡片通道。
         */
        /**
         * fix23：**吸顶分组标题条（「今天」那一条）是不透明近白 TextView，不是卡片。**
         *
         * 1.4.9-diag-usage 日志（权限使用记录）实测：
         * `TextView#usage_item_float_title [48,0,1032x105] txt="今天"
         *  bg=ColorDrawable argb=#FFF3F3F3 alpha=255 opaque=true`。
         * 它是 RecyclerView 的分组吸顶条，纯不透明近白；下面各行已经透了，只剩它还是实的，
         * 用户看到的就是「最上面今天那一行不是透明的」。
         *
         * 既有通道全漏：bg 是 ColorDrawable（不是卡片类底板，过不了 knownWhiteCard），
         * 类名 textview 又被下面的排除表直接 return。所以单开一条，判据收得很紧：
         *  · 采样色 **完全不透明** 且近白中性（minRGB ≥ 225、色差 ≤ 10）；
         *  · **宽 ≥ 50% 屏宽**（标题条横跨整行，不是小标签）；
         *  · **高 60~200**（是条不是整块面板，也不是单行文字）；
         *  · 类名是 textview / linearlayout 这类文字容器。
         * 处理：换成 SETTINGS_ROW_BG_LAYER_ALPHA（16.5%）的壳，文字由子内容照常绘制。
         *
         * @return true 表示已按标题条通道处理过。
         */
        private fun adaptSectionTitleStrip(activity: Activity, view: View, bg: Drawable): Boolean {
            val screenW = activity.resources.displayMetrics.widthPixels
            if (screenW <= 0) return false
            if (view.width < (screenW * 0.50f).toInt()) return false
            if (view.height < 60 || view.height > 200) return false
            val color = sampleDrawableColor(bg) ?: return false
            if (Color.alpha(color) != 255) return false
            val r = Color.red(color)
            val g = Color.green(color)
            val b = Color.blue(color)
            if (maxOf(r, g, b) - minOf(r, g, b) > 10) return false
            if (minOf(r, g, b) < 225) return false
            val cls = view.javaClass.name.lowercase()
            if (!containsAny(cls, "textview", "linearlayout", "relativelayout", "framelayout")) {
                return false
            }
            if (!bgWrappedViews.contains(view)) {
                bgWrappedViews.add(view)
                bgWrappedOriginals.add(bg)
                BackgroundApplier.whiteRowWrapCount++
                BackgroundApplier.rowWrapLog.append("title:")
                    .append(cls.substringAfterLast('.'))
                    .append('#').append(resourceEntryName(activity, view.id))
                    .append('[').append(view.width).append('x').append(view.height).append("] ")
                    .append(String.format("#%08X", color)).append('\n')
                if (BackgroundApplier.rowWrapLog.length > 900) {
                    BackgroundApplier.rowWrapLog.setLength(0)
                }
            }
            view.background = AlphaForegroundDrawable(bg, SETTINGS_ROW_BG_LAYER_ALPHA)
            return true
        }

        private fun adaptTranslucentPillSurface(activity: Activity, view: View, bg: Drawable): Boolean {
            // fix19：直接摘底的胶囊（SIM 能力条），宿主的 setBackground 会反复把底设回来，
            // 所以不能“只摘一次然后记进 bgWrappedViews 不再处理”——那样只有第一次生效。
            if (clearedPillViews.contains(view)) {
                clear(view)
                view.invalidate()
                return true
            }
            if (bgWrappedViews.contains(view)) return false
            // fix15：**凡是「装饰条类型底板」的视图，先记一条候选行，再判几何。**
            // 两版日志里只有 `pillTest` / `pillHit` 两个数，看不出候选是谁、卡在哪；
            // 这里把类名、尺寸、子 View 数、采样色一起写进 rowBg，一次日志就能定位。
            val bgClsName = bg.javaClass.name.lowercase()
            val decorCandidate = bgClsName.contains("gradientdrawable") ||
                bgClsName.contains("smoothcontainer")
            // fix18：**SIM 能力月卡不是“整行宽”，而 40% 门槛把它挡在门外。**
            //
            // fix16 日志（移动网络）两颗 sim 同时在场：
            //  · `RatioSimImageView#sim1 [84,1451 516x96] bg=SmoothContainerDrawable #6BFFFFFF` —— 516/1200=43%，
            //    勉强过门槛，包壳后屏上已不是纯白；
            //  · `RatioSimImageView#no_default [344x96] c=#FFFFFFFF bg=SmoothContainerDrawable` —— 344/1200=28.7%，
            //    **永远进不来**，这就是用户说“两颗 SIM 卡控件都不行”里没被处理的那颗。
            //
            // 这里只对「非 ViewGroup + SmoothContainerDrawable」这一类放宽到 22% 屏宽：
            // MIUIX 的按钮底板是 GradientDrawable，这条不会把按钮拉进来；
            // 而有子 View 的容器在下面依旧会被 `childCount > 0` 挡住。
            val narrowDecorPill = view !is ViewGroup && bgClsName.contains("smoothcontainer")
            val screenW0 = activity.resources.displayMetrics.widthPixels
            // 只记录「有那么宽的」候选，否则每个按钮都会写一行，日志被垃圾撑爆。
            if (decorCandidate && screenW0 > 0 && view.width >= (screenW0 * 0.20f).toInt()) {
                val sampled = sampleDrawableColor(bg)
                BackgroundApplier.rowWrapLog.append("cand:")
                    .append(view.javaClass.name.substringAfterLast('.'))
                    .append('#').append(resourceEntryName(activity, view.id))
                    .append('[').append(view.width).append('x').append(view.height).append(']')
                    .append(" kids=").append(if (view is ViewGroup) view.childCount else -1)
                    .append(" c=").append(if (sampled == null) "null" else String.format("#%08X", sampled))
                    .append(" bg=").append(bg.javaClass.name.substringAfterLast('.'))
                    .append('\n')
                if (BackgroundApplier.rowWrapLog.length > 900) {
                    BackgroundApplier.rowWrapLog.setLength(0)
                }
            }
            val screenW = activity.resources.displayMetrics.widthPixels
            if (screenW <= 0) return false
            // fix13：宽度门槛 35% → 40%（移动网络 SIM 能力条 516/1200 = 43% 才勉强够）；
            // 高度 40~240（个性化「更多免费主题」长条 149、SIM 条 96）。
            // fix18：**`no_default` 不是「整行宽」，而是 344/1200 = 28.7%，被 40% 门槛永远挡外面。**
            // 它和 `sim1` 是同一个控件的两种状态（有卡 / 无卡），只对「非 ViewGroup +
            // SmoothContainerDrawable」这一类放宽到 22%，按钮（GradientDrawable）不受影响。
            val minWidth = if (narrowDecorPill) (screenW * 0.22f).toInt() else (screenW * 0.40f).toInt()
            if (view.width < minWidth) {
                return pillMiss(view, "narrow ${view.width}/$minWidth")
            }
            // fix21：**两列布局里的半透明白「信息卡」不是装饰条，也不是不透明白卡。**
            //
            // fix19 日志（移动网络 MobileNetworkSettings）的视图树一次就对上用户描述：
            //   LinearLayout [1200x527]
            //     ├─ LinearLayout#sim_info   [546x341] bg=SmoothContainerDrawable #88FFFFFF alpha=136  (53% 白)
            //     └─ RelativeLayout#extra_info [546x149] bg=SmoothContainerDrawable #9DFFFFFF alpha=157 (62% 白)
            // `extra_info` 就是用户说的「话费信息卡」，546/1200 = 45.5%，高 341 又超过胶囊通道 240 上限，
            // 且 `extra_info` 里带着 `#red_dot` 被 `childCount>0` 判成“真卡片”—— 两条都在门外，所以一直白着。
            //
            // 它俩的共同点：**SmoothContainerDrawable + 半透明白**，压在壁纸上，只是一个信息底板，
            // 不需要 53%~62% 的白。处理与胶囊一致（包低 alpha 壳），但判据独立、不放松颜色：
            //  · SmoothContainerDrawable + **有 id**（排除匿名容器，1056x120 那类行是空 id）；
            //  · 宽 ≥ 35% 屏宽、高 100~420（两列卡片量级：341 / 149）；
            //  · 采样是半透明白，或采样失效（MIUIX 自绘常回不透明黑）才按类型认定。
            val infoId = resourceEntryName(activity, view.id)
            val infoCard = view is ViewGroup && bgClsName.contains("smoothcontainer") &&
                infoId.isNotEmpty() &&
                view.width >= (screenW * 0.35f).toInt() && view.height in 100..420
            if (infoCard) {
                val c0 = sampleDrawableColor(bg)
                val a0 = if (c0 == null) -1 else Color.alpha(c0)
                val nearWhite0 = c0 != null && run {
                    val r0 = Color.red(c0)
                    val g0 = Color.green(c0)
                    val b0 = Color.blue(c0)
                    maxOf(r0, g0, b0) - minOf(r0, g0, b0) <= 14 && minOf(r0, g0, b0) >= 190
                }
                val okSample = c0 != null && (
                    (a0 in 40..250 && nearWhite0) ||
                        // fix21b：**采样常把半透明白弄成不透明纯白。**
                        // cand 行 700 次全是 `c=#FFFFFFFF`，而视图树里 extra_info 是 `#9DFFFFFF`(62%)。
                        // 不透明纯白本身就是「白底板」的铁证，不该当落选理由。
                        (a0 >= 250 && nearWhite0)
                    )
                val brokenSample = c0 == null || run {
                    val mx0 = maxOf(Color.red(c0), Color.green(c0), Color.blue(c0))
                    Color.alpha(c0) >= 250 && mx0 <= 40
                }
                if (okSample || brokenSample) {
                    BackgroundApplier.pillHitCount++
                    BackgroundApplier.whiteRowWrapCount++
                    synchronized(BackgroundApplier.pillHitLog) {
                        if (BackgroundApplier.pillHitLog.size >= 16) {
                            BackgroundApplier.pillHitLog.removeAt(0)
                        }
                        BackgroundApplier.pillHitLog.add(
                            "card:" + view.javaClass.name.substringAfterLast('.') + '#' + infoId +
                                "[${view.width}x${view.height}] a=$a0 " +
                                (if (okSample) "sampled" else "byType"))
                    }
                    // 幂等：已经是我们的壳就不再套第二层（宿主换背景时会回到原 drawable，
                    // 下一帧再进来重新包 —— 与 fix19 对 SIM 条的处理同一思路）。
                    if (view.background !is AlphaForegroundDrawable) {
                        view.background = AlphaForegroundDrawable(bg, SETTINGS_ROW_BG_LAYER_ALPHA)
                        view.invalidate()
                    }
                    return true
                }
            }
            if (view.height < 60 || view.height > 240) {
                return pillMiss(view, "height ${view.height}")
            }
            // 有子 View 的容器不是装饰条：真卡片里装着图标和文字，装饰条是空的。
            if (view is ViewGroup && view.childCount > 0) {
                return pillMiss(view, "children ${view.childCount}")
            }
            BackgroundApplier.pillTriedCount++
            val color = sampleDrawableColor(bg)
            val translucentWhite = color != null && run {
                val alpha = Color.alpha(color)
                if (alpha < 40 || alpha > 250) return@run false
                val r = Color.red(color)
                val g = Color.green(color)
                val b = Color.blue(color)
                maxOf(r, g, b) - minOf(r, g, b) <= 14 && minOf(r, g, b) >= 200
            }
            val bgName = bg.javaClass.name.lowercase()
            val knownDecorType = bgName.contains("gradientdrawable") ||
                bgName.contains("smoothcontainer")
            // fix14：**`pillHit=0` 的真因找到了 —— 采样不是返回 null，而是返回不透明白/黑。**
            //
            // fix13 日志（18:10）实测：`pillTest` 有 73+ 次（几何门槛全过），`pillHit` 恒为 0，
            // 而这两处明明就是半透明白装饰条：
            //  · `Button#find_more_theme [1004x149] bg=GradientDrawable #C0FFFFFF alpha=192`
            //  · `RatioSimImageView#sim1 [516x96] bg=SmoothContainerDrawable #6BFFFFFF alpha=107`
            // fix13 的兜底写的是 `color == null`，但 MIUIX 这类 drawable 画进采样位图得到的是
            // **不透明的黑 `#FF000000`**（与 CardDrawable 同一现象），不是 null ——
            // 于是 `alpha 40~250` 不成立、`color == null` 也不成立，两条路同时断，一次都不命中。
            // 现在把「不透明白 + 不透明白黑色」一并视为采样失效，再交给 drawable 类型兜底。
            val samplingBroken = color == null || run {
                val alpha = Color.alpha(color)
                val maxc = maxOf(Color.red(color), Color.green(color), Color.blue(color))
                val minc = minOf(Color.red(color), Color.green(color), Color.blue(color))
                // fix15：**采样同样会给「不透明的白」。**
                // fix14 日志（移动网络）实测：`pillTest=11 pillHit=0`，SIM 能力条仍在，
                // 说明 `SmoothContainerDrawable #6BFFFFFF` 采样回来的是不透明色而不是 42% 白：
                // 要么全黑 `#FF000000`（fix14 已覆盖），要么被 fill 成全白 `#FFFFFFFF`
                // —— 后者 alpha=255 进不了 40~250、maxc=255 又进不了 <=40，两条路再次同时断。
                // 装饰条类型的 drawable 采不到真实半透明色是已知现象（CardDrawable 同源），
                // 所以「不透明黑 / 不透明白」一律判为采样失效，交给类型兜底。
                alpha >= 250 && (maxc <= 40 || minc >= 200)
            }
            if (!translucentWhite && !(samplingBroken && knownDecorType)) {
                return pillMiss(view, "color ${if (color == null) "null" else String.format("#%08X", color)} $bgName")
            }
            // fix19：**SIM 能力条这条支路要前置到“记账”之前。**
            //
            // fix18 是把它写在最后：先在 `bgWrappedViews` 里登记、再加计数，然后才摘底。
            // 后果是第二次进来就被开头的 `bgWrappedViews.contains(view)` 挡回去，
            // 宿主动一下状态就白回来（日志逐帧比对：`no_default` 真 null，`sim1` 底一直在）。
            // 现在改成：登记到 `clearedPillViews`，不碰 `bgWrappedViews`，每次都重摘。
            if (narrowDecorPill) {
                val alpha0 = if (color != null) Color.alpha(color) else -1
                synchronized(BackgroundApplier.pillHitLog) {
                    if (BackgroundApplier.pillHitLog.size >= 16) BackgroundApplier.pillHitLog.removeAt(0)
                    BackgroundApplier.pillHitLog.add(
                        "pill:" + view.javaClass.name.substringAfterLast('.') +
                            '#' + resourceEntryName(activity, view.id) +
                            "[${view.width}x${view.height}] a=$alpha0 " +
                            (if (translucentWhite) "" else "byType ") + "CLEAR")
                }
                clearedPillViews.add(view)
                BackgroundApplier.whiteRowWrapCount++
                BackgroundApplier.pillHitCount++
                clear(view)
                view.invalidate()
                return true
            }
            bgWrappedViews.add(view)
            bgWrappedOriginals.add(bg)
            BackgroundApplier.whiteRowWrapCount++
            BackgroundApplier.pillHitCount++
            val alpha = if (color != null) Color.alpha(color) else -1
            // fix18：**命中记录单独存，不只写 rowWrapLog。**
            // rowWrapLog 超 900 字就 setLength(0)，候选行会把命中行冲掉（fix16 就是这样：
            // `pillTest=1 pillHit=1` 确实命中过，但 rowBg= 里一个 `pill:` 都没有）。
            val hit = "pill:" + view.javaClass.name.substringAfterLast('.') +
                '#' + resourceEntryName(activity, view.id) +
                "[${view.width}x${view.height}] a=$alpha" +
                (if (translucentWhite) "" else " byType") +
                " bg=" + bg.javaClass.name.substringAfterLast('.')
            synchronized(BackgroundApplier.pillHitLog) {
                if (BackgroundApplier.pillHitLog.size >= 16) BackgroundApplier.pillHitLog.removeAt(0)
                BackgroundApplier.pillHitLog.add(hit)
            }
            view.background = AlphaForegroundDrawable(bg, SETTINGS_PILL_BG_LAYER_ALPHA)
            // fix14：**胶囊本体自己在 onDraw 里又铺一层不透明白。**
            //
            // fix13 日志（移动网络）实测：`RatioSimImageView#sim1 [516x96] bg=#6BFFFFFF(42%白)`，
            // 而它所在的点 [248,1500] 屏幕采样是纯 `#FFFFFFFF` ——
            // 42% 白叠在浅灰底图上最多到 #EA，到不了 FF，说明白是控件自己画的，且盖在我们包壳的 background 之上。
            // 只挂厂商子类（RatioSimImageView）自己的 onDraw，不碰 android.widget.ImageView：
            // 后者是全进程每帧的共用方法，1 核机器上代价不可接受。
            // fix18：**这条实测没挂上。** fix16 日志里 `OWN:` 登记为空——
            // RatioSimImageView 的继承链（含 androidx）上一层都没自己声明 onDraw，
            // 函数返回 false 且不报错，于是这条通道一直在空转。
            // 现在把结果写进命中记录，下份日志能直接看出是“没挂上”还是“挂了没用”。
            if (knownDecorType) {
                val ok = SelfDrawnSurfaceSuppressor.suppressOwnDrawOnly(view)
                synchronized(BackgroundApplier.pillHitLog) {
                    if (BackgroundApplier.pillHitLog.size >= 16) BackgroundApplier.pillHitLog.removeAt(0)
                    BackgroundApplier.pillHitLog.add("own=" + if (ok) "ok" else "MISS")
                }
            }
            return true
        }

        /**
         * fix15：**胶囊通道的落选原因必须写进日志。**
         *
         * 两版日志（fix13/fix14）都只有 `pillTest=N pillHit=0` 这一个数字，
         * 再加一轮代码改动去猜「到底是宽度、高度、子 View 还是采样色」——
         * 每猜一轮就是一次出包 + 一次装机 + 一份日志。
         * 这里把落选原因连同类名、尺寸一起记下来，下一步直接看日志定位。
         */
        private fun pillMiss(view: View, reason: String): Boolean {
            BackgroundApplier.pillMissCount++
            BackgroundApplier.lastPillMiss = view.javaClass.name.substringAfterLast('.') +
                "[${view.width}x${view.height}] " + reason
            return false
        }

        /** fix9：供 onSettingsViewBackgroundChanged 调用 —— RecyclerView 重绑时立即降透明。 */
        fun wrapRowSurface(activity: Activity, view: View) {
            adaptSettingsOpaqueRowSurface(activity, view)
        }

        // MIUIX 已知的「不透明白卡片容器」：采样不可靠，直接按名字认定。
        private val KNOWN_WHITE_CARD_IDS = setOf(
            "view_corner",
            "view_high_light_root",
            "recommendlayout",
            "line_layout",
            "l_highlight",
            "cardview",
            "view_card",
            "card_container",
        )

        private fun restoreSettingsRowBackgrounds() {
            for (i in bgWrappedViews.indices) {
                try {
                    bgWrappedViews[i].background = bgWrappedOriginals[i]
                } catch (_: Throwable) {
                }
            }
            bgWrappedViews.clear()
            bgWrappedOriginals.clear()
        }

        private fun adaptSettingsCardSurface(activity: Activity, view: View) {
            val fg = view.foreground ?: return
            if (!isLightMode(activity)) return
            try {
                // 上一版遗留的包裹层：遇到就还原成原 drawable 再继续摘除，
                // 避免叠加两层包装（也可能来自同进程里被其它路径包过）。
                val wrapped = fg as? AlphaForegroundDrawable
                if (wrapped != null) {
                    view.setAdditionalInstanceField(SETTINGS_CARD_ORIGINAL, wrapped.inner)
                    if (!cardSurfaces.contains(view)) cardSurfaces.add(view)
                    view.foreground = null
                    cardAdaptCount++
                    return
                }
                // fix5：**CardDrawable 与 CardStateDrawable 同族**（安全中心卡片底板用前者），
                // 原来只认 CardStateDrawable，导致 `fg=CardDrawable` 的整排卡片一条都没摘掉。
                // 这与 diag34 在 adaptSettingsOpaqueRowSurface 里已经写下的结论一致：
                // 「MIUIX 自绘底板（CardDrawable / CardStateDrawable）直接按类型认定，不信采样」。
                val cardLike = fg.javaClass.name.lowercase().let {
                    it.contains("cardstatedrawable") || it.contains("carddrawable")
                }
                if (!cardLike) return
                // diag13：直接把卡片底板摘掉，不再尝试「把它变淡」。
                //  · setAlpha —— MIUIX 自绘 drawable 不实现，空转；
                //  · PorterDuffColorFilter(SRC_ATOP) —— 公式是「结果 alpha = 目标 alpha」，
                //    卡片本来 255，叠再浅的白也还是 255；
                //  · saveLayerAlpha 包裹 —— 理论有效，但只包到窗口期内已 inflate 的项，
                //    列表项后来才建出来，压根没轮到。
                //
                // 摘掉 foreground 后这层无论内部怎么混合都不再绘制，白必然消失。
                // 代价：按下态高亮一起没了；文字颜色由 TextColorOverride 负责，不受影响。
                // fix9 回退说明：试过「不摘 fg、只降透明度以保留卡片轮廓」，但那条改动会
                // 同时作用在已经修好的所有设置页上（用户 15:37 明确「大部分设置页都 OK 了」），
                // 风险大于收益，先退回已验证的「摘除底板」。控制消失类问题另行取证。
                if (!cardSurfaces.contains(view)) {
                    view.setAdditionalInstanceField(SETTINGS_CARD_ORIGINAL, fg)
                    cardSurfaces.add(view)
                }
                view.foreground = null
                cardAdaptCount++
            } catch (_: Throwable) {
            }
        }

        private fun restoreSettingsCards() {
            for (view in cardSurfaces) {
                try {
                    val original = view.getAdditionalInstanceField(SETTINGS_CARD_ORIGINAL) as? Drawable
                    if (original != null) view.foreground = original
                    view.removeAdditionalInstanceField(SETTINGS_CARD_ORIGINAL)
                } catch (_: Throwable) {
                }
            }
            cardSurfaces.clear()
        }

        private fun isSettingsTransparentSurface(
            activity: Activity,
            view: View,
            root: View,
            idName: String,
        ): Boolean {
            val bg = view.background ?: return false
            if (containsAny(idName, "card", "button", "switch", "checkbox", "icon",
                    "avatar", "image", "banner", "chip", "badge", "thumb", "track", "seek")) {
                return false
            }
            val cls = view.javaClass.name.lowercase()
            if (containsAny(cls, "cardview", "button", "switch", "checkbox", "seekbar",
                    "sliding", "edittext")) return false
            if (view is ImageView) return false
            val rootWidth = maxOf(root.width, activity.resources.displayMetrics.widthPixels)
            val rootHeight = maxOf(root.height, activity.resources.displayMetrics.heightPixels)
            if (view.width < (rootWidth * 0.94f).toInt()) return false
            if (view.height < (rootHeight * 0.15f).toInt()) return false
            return isOpaqueNeutralColorDrawable(bg)
        }

        private fun isPageImage(activity: Activity, view: ImageView, root: View): Boolean {
            if (view.drawable == null) return false
            val width = maxOf(root.width, activity.resources.displayMetrics.widthPixels)
            val height = maxOf(root.height, activity.resources.displayMetrics.heightPixels)
            if (view.width < width * 0.72f || view.height < height * 0.32f) return false
            val name = resourceEntryName(activity, view.id)
            return containsAny(name, "background", "wallpaper", "backdrop", "mask", "surface") ||
                (view.width >= width * 0.90f && view.height >= height * 0.62f)
        }

        private fun clearPageImage(view: ImageView) {
            if (!clearedImages.contains(view)) {
                clearedImages.add(view)
                originalImages.add(view.drawable)
            }
            view.setImageDrawable(null)
        }

        private fun isPageSurface(activity: Activity, view: View, root: View, depth: Int): Boolean {
            if (view === root) return true
            val bg = view.background ?: return false
            val rootWidth = maxOf(root.width, activity.resources.displayMetrics.widthPixels)
            val rootHeight = maxOf(root.height, activity.resources.displayMetrics.heightPixels)
            val width = view.width
            val height = view.height
            val large = width >= (rootWidth * 0.72f).toInt() && height >= (rootHeight * 0.32f).toInt()
            val idName = resourceEntryName(activity, view.id)
            val pkg = activity.packageName

            if ("com.milink.service" == pkg
                && view is ViewGroup
                && width >= (rootWidth * 0.965f).toInt()
                && height >= (rootHeight * 0.05f).toInt()
                && !containsAny(idName, "card", "button", "switch", "checkbox", "icon", "image", "banner")
            ) return true

            if (isCardView(view)) return false
            val externalSettingsPage = BackgroundContract.PACKAGE_PHONE == pkg
                || BackgroundContract.PACKAGE_ACCOUNT == pkg
                || BackgroundContract.PACKAGE_THEME_MANAGER == pkg
                || BackgroundContract.PACKAGE_SECURITY_CENTER == pkg
                || BackgroundContract.PACKAGE_POWER_KEEPER == pkg
                || BackgroundContract.PACKAGE_MI_SETTINGS == pkg
            if (externalSettingsPage
                && view is ViewGroup
                && depth <= 8
                && width >= (rootWidth * 0.94f).toInt()
                && height >= (rootHeight * 0.15f).toInt()
                && !containsAny(idName, "card", "button", "switch", "checkbox", "icon", "image", "banner")
            ) return true

            if (externalSettingsPage
                && width >= (rootWidth * 0.5f).toInt()
                && height >= (rootHeight * 0.05f).toInt()
                && isOpaqueNeutralColorDrawable(bg)
            ) return true

            if (!large) return false

            // A large ImageView with a neutral opaque background is a valid surface;
            // clear only its background, never its image drawable.
            if (view is ImageView) return isOpaqueNeutralColorDrawable(bg)

            val cls = view.javaClass.name.lowercase()
            if (containsAny(idName, "card", "button", "switch", "checkbox", "icon", "avatar", "image", "banner", "header_card")) return false
            if (containsAny(cls, "cardview", "button", "switch", "checkbox")) return false

            if (containsAny(idName,
                    "content", "container", "recycler", "list", "prefs", "preference",
                    "nestedheader", "scroll", "fragment", "root", "main", "area", "panel")) return true
            if (containsAny(cls,
                    "recyclerview", "nestedscrollview", "scrollview", "listview",
                    "coordinatorlayout", "fragmentcontainerview", "viewpager")) return true

            return view is ViewGroup
                && width >= (rootWidth * 0.90f).toInt()
                && height >= (rootHeight * 0.62f).toInt()
        }

        private fun resourceEntryName(activity: Activity, id: Int): String {
            if (id == View.NO_ID || id == 0) return ""
            return try {
                activity.resources.getResourceEntryName(id).lowercase()
            } catch (_: Throwable) {
                ""
            }
        }

        private fun containsAny(value: String?, vararg needles: String): Boolean {
            if (value.isNullOrEmpty()) return false
            for (needle in needles) if (value.contains(needle)) return true
            return false
        }

        // 沿继承链识别 androidx CardView（含各厂商子类，如 com.miui.support.cardview.CardView），
        // 不直接引用 androidx.cardview，避免为一个判断引入编译期依赖。
        private fun isCardView(view: View): Boolean {
            var type: Class<*>? = view.javaClass
            while (type != null) {
                if ("androidx.cardview.widget.CardView" == type.name) return true
                type = type.superclass
            }
            return false
        }

        // Sample a copy so the live drawable bounds are not changed.
        private fun isOpaqueNeutralColorDrawable(bg: Drawable?): Boolean {
            if (bg == null) return false
            if (bg is ColorDrawable) return isOpaqueNeutral(bg.color)
            val state = bg.constantState
            val cached = if (state == null) null else sampledColors[state]
            val color = if (cached != null) cached else {
                val sampled = sampleDrawableColor(bg) ?: return false
                if (state != null) sampledColors[state] = sampled
                sampled
            }
            return isOpaqueNeutral(color)
        }

        private fun sampleDrawableColor(bg: Drawable): Int? {
            return try {
                val copy = (bg.constantState ?: return null).newDrawable().mutate()
                // diag24：原来只画 1x1 位图。MIUIX 的白卡片背景是带大圆角的 drawable，
                // 圆角半径大于画布时整张画布都被切掉，采到的是透明——于是「明明是白色
                // 卡片却判定不是白」，diag23 一条都没改到。改成 64x64 取中心像素，
                // 圆角不会影响到中心；若中心仍透明再回退到 1x1（有些不支持大画布）。
                val color = renderSamplePixel(copy, 64) ?: renderSamplePixel(copy, 1)
                color
            } catch (_: Throwable) {
                null
            }
        }

        private fun renderSamplePixel(drawable: Drawable, size: Int): Int? {
            return try {
                val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                drawable.setBounds(0, 0, size, size)
                drawable.draw(Canvas(bmp))
                val color = bmp.getPixel(size / 2, size / 2)
                bmp.recycle()
                if (Color.alpha(color) == 0) null else color
            } catch (_: Throwable) {
                null
            }
        }

        private fun isOpaqueNeutral(color: Int): Boolean {
            if (Color.alpha(color) != 255) return false
            val r = Color.red(color)
            val g = Color.green(color)
            val b = Color.blue(color)
            val max = maxOf(r, maxOf(g, b))
            val min = minOf(r, minOf(g, b))
            return max - min <= 24
        }
    }

    private class ActionBarSurface(val view: View, val primaryBackground: Drawable?)
    private class DeviceSession(
        val backgroundView: View,
        val originalVisibility: Int,
        val media: BackgroundMediaView,
    ) {
        val clearedViews = ArrayList<View>()
        val clearedOriginal = ArrayList<Drawable>()
        val cardViews = ArrayList<View>()
        val cardOriginal = ArrayList<Drawable>()
        var observedRoot: View? = null
        var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
        var lastScanAt = 0L
    }
}
