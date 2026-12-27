plugins {
    id("com.android.application")
}

android {
    namespace = "com.nacht.zero"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nacht.zero"
        minSdk = 29
        targetSdk = 35
        versionCode = 37
        versionName = "1.5.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = false
            isCrunchPngs = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    packaging {
        resources {
            pickFirsts += "META-INF/xposed/*"
            excludes += setOf(
                "META-INF/*.kotlin_module",
                "META-INF/com.android.tools/**",
                "kotlin/**",
                "DebugProbesKt.bin"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly(files("libs/libxposed-api-102.0.0.jar"))
    implementation(files("libs/libxposed-service-102.0.0.jar"))
    implementation(files("libs/libxposed-interface-102.0.0.jar"))
    implementation(files("libs/astraisland-sdk-0.2.0.aar"))
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.1.20")
}
