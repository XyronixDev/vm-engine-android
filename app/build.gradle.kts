import java.util.Properties
import java.io.FileInputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "app.nestbox"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.xyronixdev.vmengine"
        minSdk = 29
        // 28: legacy storage for the shared folder (/sdcard/Nestbox) and boot logs, and the engine may
        // run guest programs from app storage, which Android blocks for apps targeting 29+.
        targetSdk = 28
        versionCode = 20
        versionName = "1.5.2"
        ndk { abiFilters += "arm64-v8a" }
        // ./gradlew assembleDebug -Pstats: measurement build, with a tawcroot built by
        // EXTRA_CFLAGS="-DTAWCROOT_STATS -DTAWCROOT_FASTPATH=1" scripts/build_tawcroot.sh
        val stats = project.hasProperty("stats")
        buildConfigField("boolean", "TAWC_STATS", stats.toString())
        if (stats) versionNameSuffix = "-stats"
    }

    signingConfigs {
        create("release") {
            val propsFile = rootProject.file("../vmengine-signing.properties")
            if (propsFile.exists()) {
                val props = Properties()
                FileInputStream(propsFile).use { props.load(it) }
                storeFile = file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        // Engine programs (libvine_helper.so, libloader.so…) are executed, so they must be real files on disk.
        jniLibs { useLegacyPackaging = true }
    }
    lint {
        // targetSdk 28 is deliberate (see defaultConfig).
        disable += "ExpiredTargetSdkVersion"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.kotlinx.serialization.json)
    // In-app wireless debugging pairing (Xiaomi setup › Background process limit)
    implementation(libs.libadb.android)
    implementation(libs.sun.security.android)
    implementation(libs.conscrypt.android)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test:2.0.21")
}
