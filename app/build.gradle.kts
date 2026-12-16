import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val rawQnnSdkDir: String = ((project.findProperty("qnn.sdk.dir") as String?)
    ?: localProps.getProperty("qnn.sdk.dir")
    ?: "").replace("\\", "/")
val hasExternalQnnSdk: Boolean = rawQnnSdkDir.isNotBlank() && file(rawQnnSdkDir).exists()
val qnnIncludeRoot: String = if (hasExternalQnnSdk) {
    rawQnnSdkDir
} else {
    file("src/main/cpp/third_party/qnn").absolutePath.replace("\\", "/")
}

val gaussSimplifyDir: String = file("src/main/cpp/third_party/GaussSimplify")
    .absolutePath
    .replace("\\", "/")

android {
    namespace = "com.yuha.picosharpqnn"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.yuha.spatialsnap"
        minSdk = 35
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters.add("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-O2", "-fexceptions", "-frtti")
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DQNN_SDK_DIR=$qnnIncludeRoot",
                    "-DGAUSS_SIMPLIFY_DIR=$gaussSimplifyDir"
                )
            }
        }
    }

    androidResources {
        noCompress += listOf(".ply", ".spz", ".glb", ".gltf")
    }

    signingConfigs {
        create("release") {
            val ksFile = file("../../keystore/spatialsnap-release.jks")
            if (ksFile.exists()) {
                storeFile = ksFile
                storePassword = (project.findProperty("release.storePassword") as String?) ?: "SpatialSnap2026!"
                keyAlias = (project.findProperty("release.keyAlias") as String?) ?: "spatialsnap"
                keyPassword = (project.findProperty("release.keyPassword") as String?) ?: "SpatialSnap2026!"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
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

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn("copyQnnSkel")
}
tasks.matching { it.name.contains("Lint", ignoreCase = true) }.configureEach {
    dependsOn("copyQnnSkel")
}
tasks.matching { it.name.matches(Regex("merge.*JniLib.*")) }.configureEach {
    dependsOn("copyQnnLibs")
}

tasks.register<Copy>("copyQnnLibs") {
    description = "Copy QNN Android HTP .so libraries to jniLibs"
    group = "build setup"
    onlyIf { hasExternalQnnSdk }
    val jniDir = file("src/main/jniLibs/arm64-v8a")
    val sdkLibDir = file("$rawQnnSdkDir/lib/aarch64-android")
    from(sdkLibDir) {
        include(
            "libQnnHtp.so",
            "libQnnHtpPrepare.so",
            "libQnnSystem.so",
            "libQnnHtpNetRunExtensions.so",
            "libQnnModelDlc.so",
            "libQnnHtpV68Stub.so",
            "libQnnHtpV69Stub.so",
            "libQnnHtpV73Stub.so",
            "libQnnHtpV75Stub.so",
            "libQnnHtpV79Stub.so",
            "libQnnHtpV81Stub.so",
            "libQnnHtpV68CalculatorStub.so",
            "libQnnHtpV69CalculatorStub.so",
            "libQnnHtpV73CalculatorStub.so",
            "libQnnHtpV75CalculatorStub.so",
            "libQnnHtpV79CalculatorStub.so",
            "libQnnHtpV81CalculatorStub.so"
        )
    }
    into(jniDir)
}

tasks.register<Copy>("copyQnnSkel") {
    description = "Copy QNN Hexagon Skel .so libraries to assets"
    group = "build setup"
    onlyIf { hasExternalQnnSdk }
    val assetDir = file("src/main/assets/qnn_skel")
    val versions = listOf("v68", "v69", "v73", "v75", "v79", "v81")
    versions.forEach { ver ->
        from("$rawQnnSdkDir/lib/hexagon-$ver/unsigned") {
            include("libQnnHtp${ver.replaceFirstChar { it.uppercase() }}Skel.so")
            into(ver)
        }
    }
    into(assetDir)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(platform(libs.spatial.bom))
    implementation(libs.spatial.core)
    implementation(libs.spatial.ui.platform)
    implementation(libs.spatial.ui.foundation)
    implementation(libs.spatial.ui.design)
    implementation(libs.spatial.ui.tracking)
    implementation(libs.spatial.ml.securemr)
    implementation(libs.spatial.ml.readback)
    implementation(libs.androidx.ui.tooling)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appcompat)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    debugImplementation(libs.androidx.ui.tooling.preview)
}

configurations.all {
    resolutionStrategy {
        exclude("androidx.compose.ui", "ui")
        exclude("androidx.compose.ui", "ui-graphics")
        exclude("androidx.compose.ui", "ui-text")
        exclude("androidx.compose.foundation", "foundation")
    }
}
