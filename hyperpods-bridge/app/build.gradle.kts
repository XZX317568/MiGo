import java.util.Properties
import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("kotlin-parcelize")
}

// BUILD_MARK 是项目里「构建标记」的唯一来源（FeatureUiInjector.kt），这里把它解析出来写进 debug 的 versionName，
// 于是「设备上装的是哪一版」可以直接用 `adb shell dumpsys package` 看出，不必靠 SHA256 去区分一堆字节数相同的 APK。
// 注：这是在配置期读源文件，属于未声明的构建输入 —— 本工程未开启 configuration cache，故无影响；
// 若以后开启，需改成 providers.fileContents(...)。
val buildMark: String = run {
    val src = file("src/main/java/me/hyperpods/bridge/xposed/FeatureUiInjector.kt")
    val m = Regex("""BUILD_MARK\s*=\s*"([^"]+)"""").find(src.readText())
    m?.groupValues?.get(1) ?: error(
        "BUILD_MARK 解析失败：在 ${src.path} 里找不到 BUILD_MARK = \"…\"。"
            + "构建标记是「设备上装的是哪一版」的唯一来源（OI-B2），不允许静默退化成 unknown。"
    )
}

val unsignedRelease = providers.gradleProperty("hpUnsignedRelease")
    .map { it.toBooleanStrict() }.orElse(false).get()
val keystoreProps = Properties().apply {
    if (!unsignedRelease) {
        val f = rootProject.file("keystore.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
}
val hasReleaseKeystore = keystoreProps.getProperty("storeFile") != null

// Public archives keep this marker so a source rebuild cannot accidentally re-enable private art.
val publicArtwork = providers.gradleProperty("hpPublicAssets")
    .map { it.toBooleanStrict() }.orElse(rootProject.file("PUBLIC_SOURCE").exists()).get()
val publicPolicyFile = rootProject.file("tools/public-artwork-policy.json")
@Suppress("UNCHECKED_CAST")
val publicPolicy = JsonSlurper().parse(publicPolicyFile) as Map<String, Any>
@Suppress("UNCHECKED_CAST")
val publicReplacements = publicPolicy["resourceReplacements"] as Map<String, String>
val publicRes = layout.buildDirectory.dir("generated/publicArtwork/res")
val publicAssets = layout.buildDirectory.dir("generated/publicArtwork/assets")
val preparePublicResources = tasks.register<Sync>("preparePublicResources") {
    inputs.file(publicPolicyFile)
    inputs.files(fileTree("src/main/res")) // Includes removed/replaced names, not only retained bytes.
    from("src/main/res") {
        exclude { !it.isDirectory && publicReplacements.containsKey(it.file.nameWithoutExtension) }
    }
    into(publicRes)
    doLast {
        file("src/main/res").walkTopDown().filter { it.isFile }.forEach { original ->
            val drawable = publicReplacements[original.nameWithoutExtension] ?: return@forEach
            val relative = original.relativeTo(file("src/main/res"))
            val target = publicRes.get().file(relative.parent + "/" + original.nameWithoutExtension + ".xml").asFile
            target.parentFile.mkdirs()
            val drawableReference = when (drawable) {
                "hp_public_mode_off", "hp_public_transparency", "hp_public_adaptive", "hp_public_adaptive_on", "hp_public_anc" -> "@drawable/$drawable"
                "ic_menu_manage", "ic_lock_silent_mode", "ic_lock_silent_mode_off" -> "@android:drawable/$drawable"
                else -> error("Unexpected drawable in public policy: $drawable")
            }
            target.writeText("""<?xml version="1.0" encoding="utf-8"?>
<inset xmlns:android="http://schemas.android.com/apk/res/android" android:drawable="$drawableReference" />
""")
        }
        check(publicRes.get().asFile.walkTopDown().none { it.isFile &&
            it.extension.lowercase() in setOf("png", "jpg", "jpeg", "webp") }) {
            "A new raster resource needs an explicit public artwork policy before release."
        }
    }
}
val preparePublicAssets = tasks.register<Sync>("preparePublicAssets") {
    inputs.file(publicPolicyFile)
    from("src/main/assets") { exclude("widgetpatch/**") }
    into(publicAssets)
    doLast { publicAssets.get().file("public-artwork.json").asFile.writeText(publicPolicyFile.readText()) }
}
val includeWechatNative = providers.gradleProperty("hpIncludeWechatNative")
    .map { it.toBooleanStrict() }
    .orElse(file("src/main/cpp/wechat_owned/CMakeLists.txt").isFile && !rootProject.file("PUBLIC_SOURCE").exists())
    .get()
// A direct assembleRelease must obey the same rule as release.ps1.
val artworkProject = project
gradle.taskGraph.whenReady {
    val hasReleaseTask = allTasks.any {
        it.project == artworkProject && it.name.contains("Release") &&
            !it.name.contains("Clean", ignoreCase = true)
    }
    check(publicArtwork || !hasReleaseTask) {
        "Release requires -PhpPublicAssets=true. Private artwork is only available in local debug builds."
    }
    check(!includeWechatNative || !hasReleaseTask) {
        "Release requires -PhpIncludeWechatNative=false. Private WeChat native bridge is excluded from public releases."
    }
}

android {
    namespace = "me.hyperpods.bridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "me.hyperpods.bridge"
        buildConfigField("boolean", "PUBLIC_ARTWORK", publicArtwork.toString())
        // 线协议探针（files/probe.cmd 往耳机发任意帧）只在显式 -Pwiretap=true 时编进调试包；
        // 交付给用户的 debug 包不能默认带这个入口。
        buildConfigField("boolean", "WIRETAP", project.hasProperty("wiretap").toString())
        minSdk = 29
        targetSdk = 35
        // Strip ~84 unused AppCompat/Material locale tables from resources.arsc; keep zh/en families only.
        resourceConfigurations += listOf("zh", "zh-rCN", "zh-rTW", "zh-rHK", "en")
        // 发布时用 -PhpVersionCode / -PhpVersionName 覆盖（tools\release.ps1 会传）
        versionCode = (project.findProperty("hpVersionCode") as String?)?.toIntOrNull() ?: 1
        versionName = (project.findProperty("hpVersionName") as String?) ?: "0.2.0"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        if (!project.hasProperty("hpUiPreview")) externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += "-DANDROID_STL=c++_static"
                arguments += "-DHP_INCLUDE_WECHAT_NATIVE=${if (includeWechatNative) "ON" else "OFF"}"
            }
        }
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // ⚠️ 这两个开关**故意保持关闭**：本模块靠 LSPosed 在运行时按类名/方法名找目标
            // （AncController / MiuiAirpodsFragment / AirCoreManager…），R8 收缩或改名会静默失效，
            // 而那类失效在真机上只表现为「功能没反应」，很难归因。要开必须先把 keep 规则与真机回归补齐。
            isMinifyEnabled = false
            isShrinkResources = false
            isDebuggable = false
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = if (project.hasProperty("hpUiPreview")) ".preview" else ".debug"
            // debug 包带构建标记，方便 `dumpsys package` 直接读出「现在跑的是哪一版」
            versionNameSuffix = "+$buildMark-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf(
            "-opt-in=kotlin.ExperimentalStdlibApi",
            "-opt-in=kotlin.io.encoding.ExperimentalEncodingApi"
        )
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    // 工程无 androidTest / Robolectric（只有 junit），单测里触碰 android.* 的调用原先会直接抛
    // "Method … not mocked"。打开 returnDefaultValues 后这些调用返回默认值，使「协议解析边界」这类
    // 纯数据路径能在 JVM 单测里被真正断言（见 defects/verify.md §2 的最小可测化建议）。
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.jvmArgs("-Dfile.encoding=UTF-8")
            if (project.hasProperty("hpUiRender")) {
                it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
            }
        }
        if (project.hasProperty("hpUiRender")) {
            unitTests.isIncludeAndroidResources = true
        }
    }

    if (publicArtwork) {
        sourceSets.getByName("main").res.setSrcDirs(listOf(publicRes))
        sourceSets.getByName("main").assets.setSrcDirs(listOf(publicAssets))
    }

    // Opt-in host-side rendering exercises the real shared widget without a phone/Bluetooth.
    if (project.hasProperty("hpUiRender")) {
        sourceSets.getByName("test").java.srcDir("src/renderTest/java")
        // ROM vector fixtures are only packaged for offline render tests, never delivery.
        sourceSets.getByName("debug").res.srcDir("src/renderTest/res")
        // Reuse the recording Xposed boundary, never the replay harness's android.* stubs.
        sourceSets.getByName("test").java.srcDir(rootProject.file("tools/state-regression/de"))
    }

    // lint 本来就不是默认的构建门；这里显式声明"error 必须拦住"（warning 不拦，避免 186 条刷屏阻塞）。
    // 接入位置在 tools/verify.ps1（-SkipLint 可逃生）。
    lint {
        abortOnError = true
        warningsAsErrors = false
        // Preview intentionally removes host services and notification permissions from its
        // manifest; avoid static false positives from those unreachable production code paths.
        if (project.hasProperty("hpUiPreview")) {
            disable += setOf("ForegroundServiceType", "NotificationPermission")
        }
    }

    // LibrePods-derived L2CAP hook (optional until NDK is available)
    if (project.hasProperty("hpUiPreview")) {
        sourceSets.getByName("debug") {
            java.srcDir("src/preview/java")
            res.srcDir("src/preview/res")
            res.srcDir("src/renderTest/res")
            // Local-only preview artwork lives under build/ so it never enters source control.
            if (!publicArtwork) res.srcDir(layout.buildDirectory.dir("previewArtwork/res"))
            manifest.srcFile("src/preview/AndroidManifest.xml")
        }
        if (project.hasProperty("hpUiRender")) sourceSets.getByName("test").java.srcDir("src/previewTest/java")
        val previewAssets = layout.buildDirectory.dir("generated/isolatedPreview/assets")
        val preparePreviewAssets = tasks.register<Sync>("preparePreviewAssets") {
            from("src/main/assets") { exclude("xposed_init", "native_init.list") }
            into(previewAssets)
        }
        sourceSets.getByName("main").assets.setSrcDirs(listOf(previewAssets))
        tasks.named("preBuild") { dependsOn(preparePreviewAssets) }
        packaging.resources.excludes += "META-INF/xposed/**"
    }
    if (!project.hasProperty("hpUiPreview")) externalNativeBuild {
        cmake {
                path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    ndkVersion = "27.0.12077973"
}

if (publicArtwork) tasks.named("preBuild") {
    dependsOn(preparePublicResources, preparePublicAssets)
}

dependencies {
    // Classic Xposed (Settings inject helpers) — provided at runtime by LSPosed
    compileOnly("de.robv.android.xposed:api:82")
    compileOnly("de.robv.android.xposed:api:82:sources")
    // Modern libxposed (META-INF/xposed + native_init.list)
    compileOnly("io.github.libxposed:api:101.0.0")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    testImplementation("junit:junit:4.13.2")
    if (project.hasProperty("hpUiRender")) {
        // Only Robolectric render tests instantiate androidx.preference (needs AAR R.class generation);
        // production delivery builds do not pass -PhpUiRender, so the APK omits preference-ktx completely.
        implementation("androidx.preference:preference-ktx:1.2.1")
        testImplementation("org.robolectric:robolectric:4.14.1")
    }
}
