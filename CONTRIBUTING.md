# CONTRIBUTING.md — miswolf コントリビューションガイド

`miswolf` へのコントリビューションを歓迎します。作業前に [`AGENTS.md`](AGENTS.md) および [`.agents/rules.md`](.agents/rules.md) もあわせて確認してください。

## 1. 開発環境の前提条件

| ツール / SDK | 推奨・固定バージョン | 備考 |
| :--- | :--- | :--- |
| JDK | `17` | `jvmToolchain(17)` / `JavaVersion.VERSION_17` |
| Android SDK | `compileSdk = 35` / `targetSdk = 35` / `minSdk = 29` | Android 10+ |
| AGP | `8.7.3` | `gradle/libs.versions.toml` と同一 |
| Android NDK | `28.0.13004108` | `16KB` ページサイズ対応（`r28`） |
| CMake | `3.22.1` | `cpp/CMakeLists.txt` |
| Gradle | `8.11.1` | `.github/workflows/ci.yml` と同一（`gradlew` 非同梱のため `PATH` 上の `gradle` `8.11.1` を使用） |
| Python | `3` | 標準ライブラリのみ（CI ガードレール検証用） |

## 2. 5層モジュール境界

依存方向は上位から下位への一方向とし、境界違反や責務の二重実装を禁止します。

| モジュール | 技術スタック | 責務 | 禁止事項 |
| :--- | :--- | :--- | :--- |
| `cpp/dsp_core` | 純粋 C++17 `STATIC` | FFT・YIN・Banded Viterbi・特徴量抽出・リサンプリング・リングバッファ・離散ガイドノート＆ビブラート/しゃくりスパン抽出（SSOT） | Android API・JNI・Oboe 依存、RT 経路での動的メモリ確保 |
| `cpp/audio_engine` | C++17 + Oboe + JNI | 単一共有ライブラリ `libmiswolf_native.so`、2層状態機械、3トラックミキサー、JNI ラッパー | UI 依存、RT コールバック内の malloc / mutex / I/O / log |
| `core-domain` | 純粋 Kotlin JVM (`kotlin("jvm")`) | 3区分診断ルールエンジン（`priority_issues` / `timbre_options` / `expression_advice`）、`PhraseStats`、契約 DTO | `android.*` 依存、`DirectByteBuffer` 所有権露出、抽出処理の二重実装 |
| `ml-separation` | 純粋 Kotlin JVM (`kotlin("jvm")`) | マニフェスト検証、Tukey OLA、ONNX セッションライフサイクル管理（`onnxruntime-android` 本体は `:app` にリンク） | `cpp/dsp_core` への直接リンク、Foreground Service 実装 |
| `app` | Jetpack Compose + Android API | UI、FGS、MediaCodec、`ThermalGovernor`、キャッシュ管理、DI、パイプライン統括 | 生 `.dp`/`.sp` リテラル、Unicode 絵文字、DSP/診断ロジックの直書き |

## 3. ライセンスポリシー（厳格・例外なし）

- APK に同梱されるランタイム・ネイティブ依存およびモデルマニフェストは **MIT** / **Apache-2.0** のみを許可します。
- APK に含まれないテスト専用ツール（例: `junit:junit:4.13.2` / `EPL-1.0`）は [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) §3 にて個別に管理します。
- 以下のライセンス・ライブラリ・フォント同梱を禁止します: GPL / LGPL / AGPL / BSD-3-Clause / FFmpeg / `libFLAC` / `xiph/flac` / OFL フォント同梱。
- 数字の等幅表示（`tnum`）はシステム標準フォントの `fontFeatureSettings = "tnum"` のみを使用します。
- 依存関係またはモデルマニフェストを変更した場合は、[`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) を同時更新し、`python3 scripts/ci/check_licenses.py` を通過させてください。

## 4. UI・アクセシビリティ・コピー規約

- デザインシステムは `app/src/main/kotlin/com/miswolf/app/ui/theme/MiswolfTheme.kt` のトークンを使用し、`app/src/main/**` での生 `.dp` / `.sp` リテラルや `dimens.xml` を禁止します（`0.dp` / `Dp.Hairline` / `@Preview` / `MiswolfTheme.kt` 定義を除く）。
- Canvas 描画での `DrawScope` / `onDraw` 内アロケーション（`Paint()` / `Path()` / `Rect()` / `PathEffect` / `Brush` の生成）を禁止します。これらは `drawWithCache` 内でキャッシュしてください（`check_static_guardrails.py` では未自動検査のためレビュー時に確認）。
- ソースコード・リソース・ドキュメントを通じて **Unicode 絵文字をゼロ** に保ってください（`U+2934` / `U+2935` 等の装飾記号含む）。`scripts/ci/check_static_guardrails.py` は `src/main` 配下の `.kt` / `.java` / `.xml` を走査します。
- ユーザー向け文言にお世辞・誇張表現を含めず、`config/lint/banned_flattery_words.txt` の検査を通過させてください。
- WCAG 2.1 AA コントラスト比（通常テキスト `>= 4.5:1` / 大テキスト・非テキスト UI `>= 3.0:1`）、`touchTargetMin >= 48.dp`、Machado et al. (2009) に基づく 3 種色覚シミュレーション（Protanopia / Deuteranopia / Tritanopia、`severity = 1.0`）、および 7 種の `illus_*.xml`（`320x180`、`< 25` パス）を満たすこと。

## 5. PR 前のローカル検証コマンド

変更範囲に応じて、以下をローカルで実行しすべて成功することを確認してください。

```bash
# C++ DSP / Audio Engine ビルド・テスト（asan-ubsan 例）
# tsan は setarch $(uname -m) -R ctest ...、リリースゼロアロク確認は -DCMAKE_BUILD_TYPE=Release（CI プロファイル: asan-ubsan / tsan / release-rt-zero-alloc）
cmake -S cpp -B cpp/build -DMISWOLF_ENABLE_ASAN_UBSAN=ON -DMISWOLF_BUILD_TESTS=ON && cmake --build cpp/build -j$(nproc)
ctest --test-dir cpp/build --output-on-failure

# Kotlin JVM / Android 単体テスト（Roborazzi 除外）
gradle :core-domain:test :ml-separation:test :app:testDebugUnitTest -PexcludeRoborazzi=true

# Detekt 静的解析
gradle detekt --stacktrace

# 静的 UI・コピーガードレール
python3 scripts/ci/check_static_guardrails.py

# WCAG 2.1 AA・色覚 (CVD)・イラスト静的検証
python3 scripts/ci/check_a11y_and_cvd.py

# MIT / Apache-2.0 3層ライセンス監査
python3 scripts/ci/check_licenses.py

# スクリーンショット回帰検証（x86_64 環境）
gradle :app:verifyRoborazziDebug

# （任意）リリース APK の 16KB ELF アライメント検証
bash scripts/ci/check_16kb_alignment.sh <apk>
```

## 6. コミット規約・PR チェックリスト

### コミット規約

- **Conventional Commits**（例: `feat(...)`, `fix(...)`, `docs(...)`, `test(...)`, `ci(...)`, `build(...)`）を使用します。
- **1 タスク = 1 アトミックコミット** を原則とし、規約変更・リファクタ・機能追加を混在させないでください。

### PR チェックリスト

- [ ] 5層モジュール境界およびデータ契約（`contracts/v1/fixtures/*.json`）に違反していないこと
- [ ] `ctest`、`gradle` 単体テスト、各種静的ガードレールスクリプトがすべて PASS していること
- [ ] 依存追加・更新時に `THIRD_PARTY_NOTICES.md` と `gradle/libs.versions.toml` が一致していること
- [ ] UI 変更時に `gradle :app:verifyRoborazziDebug` および `python3 scripts/ci/check_a11y_and_cvd.py` を確認したこと
- [ ] 実機検証が必要な変更は [`docs/verification/M4-01_device_hardening_checklist.md`](docs/verification/M4-01_device_hardening_checklist.md) の該当項目を参照・更新したこと
