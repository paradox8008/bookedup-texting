import java.util.Properties

plugins {
    id("com.android.application")
}

val texterVersionCode = (property("texterVersionCode") as String).toInt()
val texterVersionName = property("texterVersionName") as String

// Release signing lives OUTSIDE this repo. Default: ../texter-signing/keystore.properties
// Override with -PtexterSigning=/path/to/keystore.properties or env TEXTER_SIGNING.
val signingPropsFile: File = (findProperty("texterSigning") as String?
    ?: System.getenv("TEXTER_SIGNING"))
    ?.let { file(it) }
    ?: rootProject.file("../texter-signing/keystore.properties")
val signingProps: Properties? = signingPropsFile.takeIf { it.isFile }?.let { f ->
    Properties().apply { f.inputStream().use { load(it) } }
}

android {
    namespace = "com.paradoxdatasystems.bookeduptexter"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.paradoxdatasystems.bookeduptexter"
        minSdk = 26
        targetSdk = 37
        versionCode = texterVersionCode
        versionName = texterVersionName
    }

    signingConfigs {
        if (signingProps != null) {
            create("release") {
                storeFile = File(signingPropsFile.parentFile, signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        // Not distributed through Google Play, so Play-only policy checks don't apply.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.work:work-runtime:2.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation("junit:junit:4.13.2")
    // Real org.json for JVM unit tests (android.jar only has stubs).
    testImplementation("org.json:json:20260814")
}

// ./gradlew dist  -> signed APK + latest.json in <repo>/dist
val distDir = rootProject.layout.projectDirectory.dir("dist")
tasks.register("dist") {
    group = "distribution"
    description = "Builds the signed release APK and writes dist/BookedUp-Texter-<version>.apk + dist/latest.json"
    dependsOn("assembleRelease")
    val apkDir = layout.buildDirectory.dir("outputs/apk/release")
    val vCode = texterVersionCode
    val vName = texterVersionName
    val notes = (findProperty("releaseNotes") as String?) ?: "Bug fixes and improvements."
    val hasSigning = signingProps != null
    inputs.dir(apkDir)
    outputs.dir(distDir)
    doLast {
        check(hasSigning) { "No signing config found; refusing to publish an unsigned APK." }
        val apk = apkDir.get().asFile.listFiles { f -> f.name.endsWith(".apk") }
            ?.singleOrNull() ?: error("Release APK not found in ${apkDir.get().asFile}")
        val out = distDir.asFile
        out.mkdirs()
        apk.copyTo(File(out, "BookedUp-Texter-$vName.apk"), overwrite = true)
        fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        File(out, "latest.json").writeText(
            """
            |{
            |  "versionCode": $vCode,
            |  "versionName": "${esc(vName)}",
            |  "url": "https://app.paradoxdatasystems.com/texter/BookedUp-Texter.apk",
            |  "notes": "${esc(notes)}"
            |}
            |""".trimMargin()
        )
        println("dist: ${out.absolutePath}")
    }
}
