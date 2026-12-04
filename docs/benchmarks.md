# Benchmarks

`:benchmark` holds a cold start benchmark (`StartupBenchmark`) and a baseline profile
generator (`BaselineProfileGenerator`). Both need a device or emulator, unlocked and awake.
`just benchmark` runs them.

## Running them beside an installed copy of the app

A run installs the app's `benchmark` build and removes it afterwards. By default that is
`com.cascadiacollections.bauhaus`: on a phone that already has the app, the run installs over
it and then uninstalls it, data included. Give the build the F-Droid suffix to benchmark a
separate package instead:

```sh
./gradlew :benchmark:connectedBenchmarkAndroidTest -Pbauhaus.applicationIdSuffix=.foss
```

The one property renames the app and tells the tests which package to start.

Results are written under
`benchmark/build/outputs/connected_android_test_additional_output/benchmark/connected/<device>/`:
`*-benchmarkData.json`, a Perfetto trace per start, and the generated profile
(`BaselineProfileGenerator_generate-baseline-prof.txt`). `app/src/main/baseline-prof.txt` is
still written by hand; copying the generated one over it is a separate decision.

## Android 17

Macrobenchmark 1.5.0 cannot read start-up times on Android 17: `StartupBenchmark` fails with
"Error with query". 1.6.0-alpha03 can, which is why the module is on an alpha.
Checked on a Pixel 10 (2026-12-03).
