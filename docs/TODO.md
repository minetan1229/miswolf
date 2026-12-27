# TODO.md — miswolf 設計・実装ロードマップ（基本設計・詳細設計・M0〜M4）

Target Repository Path: `TODO.md`
Version: `1.2.0` (Detailed Design v1.1.0 Frozen)

## 基本設計フェーズ（完了）
- [x] T-01 (BD-1): アーキテクチャ・5層モジュール境界
- [x] T-02 (BD-2): Oboe オーディオエンジン・2層状態機械・キャリブレーション（5視点監査済）
- [x] T-03 (BD-3): C++17 DSP パイプライン・データ契約（5視点監査済）
- [x] T-04 (BD-4): 純粋 Kotlin JVM 2層診断ルールエンジン（5視点監査済）
- [x] T-05 (BD-5): オンデバイス音源分離キャッシュ・ローカル永続化（監査済）
- [x] T-06 (BD-6): UI / `DESIGN.md`・WCAG AA・60fps Canvas・CI ガードレール（5視点監査済）
- [x] T-07: BD-1〜BD-6 横断統合レビュー（5視点監査・8件の不整合を統合解消）
- [x] T-08: 基本設計 Freeze & 初期ガバナンス・設計ドキュメント（`awesome-design-md` 準拠 `DESIGN.md` 含む）・アイコン整備

## 詳細設計フェーズ（DD-T01〜DD-T08）
- [x] DD-T01 (DD-1): データ契約・`ref_features.bin` バイトレイアウト・JNI 境界・エラーコード詳細（5視点検証済・v1.1.0 Frozen）
- [x] DD-T02 (DD-2): `cpp/dsp_core` アルゴリズム・具体数式・ポリフェーズ FIR・`ctest` 合成波形テスト詳細（5視点検証済・v1.1.0 Frozen）
- [x] DD-T03 (DD-3): `cpp/audio_engine` 論理×物理状態遷移表・SPSC/ダブルバッファ・3トラックミキサー・4フェーズ校正詳細（5視点検証済・v1.1.0 Frozen）
- [x] DD-T04 (DD-4): `core-domain` 全診断ルールカタログ・閾値・固定パス `PhraseStats`・`message_key` 日本語辞書詳細（5視点検証済・v1.1.0 Frozen）
- [x] DD-T05 (DD-5): `ml-separation` モデルマニフェスト・FGS チェックポイント・`ActiveTakeLease`・`ThermalGovernor`・排他詳細（5視点検証済・v1.1.0 Frozen）
- [x] DD-T06 (DD-6): `app` 全画面 `UiState`/`UiEvent`・NavGraph・Canvas 描画・7種 16:9 図解・Lint/Roborazzi CI 詳細（5視点検証済・v1.1.0 Frozen）
- [x] DD-T07: 詳細設計 横断統合レビュー（5視点ナイーブ監査完了・全 Must-Fix 解消）
- [x] DD-T08: 詳細設計 Freeze v1.1.0 & `docs/detailed_design/` 確定

## M0: リポジトリ基盤・契約フィクスチャ・CI ハーネス
- [x] M0-01: マルチモジュール Gradle / CMake 骨格構築（`cpp/dsp_core`, `cpp/audio_engine`, `core-domain`, `ml-separation`, `app`、`compileSdk=35`, `targetSdk=35`, `minSdk=29`、AGP `8.7.3`, NDK `28.0.13004108`）。
  - 検証基準: Linux CMake (`ASan+UBSan` / `TSan`) PASS 済。Android APK ビルドは GitHub Actions `build-release-apk` で検証。
- [x] M0-02: `contracts/v1/fixtures/*.json`（7件）と `ref_features_v2.bin` バイナリゴールデン（688B, CRC32 一致）を作成し、C++ / Kotlin 両側の round-trip テストを実装。
  - 検証基準: C++ `ctest` (`ASan+UBSan` / `TSan`) 全件 PASS・Python `zlib.crc32` 相互検証 PASS。Kotlin `:core-domain:test` / `:ml-separation:test` は GitHub Actions `jvm-unit-tests` で検証。
- [x] M0-03: GitHub Actions CI 構築（7ジョブ並列 DAG・`ASan+UBSan`/`TSan`/`release-rt-zero-alloc`、`jvm-unit-tests`、`static-lint-guardrails`、`build-release-apk`、`license-audit`、`elf-16kb-alignment`、`roborazzi-visual-regression`）。
  - 検証基準: `check_static_guardrails.py` 0違反・`check_licenses.py` 厳格 MIT/Apache-2.0 PASS 済。

## M1: C++17 `dsp_core` + Oboe `audio_engine` + 0秒ソロ録音・診断 MVP
- [x] M1-01: `cpp/dsp_core` 実装（48kHz / frame=2048 / hop=480 共有 4096 FFT、YIN + 因果平滑化、Banded Viterbi、適応有声マスク、H1-H2/core/jitter/shimmer、`octave_shift`、rhythm cross-corr、ポリフェーズ FIR リサンプラ、ロックフリーリングバッファ）。
  - 検証基準: 合成波形 `ctest` 全項目が `ASan+UBSan` / `TSan` 両方でパス。
- [x] M1-02: `cpp/audio_engine` 実装（2層状態機械、単一非 RT 制御スレッド、48kHz 正規化、`raw_clip_ratio` / `discontinuity_samples` / `non_finite_count`、先読みダブルバッファ再生、4フェーズキャリブレーション）。
  - 検証基準: 実機/エミュレータで 5 分連続録音時に xrun 0・RT 内 malloc 0、`ErrorDisconnected` / フォーカス喪失時に安全停止すること。
- [x] M1-03: `core-domain` 2層診断ルールエンジン実装（Tier-0 厳格評価順 1〜6、`CrossTrackAlignment`、`PhraseStatsScratch` `< 500 KiB`・固定パス `O(N+B)` `PhraseStatsBuilder`、全 16 ルール・発声安全交差抑止・19 `message_key` 日本語辞書・10ステップ `DiagnosisEngine`、5パネル独立監査＋全 Must-Fix 解消済）。
  - 検証基準: JVM JUnit 10スイート 53/53 PASS（30,000 フレーム `< 15ms` / 60,000 フレーム `< 25ms`、`PhraseStatsScratch` `511,416 B < 500 KiB`、100回ルール順シャッフル 100% 決定性一致、`check_static_guardrails.py` 0違反、`check_licenses.py` PASS）。
- [x] M1-04: Home / Sing（Solo）/ Calibration モーダル / Diagnosis List（Solo）/ `CorrectionDetail`（Half/Peek・7種 VectorDrawable 図解）実装（5パネル独立監査＋全 Must-Fix 解消済）。
  - 検証基準: 純粋 Kotlin JVM テスト 32/32 PASS・`check_static_guardrails.py` 0違反・`check_licenses.py` PASS・JNI 21本 1:1 一致。Compose / Roborazzi（`360dp`, `1.0x/1.3x`）・`SingCanvasZeroRecompositionTest` は GitHub Actions CI で実行検証。

## M2: オンデバイス音源分離（`ml-separation`）とローカルキャッシュ永続化
- [x] M2-01: `ml-separation` 実装（ONNX Runtime Mobile XNNPACK EP 抽象設定、`AllowIntraOpSpinning="0"`、マニフェスト検証・RAM ゲート・SHA-256/パス封じ込め検証、Tukey 窓 OLA・Welford ステレオ相関、単一ロック＋軽量 `terminateLock` セッション管理、`umxhq` デフォルト＋6GB+ 端末向け `htdemucs` オプトイン、5パネル独立監査＋全 Must-Fix 解消済）。
  - 検証基準: 純粋 Kotlin JVM テスト 3スイート 31/31 PASS（COLA `< 1e-6`、超短尺/端数長/チェックポイント再開/並行 `close`・`requestTerminate` 競合・キャッシュバイパス耐性）・`check_static_guardrails.py` 0違反・`check_licenses.py` PASS。
- [x] M2-02: `app` 分離 FGS（API 35+ `mediaProcessing` / API 29–34 `dataSync` + `onTimeout` `< 500ms` 非ブロッキングチェックポイント保全）、`MediaCodec` 順次デコード（64相 Blackman ポリフェーズ FIR リサンプラ＋有界バックプレッシャー）、`umxhq` 位相整合減算＋`-1 dBFS` 正規化、`ref_features.bin` 原子的再生成、`ActiveTakeLease`・2段階削除・512 MiB LRU（JSON インデックス永続化）・`ThermalGovernor`・BD-2 排他制御を実装（5パネル独立監査＋全 Must-Fix 解消済）。
  - 検証基準: 純粋 Kotlin JVM テスト 4スイート 23/23 PASS（`CheckpointResumeTest`・`ExclusivityCoordinatorTest`・`ThermalGovernorHysteresisTest`・`ActiveTakeLeaseLruTest`、ストリーミング未知長再開・LRU 永続化/一括2段階削除回帰含む）・`check_static_guardrails.py` 0違反・`check_licenses.py` PASS・`backup_rules.xml`/`data_extraction_rules.xml` で `filesDir/miswolf/` Auto Backup 除外確認済。

## M3: カラオケ比較モード（3トラックミキサー・同期比較・Growth）
- [x] M3-01: Karaoke タブ（SAF `OpenDocument` インポート＋10分上限検証、1:1 `cover.webp` 256px アスペクト保持 `RGB_565` デコード＋8 MiB LRU キャッシュ＋フラット幾何フォールバック、永続分離ミニバー＋熱待機再開ガード）と設定/モデル/キャッシュ管理シート（`umxhq`/`htdemucs` 6GB+ RAM ゲート、512 MiB/1 GiB 上限、`TEMP_FILES`/`SEPARATED_AUDIO` 分離削除＋`cover.webp`・有効チェックポイント保護）実装（5パネル独立監査＋全 Must-Fix 解消済）。
  - 検証基準: 純粋 Kotlin JVM テスト 8スイート 69/69 PASS（`KaraokeImportAndSettingsTest` 14/14＋M2-02/M1-04 既存 55/55、並行削除・並行設定保存・10分超/不正 URI/BiDi 制御文字拒否・`cover.webp` 保護・有効 `checkpoint.json` 保護・非同期 FIFO 削除競合回帰含む）・`check_static_guardrails.py` 0違反・`check_licenses.py` PASS。
- [x] M3-02: Sing（Karaoke モード: 1ページ完結 `4–8s` クランプ青/黄 2D Canvas＋白ハロー・CVD 二重符号化 RLE・`1.2s→0.5s` 実フレーズ連動ブレスキュー・任意 `.lrc` パーサ＆表示・下部片手ドック＋フォーカスバナー）と Diagnosis List（Karaoke Score / Compare タブ・Draw-phase `1024x128 ARGB_8888` 波形 `ImageBitmap`＋タップ/TalkBack シーク・3点 equal-power A/B クロスフェーダー＋RMS マッチング＋L/R トグル・`CorrectionDetail` 双方向リトライ＋`popUpTo<DiagnosisRoute>(inclusive=true)`）実装（5パネル独立監査＋全 Must-Fix 解消済）。
  - 検証基準: 純粋 Kotlin JVM テスト 9スイート 83/83 PASS（`M302KaraokeAndCompareTest` 14/14＋既存 69/69、30,000 フレーム解析＋1024 ピーク生成 `< 250ms` 予算検証・重複/長尺ノート正規化・`LrcParser` BiDi/UTF-8/512文字/オフセット境界・`SingCanvasFrameState` O(1) キャッシュ＆並行 `setGuideTrack`/`syncGuideWindow`・equal-power/RMS マッチング・Tier-0 伝播回帰含む）・`check_static_guardrails.py` 0違反・`check_licenses.py` PASS。
- [x] M3-03: Growth タブ実装（軽量解析サマリ `take_summary.json` リポジトリ＋原子的保存/境界検証、120点ダウンサンプリング＆1-draw-call バッチ描画対応 `GrowthTrendChart`、モード別フィルタ/ピン留めトグル/PCM 退避済みテイク安全閲覧対応 `GrowthScreen`、`DiagnosisViewModel` 永続サマリ復元＆PCM 欠損時再生ガード、`StorageLruManager` `enforceLock`＋`evictingKeys` 競合保護）（5パネル独立監査＋全 Must-Fix 解消済）。
  - 検証基準: 純粋 Kotlin JVM テスト 10スイート 91/91 PASS（`GrowthHistoryAndLruSurvivalTest` 8/8＋既存 83/83、PCM のみ LRU 削除後の全 DTO/Solo・Karaoke 推移・`baseline_source` (`CALIBRATED`/`AUTO_INFERRED`/`FALLBACK`) 保持、`schema_version`/非文字列/NaN・Inf/パス不一致/BiDi タイトル境界、並行 `TogglePin`＋`enforceBudget()`＋`RefreshHistory` 競合耐性含む）・`check_static_guardrails.py` 0違反・`check_licenses.py` PASS。

## M4: 実機ハードニング・OSS 公開準備
- [x] M4-01: 複数実機向けエンドツーエンド結合・熱スロットリング・アクセシビリティ／色覚シミュレーション検証基盤の整備（`M401EndToEndHardeningTest` 4GB/6GB+ RAM・有線/BT 遅延・サーマル 60s/45s/45s ヒステリシス・ActiveTakeLease・Solo/Karaoke LRU 退避後 Growth 生存、`check_a11y_and_cvd.py` WCAG 2.1 AA・Machado 2009 CVD 3型・sRGB アルファ合成図解コントラスト・`48dp` トークン検査、`MiswolfRoborazziTest` 全5画面＋シート/モーダル/ミニバー `1.0x/1.3x` 拡充、`ci.yml` `:app:testDebugUnitTest`＆`fonts-noto-cjk` 配線、`docs/verification/M4-01_device_hardening_checklist.md` 実機検証手順書）（5パネル独立監査＋全 Must-Fix 解消済；実機ハードウェア最終サインオフは物理端末接続後に実施）。
  - 検証基準: 純粋 Kotlin JVM テスト 11スイート 97/97 PASS（`M401EndToEndHardeningTest` 6/6＋既存 91/91）・C++ `ctest` 20/20 PASS・`check_a11y_and_cvd.py` PASS・`check_static_guardrails.py` 0違反・`check_licenses.py` PASS。
- [x] M4-02: `CONTRIBUTING.md`・`THIRD_PARTY_NOTICES.md`・`CHANGELOG.md`・`README.md` 整備、`versionName = "0.1.0"` 更新、`build.gradle.kts` `detekt` ソースパス修正、`check_licenses.py` TOML 全座標整合検査＆`bsd-3`/`bsd-2`/`xiph` 禁止追加、`ci.yml` タグトリガ追加、およびローカル注釈付きタグ `v0.1.0` 作成（5パネル独立監査＋全 Must-Fix 解消済；リモート push は VM ポリシー制限のため未実施）。
