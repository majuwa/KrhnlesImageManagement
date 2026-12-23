plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.spotless)
    alias(libs.plugins.detekt)
    jacoco
}

android {
    namespace = "de.majuwa.android.paper.krhnlesimagemanagement"
    compileSdk {
        version =
            release(37) {
                minorApiLevel = 1
            }
    }

    defaultConfig {
        applicationId = "de.majuwa.android.paper.krhnlesimagemanagement"
        minSdk = 35
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures {
        compose = true
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            // Absolute paths for source-scanning tests (e.g. NoLintSuppressionRegressionTest),
            // so they do not depend on the test JVM's working directory.
            val moduleDir = project.projectDir.absolutePath
            val rootDir = rootProject.projectDir.absolutePath
            all {
                it.systemProperty("krhnles.moduleDir", moduleDir)
                it.systemProperty("krhnles.projectDir", rootDir)
                // Robolectric loads app classes through its own class loader (no code source);
                // without this JaCoCo records no coverage for them.
                it.extensions.configure(JacocoTaskExtension::class.java) {
                    isIncludeNoLocationClasses = true
                    excludes = listOf("jdk.internal.*")
                }
            }
        }
    }
    lint {
        warningsAsErrors = true
        abortOnError = true
        htmlReport = true
    }
}

dependencies {
    // Compose BOM
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material.icons.extended)
    debugImplementation(libs.compose.ui.tooling)

    // Activity & Lifecycle
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)

    // Navigation
    implementation(libs.navigation.compose)

    // Coil (image loading)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    // Video frame thumbnails; registered only through LocalVideoFrameDecoderFactory (service loader off).
    implementation(libs.coil.video)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.datasource.okhttp)

    // WorkManager
    implementation(libs.workmanager)

    // OkHttp
    implementation(libs.okhttp)

    // Login Flow for Nextcloud (resolved locally via composite build submodule)
    implementation(libs.nextcloud.login.flow)

    // ML Kit (object detection for subject-region blur analysis)
    implementation(libs.mlkitObjectDetection)

    // DataStore
    implementation(libs.datastore.preferences)

    // Coroutines
    implementation(libs.coroutines.android)

    // Core
    implementation(libs.androidx.core.ktx)

    // Tests
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.turbine)
    testImplementation(libs.robolectric)
    testImplementation(libs.workmanager.testing)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.mockk)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

spotless {
    kotlin {
        target("src/**/*.kt")
        ktlint()
    }
}

detekt {
    config.setFrom(files("$rootDir/detekt.yml"))
    buildUponDefaultConfig = true
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

android {
    buildTypes {
        debug {
            enableUnitTestCoverage = true
        }
    }
}

tasks.register<JacocoReport>("jacocoTestReport") {
    dependsOn("testDebugUnitTest")
    group = "verification"
    description = "Generate JaCoCo coverage report for debug unit tests."

    reports {
        xml.required.set(true)
        html.required.set(true)
        csv.required.set(false)
    }

    val mainSrc = "$projectDir/src/main/java"
    // AGP's built-in Kotlin compiles to intermediates/built_in_kotlinc; tmp/kotlin-classes is the
    // location of the standalone Kotlin plugin.
    val debugTree = fileTree(layout.buildDirectory) {
        include("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes/**")
        include("tmp/kotlin-classes/debug/**")
        exclude(
            "**/R.class",
            "**/R\$*.class",
            "**/BuildConfig.*",
            "**/Manifest*.*",
            "**/*_Factory.*",
            "**/*_MembersInjector.*",
            // Compose-generated
            "**/*ComposableSingletons*",
        )
    }

    sourceDirectories.setFrom(files(mainSrc))
    classDirectories.setFrom(debugTree)
    executionData.setFrom(
        fileTree(layout.buildDirectory) {
            include("outputs/unit_test_code_coverage/debugUnitTest/testDebugUnitTest.exec")
        },
    )
}
