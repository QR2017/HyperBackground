plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ## 签名（本 fork 决策）
//
// 签名库随仓库一起走：`signing/hyperbackground-release.p12`，密码写在这里。
// 与 game 仓库同一套取舍：
//   - 用 GitHub Secrets 需要 admin 权限的 token 才能创建，CI 里只有 GITHUB_TOKEN（读不到 Secrets 管理接口），
//     每次手工去网页配一遍，迟早会漏配、然后构建悄悄退回 debug 签名（diag1~diag5 就是这么来的，
//     每包证书都不同，用户每次都得卸载重装、配置全丢）；
//   - 仓库本来就是自己的，能读代码的人本来就能改代码，签名库只是同一权限级别；
//   - 代价是仓库里有一把可签名的私钥，**不要把这个 fork 变成公开协作仓库**。
//
// **换掉这个文件 = 换 App 身份**：Android 只允许同签名的包覆盖安装。
// 该文件一旦发过包就不能再动，否则所有用户必须卸载重装且数据全丢。
val forkKeystore = file("../signing/hyperbackground-release.p12")
val releaseSigningReady = forkKeystore.isFile
val releaseRequested = gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) }

if (releaseRequested && !releaseSigningReady) {
    error("Missing signing/hyperbackground-release.p12 — 仓库内签名库缺失，构建终止")
}

android {
    namespace = "com.ciallo.hyperbackground"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.ciallo.hyperbackground"
        minSdk = 33
        targetSdk = 35
        versionCode = 95
        versionName = "1.4.6-diag6"
        resourceConfigurations += listOf("en", "zh-rCN")
        // 本 fork：浅色遮挡诊断开关。诊断包开 true，修复验证通过后设为 false 即可下线追踪代码。
        buildConfigField("boolean", "DIAG_TRACE", "true")
    }

    buildFeatures {
        compose = true
        buildConfig = true
        resValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        if (releaseSigningReady) {
            create("release") {
                storeFile = forkKeystore
                storeType = "PKCS12"
                storePassword = "hbDI54A24F7B4T423QAYBHZK"
                keyAlias = "hyperbg"
                keyPassword = "hbDI54A24F7B4T423QAYBHZK"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        create("releaseFast") {
            initWith(getByName("release"))
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    packaging {
        resources.excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*")
    }
}

// 构建前把仓库根目录的 CHANGELOG.md 同步进 assets，作为“本次版本说明”卡片的唯一数据源。
// 直接写入默认 assets 源集目录，避免向 Android SourceSet 传入 Provider。
val syncChangelogAsset by tasks.registering(Copy::class) {
    from(rootProject.file("CHANGELOG.md"))
    into(layout.projectDirectory.dir("src/main/assets"))
}

tasks.named("preBuild") {
    dependsOn(syncChangelogAsset)
}

dependencies {
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.core:core-ktx:1.19.0")

    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.4")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.4")
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:0.9.4")
    implementation("top.yukonga.miuix.kmp:miuix-icons-android:0.9.4")

    implementation("org.luckypray:dexkit:2.3.0")

    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("io.github.libxposed:api:102.0.0")
}
