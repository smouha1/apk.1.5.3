plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.smouha.call"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.smouha.call"
        minSdk = 24
        targetSdk = 34
        versionCode = 16
        versionName = "1.7.2"
    }

    val ksPath = System.getenv("SMOUHA_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
    val ksPass = System.getenv("SMOUHA_KEYSTORE_PASS")?.takeIf { it.isNotBlank() }
    val ksAlias = System.getenv("SMOUHA_KEY_ALIAS")?.takeIf { it.isNotBlank() }
    val ksKeyPass = System.getenv("SMOUHA_KEY_PASS")?.takeIf { it.isNotBlank() }
    val hasReleaseSigning = ksPath != null && ksPass != null && ksAlias != null && ksKeyPass != null && file(ksPath).exists()

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(ksPath!!)
                storePassword = ksPass
                keyAlias = ksAlias
                keyPassword = ksKeyPass
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        checkReleaseBuilds = true
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
