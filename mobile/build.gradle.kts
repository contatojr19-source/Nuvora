plugins {
    id("com.android.application")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

android {
    namespace = "dev.nuvora.mobile"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.nuvora.mobile"
        minSdk = 26
        targetSdk = 36
        // Version codes da família Nuvora começam em 10000 (o servidor é 12000).
        versionCode = 10000
        versionName = "1.0.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
