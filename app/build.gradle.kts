plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ## 签名：密钥不随仓库走，由 CI 从 Secrets 注入
//
// 本 fork 是**公开**仓库，签名库与密码都不入库。
// CI 构建前把 `RELEASE_KEYSTORE_BASE64` 还原成文件，并导出四个环境变量：
//   RELEASE_KEYSTORE_PATH / RELEASE_KEYSTORE_PASSWORD / RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD
// 缺任何一个：release 任务直接报错，**绝不悄悄退回 debug 签名**。
// （diag1~diag5 就是那样退回去的：每包证书都不同，用户每次都得卸载重装、配置全丢。）
//
// **换掉密钥 = 换 App 身份**：Android 只允许同签名覆盖安装，
// 换钥后所有用户必须卸载重装且数据全丢。1.3.6 起本 fork 使用自有证书。
val signingKeystorePath = providers.environmentVariable("RELEASE_KEYSTORE_PATH").orNull
val signingKeystorePassword = providers.environmentVariable("RELEASE_KEYSTORE_PASSWORD").orNull
val signingKeyAlias = providers.environmentVariable("RELEASE_KEY_ALIAS").orNull
val signingKeyPassword = providers.environmentVariable("RELEASE_KEY_PASSWORD").orNull
val signingReady = listOf(signingKeystorePath, signingKeystorePassword, signingKeyAlias, signingKeyPassword)
    .all { !it.isNullOrBlank() }
val releaseBuildRequested = gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) }
if (releaseBuildRequested && !signingReady) {
    error("Release 构建需要 RELEASE_KEYSTORE_PATH / RELEASE_KEYSTORE_PASSWORD / RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD（CI 由 Secrets 注入）")
}

android {
    namespace = "com.ciallo.hyperbackground"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.ciallo.hyperbackground"
        minSdk = 33
        targetSdk = 35
        versionCode = 153
        versionName = "1.4.9-diag-usage"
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
        if (signingReady) {
            create("release") {
                storeFile = file(requireNotNull(signingKeystorePath))
                storeType = "PKCS12"
                storePassword = requireNotNull(signingKeystorePassword)
                keyAlias = requireNotNull(signingKeyAlias)
                keyPassword = requireNotNull(signingKeyPassword)
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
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
