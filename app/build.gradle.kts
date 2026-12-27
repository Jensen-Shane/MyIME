plugins {
    id("com.android.application")
}

android {
    namespace = "com.liteime.input"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.liteime.input"
        minSdk = 36
        targetSdk = 36
        versionCode = 23
        versionName = "0.9.13"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = false
        aidl = false
        shaders = false
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}