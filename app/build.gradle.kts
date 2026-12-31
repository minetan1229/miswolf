import com.android.build.api.variant.FilterConfiguration
import org.gradle.api.GradleException

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.roborazzi)
}

val releaseKeystorePath = providers.environmentVariable("MISWOLF_KEYSTORE_PATH").orNull?.takeIf { it.isNotBlank() }
val releaseKeystorePassword = providers.environmentVariable("MISWOLF_KEYSTORE_PASSWORD").orNull?.takeIf { it.isNotBlank() }
val releaseKeyAlias = providers.environmentVariable("MISWOLF_KEY_ALIAS").orNull?.takeIf { it.isNotBlank() }
val releaseKeyPassword = providers.environmentVariable("MISWOLF_KEY_PASSWORD").orNull?.takeIf { it.isNotBlank() }

val signingVarsProvided = listOfNotNull(
    releaseKeystorePath,
    releaseKeystorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
).size

if (signingVarsProvided in 1..3) {
    throw GradleException(
        "Incomplete release signing configuration: set all 4 env vars " +
            "(MISWOLF_KEYSTORE_PATH, MISWOLF_KEYSTORE_PASSWORD, MISWOLF_KEY_ALIAS, MISWOLF_KEY_PASSWORD) " +
            "or leave all unset for unsigned CI builds.",
    )
}

val rawBaseVersionCode = providers.environmentVariable("MISWOLF_BASE_VERSION_CODE").orNull?.trim()
val baseVersionCode = if (rawBaseVersionCode.isNullOrEmpty()) {
    1
} else {
    rawBaseVersionCode.toIntOrNull()?.takeIf { it > 0 }
        ?: throw GradleException("MISWOLF_BASE_VERSION_CODE must be a positive integer, got: '$rawBaseVersionCode'")
}
val appVersionName = providers.environmentVariable("MISWOLF_VERSION_NAME").orNull?.takeIf { it.isNotBlank() } ?: "0.1.0"

android {
    namespace = "com.miswolf.app"
    compileSdk = 35
    ndkVersion = "28.0.13004108"

    defaultConfig {
        applicationId = "com.miswolf.app"
        minSdk = 29
        targetSdk = 35
        versionCode = baseVersionCode
        versionName = appVersionName
        buildConfigField("int", "BASE_VERSION_CODE", "$baseVersionCode")

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    "-DMISWOLF_BUILD_TESTS=OFF"
                )
            }
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = true
        }
    }

    signingConfigs {
        if (releaseKeystorePath != null &&
            releaseKeystorePassword != null &&
            releaseKeyAlias != null &&
            releaseKeyPassword != null
        ) {
            val keystoreFile = file(releaseKeystorePath)
            if (!keystoreFile.isFile) {
                throw GradleException("MISWOLF_KEYSTORE_PATH does not point to an existing file: $releaseKeystorePath")
            }
            create("release") {
                storeFile = keystoreFile
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (signingVarsProvided == 4) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
        compose = true
        prefab = true
    }

    externalNativeBuild {
        cmake {
            path = file("../cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            // miswolf only builds 64-bit native libraries (arm64-v8a, x86_64); strip 32-bit
            // transitive AAR libraries from the universal APK so 16KB ELF alignment holds.
            excludes += listOf(
                "lib/armeabi-v7a/**",
                "lib/x86/**",
            )
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                if (project.hasProperty("excludeRoborazzi")) {
                    it.exclude("**/MiswolfRoborazziTest.class")
                }
                it.testLogging {
                    events("started", "passed", "failed", "skipped")
                }
            }
        }
    }
}

val abiVersionOffsets = mapOf(
    "x86_64" to 1,
    "arm64-v8a" to 2,
)

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val abiName = output.filters
                .find { it.filterType == FilterConfiguration.FilterType.ABI }
                ?.identifier
            val offset = abiVersionOffsets[abiName] ?: 0
            output.versionCode.set(baseVersionCode * 10 + offset)
        }
    }
}

dependencies {
    implementation(project(":core-domain"))
    implementation(project(":ml-separation"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    implementation(libs.google.oboe)
    implementation(libs.onnxruntime.android)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
}
