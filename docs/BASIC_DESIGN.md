# docs/BASIC_DESIGN.md — miswolf 基本設計マスター仕様（BD-1〜BD-6 + T-07 統合 / v1.1.1 凍結版）

Target Repository Path: `docs/BASIC_DESIGN.md`
Version: `1.1.1` (Synced with Detailed Design v1.1.0 Frozen after Cross-Block 5-Panel Independent Audit)

## BD-1: アーキテクチャとモジュール境界
5層構成でネイティブ DSP・ドメインロジック・ML 推論・Android UI を完全分離する。
- `cpp/dsp_core`: 純粋 C++17 静的ライブラリ（Android 非依存、Linux `ctest` 対象）。FFT・YIN・Banded Viterbi・特徴量抽出・リサンプリング・離散ガイドノートおよびビブラート／しゃくりスパン抽出の **単一実装正本（SSOT）** を担う。
- `cpp/audio_engine`: Oboe + JNI アダプタ。`dsp_core` を内包した単一共有ライブラリ `libmiswolf_native.so` を出力する。`DirectByteBuffer` の確保・プール・所有権は本層と `app` の JNI ラッパー内に閉じる。
- `core-domain`: 純粋 Kotlin JVM（`kotlin("jvm")`、`android.*` ゼロ）。純粋 `FloatArray` / イミュータブル DTO のみを受け取り、`PhraseStats` と 3 区分診断ルールエンジンを実行する。
- `ml-separation`: ONNX Runtime Mobile 推論 API と Tukey OLA 純処理のみ（`cpp/dsp_core` 依存禁止、FGS 実装禁止）。
- `app`: Jetpack Compose UI、Android APIs（FGS, `MediaCodec`, `ThermalGovernor`, キャッシュ/Lease 管理）、DI、および `MediaCodec → ml-separation → libmiswolf_native.so` のオーケストレーション。
- 共有契約フィクスチャ: `contracts/v1/fixtures/*.json` およびバイナリゴールデンヘッダにより C++ / Kotlin 間の契約整合を CI で保証する。

## BD-2: オーディオエンジン（Oboe / 状態機械 / キャリブレーション）
- **2層状態機械**: 論理状態（`Idle` / `Calibrating` / `RecordingSolo` / `RecordingWithTrack` / `Comparing`）と物理ストリーム状態を分離し、単一の非 RT 制御スレッド上で非 RT MPSC コマンドキュー（`mutex+cv+deque`）により直列化する。RT コールバック内は完全ゼロアロケーション・ロックフリー・I/O 禁止・ログ禁止。
- **サンプリングとミキサー**:
  - 入力は端末ネイティブ SR / `I16` を受け入れて Oboe FAST / MMAP 経路を維持し、DSP 入力段で 48,000 Hz Float32 へ正規化する。
  - 3トラックミキサー（`inst` + `ref vocal` + `user vocal`）は 48kHz Int16 LE raw PCM をストリーミング再生する。Oboe RT スレッドは未常駐 `mmap` を直接読まず、非 RT スレッドの先読みダブルバッファ（`<= 2 MiB`）経由で供給し Major Page Fault による xrun を防ぐ。
  - A/B 比較再生時は短期 RMS マッチングと 8ms（384サンプル）raised-cosine / equal-power クロスフェードを**再生出力経路のみ**に適用する（録音生 PCM には適用せず 48kHz 換算の `discontinuity_samples` を記録）。
- **3クロック分離**: `int64_t monotonic_output_frame`（RT・レイテンシ計測専用）、`media_frame_pos`（音楽時間・Sing Canvas 基準）、`input_frame_pos`（収録サンプル位置）。`aligned_input_frame = input_frame_pos - latency_offset_samples`。Sing Canvas 描画時は `media_frame_pos` に対して DSP 半窓（`21.3ms`）＋推定入出力レイテンシを補正して表示する。
- **キャリブレーション（最大4フェーズ、後半2つは任意）**:
  1. 1秒環境ノイズ計測（p10–p50、`-120 dBFS` クランプ、`floor_clamp_ratio` 記録）。
  2. レイテンシ計測（スピーカー時は短チャープ/MLS 相互相関＋SNR ゲート、イヤホン時は手動メトロノームスライダー）。オーディオ経路変更で自動無効化。
  3. 任意: 3秒リラックス地声ベースライン。
  4. 任意: 3秒裏声ロングトーンベースライン（スキップ時は初回裏声区間から自動較正）。
- **入力ガードと異常系**: Kotlin 側で `PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED` を確認。`agc_suspected`・`hpf_suspected`・`raw_clip_ratio`（`-40 dBFS` 以上分母で `|x| >= 0.99f`）・`clip_ratio_voiced`・`non_finite_count`・`discontinuity_samples`（48kHz サンプル数）を出力。BT マイク検知（`AudioDeviceInfo.TYPE_BLUETOOTH_SCO` / `TYPE_BLE_HEADSET` または `SR <= 16kHz`）時は警告して内蔵マイク優先を案内。`ErrorDisconnected` / `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK` / `ACTION_AUDIO_BECOMING_NOISY` 時は安全停止＋ゼロ埋め無音検知を行う。

## BD-3: DSP パイプラインとデータ契約（v1.1.0 確定）
- **基本フレーム仕様**: 48kHz モノラル、`frame = 2048`（42.67ms）、`hop = 480`（10.0ms = 100fps）、タイムスタンプは窓中心（`frame_idx * 480 + 1024`）。1フレームあたり単一のゼロパディング実 FFT（`N = 4096`）を共有し、YIN/HNR 自己相関・CPP・Spectral Flux・2.5–4kHz 帯域比・重心・H1-H2 を算出する。
- **リアルタイム vs オフライン**:
  - リアルタイム（Sing）: SPSC（単調サンプル番号付き、オーバーラン時は欠落区間を無声パディング）→ ワーカースレッド → YIN + 因果平滑化 → 固定長 `FloatArray` リングバッファ（UI ゼロアロケーション）。
  - オフライン（Diagnosis / リファレンス抽出）: 有声アイランド単位の Banded Viterbi（`uint16` バックポインタ）→ `cpp/dsp_core` 内の共通関数でノート区間・ビブラート・しゃくりスパンを抽出。
- **特徴量と適用制限**:
  - `rms_dbfs = 20 * log10(max(sqrt(mean(x^2)), 1e-6))`。
  - `pitch_confidence = clamp(1.0f - yin_cmnd_min, 0.0f, 1.0f)`（高いほど高信頼）。
  - 適応有声マスク: `max(noise_floor_dbfs + margin_db, p90_rms - 28dB)` かつ `pitch_confidence >= 0.65`（`>= 8` フレーム連続＋1–2 フレームギャップ補完）。
  - `h1_h2_db`: ピッチ同期 DFT、中音域定常母音（150–350Hz）限定。分離ボーカル上および高音域では除外。
  - `singer_core_ratio_db`: 有声母音の 2.5–4kHz パワー比（`10 * log10`）、ベースライン相対差分のみ使用。
  - `jitter_pct` / `shimmer_pct`: 定常ロングトーン `>= 200ms` 限定（4–8Hz ビブラート除外）、`agc_suspected` 時は無効化、分離ボーカルとの非対称比較を禁止しユーザー自己基準で評価。
  - `octave_shift`: `f0_user > 0 && f0_ref > 0` かつ有限値の有声共通フレーム限定で `diff_st = 12 * log2(f0_user / f0_ref)` が `±11..±13` 半音以内かつ分散減少で認定。認定時は `f0_user_aligned = f0_user_midi - tuning_offset_cent / 100.0 + 12 * octave_shift`（DD-1/DD-2 正本符号） を `±35 cent` 一致判定および診断比較へ適用する。
  - `rhythm_cross_corr`: 100fps オンセット/RMS 包絡の相互相関（`±25 lags = ±250ms`）＋放物線補間、`|best_lag| == 25` 飽和フラグ付き。
- **ノート区間・表現ニュアンス抽出（`cpp/dsp_core` SSOT・追加 FFT / ML なし・厳密 `O(N)`）**:
  - **2 系列分離（ビブラート・しゃくり分断防止）**: 離散ガイドノートの骨格分割は「一時的な移動中央値平滑化 F0（奇数固定窓 `W = 15` フレーム = 150ms、`voiced_mask == true` のみ参照、`O(N)`）」に対して行い、ビブラートおよびしゃくり検出は **非平滑化の生 100fps Viterbi F0** に対して行う。原曲・ユーザー歌唱の双方で同じ C++ 関数を通す。
  - **離散ガイドノート（`guide_notes[]`, 半開区間 `[start_frame, end_frame)`）**:
    - ヒステリシス付き統合（維持閾値 `±0.55` 半音 / 新規分割閾値 `±0.45` 半音が 3 フレーム以上継続）、連続同音分割トリガ（Spectral Flux オンセットまたは RMS 谷 `>= 6 dB`、または無声ギャップ `>= 30ms`）。
    - 最小長 `>= 80ms`（8 フレーム）。`< 80ms` 短音は前後と同半音なら吸収、異半音ならガイドバーから除外し軌跡のみ表示。
    - `median_midi_f32` は A4=440Hz 基準の未補正生値を保持し、`target_midi_q = clamp(round(median_midi_f32 - tuning_offset_cent / 100.0f), 36, 96)` のみで 1 回チューニング補正を適用する（二重適用防止）。
    - 1 ページ分割は `phrase_boundaries[]` を優先し、**デフォルト 4〜6 秒（最小 4 秒・最大 8 秒クランプ）** で分割（超過時はノート境界の最小 RMS 谷・最大ギャップで強制改ページ、未満は次フレーズと結合）。
  - **しゃくり区間（`scoop_spans[]`）**:
    - 対象ノート長 `>= 300ms`。生 F0 に前段 3 フレーム中央値フィルタを掛け、検索窓 `[max(prev_end, start_frame - 22), min(end_frame, start_frame + 22)]`（フレーズ先頭・前ノート境界クランプ）内で探索。
    - 目標中央値はノート安定部（`220ms..end`）から算出。開始 F0 が目標中央値より `-80..-300 cent` 低く、累積ドローダウン `max_so_far_cent - f0_cent[t] < 15.0` で単調上昇し、`±25 cent` 以内が連続 3 フレーム収束した点を `end_frame` とする。`depth_cent` は負値（`-80..-300`）で記録し、`note_index: uint32` を付与。
  - **ビブラート区間（`vibrato_spans[]`）**:
    - 対象ノート長 `>= 500ms`、確定済み `scoop_spans[]` の `[start_frame, end_frame)` を除外した残差 F0 から 200ms 移動平均を減算して DC ドリフトを除去。
    - **固定スライド窓（`win = 45` フレーム = 450ms、`hop = 5` フレーム、`lag = 12..23` 算出・ピーク探索 `13..22` の正規化自己相関＋放物線補間）** により厳密 `O(N)` で抽出。レート `4.5–7.5 Hz`、片振幅 `extent_cent = (p90 - p10) / 2` が `20–120 cent`、継続 `>= 450ms`（`>= 2.0` 周期）、連続周期比 `0.75..1.33`、`T <= 0`・非有限値ガード、フレーム信頼度 `pitch_confidence >= 0.72` を必須ゲートとする。`note_index: uint32` を付与し `scoop_spans[]` と対称化。
  - **分離ボーカル側の品質ガード（`umxhq` / `htdemucs` 共通）**:
    - 原曲側 `ref_vibrato_spans[]` / `ref_scoop_spans[]` の付与は、上記フレームゲート（`>= 0.72`）と **AND 条件** で「ノート内平均 `pitch_confidence >= 0.75`」「RMS 局所フロア差 `>= +15 dB`」「フレーム間異常ジャンプ（ハモリ飛び）なし」をすべて満たす高信頼ノートのみに限定する（false-positive より false-negative を優先）。
- **データ契約**:
  - Hot path（100fps 特徴量、12ch × 最大 60,000 フレーム SoA ＋ ユーザー側抽出スパン `user_vibrato_spans[]` / `user_scoop_spans[]`）: バイナリ / `DirectByteBuffer`（JNI 閉じ込め、単面再利用 `3.25 MiB`（`<= 6 MiB` 予算厳守・Mutex リース管理））→ `FloatArray` / イミュータブル DTO。
  - Cold path（診断サマリ・設定・フィクスチャ）: `snake_case`、`schema_version: 1` JSON を維持し、`expression_advice` は既定値 `[]` の optional 配列（`message_key`, `params`, `rule_id`, `source_span`）として後方互換拡張する。`karaoke_metrics` は `rhythm_error_mean_ms`・`rhythm_abs_error_mean_ms`・`rhythm_error_sd_ms` を分離保持し、`dynamics_range_db = p95 - p10` は有声・非クリップ・非 discontinuity フレーム限定で算出。

## BD-4: 3区分診断ルールエンジン（純粋 Kotlin JVM / v1.1.0 確定）
- **アーキテクチャ**: `DiagnosisRule` インターフェース＋コンストラクタ DI。言語非依存の `message_key` + 型付き `params` を返し、日本語コピーは `app` 層で解決する。`requires_ref: Boolean` と `ReferenceData.Absent / Present` を明示し、`baseline_source` 未確立時は `delta_*` 系ルールを `timbre_options` へ降格する。
- **「うまさ」の定義と 3 区分分離**:
  - 「歌がうまく聞こえる」を (1) 破綻のなさ（音程着地・語尾維持・リズムポケット・発声の余裕）、(2) 声の抜けと輪郭、(3) 強弱と質感のコントラスト、(4) 意図的なニュアンスの 4 層で定義し、ビブラート・しゃくりの回数や秒数による強制加点・減点ノルマを禁止する。
    1. **`priority_issues`（初回上限 3 件）**: 土台（音程・リズム・発声負荷・抜け/強弱の破綻）に直結する観測事実。
    2. **`timbre_options`（初回上限 2 件）**: ハスキーさやグルーヴなど安定した声質・リズム個性（「そのまま残す / 任意で調整する」2 択必須）。
    3. **`expression_advice`（初回上限 2 件、任意・加点対象外）**: `ReferenceData.Present` 時のみ生成。原曲の高信頼ノートと時間重なり `>= 50%` のユーザー有声区間を対応付け、原曲のみ `vibrato_spans` / `scoop_spans` が存在しユーザー側が該当スパンなし（ストレート）等の事実差分を「真似したい時の任意ヒント」として提示する。スコアおよび `priority_issues` 順序には一切影響させない。
  - **`expression_advice` の抑止条件（一意ブール式）**: `suppress = (ref is ReferenceData.Absent) || (tier0_warnings.any { it in {SYS_HIGH_NOISE, SYS_BT_MIC, SYS_AGC_SUSPECTED, SYS_CLIP_WARN, SYS_DISCONTINUITY_WARN} }) || (all_fired_rules.any { it.isVocalSafetyLoad })`。ここで `isVocalSafetyLoad = true` は `{VOC_STRAIN_HIGH, VOC_FALSETTO_PUSH}` とし、表示上限 3 件切り詰め前の全発火ルールに対して評価する。
- **Tier-0 ガード評価順（厳格固定）**:
  1. `non_finite_count > 0` → 即時サニタイズ＋棄却。
  2. `raw_clip_ratio >= 0.01` → `SYS_CLIPPING` 棄却（`0.005 <= raw_clip_ratio < 0.01` は `SYS_CLIP_WARN` 警告）。
  3. `discontinuity_samples > 2400`（50ms 超 @ 48kHz）→ 欠落区間マスク＋`SYS_DISCONTINUITY_WARN` 警告（`> 9600` = 200ms 超または有声比 5% 超で棄却）。
  4. `SYS_INSUFFICIENT_VOICED_DATA`（`voiced_duration_ms < 500` または 0 フレーズ）→ 棄却。
  5. `clip_ratio_voiced >= 0.02` → `SYS_CLIPPING` 棄却（`0.01 <= clip_ratio_voiced < 0.02` は `SYS_CLIP_WARN` 警告）。
  6. `SYS_HIGH_NOISE_OR_OS_FX`: `snr_db = voiced_rms_median_dbfs - noise_floor_dbfs < 15.0` で `SYS_HIGH_NOISE`（Tier 2–4・`expression_advice` 抑止）、`agc_suspected` で `SYS_AGC_SUSPECTED`（音量/ダイナミクス・`expression_advice` 抑止）、`hpf_suspected` で重心/低域 HNR 抑止、BT マイク検知時は `SYS_BT_MIC`（音色・詳細リズム・`expression_advice` を抑止しピッチ傾向のみ表示）。
- **境界定義（Karaoke / Solo 両対応）**:
  - `phrase`: `ReferenceData.Present` 時は ref 無音ギャップ `>= 400ms`、`Absent`（Solo）時はユーザー自身の `voiced_mask` 無音ギャップ `>= 400ms`。
  - `high_register`: `>= f0_p75`（MIDI 半音単位。Present 時は ref、Absent 時はユーザー有声から算出）。
  - `tail`: 連続ノート（Solo 時は連続有声）`>= 250ms` の末尾 `max(1, round(min(150.0, 0.25 * dur_ms) / 10.0))` フレーム。
- **声楽・個性保護ルール**:
  - 裏声ルール（`VOC_FALSETTO_PUSH` / `VOC_FALSETTO_AIRY`）は `h1_h2_db` を使わず専用裏声ベースライン＋不安定度/脱落の共起で判定し、喉の痛み・嗄声時の休憩ガイドを必須付与する。
  - 原因優先の交差抑止: `VOC_STRAIN_HIGH` 発火時は副次の `PIT_HIGH_FLAT` / `PIT_HIGH_SHARP` / `OPT_CENTROID_LIFT` を統合し、折りたたみ詳細に統合理由を1行明記する。
  - リズムは母音核基準。一定オフセット（低 SD＝グルーヴ）は `timbre_options`、高分散のみ課題化。対称反復（`>= 2` 回かつ `>= 40%`）で確度担保。
- **性能・決定性・集約**: 1パス `O(N)` `PhraseStats`（30,000 フレームで JVM `< 50ms`、上限 60,000 フレームの診断遷移 SLA `p95 < 250ms` 内訳: ネイティブ抽出 `< 90ms` / JNI 転送 `< 20ms` / JVM `PhraseStats < 100ms` / 波形描画 `< 25ms`）。決定性コンパレータ `(tier.rank ASC, priority DESC, ruleId ASC)` を 3 区分すべてに適用＋CI シャッフルテスト。ピン重複排除（`<= 1.5s`）、曲全体昇格（`>= 60%`）、初回表示上限（`priority_issues <= 3`, `timbre_options <= 2`, `expression_advice <= 2`、残りは展開）。

## BD-5: 音源分離キャッシュとローカル永続化（v1.1.0 確定）
- **モデルと推論**:
  - チャンク長・オーバーラップ・SR はモデルマニフェスト JSON から動的ロードし、Tukey 窓 OLA（中央フラット＋両端ハーフ Hann、先頭左端・末尾右端はフェードなし）で結合する。
  - 44.1kHz↔48kHz 変換はポリフェーズ FIR リサンプリング（線形補間禁止・群遅延ゼロ補正）。
  - デフォルトは MIT `umxhq` vocals-only（~35.6 MB）。伴奏 `inst` は位相・遅延整合減算＋`-1 dBFS` ソフトリミッター正規化で生成する。`htdemucs_fp16weights.onnx`（~166 MB / ~1.1 GB RAM）は **RAM 6GB 以上端末のみ**オプトイン許可し、`no_vocals` ステムを直接利用する。
  - XNNPACK EP（`AllowIntraOpSpinning = "0"`, ORT threads = 1）。分離停止・完了時および録音・再生・Diagnosis 開始前に ONNX Session を完全解放する（4GB RAM 端末の不変条件）。
- **Android 14/15 実行制御と排他**:
  - API 35+ は `foregroundServiceType="mediaProcessing"`＋`Service.onTimeout(int, int)`（`< 500ms` で即時中断・`stopSelf()`）、API 29–34 は `dataSync` とする。アプリ内 UI を主たる進捗・キャンセル操作とする。
  - **BD-2 排他**: 録音・再生・キャリブレーション開始時は分離推論とステージング書出を自動一時停止（チェックポイント保存）する。
  - **統合 `ThermalGovernor`**: `app` 層の単一ガバナー（降格即時・復帰 30–60 秒クールダウン）で `LIGHT`（`Modifier.requestedFrameRate(60f)` またはフォールバック `withFrameNanos >= 14.0ms` ガードによる Canvas 60fps 固定＋推論スレッド制限）、`MODERATE`（推論停止）、`SEVERE`（Session 解放）を制御。
- **デコード・後処理・`ref_features.bin` (`format_version = 2`) バイナリ契約**:
  - 楽曲長上限は **10分（60,000 フレーム）**（超過時はインポート拒否）。`MediaCodec` 順次デコード（VBR MP3 の `seekTo` 禁止、`KEY_PCM_ENCODING` と `ByteOrder.nativeOrder()` 検査）。
  - 後処理順: 連続 Float32 リサンプリング → 全曲相関モノラルダウンミックス → Float32 `ref_features.bin` 抽出 → ディザ＋Int16 LE 保存。
  - **バイナリ構造（Little-Endian、一括シーケンシャル読込＋末尾 CRC32 検証）**:
    - 固定長ヘッダ（64B 以上、DD-1 で正確なバイトオフセット固定）: `magic[4]="MWRF"`, `format_version=2`, `dsp_algo_version`, `sample_rate=48000`, `frame_size=2048`, `hop_samples=480`, `window_center_offset=1024`, `layout=channel_major_soa_f32_le`, `source_type`, `frame_count` (`<= 60000`), `num_channels=12`, `valid_flags`, および6 セクション記述子（`soa_features`, `frame_flags`, `phrase_boundaries`, `guide_notes`, `ref_vibrato_spans`, `ref_scoop_spans`）の `(offset_bytes: u32, count: u32, stride_bytes: u32)` テーブル。
    - ペイロード部: 12ch Float32 SoA → `frame_flags[]`（1B/frame、4B 整列）→ `phrase_boundaries[]`（上限 2,048）→ `guide_notes[]`（上限 8,192）→ `ref_vibrato_spans[]`（上限 2,048）→ `ref_scoop_spans[]`（上限 8,192）。すべて `static_assert` 済みパックド LE 構造体とし、`NaN/Infinity` および要素数・オフセット範囲外を検証する。
    - ファイル末尾トレーラ: `crc32: u32`（IEEE 802.3、ファイル先頭〜`crc32` 直前までの全ヘッダ＋全ペイロードを保護）。
    - 再生成規則: `format_version != 2 || dsp_algo_version != CURRENT || source_type != expected || crc32_mismatch || size_mismatch` 時は **選択曲のみのオンデマンド非同期再生成**（進捗表示・キャンセル可、診断遷移 `p95 < 250ms` SLA 計測対象外）を Int16 PCM から実行する。Int16 PCM 不在時は `ReferenceData.Absent` フォールバックまたは再分離を案内する。
- **ストレージと耐破損性・4GB RAM 予算**:
  - パス: `filesDir/miswolf/`（Auto Backup 除外）。ソロテイクは `takes/_solo/<take_id>/`、楽曲 ID は `song_id = <sha256_8bytes_16hex>_<decoded_duration_ms>`（`dur_ms = total_samples_48k / 48L`）。
  - 書込は `staging/<job_id>/` 経由の `*.tmp -> fsync -> rename -> fsync(parent_dir)`、事前 `StatFs` 空き容量チェック。
  - ライフサイクル分離: 大容量 PCM は **グローバル LRU 512 MiB（設定で 1 GiB まで拡張可）を最優先上限** とし、その範囲内で 1 曲あたり未ピン留め 10 テイク上限を適用する。軽量解析サマリ JSON は独立保持。
  - 4GB RAM ピーク予算: Oboe 先読みダブルバッファ `<= 2 MiB`、SoA `DirectByteBuffer` 単面再利用 `3.25 MiB`（`<= 6 MiB` 予算厳守・Mutex リース管理）、Diagnosis 波形は `100fps rms_dbfs`（`< 240 KiB`）から直接 `ImageBitmap`（`<= 2 MiB`）を生成し Int16 PCM 全量ロードを禁止する。
  - **`ActiveTakeLease`**: 再生・Diagnosis 表示・`CorrectionDetail` リトライ中は参照カウントで削除を抑止し、2段階削除（`DELETING` トゥームストーン＋起動時孤児回収）で `SIGBUS` を防止。診断ログは `diag_0.log` / `diag_1.log`（512KB × 2）単一ライター＋サーキットブレーカー。

## BD-6: UI / UX 概要（詳細は `docs/DESIGN.md` v1.1.1）
- **Pixel 9a (`412 × 916 dp`) 基準・Meta 系トークン（WCAG 2.1 AA 準拠）**: 白キャンバス (`#FFFFFF`)・淡グレー面 (`#F5F6F8`)・Deep Slate (`#1C2B33`)・希少な Meta Blue (`#0467DF`)・濃色ミュート (`#646F7A`, 白上 5.13:1)・警告赤 (`#B42318`, 背景上 6.05:1)。境界線付きヘッダーバーを排し、`WindowInsets.safeDrawing` + 呼吸余白トークン（`12dp` / `8dp`）でパンチホールカメラを安全回避する。
- **5 画面構成（Plan B）**: 常設 3 タブ（Home / Karaoke / Growth）＋ボトムバー非表示の 2 集中画面（Sing → Diagnosis）＋キャリブレーションモーダル＋設定/モデル/キャッシュシート＋永続分離ミニバー。
- **1 ページ型カラオケ音程モニター（Sing 比較モード / 60–120fps ゼロアロケーション）**:
  - 暗色ステージ (`#101820`) に 1 フレーズ（4〜8 秒クランプ）全体の正解ガイドバー (`#2B3E52` / `#6E8FAE`) を事前キャッシュ描画。
  - 再生バー進行中、ビブラート中心線（250ms 移動中央値）と楽曲チューニング補正後 `median_midi_f32`（`octave_shift` 時は `±12` 半音折りたたみ）との偏差 `<= ±35 cent` の区間だけを **プリアロケート済み RLE スパン＋単一 `clipRect`** でゴールド (`#FBBF24`) 塗りつぶし＋色覚多様性（CVD）対応の形状・線種二重符号化を行う。外れた区間は `#F87171` 歌唱ライン（破線/高低マーカー併用）を固定長 `FloatArray` へ差分追記。
  - 原曲のビブラート・しゃくりマーカー（`#93C5FD`）は Unicode 記号に依存せず **Canvas ベクターパス／VectorDrawable XML** でバー外側へオフセット描画し、任意 ON/OFF（加点強制なし）とする。
- **3 区分 Diagnosis**: `priority_issues`（土台 ≤ 3）＋`timbre_options`（個性 2 択 ≤ 2）＋`expression_advice`（任意・加点対象外 ≤ 2）と Half/Peek `CorrectionDetail` シート。
- **品質・CI**: ゼロ絵文字・ゼロお世辞、`withFrameNanos` Draw-phase Canvas、AST Lint（生 `.dp`/`.sp` 禁止、`typography.lyric = 20sp` トークン定義済）、Roborazzi（`360dp`, `1.0x/1.3x`, `maxLines = 2` 折返し耐性）CI 回帰。
