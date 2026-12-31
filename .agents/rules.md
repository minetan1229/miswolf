# .agents/rules.md — miswolf 開発ルール・データ契約・禁止事項

Target Repository Path: `.agents/rules.md`
Version: `1.1.0` (Basic Design v1.1.0 Frozen after 5-Panel Audit)

## 1. ライセンス制約（厳格・例外なし）
- **許可ライセンス**: **MIT** および **Apache-2.0** のみ。
- **禁止**: GPL / LGPL / AGPL / FFmpeg / `libFLAC`（BSD-3-Clause）/ `xiph/flac`（GPL-2.0）/ OFL-1.1 フォント同梱 / 商用制限付き SDK。
- **フォント**: 数字の等幅表示（`tnum`）はシステム標準フォントの `fontFeatureSettings = "tnum"` のみを使用し、外部フォントファイルを同梱しない。
- **モデル重み**: デフォルト候補は MIT ライセンスの `umxhq` vocals-only（~35.6 MB）。`htdemucs`（~166 MB）はアプリ非同梱のオプトイン扱いとし、重みの配布条件をコードの MIT と分離明記する。
- **CI 強制**: Gradle / CMake の全依存ライセンスを自動検査し、MIT / Apache-2.0 以外を検出したらビルドを失敗させる。Apache-2.0 依存の帰属は `THIRD_PARTY_NOTICES` に網羅する。

## 2. モジュール依存ルール（BD-1 / v1.1.0 確定）
5層構成と厳格な依存方向を遵守する。

| モジュール | 技術スタック | 責務 | 禁止事項 |
| :--- | :--- | :--- | :--- |
| `cpp/dsp_core` | 純粋 C++17 `STATIC` | FFT・YIN・Banded Viterbi・特徴量抽出・リサンプリング・リングバッファ・**離散ガイドノート＆ビブラート/しゃくりスパン抽出（SSOT）** | Android API・JNI・Oboe 依存、動的メモリ確保（RT経路） |
| `cpp/audio_engine` | C++17 + Oboe + JNI | 単一ネイティブ共有ライブラリ `libmiswolf_native.so`、2層状態機械、3トラックミキサー、JNI ラッパー（12ch SoA＋抽出スパン転送） | UI 依存、RT コールバック内の malloc / mutex / I/O / log |
| `core-domain` | 純粋 Kotlin JVM (`kotlin("jvm")`) | **3区分診断ルールエンジン**（`priority_issues` / `timbre_options` / `expression_advice`）、`PhraseStats`、契約 DTO | `android.*` 依存、`DirectByteBuffer` 所有権の露出、ノート/ビブラート抽出の二重実装 |
| `ml-separation` | Kotlin + ONNX Runtime Mobile | ONNX 推論 API と Tukey OLA 純処理のみ | `cpp/dsp_core` への直接リンク、Foreground Service 実装 |
| `app` | Jetpack Compose + Android API | UI、FGS、MediaCodec、`ThermalGovernor`、キャッシュ管理、DI、パイプライン統括 | 生 `.dp`/`.sp` リテラル、Unicode 絵文字（`U+2934` 等含む）、DSP/診断ロジックの直書き |

- `MediaCodec` デコード → `ml-separation` 推論 → `libmiswolf_native.so` (`dsp_core`) 特徴量＆ノート/ニュアンス抽出のオーケストレーションは `app` が担当する。

## 3. 命名・シリアライズ・データ契約
- **Cold path JSON / C++ / バイナリヘッダ**: `snake_case`、エンベロープなし、`schema_version: 1` 必須、日時は ISO8601 (UTC)。`expression_advice` は既定値 `[]` の optional 配列（`message_key`, `params`, `rule_id`, `source_span`）として `schema_version: 1` 後方互換拡張する。
- **Kotlin**: `camelCase` プロパティ＋全フィールドに `@SerialName("snake_case")` を必須化。
- **特殊浮動小数点**: JSON および `ref_features.bin`（`format_version = 2`、12ch SoA および `guide_notes[]` / `ref_vibrato_spans[]` / `ref_scoop_spans[]` 全セクション）内での `NaN` / `Infinity` 出力を厳禁する（JSON は `null`、バイナリは `0.0f`＋有効フラグ/信頼度チャネルで表現）。
- **`kotlinx.serialization` 設定**:
  - 契約テスト用: `Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = false }`（全 nullable プロパティの既定値は `null` に統一し、`ReferenceData` の discriminator を固定）。
  - 本番デコード用のみ `ignoreUnknownKeys = true` を許可する。
- **PCM 変換規約**:
  - Float32 → Int16: `round(clamp(f, -1.0, 32767.0 / 32768.0) * 32768.0)`
  - Int16 → Float32: `int16 / 32768.0f`
  - `clip_ratio` およびノイズフロア計測は必ず Int16 量子化前の Float32 収録バッファで実施する。
- **時間軸・符号規約**:
  - `aligned_input_frame = input_frame_pos - latency_offset_samples`（正 = 収録遅延、単位: 48kHz Int64 サンプル）。
  - `frame_timestamp_samples = frame_idx * 480 + 1024`（窓中心時刻）。
  - `rhythm_cross_corr` の符号は「正 = 後走り（遅れ）」、`|best_lag| == 25` で飽和フラグを立てる。
  - ガイドノート・ビブラート・しゃくり区間はすべて **半開区間 `[start_frame, end_frame)`** とし、`scoop.depth_cent` は負値（`-80..-300`）で統一する。

## 4. Android SDK・ビルド・セキュリティ規約
- **SDK 固定**: `compileSdk = 35`, `targetSdk = 35`, `minSdk = 29`（Android 10+）。
- **ネイティブビルド**: AGP `>= 8.5.1`、NDK `>= r28`、16KB ページサイズ対応済み `onnxruntime-android` バージョンを `libs.versions.toml` で固定（未対応の `onnxruntime-extensions` 等は禁止）。
- **Auto Backup 除外**: `filesDir/miswolf/` 配下の音声キャッシュ・録音データ・ログは `data_extraction_rules.xml` で Android Auto Backup から除外する。
- **外部通信の最小化**: コア機能（録音・診断・音源分離）は完全オフライン動作とする。ネットワーク通信は GitHub Releases によるアプリ更新確認・署名済み APK 取得および任意モデル取得のみに限定し、テレメトリ・解析 SDK は追加しない。

## 5. 必須 CI ゲート一覧
1. **C++ `ctest` (2ジョブ分離)**: `ASan+UBSan` ジョブと `TSan` ジョブを分離実行。合成波形テスト（440Hz サイン波誤差 `<= 0.5Hz`、+120ms オンセット、SNR 6dB 固定シード、5Hz ビブラート検出＋4.0/8.0Hz・15cent・400ms 棄却境界、しゃくり検出・逆行15cent棄却境界、低信頼ノイズ区間での偽陽性ゼロ、`octave_shift == -1`、無音/`NaN`/クリップ/70ms vs 80ms ノート統合境界、`format_version = 2` ゴールデンヘッダ＆CRC32破損フォールバック、RT 非アロケーション、ロックフリーリングバッファ競合）を通過すること。
2. **Kotlin JVM テスト**: `:core-domain:test` で 3 区分ルール順序シャッフル決定性テスト、`expression_advice` がスコアおよび `priority_issues` 順序に影響しないことの検証、Tier-0 警告・声帯安全負荷・Solo 時の `expression_advice` 抑止テスト、および `contracts/v1/fixtures/*.json` round-trip テストを通過すること。
3. **UI 静的解析**: AST ベース（detekt / Android Lint）で `app/src/main/**` の生 `.dp`/`.sp` 禁止（`0.dp` / `Dp.Hairline` / `@Preview` / トークン定義ファイルを除外）、Unicode 絵文字（`Emoji_Presentation` / `Extended_Pictographic`、`U+2934` 等含む）禁止、全 `message_key` の日本語文言網羅およびゼロお世辞チェック。
4. **スクリーンショット回帰**: Roborazzi（`@GraphicsMode(NATIVE)`）を `ubuntu-latest` (`x86_64`) で `360dp` x `fontScale = 1.0f / 1.3f` 実行。
5. **16KB ページサイズ & ライセンス**: 全 ABI の全 `.so`（`oboe`・`libc++_shared.so`・`onnxruntime` 含む）に `llvm-readelf -l` (`Align >= 0x4000`) ＋ APK `zipalign` 16KB 検証 ＋ 依存ライセンス検査。
