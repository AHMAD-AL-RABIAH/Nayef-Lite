import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.aboutlibraries)
}

android {
    namespace = "com.phoneuse"
    compileSdk = 37
    androidResources { noCompress += "bin" }

    defaultConfig {
        applicationId = "com.nayef.lite"
        testInstrumentationRunner = "com.phoneuse.bench.OfflineNavigationBench"
        minSdk = 30
        targetSdk = 35
        versionCode = 102
        versionName = "1.0.2-nayef-lite"
    }

    // The release key stays outside the repository: in ~/.openphoneuse/keystore.properties on the maintainer's
    // machine, or in RELEASE_* environment variables in the release workflow.
    val releaseKeys = Properties().apply {
        val file = File(System.getProperty("user.home"), ".openphoneuse/keystore.properties")
        if (file.isFile) file.inputStream().use { load(it) }
        mapOf(
            "storeFile" to "RELEASE_STORE_FILE",
            "storePassword" to "RELEASE_STORE_PASSWORD",
            "keyAlias" to "RELEASE_KEY_ALIAS",
            "keyPassword" to "RELEASE_KEY_PASSWORD",
        ).forEach { (key, env) -> System.getenv(env)?.takeIf { it.isNotEmpty() }?.let { setProperty(key, it) } }
    }
    signingConfigs {
        if (releaseKeys.isNotEmpty()) create("release") {
            storeFile = file(releaseKeys.getProperty("storeFile"))
            storePassword = releaseKeys.getProperty("storePassword")
            keyAlias = releaseKeys.getProperty("keyAlias")
            keyPassword = releaseKeys.getProperty("keyPassword")
        }
    }
    buildTypes {
        debug {
            // Installs beside the released app.
            applicationIdSuffix = ".dev"
        }
        release {
            // Keep full symbols & resources to avoid R8 stripping LiteRT-LM / reflection / Compose classes on Android 16.
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    splits {
        abi {
            isEnable = gradle.startParameter.taskNames.any { Regex("(?i)release").containsMatchIn(it) }
            reset()
            include("arm64-v8a")
            isUniversalApk = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // User-facing text follows the device language (i18n/Lang); tests pin it to Korean.
        unitTests.all {
            it.systemProperty("user.language", "ko")
            it.systemProperty("user.country", "KR")
        }
    }
    packaging {
        dex { useLegacyPackaging = true }
        jniLibs { useLegacyPackaging = true }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.browser)
    implementation(libs.fragment) // A library brings 1.1.0, too old for registerForActivityResult (release lint).
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.datastore.preferences)
    implementation(libs.lifecycle.runtime)
    implementation(libs.lifecycle.service)
    implementation(libs.savedstate)
    implementation(libs.exifinterface)
    implementation(libs.osmdroid)
    // Place routines: geofences (Galaxy phones have Play services; without them place routines are off).
    implementation(libs.play.services.location)
    // Claude (Anthropic API key). Its Jackson Kotlin module needs kotlin-reflect at the compiler's version.
    implementation(libs.anthropic.java)
    implementation(libs.kotlin.reflect)

    implementation(libs.webrtc)
    // Google AI Edge LiteRT-LM for true on-device local LLM inference (.litertlm models on CPU/GPU).
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.20.0")

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // Runs the chat.db schema and its FTS queries on real SQLite in JVM tests.
    testImplementation(libs.sqlite.jdbc)
}
