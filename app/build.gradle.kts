import com.android.build.api.artifact.SingleArtifact
import java.util.Base64
import java.util.Properties

plugins {
    id("com.android.application")
    id("com.android.legacy-kapt")
    id("org.jetbrains.kotlin.plugin.compose")
}

val keystoreProperties = Properties().apply {
    val propertiesFile = rootProject.file("keystore.properties")
    if (propertiesFile.exists()) propertiesFile.inputStream().use { load(it) }
}
val hasReleaseSigning = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
    .all { !keystoreProperties.getProperty(it).isNullOrBlank() }

// Supabase (curators' schedule changes): sect.txt (git-ignored) lines NAME=value. Only the project URL and the
// publishable key go into the app; the secret key in the same file stays out of it. Missing values turn the feature off.
val sectLines = rootProject.file("sect.txt").takeIf { it.exists() }?.readLines().orEmpty().map { it.trim() }
val supabase = sectLines
    .mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() } }
    .toMap()
val supabaseUrl = supabase["SUPABASE_URL"].orEmpty().trimEnd('/')
// A bare sb_publishable_… line counts too (pasted as is from the dashboard).
val supabaseKey = supabase["SUPABASE_PUBLISHABLE_KEY"] ?: sectLines.firstOrNull { it.startsWith("sb_publishable_") }.orEmpty()
// The secret key, or a legacy service_role JWT, is admin access to the whole database: never in the APK.
val supabaseKeyRole = supabaseKey.takeIf { it.startsWith("eyJ") }?.split('.')?.getOrNull(1)
    ?.let { runCatching { String(Base64.getUrlDecoder().decode(it)) }.getOrNull() }
    ?.let { Regex("\"role\"\\s*:\\s*\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
require(!supabaseKey.startsWith("sb_secret_") && !supabaseKey.startsWith("sbp_") &&
    (!supabaseKey.startsWith("eyJ") || supabaseKeyRole == "anon")) {
    "SUPABASE_PUBLISHABLE_KEY in sect.txt is a secret (admin) key: use the publishable or legacy anon key"
}
require(supabaseUrl.isEmpty() || supabaseUrl.startsWith("https://")) { "SUPABASE_URL in sect.txt must be https://…" }
val naviAccessUrl = supabase["NAVI_ACCESS_URL"].orEmpty().trim()
require(naviAccessUrl.isEmpty() || Regex("""https://[^/?#@]+[.][^/?#@]+(/.*)?""").matches(naviAccessUrl)) {
    "NAVI_ACCESS_URL in sect.txt must be https://…"
}

fun javaStringLiteral(value: String): String = "\"" + value
    .replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")
    .replace("\t", "\\t").replace("\b", "\\b").replace("\u000c", "\\f") + "\""

android {
    namespace = "com.rassvet.lecturial"
    compileSdk = 37

    defaultConfig {
        // Lecturial 1 used com.rassvet.lecturial. A distinct ID lets both apps coexist
        // and avoids Android signature conflicts when the old app is still installed.
        applicationId = "com.rassvet.lecturial2"
        minSdk = 26
        targetSdk = 37
        versionCode = 52
        versionName = "1.15.3"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Application (client) ID of the app registered in Microsoft Entra for the Outlook sync.
        // Not a secret: public clients sign in with PKCE. Empty turns the Outlook sync off.
        val msClientId = providers.gradleProperty("lecturial.msClientId").getOrElse("")
        buildConfigField("String", "MS_CLIENT_ID", javaStringLiteral(msClientId))
        buildConfigField("String", "SUPABASE_URL", javaStringLiteral(supabaseUrl))
        buildConfigField("String", "SUPABASE_KEY", javaStringLiteral(supabaseKey))
        // Public half of the key the server signs shared schedule weeks with (base64 SPKI); not a secret.
        buildConfigField("String", "SNAPSHOT_PUBLIC_KEY", javaStringLiteral(supabase["SNAPSHOT_PUBLIC_KEY"].orEmpty()))
        // The Yandex function that gives the navigator's data to a signed-in LKS account (yandex/navi-access); not a secret.
        buildConfigField("String", "NAVI_ACCESS_URL", javaStringLiteral(naviAccessUrl))
    }

    signingConfigs {
        if (hasReleaseSigning) create("release") {
            storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
            storePassword = keystoreProperties.getProperty("storePassword")
            keyAlias = keystoreProperties.getProperty("keyAlias")
            keyPassword = keystoreProperties.getProperty("keyPassword")
            enableV3Signing = true
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
        }
        // Release-optimized build signed with the debug key, for measuring performance
        // on a device without replacing the installed release app.
        create("benchmark") {
            initWith(getByName("release"))
            applicationIdSuffix = ".benchmark"
            versionNameSuffix = "-benchmark"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // the positioning replay benchmark keeps the building grid and two radio maps in memory
        unitTests.all { it.maxHeapSize = "1536m" }
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

// The plain building data (map/, radio/) is git-ignored but may lie on disk: a release must never pack it.
tasks.matching { it.name == "mergeReleaseAssets" }.configureEach {
    doLast {
        outputs.files.filter { it.isDirectory }.forEach { dir ->
            dir.walk().filter { it.isFile }.forEach { asset ->
                check(asset.relativeTo(dir).invariantSeparatorsPath.split('/').none { it == "map" || it == "radio" }) {
                    "Plain building data must not be packaged in a release build: ${asset.relativeTo(dir)}"
                }
            }
        }
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        val apkDirectory = variant.artifacts.get(SingleArtifact.APK)
        val manifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
        val artifactsLoader = variant.artifacts.getBuiltArtifactsLoader()
        val checker = rootProject.file("tools/check_release_apk.py")
        val python = providers.gradleProperty("python").getOrElse(
            if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3",
        )
        val checkReleaseApk = tasks.register("checkReleaseApk") {
            inputs.dir(apkDirectory)
            inputs.file(manifest)
            inputs.file(checker)
            doLast {
                val apks = artifactsLoader.load(apkDirectory.get())
                    ?: error("Release APK metadata missing")
                check(apks.elements.isNotEmpty()) { "Release APK missing" }
                apks.elements.forEach { apk ->
                    val result = providers.exec {
                        commandLine(python, "-I", checker.absolutePath, apk.outputFile,
                            "--manifest", manifest.get().asFile.absolutePath)
                        isIgnoreExitValue = true
                    }
                    print(result.standardOutput.asText.get())
                    print(result.standardError.asText.get())
                    result.result.get().assertNormalExitValue()
                }
            }
        }
        // Check the packaged result, including files added by libraries.
        tasks.matching { it.name == "assembleRelease" }.configureEach {
            finalizedBy(checkReleaseApk)
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.08.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material3:material3:1.5.0-alpha27")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.datastore:datastore-preferences:1.2.1")
    implementation("androidx.room:room-runtime:2.8.4")
    implementation("androidx.room:room-ktx:2.8.4")
    kapt("androidx.room:room-compiler:2.8.4")
    implementation("com.squareup.okhttp3:okhttp:5.1.0")
    implementation("org.jsoup:jsoup:1.23.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation(project(":navigator"))

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation("com.squareup.okhttp3:mockwebserver:5.1.0")

    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:core-ktx:1.7.0")
    // Compose's transitive Espresso 3.5 uses InputManager.getInstance, removed on newer Android.
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}
