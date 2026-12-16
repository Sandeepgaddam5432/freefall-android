plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val defaultBaseUrl: String = (
    providers.gradleProperty("captus.baseUrl").orNull?.takeIf { it.isNotBlank() }
        ?: providers.environmentVariable("CAPTUS_BASE_URL").orNull
        ?: ""
    ).trim()

android {
    namespace = "dev.freefall.mobile"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.freefall.mobile"
        minSdk = 30
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "DEFAULT_BASE_URL", "\"" + defaultBaseUrl.replace("\"", "") + "\"")
    }

    // A fixed, public debug keystore keeps debug APKs from different machines/CI upgradeable in place.
    // It is NOT a release key. Never publish builds signed with it.
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = false
        disable += setOf("MissingTranslation", "ObsoleteSdkInt")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // Runtime has ZERO third-party dependencies: only the Android framework + Kotlin stdlib.
    testImplementation("junit:junit:4.13.2")
    // android.jar's org.json is a stub on the JVM; the real implementation is needed for unit tests only.
    testImplementation("org.json:json:20240303")
}
