// НТУ Навигатор: indoor navigation of the main building, by its author, opened from Lecturial's lesson cards.
plugins {
    id("com.android.library")
}

android {
    namespace = "com.gmcnav.navi"
    compileSdk = 37

    defaultConfig {
        // Wi-Fi scan throttling and the sensors it relies on need Android 10; Lecturial gates the entry points.
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
