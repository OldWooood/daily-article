plugins {
    // 版本统一在 gradle/libs.versions.toml 维护，避免根构建与版本目录漂移
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
