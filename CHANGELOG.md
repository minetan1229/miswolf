# Changelog

All notable changes to `miswolf` are documented in this file.
This project adheres to [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and Semantic Versioning.

## [0.1.0] - 2026-12-27

M0〜M4 の全マイルストーン実装とオフライン CI 検証を完了した初回 OSS リリースです。

### Added

- **M0（骨格・契約・CI 基盤）**:
  - 5層マルチモジュール Gradle / CMake 構成（`app`, `core-domain`, `ml-separation`, `cpp/audio_engine`, `cpp/dsp_core`）および `MiswolfTheme.kt` トークン定義
  - `contracts/v1/fixtures/*.json` 契約フィクスチャとゴールデンバイナリ `ref_features_v2.bin` による C++ / Kotlin round-trip テスト
  - GitHub Actions CI ワークフロー（`.github/workflows/ci.yml`）および静的検証スクリプト（`check_static_guardrails.py`, `check_licenses.py`, 16KB ページ境界チェック）
- **M1（ソロ即時診断パイプライン）**:
  - `cpp/dsp_core`: 自前 FFT、YIN、Top-M Viterbi、ビブラート/しゃくりニュアンス抽出、FIR リサンプラおよび `ctest` スイート
  - `cpp/audio_engine`: 3トラックミキサー、キャリブレーション、Tier-0 ガード、21 JNI ブリッジ
  - `core-domain`: 3区分・2層診断ルールエンジン（`priority_issues` / `timbre_options` / `expression_advice`）
  - `app`: ホーム・歌唱（`SingCanvas`）・診断画面 UI、ViewModel、単体テスト
- **M2（オンデバイス音源分離・排他・サーマル基盤）**:
  - `ml-separation`: モデルマニフェスト検証、Tukey OLA、ONNX Runtime セッションライフサイクル管理
  - `app`: 音源分離 Foreground Service（FGS）、`MediaCodec` デコーダ、`ActiveTakeLease` / LRU キャッシュ、`ThermalGovernor`、録音/分離排他コーディネータ
- **M3（カラオケ比較・Growth 履歴）**:
  - カラオケタブ、カバー読み込み、永続 `SeparationMiniBar`、設定/キャッシュシート
  - 歌唱カラオケ Canvas・`.lrc` 歌詞同期、診断比較波形・クロスフェーダー
  - Growth タブ推移チャート、`take_summary` リポジトリ、PCM 退避後も維持される履歴表示
- **M4（ハードニング・OSS リリース準備）**:
  - `M401EndToEndHardeningTest`、WCAG 2.1 AA / Machado (2009) CVD / 7種イラスト静的検査（`scripts/ci/check_a11y_and_cvd.py`）
  - Roborazzi 回帰カバレッジ: `Home` / `Karaoke` / `Sing` / `Growth` / `CalibrationModal` / `SettingsSheet` / `SeparationMiniBar` の `360dp × 1.0x / 1.3x`、`DiagnosisScreen` ベース `1.3x`、および `CorrectionDetailSheet` 安全ガイド・音色2択バリアント `1.0x`
  - [`docs/verification/M4-01_device_hardening_checklist.md`](docs/verification/M4-01_device_hardening_checklist.md)、[`CONTRIBUTING.md`](CONTRIBUTING.md)、[`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) の整備

### Changed

- `app/build.gradle.kts` の `versionName` を `"0.1.0-m0"` から `"0.1.0"` に更新

### Notes

- **実機検証ステータス（未実施）**: [`docs/verification/M4-01_device_hardening_checklist.md`](docs/verification/M4-01_device_hardening_checklist.md) の実機検証 6 項目（E2E・サーマル `adb shell cmd thermalservice`・プロセス復帰・LRU 退避・`gfxinfo` P99・TalkBack / CVD）は現在すべて **`PENDING`（未実施）** です。
- **リリースビルド設定**: `v0.1.0` の `release` ビルドは未署名（unsigned）かつ `isMinifyEnabled = false` です。
