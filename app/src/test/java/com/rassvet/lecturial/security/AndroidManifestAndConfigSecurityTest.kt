package com.rassvet.lecturial.security

import java.io.File
import java.util.Base64
import java.util.Properties
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.NodeList

/**
 * Pure-JVM security audit tests covering Android manifests (`:app` and `:navigator`),
 * FileProvider path restrictions, network security and data extraction XML configs,
 * Gradle supply-chain pinning, R8/ProGuard log stripping, build-time secret guards,
 * WebView hardening in `LksLoginScreen.kt`, and a tracked source-tree scan for
 * hardcoded secrets and dangerous TLS/WebView APIs.
 */
class AndroidManifestAndConfigSecurityTest {

    private val repoRoot: File by lazy {
        val root = File("..").takeIf { File(it, "settings.gradle.kts").isFile }
            ?: File(".").takeIf { File(it, "settings.gradle.kts").isFile }
            ?: error("Cannot locate Lecturial repository root containing settings.gradle.kts from ${File(".").absolutePath}")
        root.canonicalFile
    }

    private fun repoFile(relativePath: String): File = File(repoRoot, relativePath)

    private fun readNormalized(relativePath: String): String {
        val file = repoFile(relativePath)
        assertTrue("Expected file to exist: $relativePath", file.isFile)
        return file.readText().replace("\r\n", "\n")
    }

    private fun parseXml(file: File): Document {
        assertTrue("Expected XML file to exist: ${file.path}", file.isFile)
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        return factory.newDocumentBuilder().parse(file)
    }

    private fun Element.androidAttr(name: String): String = getAttributeNS(ANDROID_NS, name)

    private fun Element.hasAndroidAttr(name: String): Boolean = hasAttributeNS(ANDROID_NS, name)

    private fun Document.elementsByTag(tag: String): List<Element> = getElementsByTagName(tag).toElements()

    private fun Element.elementsByTag(tag: String): List<Element> = getElementsByTagName(tag).toElements()

    private fun Element.directChildElements(): List<Element> = childNodes.toElements()

    private fun NodeList.toElements(): List<Element> =
        (0 until length).mapNotNull { item(it) as? Element }

    private fun Node.hasAncestorTag(tagName: String): Boolean {
        var cursor: Node? = parentNode
        while (cursor != null) {
            if (cursor is Element && cursor.tagName == tagName) return true
            cursor = cursor.parentNode
        }
        return false
    }

    private fun extractBraceBlock(source: String, headerPattern: Regex): String {
        val match = headerPattern.find(source)
        assertNotNull("Expected block matching ${headerPattern.pattern}", match)
        val openBrace = source.indexOf('{', match!!.range.first)
        assertTrue("Expected opening brace for ${headerPattern.pattern}", openBrace >= 0)
        var depth = 0
        for (i in openBrace until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(openBrace, i + 1)
                }
            }
        }
        error("Unclosed brace block for ${headerPattern.pattern}")
    }

    private fun readAppIdFromBuildGradle(): String {
        val buildGradle = readNormalized("app/build.gradle.kts")
        val match = Regex("""applicationId\s*=\s*"([^"]+)"""").find(buildGradle)
        assertNotNull("Expected applicationId in app/build.gradle.kts", match)
        return match!!.groupValues[1]
    }

    private fun isTestFile(file: File, relativePath: String): Boolean {
        val segments = relativePath.split('/')
        if (segments.any {
                it.equals("test", ignoreCase = true) ||
                    it.equals("androidTest", ignoreCase = true) ||
                    it.equals("tests", ignoreCase = true)
            }
        ) {
            return true
        }
        val name = file.name
        val lower = name.lowercase()
        return lower.startsWith("test_") ||
            lower.contains(".test.") ||
            lower.contains(".spec.") ||
            lower.endsWith("_test.py") ||
            lower.endsWith("_test.ts") ||
            lower.endsWith("_test.js") ||
            name.endsWith("Test.kt") ||
            name.endsWith("Tests.kt") ||
            name.endsWith("Test.java") ||
            name.endsWith("Tests.java")
    }

    private fun collectTrackedSourceFiles(rootDirs: List<String>): List<Pair<String, File>> {
        val collected = mutableListOf<Pair<String, File>>()
        for (dirPath in rootDirs) {
            val dir = repoFile(dirPath)
            assertTrue("Expected source directory to exist: $dirPath", dir.isDirectory)
            dir.walkTopDown()
                .onEnter { sub ->
                    val rel = sub.relativeTo(repoRoot).path.replace('\\', '/')
                    rel !in IGNORED_SOURCE_SUBDIRS &&
                        sub.name !in setOf("build", ".git", "node_modules", "__pycache__")
                }
                .filter { it.isFile }
                .forEach { file ->
                    val rel = file.relativeTo(repoRoot).path.replace('\\', '/')
                    val ext = file.extension.lowercase()
                    if (ext in TEXT_SOURCE_EXTENSIONS && !isTestFile(file, rel)) {
                        collected += rel to file
                    }
                }
        }
        return collected
    }

    private fun scanFilesForPattern(files: List<Pair<String, File>>, pattern: Regex): List<String> {
        val hits = mutableListOf<String>()
        for ((rel, file) in files) {
            val lines = file.readLines()
            lines.forEachIndexed { idx, line ->
                if (pattern.containsMatchIn(line)) {
                    hits += "$rel:${idx + 1}: ${line.trim()}"
                }
            }
        }
        return hits
    }

    // -------------------------------------------------------------------------
    // 1. AndroidManifest.xml (:app and :navigator) & FileProvider
    // -------------------------------------------------------------------------

    @Test
    fun `app manifest disables backup cleartext and debuggable and binds security xml configs`() {
        val doc = parseXml(repoFile("app/src/main/AndroidManifest.xml"))
        val applications = doc.elementsByTag("application")
        assertEquals("Expected exactly one <application> element", 1, applications.size)
        val app = applications.single()

        assertEquals("false", app.androidAttr("allowBackup"))
        assertEquals("false", app.androidAttr("usesCleartextTraffic"))
        assertFalse(
            "Manifest must not hardcode android:debuggable=\"true\"",
            app.androidAttr("debuggable").equals("true", ignoreCase = true),
        )

        val netSecRef = app.androidAttr("networkSecurityConfig")
        assertEquals("@xml/network_security_config", netSecRef)
        assertTrue(
            "Referenced network_security_config.xml must exist",
            repoFile("app/src/main/res/xml/${netSecRef.removePrefix("@xml/")}.xml").isFile,
        )

        val extractionRef = app.androidAttr("dataExtractionRules")
        assertEquals("@xml/data_extraction_rules", extractionRef)
        assertTrue(
            "Referenced data_extraction_rules.xml must exist",
            repoFile("app/src/main/res/xml/${extractionRef.removePrefix("@xml/")}.xml").isFile,
        )
    }

    @Test
    fun `app manifest explicitly declares exported on every component and restricts exported allowlist`() {
        val doc = parseXml(repoFile("app/src/main/AndroidManifest.xml"))
        val components = COMPONENT_TAGS.flatMap { tag ->
            doc.elementsByTag(tag).map { element -> tag to element }
        }
        assertTrue("Expected components in app AndroidManifest.xml", components.isNotEmpty())
        assertEquals("No activity-alias expected in app manifest", 0, doc.elementsByTag("activity-alias").size)

        val missingExported = mutableListOf<String>()
        val invalidExported = mutableListOf<String>()
        val exportedNames = mutableSetOf<String>()

        for ((tag, element) in components) {
            val name = element.androidAttr("name")
            assertTrue("Component <$tag> must declare android:name", name.isNotBlank())
            if (!element.hasAndroidAttr("exported")) {
                missingExported += "<$tag android:name=\"$name\">"
                continue
            }
            val exported = element.androidAttr("exported")
            if (exported != "true" && exported != "false") {
                invalidExported += "<$tag android:name=\"$name\" android:exported=\"$exported\">"
            }
            if (exported == "true") {
                exportedNames += name
            }
        }

        assertEquals("Every component must explicitly set android:exported", emptyList<String>(), missingExported)
        assertEquals("android:exported must be boolean literal", emptyList<String>(), invalidExported)
        assertEquals(
            "Only allowlisted components may be exported",
            setOf(".MainActivity", ".ui.OutlookAuthActivity", ".notify.BootCompletedReceiver"),
            exportedNames,
        )

        // Verify MainActivity only exposes the launcher entry intent-filter.
        val mainActivity = doc.elementsByTag("activity").single { it.androidAttr("name") == ".MainActivity" }
        val filters = mainActivity.elementsByTag("intent-filter")
        assertEquals("MainActivity should declare only the LAUNCHER intent-filter", 1, filters.size)
        val actions = filters.single().elementsByTag("action").map { it.androidAttr("name") }.toSet()
        val categories = filters.single().elementsByTag("category").map { it.androidAttr("name") }.toSet()
        assertEquals(setOf("android.intent.action.MAIN"), actions)
        assertEquals(setOf("android.intent.category.LAUNCHER"), categories)
    }

    @Test
    fun `app manifest keeps every provider non-exported and scopes FileProvider authority`() {
        val doc = parseXml(repoFile("app/src/main/AndroidManifest.xml"))
        val providers = doc.elementsByTag("provider")
        assertTrue("Expected FileProvider in app AndroidManifest.xml", providers.isNotEmpty())

        for (provider in providers) {
            val name = provider.androidAttr("name")
            assertEquals("Provider $name must have android:exported=\"false\"", "false", provider.androidAttr("exported"))
        }

        val fileProvider = providers.single { it.androidAttr("name") == "androidx.core.content.FileProvider" }
        assertEquals("\${applicationId}.fileprovider", fileProvider.androidAttr("authorities"))
        assertEquals("true", fileProvider.androidAttr("grantUriPermissions"))

        val pathsMeta = fileProvider.elementsByTag("meta-data")
            .single { it.androidAttr("name") == "android.support.FILE_PROVIDER_PATHS" }
        assertEquals("@xml/update_file_paths", pathsMeta.androidAttr("resource"))
    }

    @Test
    fun `fileProvider paths xml restricts exposed directory strictly to cache-path updates`() {
        val manifest = parseXml(repoFile("app/src/main/AndroidManifest.xml"))
        val fileProvider = manifest.elementsByTag("provider")
            .single { it.androidAttr("name") == "androidx.core.content.FileProvider" }
        val resourceRef = fileProvider.elementsByTag("meta-data")
            .single { it.androidAttr("name") == "android.support.FILE_PROVIDER_PATHS" }
            .androidAttr("resource")
        assertTrue("Expected @xml/ resource for FILE_PROVIDER_PATHS", resourceRef.startsWith("@xml/"))

        val pathsXml = parseXml(repoFile("app/src/main/res/xml/${resourceRef.removePrefix("@xml/")}.xml"))
        val root = pathsXml.documentElement
        assertEquals("paths", root.tagName)

        val forbiddenTags = listOf(
            "root-path",
            "files-path",
            "external-path",
            "external-files-path",
            "external-cache-path",
            "external-media-path",
        )
        for (forbidden in forbiddenTags) {
            assertEquals(
                "FileProvider must not declare <$forbidden>",
                0,
                pathsXml.elementsByTag(forbidden).size,
            )
        }

        val children = root.directChildElements()
        assertEquals("FileProvider paths XML must expose exactly one directory", 1, children.size)
        val entry = children.single()
        assertEquals("cache-path", entry.tagName)
        assertEquals("updates", entry.getAttribute("name"))
        val exposedPath = entry.getAttribute("path")
        assertEquals("updates/", exposedPath)
        assertFalse("FileProvider path must not contain traversal", exposedPath.contains(".."))
    }

    @Test
    fun `outlookAuthActivity enforces singleTask noHistory and exact OAuth callback URI`() {
        val doc = parseXml(repoFile("app/src/main/AndroidManifest.xml"))
        val activity = doc.elementsByTag("activity")
            .single { it.androidAttr("name") == ".ui.OutlookAuthActivity" }

        assertEquals("true", activity.androidAttr("exported"))
        assertEquals("singleTask", activity.androidAttr("launchMode"))
        assertEquals("true", activity.androidAttr("noHistory"))

        val filters = activity.elementsByTag("intent-filter")
        assertEquals("OutlookAuthActivity must declare exactly one intent-filter", 1, filters.size)
        val filter = filters.single()

        val actions = filter.elementsByTag("action").map { it.androidAttr("name") }.toSet()
        val categories = filter.elementsByTag("category").map { it.androidAttr("name") }.toSet()
        assertEquals(setOf("android.intent.action.VIEW"), actions)
        assertEquals(setOf("android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"), categories)

        val dataElements = filter.elementsByTag("data")
        assertEquals("OutlookAuthActivity must declare exactly one <data> URI filter", 1, dataElements.size)
        val data = dataElements.single()

        val appId = readAppIdFromBuildGradle()
        assertEquals("com.rassvet.lecturial2", appId)
        val rawScheme = data.androidAttr("scheme")
        assertEquals("\${applicationId}", rawScheme)
        val resolvedScheme = rawScheme.replace("\${applicationId}", appId)
        assertEquals("com.rassvet.lecturial2", resolvedScheme)
        assertEquals("oauth", data.androidAttr("host"))
        assertFalse("OAuth callback must not declare a wildcard mimeType", data.hasAndroidAttr("mimeType"))
    }

    @Test
    fun `bootCompletedReceiver disables directBootAware and limits filter to system-protected broadcasts`() {
        val doc = parseXml(repoFile("app/src/main/AndroidManifest.xml"))
        val receiver = doc.elementsByTag("receiver")
            .single { it.androidAttr("name") == ".notify.BootCompletedReceiver" }

        assertEquals("true", receiver.androidAttr("exported"))
        assertEquals("false", receiver.androidAttr("directBootAware"))

        val actions = receiver.elementsByTag("action").map { it.androidAttr("name") }.toSet()
        assertEquals(
            setOf("android.intent.action.BOOT_COMPLETED", "android.intent.action.MY_PACKAGE_REPLACED"),
            actions,
        )

        val receiverSource = readNormalized("app/src/main/java/com/rassvet/lecturial/notify/LessonAlertReceiver.kt")
        assertTrue(
            "BootCompletedReceiver.onReceive must validate ACTION_BOOT_COMPLETED and ACTION_MY_PACKAGE_REPLACED",
            receiverSource.contains("Intent.ACTION_BOOT_COMPLETED") &&
                receiverSource.contains("Intent.ACTION_MY_PACKAGE_REPLACED"),
        )
    }

    @Test
    fun `navigator manifest declares zero components and zero exported entry points`() {
        val doc = parseXml(repoFile("navigator/src/main/AndroidManifest.xml"))
        assertEquals("navigator manifest must not declare <application>", 0, doc.elementsByTag("application").size)
        for (tag in COMPONENT_TAGS) {
            assertEquals(
                "navigator manifest must declare zero <$tag> components",
                0,
                doc.elementsByTag(tag).size,
            )
        }
    }

    @Test
    fun `manifests enforce least-privilege permission bounds`() {
        val appManifest = parseXml(repoFile("app/src/main/AndroidManifest.xml"))
        val naviManifest = parseXml(repoFile("navigator/src/main/AndroidManifest.xml"))

        val allPerms = (appManifest.elementsByTag("uses-permission") + naviManifest.elementsByTag("uses-permission"))
        val permNames = allPerms.map { it.androidAttr("name") }.toSet()

        // Background location only in the app, for the separate «во время пар» consent (LessonWifi): never the navigator's own.
        assertFalse(
            naviManifest.elementsByTag("uses-permission").any { it.androidAttr("name") == "android.permission.ACCESS_BACKGROUND_LOCATION" },
        )
        val lessonJob = appManifest.elementsByTag("service").single { it.androidAttr("name") == ".data.navigator.LessonWifiJob" }
        assertEquals("false", lessonJob.androidAttr("exported"))
        assertEquals("android.permission.BIND_JOB_SERVICE", lessonJob.androidAttr("permission"))

        val forbiddenPerms = setOf(
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.MANAGE_EXTERNAL_STORAGE",
            "android.permission.QUERY_ALL_PACKAGES",
            "android.permission.CAMERA",
            "android.permission.RECORD_AUDIO",
            "android.permission.READ_CONTACTS",
            "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.READ_SMS",
        )
        assertEquals(
            "Manifests must not request over-privileged permissions",
            emptySet<String>(),
            permNames.intersect(forbiddenPerms),
        )

        val appPermByName = appManifest.elementsByTag("uses-permission").associateBy { it.androidAttr("name") }
        assertEquals("30", appPermByName["android.permission.BLUETOOTH"]?.androidAttr("maxSdkVersion"))
        assertEquals("30", appPermByName["android.permission.BLUETOOTH_ADMIN"]?.androidAttr("maxSdkVersion"))
        assertEquals(
            "neverForLocation",
            appPermByName["android.permission.BLUETOOTH_SCAN"]?.androidAttr("usesPermissionFlags"),
        )
    }

    // -------------------------------------------------------------------------
    // 2. Network Security Config & Data Extraction Rules
    // -------------------------------------------------------------------------

    @Test
    fun `network security config disables cleartext traffic and trusts only system CAs in base-config`() {
        val doc = parseXml(repoFile("app/src/main/res/xml/network_security_config.xml"))
        assertEquals("network-security-config", doc.documentElement.tagName)

        val baseConfigs = doc.elementsByTag("base-config")
        assertEquals("Expected exactly one <base-config>", 1, baseConfigs.size)
        val baseConfig = baseConfigs.single()
        assertEquals("false", baseConfig.getAttribute("cleartextTrafficPermitted"))

        val baseCerts = baseConfig.elementsByTag("certificates")
        assertEquals("base-config must declare exactly one <certificates> anchor", 1, baseCerts.size)
        val systemCert = baseCerts.single()
        assertEquals("system", systemCert.getAttribute("src"))
        assertFalse(
            "base-config must not set overridePins=\"true\"",
            systemCert.getAttribute("overridePins").equals("true", ignoreCase = true),
        )

        assertEquals(
            "No <domain-config> exceptions expected in network_security_config.xml",
            0,
            doc.elementsByTag("domain-config").size,
        )
    }

    @Test
    fun `network security config confines user CAs strictly to debug-overrides and never enables cleartext`() {
        val doc = parseXml(repoFile("app/src/main/res/xml/network_security_config.xml"))

        for (cert in doc.elementsByTag("certificates")) {
            val src = cert.getAttribute("src")
            if (src != "system") {
                assertTrue(
                    "Non-system CA (src=\"$src\") is forbidden outside <debug-overrides>",
                    cert.hasAncestorTag("debug-overrides"),
                )
            }
        }

        val allElements = doc.elementsByTag("*")
        for (el in allElements) {
            if (el.hasAttribute("cleartextTrafficPermitted")) {
                assertEquals(
                    "Element <${el.tagName}> must not permit cleartext traffic",
                    "false",
                    el.getAttribute("cleartextTrafficPermitted"),
                )
            }
        }
    }

    @Test
    fun `data extraction rules exclude all storage domains from cloud-backup`() {
        val doc = parseXml(repoFile("app/src/main/res/xml/data_extraction_rules.xml"))
        assertEquals("data-extraction-rules", doc.documentElement.tagName)

        val cloudBackups = doc.elementsByTag("cloud-backup")
        assertEquals("Expected exactly one <cloud-backup>", 1, cloudBackups.size)
        val cloudBackup = cloudBackups.single()

        assertEquals("true", cloudBackup.getAttribute("disableIfNoEncryptionCapabilities"))
        assertEquals("cloud-backup must have zero <include> rules", 0, cloudBackup.elementsByTag("include").size)

        val excludes = cloudBackup.elementsByTag("exclude")
        val excludedDomains = excludes.map { el ->
            assertEquals("Exclusion for ${el.getAttribute("domain")} must cover path \".\"", ".", el.getAttribute("path"))
            el.getAttribute("domain")
        }.toSet()

        assertTrue(
            "cloud-backup must exclude all storage domains; missing=${REQUIRED_BACKUP_DOMAINS - excludedDomains}",
            excludedDomains.containsAll(REQUIRED_BACKUP_DOMAINS),
        )
    }

    @Test
    fun `data extraction rules exclude all storage domains from device-transfer`() {
        val doc = parseXml(repoFile("app/src/main/res/xml/data_extraction_rules.xml"))

        val deviceTransfers = doc.elementsByTag("device-transfer")
        assertEquals("Expected exactly one <device-transfer>", 1, deviceTransfers.size)
        val deviceTransfer = deviceTransfers.single()

        assertEquals("device-transfer must have zero <include> rules", 0, deviceTransfer.elementsByTag("include").size)

        val excludes = deviceTransfer.elementsByTag("exclude")
        val excludedDomains = excludes.map { el ->
            assertEquals("Exclusion for ${el.getAttribute("domain")} must cover path \".\"", ".", el.getAttribute("path"))
            el.getAttribute("domain")
        }.toSet()

        assertTrue(
            "device-transfer must exclude all storage domains; missing=${REQUIRED_BACKUP_DOMAINS - excludedDomains}",
            excludedDomains.containsAll(REQUIRED_BACKUP_DOMAINS),
        )
    }

    // -------------------------------------------------------------------------
    // 3. Build Supply Chain & R8/ProGuard Audit
    // -------------------------------------------------------------------------

    @Test
    fun `gradle wrapper enforces HTTPS distributionUrl validation and valid 64-hex SHA-256 checksum`() {
        val wrapperFile = repoFile("gradle/wrapper/gradle-wrapper.properties")
        val raw = readNormalized("gradle/wrapper/gradle-wrapper.properties")
        assertTrue(
            "Raw gradle-wrapper.properties must declare HTTPS distributionUrl",
            Regex("""(?m)^distributionUrl=https\\?://""").containsMatchIn(raw),
        )

        val props = Properties().apply { wrapperFile.inputStream().use { load(it) } }
        val url = props.getProperty("distributionUrl").orEmpty()
        assertTrue("Parsed distributionUrl must use https://", url.startsWith("https://"))
        assertTrue(
            "distributionUrl must point to official services.gradle.org distribution archive",
            url.startsWith("https://services.gradle.org/distributions/") && url.endsWith(".zip"),
        )
        assertEquals("true", props.getProperty("validateDistributionUrl"))

        val sha256 = props.getProperty("distributionSha256Sum").orEmpty()
        assertTrue(
            "distributionSha256Sum must be a 64-character lowercase hex SHA-256 digest, got '$sha256'",
            Regex("^[0-9a-f]{64}$").matches(sha256),
        )
    }

    @Test
    fun `proguard rules strip Log v d and i in release matching docs SECURITY md and forbid weakening flags`() {
        val proguard = readNormalized("app/proguard-rules.pro")
        val assumeBlock = extractBraceBlock(
            proguard,
            Regex("""-assumenosideeffects\s+class\s+android\.util\.Log\s*\{"""),
        )
        assertTrue("ProGuard must strip android.util.Log.v", Regex("""public\s+static\s+int\s+v\s*\(\.\.\.\)\s*;""").containsMatchIn(assumeBlock))
        assertTrue("ProGuard must strip android.util.Log.d", Regex("""public\s+static\s+int\s+d\s*\(\.\.\.\)\s*;""").containsMatchIn(assumeBlock))
        assertTrue("ProGuard must strip android.util.Log.i", Regex("""public\s+static\s+int\s+i\s*\(\.\.\.\)\s*;""").containsMatchIn(assumeBlock))

        val weakeningDirectives = listOf(
            "-dontobfuscate",
            "-dontoptimize",
            "-dontshrink",
            "-ignorewarnings",
            "-keep class **",
        )
        for (directive in weakeningDirectives) {
            assertFalse(
                "proguard-rules.pro must not contain weakening directive '$directive'",
                proguard.contains(directive),
            )
        }
    }

    @Test
    fun `app build gradle hardens release and benchmark buildTypes with R8 optimization`() {
        val buildGradle = readNormalized("app/build.gradle.kts")
        assertEquals("com.rassvet.lecturial2", readAppIdFromBuildGradle())

        val releaseBlock = extractBraceBlock(buildGradle, Regex("""\brelease\s*\{"""))
        assertTrue("release must set isDebuggable = false", Regex("""isDebuggable\s*=\s*false""").containsMatchIn(releaseBlock))
        assertTrue("release must set isMinifyEnabled = true", Regex("""isMinifyEnabled\s*=\s*true""").containsMatchIn(releaseBlock))
        assertTrue("release must set isShrinkResources = true", Regex("""isShrinkResources\s*=\s*true""").containsMatchIn(releaseBlock))
        assertTrue(
            "release must use proguard-android-optimize.txt so R8 executes -assumenosideeffects",
            releaseBlock.contains("""getDefaultProguardFile("proguard-android-optimize.txt")"""),
        )
        assertTrue(
            "release must include app/proguard-rules.pro",
            releaseBlock.contains(""""proguard-rules.pro""""),
        )

        val benchmarkBlock = extractBraceBlock(buildGradle, Regex("""create\("benchmark"\)\s*\{"""))
        assertTrue(
            "benchmark buildType must inherit release hardening via initWith(getByName(\"release\"))",
            benchmarkBlock.contains("""initWith(getByName("release"))"""),
        )
        assertFalse(
            "benchmark buildType must not set isDebuggable = true",
            Regex("""isDebuggable\s*=\s*true""").containsMatchIn(benchmarkBlock),
        )
    }

    @Test
    fun `app build gradle enforces compile-time guard against Supabase secret keys and service_role JWTs`() {
        val buildGradle = readNormalized("app/build.gradle.kts")

        assertTrue(
            "app/build.gradle.kts must decode JWT payload with Base64.getUrlDecoder()",
            buildGradle.contains("Base64.getUrlDecoder().decode"),
        )
        assertTrue(
            "app/build.gradle.kts must block sb_secret_ and service_role JWT at build time",
            Regex("""require\(!supabaseKey\.startsWith\("sb_secret_"\)\s*&&\s*!supabaseKey\.startsWith\("sbp_"\)\s*&&\s*\(!supabaseKey\.startsWith\("eyJ"\)\s*\|\|\s*supabaseKeyRole\s*==\s*"anon"\)\)""")
                .containsMatchIn(buildGradle),
        )
        assertTrue(
            "app/build.gradle.kts must require SUPABASE_URL to be empty or https://",
            Regex("""require\(supabaseUrl\.isEmpty\(\)\s*\|\|\s*supabaseUrl\.startsWith\("https://"\)\)""")
                .containsMatchIn(buildGradle),
        )

        // Empirically verify the exact build-script guard predicate against secret and publishable inputs.
        fun isAllowedSupabaseKey(key: String): Boolean {
            val role = key.takeIf { it.startsWith("eyJ") }?.split('.')?.getOrNull(1)
                ?.let { runCatching { String(Base64.getUrlDecoder().decode(it)) }.getOrNull() }
                ?.let { Regex("\"role\"\\s*:\\s*\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
            return !key.startsWith("sb_secret_") && !key.startsWith("sbp_") && (!key.startsWith("eyJ") || role == "anon")
        }

        val header = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val serviceRolePayload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"iss":"supabase","role":"service_role"}""".toByteArray())
        val anonPayload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"iss":"supabase","role":"anon"}""".toByteArray())

        assertFalse(isAllowedSupabaseKey("sb_secret_0123456789abcdef"))
        assertFalse(isAllowedSupabaseKey("$header.$serviceRolePayload.signature"))
        assertTrue(isAllowedSupabaseKey("sb_publishable_0123456789abcdef"))
        assertTrue(isAllowedSupabaseKey("$header.$anonPayload.signature"))
        assertTrue(isAllowedSupabaseKey(""))
    }

    @Test
    fun `gitignore keeps secrets keystores and encrypted navigator asset sources out of version control`() {
        val gitignoreLines = readNormalized(".gitignore")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toSet()

        val requiredEntries = setOf(
            "sect.txt",
            "keystore/",
            "keystore.properties",
            "*.jks",
            "*.keystore",
            "*.pem",
            "*.key",
            ".env",
            "navigator/src/main/assets/map/",
            "navigator/src/main/assets/radio/",
        )
        assertTrue(
            ".gitignore missing secret/asset entries: ${requiredEntries - gitignoreLines}",
            gitignoreLines.containsAll(requiredEntries),
        )
    }

    // -------------------------------------------------------------------------
    // 4. WebView Security Invariants (LksLoginScreen.kt)
    // -------------------------------------------------------------------------

    @Test
    fun `lksLoginScreen adds and clears FLAG_SECURE via DisposableEffect`() {
        val source = readNormalized("app/src/main/java/com/rassvet/lecturial/ui/LksLoginScreen.kt")
        val effectBlock = extractBraceBlock(source, Regex("""DisposableEffect\(window\)\s*\{"""))

        assertTrue(
            "LksLoginScreen must add WindowManager.LayoutParams.FLAG_SECURE",
            effectBlock.contains("window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)"),
        )
        assertTrue(
            "LksLoginScreen must clear WindowManager.LayoutParams.FLAG_SECURE in onDispose",
            Regex("""onDispose\s*\{\s*window\?\.clearFlags\(WindowManager\.LayoutParams\.FLAG_SECURE\)\s*\}""")
                .containsMatchIn(effectBlock),
        )
    }

    @Test
    fun `lksLoginScreen hardens WebView settings tapjacking defense cleanup and forbids JS bridges`() {
        val source = readNormalized("app/src/main/java/com/rassvet/lecturial/ui/LksLoginScreen.kt")

        assertTrue("WebView must disable file access", Regex("""settings\.allowFileAccess\s*=\s*false""").containsMatchIn(source))
        assertTrue("WebView must disable content provider access", Regex("""settings\.allowContentAccess\s*=\s*false""").containsMatchIn(source))
        assertTrue("WebView must enable tapjacking protection", Regex("""filterTouchesWhenObscured\s*=\s*true""").containsMatchIn(source))
        assertTrue("WebView must clear cache after sign-in", source.contains("view.clearCache(true)"))
        assertTrue("WebView must clear history after sign-in", source.contains("view.clearHistory()"))
        assertTrue("WebView must be destroyed on release", Regex("""onRelease\s*=\s*\{\s*it\.destroy\(\)\s*\}""").containsMatchIn(source))

        val forbiddenWebViewApis = listOf(
            "addJavascriptInterface",
            "onReceivedSslError",
            "handler.proceed",
            "allowFileAccessFromFileURLs",
            "allowUniversalAccessFromFileURLs",
            "MIXED_CONTENT_ALWAYS_ALLOW",
            "setWebContentsDebuggingEnabled",
        )
        for (api in forbiddenWebViewApis) {
            assertFalse("LksLoginScreen must not reference dangerous WebView API '$api'", source.contains(api))
        }

        // Verify LksLoginScreen.kt is the sole WebView instantiation in mobile production code.
        val mobileFiles = collectTrackedSourceFiles(listOf("app/src/main", "navigator/src/main"))
            .filter { (rel, _) -> rel.endsWith(".kt") || rel.endsWith(".java") }
        val webViewCreators = mobileFiles
            .filter { (_, file) -> Regex("""\bWebView\s*\(""").containsMatchIn(file.readText()) }
            .map { (rel, _) -> rel }
        assertEquals(
            "Only LksLoginScreen.kt should instantiate WebView",
            listOf("app/src/main/java/com/rassvet/lecturial/ui/LksLoginScreen.kt"),
            webViewCreators,
        )
    }

    @Test
    fun `lksLoginScreen enforces exact siriusuniversity domain check and HTTPS-only main-frame navigation`() {
        val source = readNormalized("app/src/main/java/com/rassvet/lecturial/ui/LksLoginScreen.kt")

        assertTrue(
            "shouldOverrideUrlLoading must restrict main-frame WebView navigation to https + isUniversityHost",
            source.contains("""url.scheme == "https" && isUniversityHost(url.host)"""),
        )
        assertTrue(
            "External browser handoff must allow only https/http schemes and ignore javascript:/file:/intent:",
            source.contains("""if (url.scheme == "https" || url.scheme == "http")"""),
        )
        assertTrue(
            "onPageFinished must verify exact LksClient.BASE host match before reading cookies",
            source.contains("""address.toUri().host != LksClient.BASE.toUri().host"""),
        )
        assertTrue(
            "UNIVERSITY_DOMAIN constant must be pinned to siriusuniversity.ru",
            source.contains("""private const val UNIVERSITY_DOMAIN = "siriusuniversity.ru""""),
        )
        assertTrue(
            "isUniversityHost must check exact match or dot-prefixed subdomain suffix",
            source.contains("""host != null && (host == UNIVERSITY_DOMAIN || host.endsWith(".${'$'}UNIVERSITY_DOMAIN"))"""),
        )

        // Verify the exact domain predicate resists suffix-spoofing and malformed hosts.
        fun isUniversityHost(host: String?): Boolean =
            host != null && (host == "siriusuniversity.ru" || host.endsWith(".siriusuniversity.ru"))

        assertTrue(isUniversityHost("siriusuniversity.ru"))
        assertTrue(isUniversityHost("lks.siriusuniversity.ru"))
        assertTrue(isUniversityHost("sso.lks.siriusuniversity.ru"))

        assertFalse(isUniversityHost(null))
        assertFalse(isUniversityHost(""))
        assertFalse(isUniversityHost("evilsiriusuniversity.ru"))
        assertFalse(isUniversityHost("not-siriusuniversity.ru"))
        assertFalse(isUniversityHost("siriusuniversity.ru.attacker.example"))
        assertFalse(isUniversityHost("siriusuniversity.ru@attacker.example"))
        assertFalse(isUniversityHost("siriusuniversity.ru:443"))
    }

    @Test
    fun `lksRepository clears WebView cookies and WebStorage on sign-in and sign-out`() {
        val source = readNormalized("app/src/main/java/com/rassvet/lecturial/data/lks/LksRepository.kt")
        val connectBlock = extractBraceBlock(source, Regex("""fun\s+connect\([^)]*\)\s*\{"""))
        val disconnectBlock = extractBraceBlock(source, Regex("""fun\s+disconnect\([^)]*\)\s*\{"""))
        val forgetBlock = extractBraceBlock(source, Regex("""private\s+fun\s+forgetWebSession\(\)\s*\{"""))

        assertTrue("connect() must wipe WebView session immediately", connectBlock.contains("forgetWebSession()"))
        assertTrue("disconnect() must wipe WebView session", disconnectBlock.contains("forgetWebSession()"))
        assertTrue("forgetWebSession() must remove all cookies", forgetBlock.contains("removeAllCookies(null)"))
        assertTrue("forgetWebSession() must flush CookieManager", forgetBlock.contains("flush()"))
        assertTrue("forgetWebSession() must clear WebStorage", forgetBlock.contains("WebStorage.getInstance().deleteAllData()"))
    }

    // -------------------------------------------------------------------------
    // 5. Source-Tree Hardcoded Secrets & Dangerous API Scan
    // -------------------------------------------------------------------------

    @Test
    fun `source tree contains zero hardcoded Supabase secret keys PEM private keys or JWTs`() {
        val allSources = collectTrackedSourceFiles(AUDITED_SOURCE_DIRS)
        assertTrue("Expected at least 100 tracked source files to be scanned, got ${allSources.size}", allSources.size >= 100)

        // No actual Supabase secret key credential anywhere in tracked non-test sources.
        val secretKeyHits = scanFilesForPattern(allSources, Regex("""sb_secret_[A-Za-z0-9_-]+"""))
        assertEquals("Hardcoded Supabase secret key found", emptyList<String>(), secretKeyHits)

        // Mobile sources (:app and :navigator) must not even mention the sb_secret_ prefix.
        val mobileSources = collectTrackedSourceFiles(listOf("app/src/main", "navigator/src/main"))
        val mobileSecretPrefixHits = scanFilesForPattern(mobileSources, Regex("""sb_secret_"""))
        assertEquals("Mobile sources must never reference sb_secret_", emptyList<String>(), mobileSecretPrefixHits)

        // No PEM private keys anywhere in tracked non-test sources.
        val privateKeyHits = scanFilesForPattern(allSources, Regex("""-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"""))
        assertEquals("Hardcoded PEM private key found", emptyList<String>(), privateKeyHits)

        // No hardcoded JWT literals anywhere in tracked non-test sources.
        val jwtHits = scanFilesForPattern(
            allSources,
            Regex("""eyJhbGciOi[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+"""),
        )
        assertEquals("Hardcoded JWT literal found", emptyList<String>(), jwtHits)
    }

    @Test
    fun `source tree contains zero TLS hostname verification or custom trust manager bypasses`() {
        val allSources = collectTrackedSourceFiles(AUDITED_SOURCE_DIRS)
        assertTrue("Expected tracked source files to be scanned", allSources.size >= 100)

        val patterns = linkedMapOf(
            "setHostnameVerifier" to Regex("""setHostnameVerifier"""),
            "hostnameVerifier" to Regex("""hostnameVerifier"""),
            "TrustAll" to Regex("""TrustAll"""),
            "ALLOW_ALL_HOSTNAME_VERIFIER" to Regex("""ALLOW_ALL_HOSTNAME_VERIFIER"""),
            "X509TrustManager" to Regex("""X509TrustManager"""),
            "sslSocketFactory" to Regex("""sslSocketFactory"""),
        )

        for ((label, regex) in patterns) {
            val hits = scanFilesForPattern(allSources, regex)
            assertEquals("Forbidden TLS bypass pattern '$label' found", emptyList<String>(), hits)
        }
    }

    @Test
    fun `source tree contains zero WebView SSL error overrides or JavascriptInterface bridges`() {
        val allSources = collectTrackedSourceFiles(AUDITED_SOURCE_DIRS)
        assertTrue("Expected tracked source files to be scanned", allSources.size >= 100)

        val patterns = linkedMapOf(
            "onReceivedSslError" to Regex("""onReceivedSslError"""),
            "handler.proceed" to Regex("""handler\s*\.\s*proceed"""),
            "addJavascriptInterface" to Regex("""addJavascriptInterface"""),
            "@JavascriptInterface" to Regex("""@JavascriptInterface"""),
            "setWebContentsDebuggingEnabled" to Regex("""setWebContentsDebuggingEnabled"""),
        )

        for ((label, regex) in patterns) {
            val hits = scanFilesForPattern(allSources, regex)
            assertEquals("Forbidden WebView API '$label' found", emptyList<String>(), hits)
        }
    }

    @Test
    fun `mobile source tree contains zero world-accessible storage modes raw stdout prints or app info logs`() {
        val mobileSources = collectTrackedSourceFiles(listOf("app/src/main", "navigator/src/main"))
            .filter { (rel, _) -> rel.endsWith(".kt") || rel.endsWith(".java") }
        assertTrue("Expected mobile Kotlin/Java sources to be scanned", mobileSources.size >= 50)

        val forbiddenMobilePatterns = linkedMapOf(
            "MODE_WORLD_READABLE" to Regex("""MODE_WORLD_READABLE"""),
            "MODE_WORLD_WRITEABLE" to Regex("""MODE_WORLD_WRITEABLE"""),
            "printStackTrace()" to Regex("""\.printStackTrace\s*\("""),
            "System.out" to Regex("""\bSystem\.out\b"""),
            "System.err" to Regex("""\bSystem\.err\b"""),
            "println(" to Regex("""\bprintln\s*\("""),
        )
        for ((label, regex) in forbiddenMobilePatterns) {
            val hits = scanFilesForPattern(mobileSources, regex)
            assertEquals("Forbidden mobile pattern '$label' found", emptyList<String>(), hits)
        }

        // :app production code logs only warnings/errors (docs/SECURITY.md); :navigator info logs are stripped by R8.
        val appCode = collectTrackedSourceFiles(listOf("app/src/main"))
            .filter { (rel, _) -> rel.endsWith(".kt") || rel.endsWith(".java") }
        val appVerboseOrInfoLogs = scanFilesForPattern(appCode, Regex("""\bLog\.(v|d|i)\s*\("""))
        assertEquals("app/src/main must not emit Log.v/Log.d/Log.i", emptyList<String>(), appVerboseOrInfoLogs)
    }

    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

        private val COMPONENT_TAGS = listOf("activity", "activity-alias", "service", "receiver", "provider")

        private val REQUIRED_BACKUP_DOMAINS = setOf(
            "root",
            "file",
            "database",
            "sharedpref",
            "external",
            "device_root",
            "device_file",
            "device_database",
            "device_sharedpref",
        )

        private val AUDITED_SOURCE_DIRS = listOf(
            "app/src/main",
            "navigator/src/main",
            "tools",
            "supabase",
            "yandex",
        )

        private val IGNORED_SOURCE_SUBDIRS = setOf(
            "navigator/src/main/assets/map",
            "navigator/src/main/assets/radio",
        )

        private val TEXT_SOURCE_EXTENSIONS = setOf(
            "kt", "java", "xml", "js", "mjs", "cjs", "ts", "py", "sql",
            "json", "pro", "properties", "sh", "ps1", "yaml", "yml", "toml", "html", "txt", "cfg",
        )
    }
}
