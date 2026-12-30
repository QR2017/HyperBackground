<div align="center">

<img src="docs/icon.png" width="180" alt="HyperBackground" />

# HyperBackground

### 为 HyperOS 的系统设置换一张自己的底图

[![release](https://img.shields.io/github/v/release/QR2017/HyperBackground?label=release&color=blue)](https://github.com/QR2017/HyperBackground/releases)
[![downloads](https://img.shields.io/github/downloads/QR2017/HyperBackground/total?label=downloads&color=brightgreen)](https://github.com/QR2017/HyperBackground/releases)
[![license](https://img.shields.io/badge/license-MIT-orange)](LICENSE)
![Platform](https://img.shields.io/badge/Platform-Android-3DDC84?logo=android&logoColor=white)
![Framework](https://img.shields.io/badge/Framework-LSPosed-8A2BE2)
![ROM](https://img.shields.io/badge/ROM-HyperOS-orange)

</div>

---

一个 LSPosed 模块：给 HyperOS 的设置页和相关系统应用铺上你自己的背景图，顺便把那些挡住背景的白色/灰色底板清掉。

> 当前版本：**1.4.8**（正式版）
>
> 包名：`com.ciallo.hyperbackground`
>
> 最低系统：**Android 13 / API 33**
>
> 开发基线：**HyperOS 4 / Android 17**
>
> 配置界面：Kotlin + Jetpack Compose + Miuix KMP
>
> Hook 框架：LibXposed API 102

## 这个分支在做什么

这个仓库专门解决一件事：**浅色模式下背景看不见**。

原项目在深色模式下效果很好，但系统切到浅色后，很多页面会盖上一层不透明或半透明的白色底板——设置分组、列表行、胶囊状信息条、各种卡片——背景图直接被糊掉。这个分支的工作就是把这些遮挡层逐页、逐控件地找出来，要么摘掉，要么改造成半透明，让背景透上来。

已处理过的页面类型包括：设置主页、移动网络、声音与触感、隐私与安全、应用设置、主题壁纸、手机管家、省电管理、小米账号、设备互联等。判断依据不是包名硬编码，而是运行时读真实视图树的背景与层级。

处理原则：

- **只处理中性白/灰底板**，彩色控件、图标、开关一律保留。
- **不动系统原生控件的行为**，只改绘制与透明度。
- 登录、授权、锁屏凭据、支付、拨号、紧急呼叫、浮动窗口**完全不碰**。
- 宿主会反复 `setBackground` 刷回来，所以摘底操作是幂等的，每帧都检查。

## 功能

### 背景通道

- 设置主页、我的设备、全局背景、通讯录与拨号、短信，五套独立通道，互不干扰。
- 「我的设备」支持静态图、GIF、动态 WebP、MP4、WebM，也能一键恢复系统原生动态背景。
- 每条通道独立调节透明度、模糊开关、模糊强度、亮度。

### 通讯录与拨号

- 独立背景，只作用于拨号盘和联系人主界面，详情页/编辑页保持原样。
- 拨号盘可以单独设一张底图，叠加在整页背景上，支持缩放、纵向偏移、四角圆角裁切和键盘面板独立不透明度。

### 自定义「我的设备」

- 三种界面样式：系统默认 / 教程卡 / 鸿蒙卡。
- 可导入机型图、背景图、LOGO，逐项调缩放、偏移、模糊、行间距、对齐和文案。
- 系统默认样式下也能换 LOGO，支持 SVG/XML 高级材质。

### 设备信息覆盖

设置页里显示的手机型号、处理器、内存、电池、屏幕、分辨率、摄像头、系统版本、存储、内核、基带等信息都可以改。**只改设置页的显示，不动任何系统属性。**

### 卡片与材质

- 设置分组卡片支持三种背景模式：自定义颜色、磨砂、柔光玻璃，深浅色分开配置。
- 通知说明卡、蓝牙设备卡、「我的设备」自绘卡片统一走同一套材质。
- 配置支持剪贴板导入导出、一键恢复默认。
- 卡片材质路由可以扩展到 LSPosed 里另外勾选的应用（那些应用只给卡片和弹窗上材质，不加整页背景）。

### 随机背景

- 从图片 API 随机取图，跟手动设置的背景互不覆盖，独立存储，开关一关立刻回到手动图。
- 图片来源支持在线 API（可改地址、选类别）和本地图库（缩略图预览、多选、单个删除）。
- 每个槽位三态：不使用 / 随刷新 / 固定。
- 换图时机：仅手动 / 仅开机 / 手动+开机 / 打开页面时（后台预取，下次进同槽位生效）。
- 每个通道详情页都能「导出当前图片」，存到相册 `Pictures/HyperBackground/`。

### 其它

- Hook 读取记录，用来确认目标进程到底有没有跑到 Hook。
- 背景通道支持 `#RRGGBB` / `#AARRGGBB` 手输颜色、Monet 壁纸取色、12 色预设、HSV 微调。

## 作用域

- `com.android.settings`
- `com.android.contacts`
- `com.android.mms`
- `com.android.phone`
- `com.milink.service`
- `com.xiaomi.account`
- `com.xiaomi.misettings`
- `com.android.thememanager`
- `com.miui.securitycenter`
- `com.miui.securitycore`
- `com.android.deskclock`
- `com.android.fileexplorer`
- `com.android.providers.downloads.ui`
- `com.android.quicksearchbox`
- `com.android.updater`
- `com.android.soundrecorder`
- `com.duokan.phone.remotecontroller`
- `com.miui.aod`
- `com.miui.calculator`
- `com.miui.cloudservice`
- `com.miui.cloudbackup`
- `com.miui.backup`
- `com.miui.huanji`
- `com.miui.misound`
- `com.miui.notes`
- `com.miui.audiomonitor`

普通设置二级页走全局背景；设置主页、我的设备、通讯录与拨号、短信各走独立通道。跨包作用域只处理已识别的全屏设置页面，敏感或临时窗口保持系统原样。

## 已知限制

**HyperOS 桌面二级设置页背景无效。** 这部分界面由 Flutter/Rust 自绘，不是 Android 原生 View 树，模块的 View 注入对它没有着力点。同页里的桌面包（`com.miui.home`）只能处理其中仍由 View 渲染的部分，Flutter 画出来的那块改不动。

## 安装

1. 去 [Releases](https://github.com/QR2017/HyperBackground/releases) 下载 APK。
2. 安装后在 LSPosed 里启用模块。
3. 勾选需要的作用域，然后结束对应应用进程（或重启手机）。
4. 打开模块选图、调透明度/模糊。

## 签名

Release APK 由 GitHub Actions 使用 Secrets 注入的私有 PKCS#12 密钥签名，私钥和密码不进仓库。

证书 SHA-256：

`A1:75:5A:BE:D4:13:5A:38:17:B0:D8:76:0F:40:BE:A5:D3:B7:00:1B:08:A8:29:EA:1D:3C:DA:90:FB:D4:4F:4B`

本分支签名与原项目不兼容，首次安装需要先卸载原版。

## 从源码构建

- Java 17 / Android SDK 37 / Build Tools 36.0.0
- Gradle 9.7.0 / AGP 9.3.1 / Kotlin 2.4.10
- Compose BOM 2026.08.00 / Miuix KMP 0.9.3

需要提供：`HYPERBG_KEYSTORE_PATH`、`HYPERBG_KEYSTORE_PASSWORD`、`HYPERBG_KEY_ALIAS`、`HYPERBG_KEY_PASSWORD`，然后跑 `./build.sh`，产物在 `dist/`。

日常构建走 GitHub Actions，`.github/workflows/build.yml` 会自动出包并发 Release。

## 参考与来源

本项目基于 **[Solomonstery/HyperBackground](https://github.com/Solomonstery/HyperBackground)** 二次开发，原项目采用 MIT 协议。

本分支的改动集中在浅色模式遮挡层处理、日志诊断体系和若干页面的适配，UI 框架与大部分功能设计沿用原项目。原始版权归原作者及贡献者所有，详见 [LICENSE](LICENSE)。

原项目地址：https://github.com/Solomonstery/HyperBackground

## License

MIT，见 [LICENSE](LICENSE)。
