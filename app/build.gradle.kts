plugins {
    id("com.android.application")
}

android {
    namespace = "com.avedit.studio"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.avedit.studio"
        minSdk = 29
        targetSdk = 35
        versionCode = 2
        versionName = "0.1.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.media3:media3-transformer:1.8.0")
}
