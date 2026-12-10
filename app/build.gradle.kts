import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}



val coreDir = (project.findProperty("coreDir") as String?)
    ?: rootProject.file("core").absolutePath

android {
    namespace = "com.seedlessds.app"
    compileSdk = 35
    ndkVersion = "25.2.9519653"

    defaultConfig {
        applicationId = "com.seedlessds.app"
        minSdk = 21
        targetSdk = 35
        versionCode = 157
        versionName = "1.1.4"

        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                arguments += "-DSEEDLESS_CORE_DIR=$coreDir"
                arguments += "-DANDROID_STL=c++_static"
                val dependencyCache = System.getenv("SEEDLESS_THIRD_PARTY_DIR")?.let { file(it) }
                    ?: rootProject.file("third-party-cache").takeIf { it.isDirectory }
                dependencyCache?.let { arguments += "-DSEEDLESS_THIRD_PARTY_DIR=${it.invariantSeparatorsPath}" }
                cppFlags += "-std=c++17"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }



    signingConfigs {
        create("release") {
            val local = Properties()
            val localFile = rootProject.file("local.properties")
            if (localFile.isFile) localFile.inputStream().use { local.load(it) }
            local.getProperty("MELONDS_KEYSTORE")?.let { storeFile = file(it) }
            storePassword = local.getProperty("MELONDS_KEYSTORE_PASSWORD") ?: ""
            keyAlias = local.getProperty("MELONDS_KEY_ALIAS") ?: ""
            keyPassword = local.getProperty("MELONDS_KEY_PASSWORD") ?: ""
        }
        create("shared") {



            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            buildConfigField("boolean", "FRAME_CONTROLS", (project.findProperty("frameControls") == "true").toString())

            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            isMinifyEnabled = false
            buildConfigField("boolean", "FRAME_CONTROLS", (project.findProperty("frameControls") == "true").toString())
            signingConfig = signingConfigs.getByName("shared")
            applicationIdSuffix = ".debug"
        }
        create("replacement") {
            initWith(getByName("debug"))
            applicationIdSuffix = ""
            isDebuggable = false
            matchingFallbacks += "debug"
            buildConfigField("boolean", "FRAME_CONTROLS", "false")
        }
        create("coexist") {
            initWith(getByName("replacement"))
            applicationIdSuffix = ".debug"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.maxHeapSize = "1g"
                // Let Robolectric fetch its android-all jar through the sandbox proxy.
                it.systemProperty("http.proxyHost", "hatch-egress-proxy")
                it.systemProperty("http.proxyPort", "3128")
                it.systemProperty("https.proxyHost", "hatch-egress-proxy")
                it.systemProperty("https.proxyPort", "3128")
                it.systemProperty("http.nonProxyHosts", "localhost|127.0.0.1")
                it.systemProperty("https.nonProxyHosts", "localhost|127.0.0.1")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }

    packaging {
        jniLibs { useLegacyPackaging = false }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.annotation:annotation:1.8.2")
    implementation("com.google.android.material:material:1.12.0")

    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.datastore:datastore-preferences:1.1.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
}
