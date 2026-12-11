import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreProps = Properties().apply {
    val propFile = rootProject.file("keystore.properties")
    if (propFile.exists()) {
        propFile.inputStream().use { load(it) }
    }
}

fun resolveKeystoreFile(pathValue: String): File {
    val direct = File(pathValue)
    if (direct.isAbsolute) return direct
    val fromModule = file(pathValue)
    if (fromModule.exists()) return fromModule
    return rootProject.file(pathValue)
}

fun configOrEnv(envName: String, propName: String): String? =
    System.getenv(envName)?.takeIf { it.isNotBlank() }
        ?: keystoreProps.getProperty(propName)?.takeIf { it.isNotBlank() }

android {
    namespace = "com.tgpowersuite.app"
    compileSdk = 35

    flavorDimensions += "platform"
    productFlavors {
        create("phone") {
            dimension = "platform"
        }
        create("tv") {
            dimension = "platform"
        }
    }

    defaultConfig {
        applicationId = "com.tgpowersuite.app"
        minSdk = 26
        targetSdk = 35
        val resolvedVersionCode = (project.findProperty("VERSION_CODE")?.toString()
            ?: System.getenv("VERSION_CODE"))
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
            ?: 2
        val resolvedVersionName = (project.findProperty("VERSION_NAME")?.toString()
            ?: System.getenv("VERSION_NAME"))
            ?.takeIf { it.isNotBlank() }
            ?: "1.1.0"

        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        val injectedAbis = project.findProperty("TPOT_ABI")
            ?.toString()
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf("arm64-v8a")

        ndk {
            abiFilters += injectedAbis
        }
    }

    val keystorePath = configOrEnv("ANDROID_KEYSTORE_PATH", "storeFile") ?: "release.keystore"
    val keystoreFile = resolveKeystoreFile(keystorePath)
    val keystorePassword = configOrEnv("ANDROID_KEYSTORE_PASSWORD", "storePassword")
    val keyAliasValue = configOrEnv("ANDROID_KEY_ALIAS", "keyAlias")
    val keyPasswordValue = configOrEnv("ANDROID_KEY_PASSWORD", "keyPassword")
    val hasReleaseSigning =
        keystoreFile.exists() && keystorePassword != null && keyAliasValue != null && keyPasswordValue != null

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = keystoreFile
                storePassword = keystorePassword
                keyAlias = keyAliasValue
                keyPassword = keyPasswordValue
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isMinifyEnabled = false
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
        viewBinding = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/LICENSE*",
                "/META-INF/NOTICE*",
                "DebugProbesKt.bin"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.fragment:fragment-ktx:1.9.1")
    implementation("androidx.constraintlayout:constraintlayout:2.2.2")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.2.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    "tvImplementation"("androidx.leanback:leanback:1.0.0")
    implementation("com.google.zxing:core:3.5.4")

    testImplementation("junit:junit:4.13.2")
}
