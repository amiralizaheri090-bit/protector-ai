import java.net.URI
import java.net.URLDecoder

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing material stays outside the repository. Supply these values
// through the environment when building a signed release; never commit them.
val releaseStoreFile = System.getenv("PROTECTOR_RELEASE_STORE_FILE")?.takeIf { it.isNotBlank() }
val releaseStorePassword = System.getenv("PROTECTOR_RELEASE_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
val releaseKeyAlias = System.getenv("PROTECTOR_RELEASE_KEY_ALIAS")?.takeIf { it.isNotBlank() }
val releaseKeyPassword = System.getenv("PROTECTOR_RELEASE_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
val hasReleaseSigning = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
).all { it != null }

android {
    namespace = "com.amiralizaheri.protectorai"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.amiralizaheri.protectorai"
        minSdk = 26
        targetSdk = 37
        versionCode = 10
        versionName = "0.4.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        getByName("debug") {
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
            enableV4Signing = false
        }
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(requireNotNull(releaseStoreFile))
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = false
            }
        }
    }
    buildTypes {
        debug {
            // APK قابل نصب تحویلی نباید debuggable باشد.
            isDebuggable = false
            isJniDebuggable = false
        }
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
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
    buildFeatures {
        compose = true
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

tasks.matching { it.name in setOf("assembleRelease", "bundleRelease", "packageRelease") }
    .configureEach {
        doFirst {
            check(hasReleaseSigning) {
                "Release signing is not configured. Set PROTECTOR_RELEASE_STORE_FILE, " +
                    "PROTECTOR_RELEASE_STORE_PASSWORD, PROTECTOR_RELEASE_KEY_ALIAS, and " +
                    "PROTECTOR_RELEASE_KEY_PASSWORD from the private keystore properties file."
            }
            check(file(requireNotNull(releaseStoreFile)).isFile) {
                "Release keystore file does not exist."
            }
        }
    }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core-ktx:1.7.0")
}

tasks.withType<Test>().configureEach {
    val proxyUrl = System.getenv("https_proxy") ?: System.getenv("HTTPS_PROXY") ?: System.getenv("http_proxy")
    if (!proxyUrl.isNullOrBlank()) {
        val proxy = URI(proxyUrl)
        if (proxy.host != null && proxy.port > 0) {
            systemProperty("https.proxyHost", proxy.host)
            systemProperty("https.proxyPort", proxy.port.toString())
            systemProperty("http.proxyHost", proxy.host)
            systemProperty("http.proxyPort", proxy.port.toString())
            proxy.userInfo?.split(":", limit = 2)?.let { parts ->
                systemProperty("https.proxyUser", URLDecoder.decode(parts[0], "UTF-8"))
                if (parts.size > 1) {
                    systemProperty("https.proxyPassword", URLDecoder.decode(parts[1], "UTF-8"))
                }
            }
        }
    }
    System.getProperty("javax.net.ssl.trustStore")?.let { systemProperty("javax.net.ssl.trustStore", it) }
    System.getProperty("javax.net.ssl.trustStorePassword")?.let {
        systemProperty("javax.net.ssl.trustStorePassword", it)
    }
    systemProperty("robolectric.dependency.repo.id", "google-maven-central-mirror")
    systemProperty(
        "robolectric.dependency.repo.url",
        "https://maven-central.storage-download.googleapis.com/maven2",
    )
    System.getProperty("robolectric.offline")?.let { systemProperty("robolectric.offline", it) }
    System.getProperty("robolectric.dependency.dir")?.let {
        systemProperty("robolectric.dependency.dir", it)
    }
}
