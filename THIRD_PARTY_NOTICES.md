# Third-Party Notices

`miswolf` is licensed under the MIT License (`LICENSE`). All runtime and native dependencies bundled in distributed APKs are strictly limited to **MIT** and **Apache-2.0** licenses. Versions and Maven coordinates below align verbatim with `gradle/libs.versions.toml` and `contracts/v1/fixtures/model_manifest_*.json`.

## 1. Runtime & Native Dependencies Bundled in Distributed APKs

Only **MIT** and **Apache-2.0** licensed components are permitted in this section.

### Native Audio & ML Runtime

- **Google Oboe** (`com.google.oboe:oboe:1.9.3`) — Apache-2.0
- **ONNX Runtime Mobile** (`com.microsoft.onnxruntime:onnxruntime-android:1.22.0`) — MIT
- **Android NDK `libc++_shared.so`** (NDK `28.0.13004108`, `ANDROID_STL=c++_shared`) — `Apache-2.0 WITH LLVM-exception`

### Kotlin Runtime & Standard Libraries

- **Kotlin** (`org.jetbrains.kotlin:kotlin-stdlib:2.0.21`) — Apache-2.0
- **kotlinx.serialization** (`org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3`) — Apache-2.0
- **kotlinx.coroutines Core** (`org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0`) — Apache-2.0 (declared in version catalog; transitive via `kotlinx-coroutines-android`)
- **kotlinx.coroutines Android** (`org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0`) — Apache-2.0

### AndroidX & Jetpack Compose

- **AndroidX Core KTX** (`androidx.core:core-ktx:1.15.0`) — Apache-2.0
- **AndroidX Core SplashScreen** (`androidx.core:core-splashscreen:1.0.1`) — Apache-2.0
- **AndroidX Activity Compose** (`androidx.activity:activity-compose:1.9.3`) — Apache-2.0
- **AndroidX Lifecycle Runtime KTX** (`androidx.lifecycle:lifecycle-runtime-ktx:2.8.7`) — Apache-2.0
- **AndroidX Lifecycle Runtime Compose** (`androidx.lifecycle:lifecycle-runtime-compose:2.8.7`) — Apache-2.0
- **AndroidX Lifecycle ViewModel Compose** (`androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7`) — Apache-2.0
- **AndroidX Navigation Compose** (`androidx.navigation:navigation-compose:2.8.5`) — Apache-2.0
- **AndroidX Compose BOM** (`androidx.compose:compose-bom:2024.12.01`) — Apache-2.0
  - `androidx.compose.ui:ui` — Apache-2.0
  - `androidx.compose.ui:ui-graphics` — Apache-2.0
  - `androidx.compose.ui:ui-tooling-preview` — Apache-2.0
  - `androidx.compose.material3:material3` — Apache-2.0

## 2. Optional On-Device Separation Models (Not Bundled in APK)

Model weights are not bundled in distributed APKs. Model licensing is tracked separately from the application source code license (MIT).

- **Open-Unmix (`umxhq`)** — MIT
  - Fixture manifest: `contracts/v1/fixtures/model_manifest_umxhq.json` (`model_id`: `umxhq_vocals_v1`, `sample_rate`: `44100`, `chunk_samples`: `264600`, `overlap_samples`: `44100`, `min_ram_gb`: `4`)
  - Default separation candidate (~35.6 MB vocals-only weights)
- **Demucs v4 (`htdemucs`, opt-in 6GB+ RAM)** — MIT
  - Opt-in only on 6GB+ RAM devices (~166 MB weights; disabled on 4GB RAM devices)

## 3. Build, Test, and Lint Tools (Not Distributed in APKs)

The following tools and plugins are used only for compilation, static analysis, and automated testing and are excluded from release APK runtime payloads.

- **Android Gradle Plugin** (`com.android.application`, `com.android.library`, `8.7.3`) — Apache-2.0
- **Kotlin Gradle Plugins** (`org.jetbrains.kotlin.android`, `org.jetbrains.kotlin.jvm`, `org.jetbrains.kotlin.plugin.compose`, `org.jetbrains.kotlin.plugin.serialization`, `2.0.21`) — Apache-2.0
- **kotlinx.coroutines Test** (`org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0`) — Apache-2.0
- **JUnit 4** (`junit:junit:4.13.2`) — EPL-1.0 (test-only; not distributed in APKs)
- **Robolectric** (`org.robolectric:robolectric:4.14.1`) — MIT
- **Roborazzi** (`io.github.takahirom.roborazzi:roborazzi:1.36.0`, `io.github.takahirom.roborazzi:roborazzi-compose:1.36.0`, `io.github.takahirom.roborazzi:roborazzi-junit-rule:1.36.0`, plugin `io.github.takahirom.roborazzi:1.36.0`) — Apache-2.0
- **Detekt** (`io.gitlab.arturbosch.detekt:1.23.7`) — Apache-2.0
- **AndroidX Compose Debug / Test Artifacts** (`androidx.compose.ui:ui-tooling`, `androidx.compose.ui:ui-test-junit4`, `androidx.compose.ui:ui-test-manifest` via `compose-bom:2024.12.01`) — Apache-2.0

## 4. License & Attribution Notices

- **MIT License** (`ONNX Runtime Mobile`, optional `umxhq` / `htdemucs` models, `Robolectric`): Copyright belongs to the respective upstream authors (Microsoft Corporation, Open-Unmix contributors, Meta Platforms, Inc., Robolectric contributors). Binary redistributions must retain the original copyright notice and MIT permission notice.
- **Apache License 2.0** (`Google Oboe`, `Kotlin` / `kotlinx.*`, `AndroidX` / `Jetpack Compose`, `Roborazzi`, `Detekt`, `AGP`): Copyright belongs to the respective upstream authors (Google LLC, The Android Open Source Project, JetBrains s.r.o., Takahiro Menju, Detekt contributors). Binary redistributions must retain copyright notices, include a copy of the Apache-2.0 license text, preserve any upstream `NOTICE` file contents, and state any modifications made.
- **Apache-2.0 WITH LLVM-exception** (`Android NDK libc++_shared.so`): Copyright LLVM Project contributors / Google LLC (NDK packaging). Redistributed under Apache-2.0 terms with the LLVM exception permitting binary linking without additional patent or attribution restrictions beyond retaining the license and notices.
