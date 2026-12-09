import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// 读取签名配置文件（key.properties 已被 .gitignore 忽略，不进仓库）。
// 文件存在时四个键缺一不可，立刻明确报错，避免 `as String` 的隐晦崩溃；
// 文件不存在时 release 为未签名构建（仅本地调试用），给出一行警告。
val keystorePropertiesFile = rootProject.file("key.properties")
val keystoreProperties = Properties()
val hasKeystore = keystorePropertiesFile.exists()
if (hasKeystore) {
    keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
    val required = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
    val missing = required.filter { keystoreProperties.getProperty(it).isNullOrBlank() }
    require(missing.isEmpty()) {
        "key.properties 缺少键: ${missing.joinToString()}（位置: ${keystorePropertiesFile.absolutePath}）"
    }
} else {
    logger.warn("未找到 key.properties：release 将生成未签名 APK（仅本地调试）")
}

android {
    namespace = "com.deatrg.dailyarticle"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.deatrg.dailyarticle"
        minSdk = 26
        targetSdk = 37
        versionCode = 9
        versionName = "1.3.0"
    }

    // 签名配置：与作者其它项目共用同一个 keystore
    signingConfigs {
        create("release") {
            if (hasKeystore) {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // debug 也用同一签名，保证同设备上 debug/release 可互相覆盖安装
            if (hasKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    // 纯 Kotlin 应用、无自带 native 库，不再按 ABI 分包：
    // 单个 universal APK 即可，构建产物从 5 份收敛为 1 份。

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
        // 故意项（clearScroll 同步 commit）已在代码处 SuppressLint，这里不再掩盖其余警告
        checkReleaseBuilds = false
    }

    // 单测跑在 JVM 上：SourceChain 里用到的 android.util.Log 等返回默认值，
    // 而不是抛 "Method not mocked"。
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.material3)

    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.jsoup)
    implementation(libs.okhttp)

    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.tooling.preview)
    testImplementation(libs.junit)
    // JVM 单测里 org.json 的 android stub 全返回默认值，引入真实实现才能测编解码/JSON 解析
    testImplementation(libs.org.json)
}
