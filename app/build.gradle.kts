import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.Sync
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.parcelize")
    id("com.google.devtools.ksp")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.github.triplet.play")
    alias(libs.plugins.spotless)
}

configurations.configureEach {
    resolutionStrategy.cacheChangingModulesFor(0, "seconds")
}

fun getProps(propName: String): String {
    val propsInEnv = System.getenv("LOCAL_PROPERTIES")
    if (propsInEnv != null) {
        val props = Properties()
        props.load(ByteArrayInputStream(Base64.getDecoder().decode(propsInEnv)))
        val value = props.getProperty(propName)
        if (value != null) {
            return value
        }
    }
    val propsFile = rootProject.file("local.properties")
    if (propsFile.exists()) {
        val props = Properties()
        props.load(FileInputStream(propsFile))
        val value = props.getProperty(propName)
        if (value != null) {
            return value
        }
    }
    return ""
}

fun getVersionProps(propName: String): String {
    val propsFile = rootProject.file("version.properties")
    if (propsFile.exists()) {
        val props = Properties()
        props.load(FileInputStream(propsFile))
        val value = props.getProperty(propName)
        if (value != null) {
            return value
        }
    }
    return ""
}

/**
 * The `key=value` files this build reads for its identity: `libbox.provenance` (written by the
 * kernel's `build_libbox` next to the AAR) and `libbox.lock.properties` (the revision this client
 * claims to package). Both use the Properties format, so one reader answers for both.
 */
fun readKeyValueFile(file: File): Map<String, String> {
    if (!file.isFile) return emptyMap()
    val props = Properties()
    file.inputStream().use { props.load(it) }
    return props.stringPropertyNames().associateWith { props.getProperty(it).trim() }
}

fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 20)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
}

fun ByteArray.indexOfBytes(needle: ByteArray): Int {
    if (needle.isEmpty() || needle.size > size) return -1
    val last = size - needle.size
    outer@ for (start in 0..last) {
        if (this[start] != needle[0]) continue
        for (offset in 1 until needle.size) {
            if (this[start + offset] != needle[offset]) continue@outer
        }
        return start
    }
    return -1
}

/**
 * True when some `libbox.so` inside [aar] contains [needle] as a plain byte run.
 *
 * This is how the kernel's build stamp is read back out of the artifact: `-X
 * github.com/sagernet/sing-box/constant.Version=<version>` is linked in as a NUL-terminated atom
 * (the symbol path itself does not survive), so a byte search for the recorded version is the
 * strongest statement available without a device or a Go toolchain. Measured on a real AAR: a
 * `v0.1.57-4-gff5429df2` build carries the atom `0.1.57-ff5429df2` verbatim in `jni/x86_64/libbox.so`.
 */
fun aarContains(aar: File, needle: String): Boolean {
    val bytes = needle.toByteArray(Charsets.UTF_8)
    if (bytes.size < 4) return false
    ZipFile(aar).use { zip ->
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (!entry.name.endsWith("libbox.so")) continue
            zip.getInputStream(entry).use { input ->
                val chunk = ByteArray(1 shl 20)
                var carry = ByteArray(0)
                while (true) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    val window = ByteArray(carry.size + read)
                    System.arraycopy(carry, 0, window, 0, carry.size)
                    System.arraycopy(chunk, 0, window, carry.size, read)
                    if (window.indexOfBytes(bytes) >= 0) return true
                    // A stamp split across a chunk boundary is the one miss this loop can cause.
                    val keep = minOf(bytes.size - 1, window.size)
                    carry = window.copyOfRange(window.size - keep, window.size)
                }
            }
        }
    }
    return false
}

/**
 * The kernel identity this client packages.
 *
 * Two sources, and the split is deliberate:
 *
 *  * `libbox.provenance` is the PRODUCER's record (the kernel builder writes it next to the AAR);
 *    it wins because it is the only file that describes the bytes themselves.
 *  * `libbox.lock.properties` is THIS repository's claim (which core revision the release ships).
 *    It is filled by the release chain from the kernel run that produced the AARs, and the gate
 *    below refuses a mismatch. It is empty in the repository on purpose: a pin that is written
 *    before the artifact exists is a promise, not a record.
 */
val libboxAar = file("libs/libbox.aar")
val libboxLegacyAar = file("libs/libbox-legacy.aar")
val libboxProvenanceFile = file("libs/libbox.provenance")
// The second ABI, when the release matrix ships one. It cannot be a dependency: its libbox.* classes
// duplicate the first AAR's, and AGP refuses that (checkOtherDebugDuplicateClasses). Only its native
// payload is used, extracted next to the generated jniLibs so the APK keeps one set of classes and
// gets one libbox.so per ABI.
val libboxX8664Aar = file("libs/libbox-x86_64.aar")
val libboxX8664LegacyAar = file("libs/libbox-legacy-x86_64.aar")
// The second ABI's own build record. The digests prove the bytes; this proves WHICH BUILD produced
// them, which is what the primary pair gets from libbox.provenance.
val libboxX8664ProvenanceFile = file("libs/libbox-x86_64.provenance")
val x8664MainJniDir = layout.buildDirectory.dir("generated/libbox-x86_64/main/jniLibs")
val x8664LegacyJniDir = layout.buildDirectory.dir("generated/libbox-x86_64/legacy/jniLibs")
// Declared before the android block on purpose: the source sets below resolve them, and a
// Kotlin script's top-level vals run in order.
val libboxLockFile = rootProject.file("libbox.lock.properties")

// Core identity is NOT a BuildConfig: the ABI splits share one Gradle variant, and building a
// single CORE_COMMIT from the first provenance is exactly how the x86_64 page ended up showing the
// ARM64 revision. The loaded Libbox exposes CoreCommit()/CoreABI(); the client reads those.

android {
    namespace = "io.nekohasekai.sfa"
    compileSdk = 37
    compileSdkMinor = 1

    ndkVersion = "28.0.13004108"

    System.getenv("ANDROID_NDK_HOME")?.let { ndkPath = it }

    ksp {
        arg("room.incremental", "true")
        arg("room.schemaLocation", "${projectDir}/schemas")
    }

    defaultConfig {
        // The product identity. The SOURCE namespace stays io.nekohasekai.sfa on purpose: AIDL,
        // JNI, the Xposed entry lists and the privileged helpers are keyed by the source package,
        // and renaming them would break every contract that is not user-visible. Only the installed
        // application id changes, which is what lets JiejieBox coexist with the original SFA and
        // with Satelite.
        applicationId = "io.github.piggycatbitshadow.jiejiebox"
        minSdk = 24
        targetSdk = 37
        versionCode = getVersionProps("VERSION_CODE").toInt()
        versionName = getVersionProps("VERSION_NAME")
        base.archivesName.set("JiejieBox-${versionName}")
    }

    signingConfigs {
        create("release") {
            storeFile = file("release.keystore")
            storePassword = getProps("KEYSTORE_PASS")
            keyAlias = getProps("ALIAS_NAME")
            keyPassword = getProps("ALIAS_PASS")
        }
    }

    buildTypes {
        debug {
            if (getProps("KEYSTORE_PASS").isNotEmpty()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
            vcsInfo.include = false
        }
    }

    dependenciesInfo {
        includeInApk = false
    }

    flavorDimensions += "vendor"
    productFlavors {
        create("play")
        create("other")
        create("otherLegacy") {
            minSdk = 21
        }
    }

    sourceSets {
        getByName("play") {
            java.directories.add("src/minApi24/java")
            aidl.directories.add("src/minApi24/aidl")
            // The x86_64 payload comes from its own AAR (see extractX8664Libbox): the AAR graph can
            // carry only one set of libbox.* classes, so the second ABI contributes native code only.
            // A plain File, because the Android SourceSet API refuses a Provider.
            jniLibs.srcDir(x8664MainJniDir.get().asFile)
        }
        getByName("other") {
            java.directories.addAll(listOf("src/minApi24/java", "src/github/java"))
            aidl.directories.add("src/minApi24/aidl")
            jniLibs.srcDir(x8664MainJniDir.get().asFile)
        }
        getByName("otherLegacy") {
            java.directories.addAll(listOf("src/minApi21/java", "src/github/java"))
            aidl.directories.add("src/minApi24/aidl")
            jniLibs.srcDir(x8664LegacyJniDir.get().asFile)
        }
    }

    splits {
        abi {
            isEnable = true
            isUniversalApk = true
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Required by android-tree-sitter
        isCoreLibraryDesugaringEnabled = true
    }

    androidResources {
        generateLocaleConfig = true
    }

    bundle {
        language {
            enableSplit = false
        }
    }

    buildFeatures {
        viewBinding = true
        aidl = true
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            // The x86_64 payload is extracted from its own AAR (see extractX8664Libbox): the AAR graph
            // can carry only one set of libbox.* classes, so the second ABI contributes native code
            // and nothing else. An empty directory is harmless.
            // A plain File: the Android SourceSet API refuses a Provider (it cannot tell generated from static).\n            jniLibs.srcDir(layout.buildDirectory.dir("generated/libbox-x86_64/jniLibs").get().asFile)
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        fatal += "NewApi"
    }

    // The extraction feeds mergeJniLibFolders, so it has to run before any packaging task.
    tasks.matching { it.name.startsWith("merge") && it.name.contains("JniLibFolders") }.configureEach {
        dependsOn(extractX8664Libbox)
    }

    applicationVariants.configureEach {
        outputs.configureEach {
            val output = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            var fileName = output.outputFileName
            fileName = fileName.replace("-release", "")
            fileName = fileName.replace("-play", "-play")
            fileName = fileName.replace("-otherLegacy", "-legacy-android-5")
            fileName = fileName.replace("-other", "")
            output.outputFileName = fileName
        }
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")

    // libbox
    "playImplementation"(files("libs/libbox.aar"))
    "otherImplementation"(files("libs/libbox.aar"))
    "otherLegacyImplementation"(files("libs/libbox-legacy.aar"))

    // API level specific versions
    val appCompatVersion24 = "1.8.0"
    val navigationVersion24 = "2.10.2"
    val guavaVersion24 = "33.8.0-android"
    val lifecycleVersion24 = "2.11.1"
    val roomVersion24 = "2.8.5"
    val workVersion24 = "2.12.0"
    val cameraVersion24 = "1.7.0"
    val browserVersion24 = "1.10.0"
    val webkitVersion24 = "1.18.0"
    val coreVersion24 = "1.19.1"
    val materialVersion24 = "1.14.0"

    val appCompatVersion21 = "1.7.1"
    val navigationVersion21 = "2.9.8"
    val guavaVersion21 = "33.4.8-android"
    val lifecycleVersion21 = "2.9.4"
    val roomVersion21 = "2.7.2"
    val workVersion21 = "2.10.5"
    val cameraVersion21 = "1.4.2"
    val browserVersion21 = "1.9.0"
    val webkitVersion21 = "1.14.0"
    val coreVersion21 = "1.17.0"
    val materialVersion21 = "1.13.0"

    // Common dependencies (no API level difference)
    implementation("androidx.constraintlayout:constraintlayout:2.2.2")
    implementation("com.google.zxing:core:3.5.4")
    implementation("androidx.coordinatorlayout:coordinatorlayout:1.3.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    // Explicit HTTP-proxy transport for subscription updates (S-A): HTTP proxy with Basic auth,
    // CONNECT for https targets, cancel/timeouts/redirects. App-update HTTP stays on libbox.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.android.tools.smali:smali-dexlib2:3.0.10") {
        exclude(group = "com.google.guava", module = "guava")
    }

    // API 24+ dependencies (play/other)
    "playImplementation"("androidx.appcompat:appcompat:$appCompatVersion24")
    "playImplementation"("androidx.navigation:navigation-fragment-ktx:$navigationVersion24")
    "playImplementation"("androidx.navigation:navigation-ui-ktx:$navigationVersion24")
    "playImplementation"("com.google.guava:guava:$guavaVersion24")
    "playImplementation"("androidx.lifecycle:lifecycle-livedata-ktx:$lifecycleVersion24")
    "playImplementation"("androidx.lifecycle:lifecycle-viewmodel-ktx:$lifecycleVersion24")
    "playImplementation"("androidx.lifecycle:lifecycle-process:$lifecycleVersion24")
    "playImplementation"("androidx.room:room-runtime:$roomVersion24")
    "playImplementation"("androidx.work:work-runtime-ktx:$workVersion24")
    "playImplementation"("androidx.camera:camera-view:$cameraVersion24")
    "playImplementation"("androidx.camera:camera-lifecycle:$cameraVersion24")
    "playImplementation"("androidx.camera:camera-camera2:$cameraVersion24")
    "playImplementation"("androidx.browser:browser:$browserVersion24")
    "playImplementation"("androidx.webkit:webkit:$webkitVersion24")
    "playImplementation"("androidx.core:core-ktx:$coreVersion24")
    "playImplementation"("com.google.android.material:material:$materialVersion24")
    "playAnnotationProcessor"("androidx.room:room-compiler:$roomVersion24")
    "kspPlay"("androidx.room:room-compiler:$roomVersion24")

    "otherImplementation"("androidx.appcompat:appcompat:$appCompatVersion24")
    "otherImplementation"("androidx.navigation:navigation-fragment-ktx:$navigationVersion24")
    "otherImplementation"("androidx.navigation:navigation-ui-ktx:$navigationVersion24")
    "otherImplementation"("com.google.guava:guava:$guavaVersion24")
    "otherImplementation"("androidx.lifecycle:lifecycle-livedata-ktx:$lifecycleVersion24")
    "otherImplementation"("androidx.lifecycle:lifecycle-viewmodel-ktx:$lifecycleVersion24")
    "otherImplementation"("androidx.lifecycle:lifecycle-process:$lifecycleVersion24")
    "otherImplementation"("androidx.room:room-runtime:$roomVersion24")
    "otherImplementation"("androidx.work:work-runtime-ktx:$workVersion24")
    "otherImplementation"("androidx.camera:camera-view:$cameraVersion24")
    "otherImplementation"("androidx.camera:camera-lifecycle:$cameraVersion24")
    "otherImplementation"("androidx.camera:camera-camera2:$cameraVersion24")
    "otherImplementation"("androidx.browser:browser:$browserVersion24")
    "otherImplementation"("androidx.webkit:webkit:$webkitVersion24")
    "otherImplementation"("androidx.core:core-ktx:$coreVersion24")
    "otherImplementation"("com.google.android.material:material:$materialVersion24")
    "kspOther"("androidx.room:room-compiler:$roomVersion24")

    // API 21 dependencies (otherLegacy)
    "otherLegacyImplementation"("androidx.appcompat:appcompat:$appCompatVersion21")
    "otherLegacyImplementation"("androidx.navigation:navigation-fragment-ktx:$navigationVersion21")
    "otherLegacyImplementation"("androidx.navigation:navigation-ui-ktx:$navigationVersion21")
    "otherLegacyImplementation"("com.google.guava:guava:$guavaVersion21")
    "otherLegacyImplementation"("androidx.lifecycle:lifecycle-livedata-ktx:$lifecycleVersion21")
    "otherLegacyImplementation"("androidx.lifecycle:lifecycle-viewmodel-ktx:$lifecycleVersion21")
    "otherLegacyImplementation"("androidx.lifecycle:lifecycle-process:$lifecycleVersion21")
    "otherLegacyImplementation"("androidx.room:room-runtime:$roomVersion21")
    "otherLegacyImplementation"("androidx.work:work-runtime-ktx:$workVersion21")
    "otherLegacyImplementation"("androidx.camera:camera-view:$cameraVersion21")
    "otherLegacyImplementation"("androidx.camera:camera-lifecycle:$cameraVersion21")
    "otherLegacyImplementation"("androidx.camera:camera-camera2:$cameraVersion21")
    "otherLegacyImplementation"("androidx.browser:browser:$browserVersion21")
    "otherLegacyImplementation"("androidx.webkit:webkit:$webkitVersion21")
    "otherLegacyImplementation"("androidx.core:core-ktx:$coreVersion21")
    "otherLegacyImplementation"("com.google.android.material:material:$materialVersion21")
    "kspOtherLegacy"("androidx.room:room-compiler:$roomVersion21")

    // Configuration editor: sora-editor (tree-sitter) for API 24+, EditorKit kept for legacy
    val soraVersion = "0.23.6"
    val treeSitterVersion = "4.3.3"
    "playImplementation"("io.github.Rosemoe.sora-editor:editor:$soraVersion")
    "playImplementation"("io.github.Rosemoe.sora-editor:language-treesitter:$soraVersion")
    "playImplementation"("com.itsaky.androidide.treesitter:android-tree-sitter:$treeSitterVersion")
    "playImplementation"("com.itsaky.androidide.treesitter:tree-sitter-json:$treeSitterVersion")
    "otherImplementation"("io.github.Rosemoe.sora-editor:editor:$soraVersion")
    "otherImplementation"("io.github.Rosemoe.sora-editor:language-treesitter:$soraVersion")
    "otherImplementation"("com.itsaky.androidide.treesitter:android-tree-sitter:$treeSitterVersion")
    "otherImplementation"("com.itsaky.androidide.treesitter:tree-sitter-json:$treeSitterVersion")
    "otherLegacyImplementation"("com.blacksquircle.ui:editorkit:2.2.0")
    "otherLegacyImplementation"("com.blacksquircle.ui:language-json:2.2.0")

    // Play Store specific
    "playImplementation"("com.google.android.play:app-update-ktx:2.1.0")
    "playImplementation"("com.google.android.gms:play-services-mlkit-barcode-scanning:18.3.1")

    // Shizuku (play and other flavors, API 24+ only)
    val shizukuVersion = "13.1.5"
    "playImplementation"("dev.rikka.shizuku:api:$shizukuVersion")
    "playImplementation"("dev.rikka.shizuku:provider:$shizukuVersion")
    "otherImplementation"("dev.rikka.shizuku:api:$shizukuVersion")
    "otherImplementation"("dev.rikka.shizuku:provider:$shizukuVersion")

    // libsu for ROOT package query (all flavors)
    val libsuVersion = "6.0.0"
    "playImplementation"("com.github.topjohnwu.libsu:core:$libsuVersion")
    "playImplementation"("com.github.topjohnwu.libsu:service:$libsuVersion")
    "otherImplementation"("com.github.topjohnwu.libsu:core:$libsuVersion")
    "otherImplementation"("com.github.topjohnwu.libsu:service:$libsuVersion")
    "otherLegacyImplementation"("com.github.topjohnwu.libsu:core:$libsuVersion")
    "otherLegacyImplementation"("com.github.topjohnwu.libsu:service:$libsuVersion")

    // Compose dependencies - API 24+ (play/other)
    val composeBom24 = platform("androidx.compose:compose-bom:2026.12.00")
    val activityVersion24 = "1.13.0"

    "playImplementation"(composeBom24)
    "playImplementation"("androidx.compose.material3:material3")
    "playImplementation"("androidx.compose.material3.adaptive:adaptive")
    "playImplementation"("androidx.compose.ui:ui")
    "playImplementation"("androidx.compose.ui:ui-tooling-preview")
    "playImplementation"("androidx.compose.material:material-icons-extended")
    "playImplementation"("androidx.activity:activity-compose:$activityVersion24")
    "playImplementation"("androidx.navigation:navigation-compose:$navigationVersion24")
    "playImplementation"("androidx.lifecycle:lifecycle-viewmodel-compose:$lifecycleVersion24")
    "playImplementation"("androidx.compose.runtime:runtime-livedata")

    "otherImplementation"(composeBom24)
    "otherImplementation"("androidx.compose.material3:material3")
    "otherImplementation"("androidx.compose.material3.adaptive:adaptive")
    "otherImplementation"("androidx.compose.ui:ui")
    "otherImplementation"("androidx.compose.ui:ui-tooling-preview")
    "otherImplementation"("androidx.compose.material:material-icons-extended")
    "otherImplementation"("androidx.activity:activity-compose:$activityVersion24")
    "otherImplementation"("androidx.navigation:navigation-compose:$navigationVersion24")
    "otherImplementation"("androidx.lifecycle:lifecycle-viewmodel-compose:$lifecycleVersion24")
    "otherImplementation"("androidx.compose.runtime:runtime-livedata")

    // Compose dependencies - API 21 (otherLegacy)
    val composeBom21 = platform("androidx.compose:compose-bom:2025.10.00")
    val activityVersion21 = "1.11.0"

    "otherLegacyImplementation"(composeBom21)
    "otherLegacyImplementation"("androidx.compose.material3:material3")
    "otherLegacyImplementation"("androidx.compose.material3.adaptive:adaptive")
    "otherLegacyImplementation"("androidx.compose.ui:ui")
    "otherLegacyImplementation"("androidx.compose.ui:ui-tooling-preview")
    "otherLegacyImplementation"("androidx.compose.material:material-icons-extended")
    "otherLegacyImplementation"("androidx.activity:activity-compose:$activityVersion21")
    "otherLegacyImplementation"("androidx.navigation:navigation-compose:$navigationVersion21")
    "otherLegacyImplementation"("androidx.lifecycle:lifecycle-viewmodel-compose:$lifecycleVersion21")
    "otherLegacyImplementation"("androidx.compose.runtime:runtime-livedata")

    // Debug/Test dependencies
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    "androidTestPlayImplementation"(composeBom24)
    "androidTestOtherImplementation"(composeBom24)
    "androidTestOtherLegacyImplementation"(composeBom21)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    // Plain JVM tests: the compatibility behaviour that has to be inherited from the mature
    // client is pure data logic, so it must be testable without a device or an emulator.
    testImplementation("junit:junit:4.13.2")

    // Common Compose-related libraries
    implementation("sh.calvin.reorderable:reorderable:3.1.0")
    implementation("com.github.jeziellago:compose-markdown:0.7.3")
    implementation("org.kodein.emoji:emoji-kt:2.5.0")

    // Terminal emulator
    val libghosttyVersion = "0.1.0-SNAPSHOT"
    implementation("io.github.sagernet:libghostty-android:$libghosttyVersion")
    implementation("io.github.sagernet:libghostty-android-extras:$libghosttyVersion")
    "playImplementation"("io.github.sagernet:libghostty-android-compose:$libghosttyVersion")
    "otherImplementation"("io.github.sagernet:libghostty-android-compose:$libghosttyVersion")
    "otherLegacyImplementation"("io.github.sagernet:libghostty-android-compose-legacy:$libghosttyVersion")

    // Xposed API for self-hooking VPN hide module
    compileOnly("de.robv.android.xposed:api:82")
    compileOnly(project(":libxposed-api"))
}

// ---------------------------------------------------------------------------
// Kernel provenance gate
//
// The client packages two kernel AARs - libbox.aar for play/other and libbox-legacy.aar for the
// API 21 otherLegacy flavor - and both are produced by the kernel CI workflow
// `.github/workflows/android-core-arm64.yml` from ONE commit. Nothing in this repository used to
// record which revision that was, so an AAR could be copied from any build and the APK would still
// call itself 1.15.0-alpha.13.
//
// `libbox.provenance` (written by the kernel's build_libbox next to the AAR) is the producer's own
// record: commit, version, and the resolved tags per variant. This gate refuses to build when:
//
//   * an AAR is packaged but no provenance travels with it (the APK would carry an unlabelled core);
//   * the recorded commit is not a revision, or the recorded tag sets are absent;
//   * libbox.lock.properties names a coreCommit and the provenance disagrees (a release chain that
//     fetched one revision and packaged another);
//   * libbox.lock.properties records an AAR digest and the bytes disagree;
//   * the AAR does not contain the version atom its provenance records (a relabelled or stale AAR);
//   * the two variants claim the same profile: android-main carries with_naive_outbound and
//     android-legacy does not. The kernel workflow owns the FULL tag policy; this asserts only the
//     one difference the dual-AAR packaging exists for, so a "legacy" AAR that is really the main
//     build fails here instead of at runtime on an API 21 device.
//
// A missing AAR is not a failure: this project supports building without one (the dependency is an
// optional file), and the gate must not break an IDE sync. Once an AAR IS packaged, every check is
// fatal.
// ---------------------------------------------------------------------------
// Copies jni/x86_64/libbox.so out of the x86_64 AARs into a generated jniLibs directory.
//
// A Gradle `Copy`-free implementation on purpose: an AAR is a zip, and the file has to be named
// libbox.so inside lib/x86_64/ or the loader will not find it. Doing this in a task keeps the AAR in
// app/libs as the single source of the bytes, so the digest check below and the packaged .so cannot
// drift apart.
val extractX8664Libbox = tasks.register("extractX8664Libbox") {
    group = "build"
    description = "Extract jni/x86_64/libbox.so from the x86_64 kernel AARs, one directory per variant"
    inputs.files(libboxX8664Aar, libboxX8664LegacyAar).optional()
    // Its own input: a change to the record alone (a re-staged provenance) must re-run the check
    // instead of leaving the task UP-TO-DATE with a stale verdict.
    inputs.file(libboxX8664ProvenanceFile).withPropertyName("libboxX8664Provenance").optional()
    outputs.dirs(x8664MainJniDir, x8664LegacyJniDir)

    doLast {
        // The two variants carry DIFFERENT native code (the legacy profile drops with_naive_outbound
        // and the rest), so they cannot share one directory: whichever was extracted last would win
        // for every flavor. Each flavor gets the payload its AAR dependency would have provided.
        fun extract(aar: java.io.File, into: File) {
            val target = File(into, "x86_64")
            target.mkdirs()
            if (!aar.isFile) return
            ZipFile(aar).use { archive ->
                val entry = archive.getEntry("jni/x86_64/libbox.so")
                    ?: throw GradleException("no x86_64 payload inside ${aar.name}")
                archive.getInputStream(entry).use { input ->
                    File(target, "libbox.so").outputStream().use { output -> input.copyTo(output) }
                }
            }
            logger.lifecycle("extractX8664Libbox: ${aar.name} -> ${File(target, "libbox.so")}")
        }
        extract(libboxX8664Aar, x8664MainJniDir.get().asFile)
        extract(libboxX8664LegacyAar, x8664LegacyJniDir.get().asFile)
    }
}

val verifyLibboxProvenance = tasks.register("verifyLibboxProvenance") {
    group = "verification"
    description = "Assert every packaged libbox AAR is the kernel build its provenance records"
    inputs.file(libboxAar).withPropertyName("libboxAar").optional()
    inputs.file(libboxLegacyAar).withPropertyName("libboxLegacyAar").optional()
    inputs.files(libboxX8664Aar, libboxX8664LegacyAar).optional()
    inputs.file(libboxProvenanceFile).withPropertyName("libboxProvenance").optional()
    inputs.file(libboxLockFile).withPropertyName("libboxLock").optional()

    val aars = listOf(libboxAar, libboxLegacyAar)
    val provenanceFile = libboxProvenanceFile
    val lockFile = libboxLockFile

    doLast {
        val provenance = readKeyValueFile(provenanceFile)
        val lock = readKeyValueFile(lockFile)
        val packaged = aars.filter { it.isFile }

        if (packaged.isEmpty()) {
            logger.lifecycle(
                "verifyLibboxProvenance: no AAR in app/libs - skipping (this build packages no kernel library)",
            )
            return@doLast
        }

        if (provenance.isEmpty()) {
            throw GradleException(
                """
                app/libs/libbox.provenance is missing, but ${packaged.joinToString(", ") { it.name }} is packaged.
                The kernel builder writes that record next to the AAR, and it is the only file that says which
                revision the bytes are. CI publishes it with the artifact:
                  gh run download <run> --name android-core-arm64-records-<sha>   # libbox.provenance
                  gh run download <run> --name android-core-arm64-legacy-<sha>   # libbox-legacy.aar
                Put libbox.provenance next to the AARs in app/libs/ and retry.
                """.trimIndent(),
            )
        }

        val commit = provenance["commit"].orEmpty()
        val version = provenance["version"].orEmpty()
        val sha40 = Regex("^[0-9a-f]{40}$")
        if (!sha40.matches(commit)) {
            throw GradleException(
                "libbox.provenance records commit '$commit', which is not a 40-hex revision. The AAR cannot be attributed.",
            )
        }
        if (version.isEmpty()) {
            throw GradleException("libbox.provenance records no version; the packaged AAR cannot be attributed.")
        }

        val mainTags = provenance["tags.android-main"].orEmpty()
        val legacyTags = provenance["tags.android-legacy"].orEmpty()
        if (mainTags.isEmpty() || legacyTags.isEmpty()) {
            throw GradleException(
                "libbox.provenance does not record both tags.android-main and tags.android-legacy. " +
                    "It was not written by the kernel's build_libbox, so the packaged AARs cannot be compared.",
            )
        }
        fun hasTag(tags: String, tag: String) = tags.split(",").any { it.trim() == tag }
        if (!hasTag(mainTags, "with_naive_outbound")) {
            throw GradleException(
                "libbox.provenance tags.android-main does not carry with_naive_outbound, so the AAR this build " +
                    "packages for play/other is not the naive-enabled build. Lineage: $mainTags",
            )
        }
        if (hasTag(legacyTags, "with_naive_outbound")) {
            throw GradleException(
                "libbox.provenance tags.android-legacy carries with_naive_outbound. The API 21 AAR must not link " +
                    "the naive outbound (it is the build without Cronet); a legacy AAR that does is a main build " +
                    "renamed. Lineage: $legacyTags",
            )
        }

        // The second ABI, when the release ships one. Its bytes are pinned by their own keys, so a
        // rotation of one ABI cannot silently validate the other; declaring the keys without staging
        // the AAR - or the reverse - is a build error rather than a silently arm64-only release.
        val x8664 = listOf(libboxX8664Aar, libboxX8664LegacyAar).filter { it.isFile }
        val x8664Keys = listOf("libboxX8664Sha256", "libboxLegacyX8664Sha256")
        val declared = x8664Keys.filter { !lock[it].orEmpty().isEmpty() }
        if (x8664.isNotEmpty() && declared.size != x8664Keys.size) {
            throw GradleException(
                "x86_64 AARs are staged but libbox.lock.properties records only ${declared.size} of the " +
                    "two ABI digests ($x8664Keys); the release matrix cannot be half-pinned.",
            )
        }
        if (x8664.isEmpty() && declared.isNotEmpty()) {
            throw GradleException(
                "libbox.lock.properties pins x86_64 (${declared.joinToString(", ")}) but app/libs has no " +
                    "x86_64 AAR; an update offered for that ABI would install an APK with no kernel.",
            )
        }
        if (x8664.isNotEmpty()) {
            // The commit the ABI's own record names must be the one the lock pins, and the version atom
            // must be inside both AARs: a digest proves the bytes are the ones recorded, and this proves
            // the build behind them is the one named.
            val x8664Provenance = readKeyValueFile(libboxX8664ProvenanceFile)
            if (x8664Provenance.isEmpty()) {
                throw GradleException(
                    "app/libs/libbox-x86_64.provenance is missing, but the x86_64 AARs are staged. " +
                        "The kernel writes that record next to the AAR; without it the second ABI's " +
                        "bytes are pinned but its build is not.",
                )
            }
            val x8664Commit = x8664Provenance["commit"].orEmpty()
            val lockX8664Commit = lock["coreCommitX8664"].orEmpty()
            if (!x8664Commit.equals(lockX8664Commit, ignoreCase = true)) {
                throw GradleException(
                    "the x86_64 AARs were built from a different commit than the lock pins.\n" +
                        "libbox.lock.properties coreCommitX8664 : $lockX8664Commit\n" +
                        "app/libs/libbox-x86_64.provenance    : $x8664Commit",
                )
            }
            val x8664Version = x8664Provenance["version"].orEmpty()
            if (x8664Version.length < 5) {
                throw GradleException("libbox-x86_64.provenance records no version; the ABI cannot be attributed.")
            }
            for (aar in x8664) {
                if (!aarContains(aar, x8664Version)) {
                    throw GradleException(
                        "${aar.name} does not contain the version atom '$x8664Version' its x86_64 record claims.",
                    )
                }
            }
            logger.lifecycle("verifyLibboxProvenance: x86_64 provenance is $x8664Commit ($x8664Version)")
        }

        for (aar in x8664) {
            val key = if (aar.name.contains("legacy")) "libboxLegacyX8664Sha256" else "libboxX8664Sha256"
            val expected = lock[key].orEmpty()
            val actual = sha256Of(aar)
            if (!expected.equals(actual, ignoreCase = true)) {
                throw GradleException(
                    "${aar.name} is not the x86_64 bytes this client records.\n" +
                        "libbox.lock.properties $key : $expected\n" +
                        "app/libs/${aar.name} sha256        : $actual",
                )
            }
            logger.lifecycle("verifyLibboxProvenance: ${aar.name} sha256 matches libbox.lock.properties")
        }

        val lockCommit = lock["coreCommit"].orEmpty()
        if (lockCommit.isNotEmpty()) {
            if (!sha40.matches(lockCommit)) {
                throw GradleException(
                    "libbox.lock.properties coreCommit '$lockCommit' is not a 40-hex revision.",
                )
            }
            if (!lockCommit.equals(commit, ignoreCase = true)) {
                throw GradleException(
                    """
                    The packaged core is not the revision this client pins.
                      libbox.provenance commit : $commit
                      libbox.lock.properties   : $lockCommit
                    Fetch the AARs built from the pinned revision (the kernel CI run for that commit) instead of
                    editing the lock to match a local build.
                    """.trimIndent(),
                )
            }
        } else {
            logger.warn(
                "verifyLibboxProvenance: libbox.lock.properties has no coreCommit. The build is attributable " +
                    "(provenance commit $commit) but the release pin is unset; a release build must fill it.",
            )
        }

        packaged.forEach { aar ->
            val digestKey = if (aar.name == "libbox.aar") "libboxSha256" else "libboxLegacySha256"
            val expectedDigest = lock[digestKey].orEmpty()
            if (expectedDigest.isNotEmpty()) {
                val actualDigest = sha256Of(aar)
                if (!actualDigest.equals(expectedDigest, ignoreCase = true)) {
                    throw GradleException(
                        """
                        ${aar.name} is not the bytes this client records.
                          libbox.lock.properties $digestKey : $expectedDigest
                          actual sha256                     : $actualDigest
                        The lock records the artifact the kernel CI published for the pinned revision; these bytes are
                        a different build. Replace the AAR (do not edit the lock).
                        """.trimIndent(),
                    )
                }
                logger.lifecycle("verifyLibboxProvenance: ${aar.name} sha256 matches libbox.lock.properties")
            } else {
                logger.warn(
                    "verifyLibboxProvenance: libbox.lock.properties records no $digestKey; ${aar.name} is checked " +
                        "by revision only.",
                )
            }

            // The version atom is what the kernel linked into this very .so. A stamp shorter than 5
            // bytes is too weak to search for, and that is recorded rather than assumed away.
            if (version.length >= 5) {
                if (!aarContains(aar, version)) {
                    throw GradleException(
                        """
                        ${aar.name} does not contain the version its provenance records.
                          provenance version : $version
                        The AAR was not produced by the build that wrote libbox.provenance - it is a different
                        revision with the same file name. Replace it with the artifact published for this core.
                        """.trimIndent(),
                    )
                }
            } else {
                logger.warn(
                    "verifyLibboxProvenance: provenance version '$version' is shorter than 5 bytes; the atom " +
                        "search was skipped for ${aar.name}.",
                )
            }
        }

        logger.lifecycle(
            "verifyLibboxProvenance: OK - ${packaged.joinToString(", ") { it.name }} from core " +
                "${commit.take(12)} (version $version)",
        )
    }
}

// preBuild is the common ancestor of every variant's pre<...>Build, so the gate runs for
// assembleOtherLegacyRelease, assembleOtherRelease and the play flavor alike - the legacy AAR is the
// one with no other consumer, and it must not be the one variant that skips verification. Matching
// both shapes keeps the wiring alive if a future AGP renames the shared hook.
tasks.matching { it.name == "preBuild" || (it.name.startsWith("pre") && it.name.endsWith("Build")) }.configureEach {
    dependsOn(verifyLibboxProvenance)
}

val playCredentialsJSON = rootProject.file("service-account-credentials.json")
if (playCredentialsJSON.exists()) {
    play {
        serviceAccountCredentials.set(playCredentialsJSON)
        defaultToAppBundles.set(true)
        val version = getVersionProps("VERSION_NAME")
        track.set(
            if (version.contains("alpha") || version.contains("beta")/* || version.contains("rc")*/) {
                "beta"
            } else {
                "production"
            }
        )
    }
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

spotless {
    kotlin {
        target("src/**/*.kt")
        ktlint(libs.versions.ktlint.get())
            .editorConfigOverride(mapOf(
                "ktlint_standard_backing-property-naming" to "disabled",
                "ktlint_standard_blank-line-before-declaration" to "disabled",
                "ktlint_standard_blank-line-between-when-conditions" to "disabled",
                "ktlint_standard_filename" to "disabled",
                "ktlint_standard_max-line-length" to "disabled",
                "ktlint_standard_property-naming" to "disabled",
            ))
    }
    java {
        target("src/**/*.java")
        googleJavaFormat()
    }
}
