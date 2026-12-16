plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
}

tasks.wrapper {
    // 生成 wrapper 时不联网校验 distribution 地址（离线环境也能生成）
    validateDistributionUrl = false
}
