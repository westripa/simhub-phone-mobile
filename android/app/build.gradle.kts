import java.util.Properties

plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

val keyProperties = Properties().apply {
    val propFile = rootProject.file("key.properties")
    if (propFile.isFile) {
        propFile.inputStream().use { load(it) }
    }
}

fun signingValue(propKey: String, envKey: String): String? =
    (keyProperties.getProperty(propKey) ?: System.getenv(envKey))?.trim()?.takeIf { it.isNotEmpty() }

val releaseStorePath = signingValue("storeFile", "ANDROID_KEYSTORE_PATH")
val releaseStorePassword = signingValue("storePassword", "ANDROID_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingValue("keyAlias", "ANDROID_KEY_ALIAS")
val releaseKeyPassword = signingValue("keyPassword", "ANDROID_KEY_PASSWORD")
val hasReleaseSigning =
    releaseStorePath != null &&
        releaseStorePassword != null &&
        releaseKeyAlias != null &&
        releaseKeyPassword != null

val requestedAbis =
    (project.findProperty("abiFilters") as String?)
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.takeIf { it.isNotEmpty() }
        ?: listOf("x86_64", "arm64-v8a")

val sipEngine =
    (project.findProperty("sipEngine") as String? ?: System.getenv("SIMHUB_SIP_ENGINE"))
        ?.trim()
        ?.lowercase()
        ?.takeIf { it == "baresip" || it == "pjsip" }
        ?: "baresip"

val appIdSuffix =
    (project.findProperty("appIdSuffix") as String? ?: System.getenv("SIMHUB_APP_ID_SUFFIX"))
        ?.trim()
        .orEmpty()

val appLabel =
    (project.findProperty("appLabel") as String? ?: System.getenv("SIMHUB_APP_LABEL"))
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: "SimHub Phone"

android {
    namespace = "local.simhub.phone"
    compileSdk = flutter.compileSdkVersion
    ndkVersion = (project.findProperty("ndkVersion") as String?)?.trim()?.takeIf { it.isNotEmpty() } ?: flutter.ndkVersion

    buildFeatures {
        buildConfig = true
        resValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        // TODO: Specify your own unique Application ID (https://developer.android.com/studio/build/application-id.html).
        applicationId = "local.simhub.phone$appIdSuffix"
        manifestPlaceholders["appLabel"] = appLabel
        // You can update the following values to match your application needs.
        // For more information, see: https://flutter.dev/to/review-gradle-config.
        minSdk = if (sipEngine == "baresip") maxOf(flutter.minSdkVersion, 28) else flutter.minSdkVersion
        targetSdk = flutter.targetSdkVersion
        // Uses the version code from pubspec.yaml. When using split APKs, 1000 * ABI_VERSION
        // is added automatically by Flutter. (https://developer.android.com/studio/build/configure-apk-splits#configure-APK-versions)
        // You can force using the value of versionCode by specifying the `-P force-version-code-ignoring-abi=true`
        // flag during build.
        versionCode = flutter.versionCode
        versionName = flutter.versionName

        val updateManifestUrl =
            (project.findProperty("updateManifestUrl") as String? ?: System.getenv("SIMHUB_UPDATE_MANIFEST_URL"))
                ?.trim()
                .orEmpty()
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
        resValue("string", "simhub_update_manifest_url", updateManifestUrl)
        buildConfigField("String", "SIP_ENGINE", "\"$sipEngine\"")

        // Native SIP engines can be built for both x86_64 emulators and arm64 phones.
        ndk {
            abiFilters += requestedAbis
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            if (sipEngine == "baresip") {
                excludes += setOf("**/libpjsua2.so", "**/libc++_shared.so")
            } else {
                excludes += setOf("**/libsimhub_baresip.so")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.google.zxing:core:3.5.3")
}
