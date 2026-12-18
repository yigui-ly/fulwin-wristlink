plugins {
    id("com.android.application")
}

dependencies {
    implementation(project(":chery-sdk"))
    implementation(project(":digital-key"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

android {
    namespace = "io.github.yigui.fulwin.wristlink"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.yigui.fulwin.wristlink"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
}
