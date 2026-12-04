plugins {
    alias(libs.plugins.android.test)
}

android {
    namespace = "com.cascadiacollections.bauhaus.benchmark"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        // foss is the flavor that ships; without a choice the build cannot pick one.
        missingDimensionStrategy("mode", "foss")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The app's package for this build: the same suffix property :app reads, so
        // -Pbauhaus.applicationIdSuffix=.foss benchmarks a copy that installs beside
        // the phone's own app instead of over it. See docs/benchmarks.md.
        testInstrumentationRunnerArguments["bauhausPackage"] = "com.cascadiacollections.bauhaus" +
            providers.gradleProperty("bauhaus.applicationIdSuffix").orElse("").get()
    }

    buildTypes {
        create("benchmark") {
            isDebuggable = true
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }

    targetProjectPath = ":app"
    experimentalProperties["android.experimental.self-instrumenting"] = true
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    // Patched minimum for Wire, which benchmark-common pulls in transitively.
    constraints {
        implementation(libs.wire.runtime.benchmark)
        implementation(libs.wire.runtime.jvm.benchmark)
    }
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.junit)
    implementation(libs.androidx.test.runner)
    implementation(libs.benchmark.macro.junit4)
    implementation(libs.androidx.test.uiautomator)
}
