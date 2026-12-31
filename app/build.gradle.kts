plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "io.github.pyjim520.isodroid"
    compileSdk = 34

    val baseVersion = providers.gradleProperty("baseVersion").orNull
        ?: System.getenv("BASE_VERSION")?.takeIf { it.isNotBlank() }
        ?: "1.3.0"

    fun gitOutput(vararg args: String): String? = try {
        val proc = ProcessBuilder(listOf("git") + args)
            .directory(rootDir)
            .redirectErrorStream(true)
            .start()
        val text = proc.inputStream.bufferedReader().readText().trim()
        if (proc.waitFor() == 0 && text.isNotEmpty()) text else null
    } catch (_: Exception) {
        null
    }

    val gitSha = gitOutput("rev-parse", "--short", "HEAD") ?: "nogit"
    val gitDirty = gitOutput("status", "--porcelain")?.isNotEmpty() == true
    val commitCount = gitOutput("rev-list", "--count", "HEAD")?.toIntOrNull() ?: 0

    val resolvedVersionCode = providers.gradleProperty("versionCode").orNull?.toIntOrNull()
        ?: System.getenv("VERSION_CODE")?.toIntOrNull()
        ?: (1000 + commitCount)

    val rawVersionName = providers.gradleProperty("versionName").orNull?.takeIf { it.isNotBlank() }
        ?: System.getenv("VERSION_NAME")?.takeIf { it.isNotBlank() }

    val resolvedVersionName = if (rawVersionName != null) {
        rawVersionName.removePrefix("v") + (if (gitDirty && System.getenv("CI") != "true") "-dirty" else "")
    } else {
        "$baseVersion-dev.$gitSha" + (if (gitDirty) "-dirty" else "")
    }

    defaultConfig {
        applicationId = "io.github.pyjim520.isodroid"
        minSdk = 24
        targetSdk = 34
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName
        buildConfigField("String", "GIT_SHA", "\"$gitSha\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            storeFile = file("../" + System.getenv("KEYSTORE_FILE"))
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }

    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        getByName("release") {
            isMinifyEnabled = false
            val hasKeystore = !System.getenv("KEYSTORE_FILE").isNullOrBlank()
            if (hasKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }

            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        // Compose BOM 2023.08 detectors crash under AGP 8.13 UAST (KotlinUastResolveProviderService NPE).
        checkReleaseBuilds = false
        abortOnError = false
    }
}

// Only javac needs these signatures. app_process uses the device's actual boot-classpath AIDL.
val compileGadgetStubs by tasks.registering(JavaCompile::class) {
    source(fileTree("src/gadgetStubs/java") { include("**/*.java") })
    classpath = files(android.bootClasspath)
    destinationDirectory.set(layout.buildDirectory.dir("gadget-stubs/classes"))
    options.release.set(11)
}
val gadgetStubsJar by tasks.registering(Jar::class) {
    from(compileGadgetStubs)
    archiveFileName.set("gadget-stubs.jar")
    destinationDirectory.set(layout.buildDirectory.dir("gadget-stubs"))
}

dependencies {
    debugCompileOnly(files(gadgetStubsJar))
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.androidx.activity)

    // Compose dependencies
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.icons.extended)
    implementation(libs.androidx.datastore)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.accompanist.systemuicontroller)
    // Activity 级 ViewModel：让控制器在旋转屏幕时不被取消，也不会创建第二个实例。
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.junit)
}
