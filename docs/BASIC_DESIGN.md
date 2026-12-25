# .agents/projects.md — miswolf 基本設計マスター仕様（BD-1〜BD-6 + T-07 凍結版）

Target Repository Path: `.agents/projects.md`
Version: `1.0.0` (Frozen after 5-Panel Audits per Block & Cross-Block Integration Audit T-07)

## BD-1: アーキテクチャとモジュール境界
5層構成でネイティブ DSP・ドメインロジック・ML 推論・Android UI を完全分離する。
- `cpp/dsp_core`: 純粋 C++17 静的ライブラリ（Android 非依存、Linux `ctest` 対象）。
- `cpp/audio_engine`: Oboe + JNI アダプタ。`dsp_core` を内包した単一共有ライブラリ `libmiswolf_native.so` を出力する。`DirectByteBuffer` の確保・プール・所有権は本層と `app` の JNI ラッパー内に閉じる。
- `core-domain`: 純粋 Kotlin JVM（`kotlin("jvm")`、`android.*` ゼロ）。純粋 `FloatArray` / イミュータブル DTO のみを受け取る。
- `ml-separation`: ONNX Runtime Mobile 推論 API と Tukey OLA 純処理のみ（`cpp/dsp_core` 依存禁止、FGS 実装禁止）。
- `app`: Jetpack Compose UI、Android APIs（FGS, `MediaCodec`, `ThermalGovernor`, キャッシュ/Lease 管理）、DI、および `MediaCodec → ml-separation → libmiswolf_native.so` のオーケストレーション。
- 共有契約フィクスチャ: `contracts/v1/fixtures/*.json` およびバイナリゴールデンヘッダにより C++ / Kotlin 間の契約整合を CI で保証する。

## BD-2: オーディオエンジン（Oboe / 状態機械 / キャリブレーション）
- **2層状態機械**: 論理状態（`Idle` / `Calibrating` / `RecordingSolo` / `RecordingWithTrack` / `Comparing`）と物理ストリーム状態を分離し、単一の非 RT 制御スレッド上で SPSC コマンドキューにより直列化する。RT コールバック内は完全ゼロアロケーション・ロックフリー・I/O 禁止・ログ禁止。
- **サンプリングとミキサー**:
  - 入力は端末ネイティブ SR / `I16` を受け入れて Oboe FAST / MMAP 経路を維持し、DSP 入力段で 48,000 Hz Float32 へ正規化する。
  - 3トラックミキサー（`inst` + `ref vocal` + `user vocal`）は 48kHz Int16 LE raw PCM をストリーミング再生する。Oboe RT スレッドは未常駐 `mmap` を直接読まず、非 RT スレッドの先読みダブルバッファ経由で供給し Major Page Fault による xrun を防ぐ。
  - A/B 比較再生時は短期 RMS マッチングと 8ms（384サンプル）raised-cosine / equal-power クロスフェードを**再生出力経路のみ**に適用する（録音生 PCM には適用せず `discontinuity_frames` を記録）。
- **3クロック分離**: `int64_t monotonic_output_frame`（RT・レイテンシ計測専用）、`media_frame_pos`（音楽時間・Sing Canvas 基準）、`input_frame_pos`（収録サンプル位置）。`aligned_input_frame = input_frame_pos - latency_offset_samples`。
- **キャリブレーション（最大4フェーズ、後半2つは任意）**:
  1. 1秒環境ノイズ計測（p10–p50、`-120 dBFS` クランプ、`floor_clamp_ratio` 記録）。
  2. レイテンシ計測（スピーカー時は短チャープ/MLS 相互相関＋SNR ゲート、イヤホン時は手動メトロノームスライダー）。オーディオ経路変更で自動無効化。
  3. 任意: 3秒リラックス地声ベースライン。
  4. 任意: 3秒裏声ロングトーンベースライン（スキップ時は初回裏声区間から自動較正）。
- **入力ガードと異常系**: Kotlin 側で `PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED` を確認。`agc_suspected`・`hpf_suspected`・`raw_clip_ratio`（`-40 dBFS` 以上分母で `|x| >= 0.99f`）・`clip_ratio_voiced`・`non_finite_count`・`discontinuity_frames` を出力。BT マイク検知時は警告して内蔵マイク優先を案内。`ErrorDisconnected` / `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK` / `ACTION_AUDIO_BECOMING_NOISY` 時は安全停止＋ゼロ埋め無音検知を行う。

## BD-3: DSP パイプラインとデータ契約
- **基本フレーム仕様**: 48kHz モノラル、`frame = 2048`（42.67ms）、`hop = 480`（10.0ms = 100fps）、タイムスタンプは窓中心（`frame_idx * 480 + 1024`）。1フレームあたり単一のゼロパディング実 FFT（`N = 4096`）を共有し、YIN/HNR 自己相関・CPP・Spectral Flux・2.5–4kHz 帯域比・重心・H1-H2 を算出する。
- **リアルタイム vs オフライン**:
  - リアルタイム（Sing）: SPSC（単調サンプル番号付き、オーバーラン時は欠落区間を無声パディング）→ ワーカースレッド → YIN + 因果平滑化 → 固定長 `FloatArray` リングバッファ（UI ゼロアロケーション）。
  - オフライン（Diagnosis）: 有声アイランド単位の Banded Viterbi（`uint16` バックポインタ）。
- **特徴量と適用制限**:
  - `rms_dbfs = 20 * log10(max(sqrt(mean(x^2)), 1e-6))`。
  - 適応有声マスク: `max(noise_floor_dbfs + margin_db, p90_rms - 28dB)` かつ `pitch_confidence >= 0.65`（`>= 8` フレーム連続＋1–2 フレームギャップ補完）。
  - `h1_h2_db`: ピッチ同期 DFT、中音域定常母音（150–350Hz）限定。分離ボーカル上および高音域では除外。
  - `singer_core_ratio_db`: 有声母音の 2.5–4kHz パワー比（`10 * log10`）、ベースライン相対差分のみ使用。
  - `jitter_pct` / `shimmer_pct`: 定常ロングトーン `>= 200ms` 限定（4–8Hz ビブラート除外）、`agc_suspected` 時は無効化、分離ボーカルとの非対称比較を禁止しユーザー自己基準で評価。
  - `octave_shift`: `diff_st = 12 * log2(f0_user / f0_ref)` が `±11..±13` 半音以内かつ分散減少で認定。
  - `rhythm_cross_corr`: 100fps オンセット/RMS 包絡の相互相関（`±25 lags = ±250ms`）＋放物線補間、`|best_lag| == 25` 飽和フラグ付き。
- **データ契約**:
  - Hot path（100fps 特徴量、12ch × 最大 60,000 フレーム SoA）: バイナリ / `DirectByteBuffer`（JNI 閉じ込め）→ `FloatArray`。
  - Cold path（診断サマリ・設定・フィクスチャ）: `snake_case`、`schema_version: 1` JSON。`karaoke_metrics` は `rhythm_error_mean_ms`（偏り）と `rhythm_abs_error_mean_ms`（MAE）を分離し、`dynamics_range_db = p95 - p10` は「有声かつ非クリップかつ非 discontinuity」フレーム限定で算出。

## BD-4: 2層診断ルールエンジン（純粋 Kotlin JVM）
- **アーキテクチャ**: `DiagnosisRule` インターフェース＋コンストラクタ DI。言語非依存の `message_key` + 型付き `params` を返し、日本語コピーは `app` 層で解決する。`requires_ref: Boolean` と `ReferenceData.Absent / Present` を明示し、`baseline_source` 未確立時は `delta_*` 系ルールを `timbre_options` へ降格する。
- **Tier-0 ガード評価順（厳格固定）**:
  1. `non_finite_count > 0` → 即時サニタイズ＋棄却。
  2. `raw_clip_ratio >= 0.01` → `SYS_CLIPPING` 棄却（`0.005..0.01` は警告）。
  3. `discontinuity_frames > 2400`（50ms 超）→ 欠落区間マスク＋警告/棄却。
  4. `SYS_INSUFFICIENT_VOICED_DATA`（`voiced_duration_ms < 500` または 0 フレーズ）→ 棄却。
  5. `clip_ratio_voiced` チェック。
  6. `SYS_HIGH_NOISE_OR_OS_FX`（`snr_db < 15.0` で Tier 2–4 抑止、`agc_suspected` で音量/ダイナミクス抑止、`hpf_suspected` で重心/低域 HNR 抑止、BT マイク低帯域時は音色・詳細リズム抑止しピッチ傾向のみ表示）。
- **境界定義（Karaoke / Solo 両対応）**:
  - `phrase`: `ReferenceData.Present` 時は ref 無音ギャップ `>= 400ms`、`Absent`（Solo）時はユーザー自身の `voiced_mask` 無音ギャップ `>= 400ms`。
  - `high_register`: `>= f0_p75`（MIDI 半音単位。Present 時は ref、Absent 時はユーザー有声から算出）。
  - `tail`: 連続ノート（Solo 時は連続有声）`>= 250ms` の末尾 `max(1, round(min(150.0, 0.25 * dur_ms) / 10.0))` フレーム。
- **声楽・個性保護ルール**:
  - 裏声ルール（`VOC_FALSETTO_PUSH` / `VOC_FALSETTO_AIRY`）は `h1_h2_db` を使わず専用裏声ベースライン＋不安定度/脱落の共起で判定し、喉の痛み・嗄声時の休憩ガイドを必須付与する。
  - 原因優先の交差抑止: `VOC_STRAIN_HIGH` 発火時は副次の `PIT_HIGH_FLAT` / `OPT_CENTROID_LIFT` を統合し、折りたたみ詳細に統合理由を1行明記する。
  - リズムは母音核基準。一定オフセット（低 SD＝グルーヴ）は `timbre_options`、高分散のみ課題化。対称反復（`>= 2` 回かつ `>= 40%`）で確度担保。
- **性能・決定性・集約**: 1パス `O(N)` `PhraseStats`（30,000 フレームで JVM `< 50ms`）。決定性コンパレータ（`tier.rank`, `priority`, `ruleId`）＋CI シャッフルテスト。ピン重複排除（`<= 1.5s`）、曲全体昇格（`>= 60%`）、初回表示上限（`priority_issues <= 3`, `timbre_options <= 2`、残りは展開）。

## BD-5: 音源分離キャッシュとローカル永続化
- **モデルと推論**:
  - チャンク長・オーバーラップ・SR はモデルマニフェスト JSON から動的ロードし、Tukey 窓 OLA（中央フラット＋両端ハーフ Hann、先頭左端・末尾右端はフェードなし）で結合する。
  - 44.1kHz↔48kHz 変換はポリフェーズ FIR リサンプリング（線形補間禁止・群遅延ゼロ補正）。
  - デフォルトは MIT `umxhq` vocals-only（~35.6 MB）。伴奏 `inst` は位相・遅延整合減算＋`-1 dBFS` ソフトリミッター正規化で生成する。`htdemucs_fp16weights.onnx`（~166 MB / ~1.1 GB RAM）は **RAM 6GB 以上端末のみ**オプトイン許可し、`no_vocals` ステムを直接利用する。
  - XNNPACK EP（`AllowIntraOpSpinning = "0"`, ORT threads = 1）。分離停止・完了時は ONNX Session を即座に解放する。
- **Android 14/15 実行制御と排他**:
  - API 35+ は `foregroundServiceType="mediaProcessing"`、API 29–34 は `dataSync`＋`Service.onTimeout(int, int)` でチェックポイント保存し即 `stopSelf()`。アプリ内 UI を主たる進捗・キャンセル操作とする。
  - **BD-2 排他**: 録音・再生・キャリブレーション開始時は分離推論とステージング書出を自動一時停止（チェックポイント保存）する。
  - **統合 `ThermalGovernor`**: `app` 層の単一ガバナー（降格即時・復帰 30–60 秒クールダウン）で `LIGHT`（Canvas 60fps 固定＋推論スレッド制限）、`MODERATE`（推論停止）、`SEVERE`（Session 解放）を制御。
- **デコード・後処理・バイナリ契約**:
  - 楽曲長上限は **10分（60,000 フレーム）**（超過時はインポート拒否）。`MediaCodec` 順次デコード（VBR MP3 の `seekTo` 禁止、`KEY_PCM_ENCODING` と `ByteOrder.nativeOrder()` 検査）。
  - 後処理順: 連続 Float32 リサンプリング → 全曲相関モノラルダウンミックス → Float32 `ref_features.bin` 抽出 → ディザ＋Int16 LE 保存。
  - `ref_features.bin` ヘッダ（LE）: `magic="MWRF"`, `format_version`, `dsp_algo_version`, `sample_rate=48000`, `frame_size=2048`, `hop_samples=480`, `window_center_offset=1024`, `layout=channel_major_soa_f32_le`, `source_type`, `frame_count`, `num_channels=12`, `valid_flags`, `phrase_boundaries[]`, `crc32`（IEEE、ヘッダ先頭〜crc32直前＋payload）。バージョン不一致時は Int16 PCM から自動再生成。
- **ストレージと耐破損性**:
  - パス: `filesDir/miswolf/`（Auto Backup 除外）。ソロテイクは `takes/_solo/<take_id>/`、楽曲 ID は `song_id = <sha256_16bytes_hex>_<decoded_duration_ms>`（`dur_ms = floor(total_samples / 48.0)`）。
  - 書込は `staging/<job_id>/` 経由の `*.tmp -> fsync -> rename -> fsync(parent_dir)`、事前 `StatFs` 空き容量チェック。
  - ライフサイクル分離: 大容量 PCM は **1曲あたり未ピン留め 10 テイク上限＋グローバル LRU 512 MiB（設定で 1 GiB まで拡張可）** で退避し、軽量解析サマリ JSON（Growth / `baseline_source` 用）は独立保持する。
  - **`ActiveTakeLease`**: 再生・Diagnosis 表示・`CorrectionDetail` リトライ中は参照カウントで削除を抑止し、2段階削除（`DELETING` トゥームストーン＋起動時孤児回収）で `SIGBUS` を防止。診断ログは `diag_0.log` / `diag_1.log`（512KB × 2）単一ライター＋サーキットブレーカー。

## BD-6: UI / UX 概要（詳細は `DESIGN.md`）
- 3タブ（Home / Karaoke / Growth）＋ボトムバー非表示の2集中画面（Sing → Diagnosis List）＋キャリブレーションモーダル＋設定/モデル/キャッシュシート＋永続分離ミニバー。
- WCAG AA 準拠の青＋黄ライトテーマ、8dp グリッド、ゼロ絵文字、ゼロお世辞、60–120fps `withFrameNanos` Draw-phase Canvas、Roborazzi（`360dp`, `1.0x/1.3x`）CI 回帰。
