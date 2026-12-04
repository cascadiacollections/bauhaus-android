package com.cascadiacollections.bauhaus.benchmark

import androidx.test.platform.app.InstrumentationRegistry

/**
 * The package the benchmarks drive. The build passes it as the `bauhausPackage`
 * instrumentation argument (see `benchmark/build.gradle.kts`).
 */
internal val targetPackage: String
    get() = InstrumentationRegistry.getArguments().getString("bauhausPackage")
        ?: "com.cascadiacollections.bauhaus"
