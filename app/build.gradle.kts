import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Signing comes from the environment (CI secrets, or /home/gsus/kiro/secrets/kiro-app/signing.env locally).
// The keystore never lives in the repository.
val keystorePath: String? = System.getenv("KIRO_KEYSTORE_PATH")

// "Hey Kiro" (0.6): sherpa-onnx keyword spotting. The library is the OFFICIAL release asset of k2-fsa/sherpa-onnx (Apache-2.0),
// pinned by SHA-256 (see docs/KWS-0.6.md); only its Java/Kotlin classes and the arm64-v8a native library go into the app.
// It is fetched once into the Gradle user home, verified, and unpacked into build/sherpa - never committed.
val sherpaVersion = "2.0.3"
val sherpaAarSha256 = "7744a3a8f08f017d59c2d8ed8d9b700345561f5abe9f4e06dc6eaef3a0b977b4"
val sherpaAarUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/sherpa-onnx-static-link-onnxruntime-$sherpaVersion.aar"
val sherpaOut = layout.buildDirectory.dir("sherpa")
val sherpaCache = File(gradle.gradleUserHomeDir, "kiro-cache/sherpa-onnx-static-link-onnxruntime-$sherpaVersion.aar")

fun sha256Of(f: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    f.inputStream().use { input ->
        val buf = ByteArray(1 shl 16)
        while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

val fetchSherpa = tasks.register("fetchSherpaOnnx") {
    inputs.property("sha256", sherpaAarSha256)
    inputs.property("url", sherpaAarUrl)
    outputs.dir(sherpaOut)
    doLast {
        if (!sherpaCache.exists() || sha256Of(sherpaCache) != sherpaAarSha256) {
            sherpaCache.parentFile.mkdirs()
            val tmp = File(sherpaCache.parentFile, sherpaCache.name + ".part")
            URI(sherpaAarUrl).toURL().openStream().use { src -> tmp.outputStream().use { src.copyTo(it) } }
            check(sha256Of(tmp) == sherpaAarSha256) { "sherpa-onnx AAR: SHA-256 stimmt nicht (erwartet $sherpaAarSha256)" }
            tmp.renameTo(sherpaCache)
        }
        val out = sherpaOut.get().asFile
        out.deleteRecursively()
        File(out, "jni/arm64-v8a").mkdirs()
        ZipFile(sherpaCache).use { zip ->
            val wanted = mapOf("classes.jar" to File(out, "classes.jar"), "jni/arm64-v8a/libsherpa-onnx-jni.so" to File(out, "jni/arm64-v8a/libsherpa-onnx-jni.so"))
            for ((name, target) in wanted) {
                val entry = checkNotNull(zip.getEntry(name)) { "sherpa-onnx AAR: $name fehlt" }
                zip.getInputStream(entry).use { src -> target.outputStream().use { src.copyTo(it) } }
            }
        }
    }
}

android {
    namespace = "app.kiro"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.kiro"
        minSdk = 31
        targetSdk = 36
        versionCode = 1000
        versionName = "0.10.0"
        // The server of installs that were made before 0.10 and never stored its address (they relied on the old built-in default).
        // It comes from the build environment, never from the repository: `kiro.legacyServer` in ~/.gradle/gradle.properties, or the
        // KIRO_LEGACY_SERVER secret of the tag build. A build without it has no legacy default and shows the setup screen.
        val legacyServer = providers.gradleProperty("kiro.legacyServer").orElse(providers.environmentVariable("KIRO_LEGACY_SERVER")).orElse("").get().trim()
        buildConfigField("String", "LEGACY_SERVER", "\"" + legacyServer.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
        // The keyword spotter ships for 64-bit ARM only (every phone of the last years); nothing else has native code.
        ndk { abiFilters += "arm64-v8a" }
    }

    sourceSets.getByName("main").jniLibs.srcDir(sherpaOut.map { it.dir("jni") })

    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KIRO_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KIRO_KEY_ALIAS")
                keyPassword = System.getenv("KIRO_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // No R8 for this private sideload app: it cannot be device-tested from CI, and a shrinker mistake
            // (reflection, serialization) would only show up on the phone. ~10 MB more is fine.
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystorePath != null) signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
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
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/LICENSE*", "META-INF/DEPENDENCIES")
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

// The Robolectric flow tests each start a whole app container; with Gradle's default 512 MB the suite ran out of memory (0.9.3).
tasks.withType<Test>().configureEach {
    maxHeapSize = "1536m"
    // A test that fails only on the CI runner (timing) must say why in the log, not just "FAILED".
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL; showCauses = true }
}

// Everything that packs or compiles against the library waits for the (verified) download.
tasks.matching { it.name.matches(Regex("merge.*JniLibFolders|merge.*NativeLibs|strip.*DebugSymbols")) }
    .configureEach { dependsOn(fetchSherpa) }

dependencies {
    implementation(project(":protocol"))
    implementation(files(sherpaOut.map { it.file("classes.jar") }).builtBy(fetchSherpa))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.exifinterface)
    implementation(libs.haze)
    // 0.9.4 "Senden planen": the safety net behind the alarm and the delivery of a scheduled message when the connection comes back.
    implementation(libs.androidx.work.runtime)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.test.ext)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
