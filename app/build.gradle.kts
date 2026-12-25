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
        versionCode = 36
        versionName = "1.4.6"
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
}
