import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 固定签名：指向仓库外的原 debug keystore（配置在本地的 keystore.properties，已 gitignore），
// 避免不同电脑自动生成不同签名导致手机无法覆盖安装。文件不存在时退回默认 debug 签名。
val fixedKeystorePropsFile = rootProject.file("keystore.properties")
val fixedKeystoreProps = Properties().apply {
    if (fixedKeystorePropsFile.exists()) {
        fixedKeystorePropsFile.inputStream().use { load(it) }
    }
}
val hasFixedKeystore = fixedKeystorePropsFile.exists() &&
    fixedKeystoreProps.getProperty("storeFile")?.isNotBlank() == true

android {
    namespace = "com.rommel.translator"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.rommel.translator"
        minSdk = 26
        targetSdk = 34
        versionCode = 42
        versionName = "0.21.10"
    }

    signingConfigs {
        if (hasFixedKeystore) {
            create("fixedDebug") {
                storeFile = rootProject.file(fixedKeystoreProps.getProperty("storeFile"))
                storePassword = fixedKeystoreProps.getProperty("storePassword")
                keyAlias = fixedKeystoreProps.getProperty("keyAlias")
                keyPassword = fixedKeystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            if (hasFixedKeystore) {
                signingConfig = signingConfigs.getByName("fixedDebug")
            }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        // junrar 里带了重复的签名/元数据文件，排除以免打包冲突
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.SF",
                "META-INF/*.DSA",
                "META-INF/*.RSA"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // 解压引擎：ZIP（含加密/分卷）、7z/tar/gz/bz2/xz、RAR
    implementation("net.lingala.zip4j:zip4j:2.11.5")
    implementation("org.apache.commons:commons-compress:1.26.2")
    // commons-compress 解压 7Z / XZ 需要 XZ for Java
    implementation("org.tukaani:xz:1.10")
    // junrar 8.x 才支持 RAR5
    implementation("com.github.junrar:junrar:8.1.2")

    // 本地 JVM 单元测试（不需要模拟器或真机）
    testImplementation("junit:junit:4.13.2")
}
