# DD-3: `cpp/audio_engine` 論理×物理状態遷移表・SPSC/ダブルバッファ・3トラックミキサー・4フェーズ校正詳細設計

Target Repository Path: `docs/detailed_design/DD-3_audio_engine.md`
Version: `1.1.0` (Frozen — Cross-Block 5-Panel Audited — Based on `docs/BASIC_DESIGN.md` v1.1.1, `DD-1` v1.1.0 & `DD-2` v1.1.0)

## 1. スレッドモデル・Oboe 経路・リアルタイム不変条件

`cpp/audio_engine` は Oboe（Apache-2.0）＋ JNI アダプタで構成され、`cpp/dsp_core` を静的リンクした単一 `.so`（`libmiswolf_native.so`）を出力する。スレッド責務を以下の 4 系統へ分離し、I/O スパイクが録音 DSP・RT コールバックへ波及しない構造とする:

1. **Oboe RT コールバックスレッド（`onAudioReady`）**:
   - **厳格禁止事項**: `malloc`/`new`、`std::mutex`/`std::condition_variable`（`notify_one()` 含む）、ファイル I/O、`mmap` 直接参照、`__android_log_print`、C++ 例外送出をすべて禁止。
   - **フルデュプレックス駆動**: `RecordingWithTrack` および `Phase 2` は Oboe 推奨の **`FullDuplexStream` パターン**（出力 `onAudioReady` 単一駆動＋入力ストリームはコールバック非設定で `inStream->read(..., 0)` ノンブロッキング同期読み出し＋開始直後の古い入力バーストをドレインしてフレーム 0 整列）を採用し、起動ジッタとハードウェアクロックドリフトを排除する。`RecordingSolo` / `Phase 1, 3, 4` は入力コールバック単独駆動。
   - **AAudio FAST / MMAP 維持ビルダー設定**: `PerformanceMode::LowLatency`, `SharingMode::Exclusive`, `Usage::Game`（または `Media`、`VoiceCommunication` 回避）, `ContentType::Music`, 入力は `ChannelCount::Mono` (`1`) 必須（非モノラル返却時は即 `MW_ERR_AUDIO_OPEN_FAILED`）。入出力とも端末ネイティブ SR（`Unspecified`）で `openStream()` し、実測 `getSampleRate()` / `getSharingMode()` / `getPerformanceMode()` / `getAudioApi()` を記録する。
2. **単一非 RT 制御スレッド（`ControlThread`）**:
   - JNI 呼び出し元（複数スレッド可）および `Worker` からのコマンドを **`std::mutex + std::condition_variable + std::deque<Command>` の MPSC キュー**で直列化し、すべての論理状態遷移・物理ストリーム開閉を専任する。
   - **同期 JNI 応答プロトコル**: 同期 API は `std::shared_ptr<CommandResult>`（`mutex`/`cv`/`done`/`status`/出力構造体）をコマンドに付与して待機する。`Shutdown` 時は残存する全同期コマンドを `MW_ERR_INVALID_STATE (-102)` で即時完了通知してからスレッドを抜ける。
   - **Oboe エラーコールバック制約**: `AudioStreamErrorCallback` は `std::shared_ptr` で寿命保護する。`onErrorBeforeClose` はブロック・`close()` 呼び出しを禁止し、`std::atomic<uint64_t>` エラービットマスクへの `fetch_or(release)`＋fire-and-forget 通知（`result == nullptr`）のみ行う。`onErrorAfterClose`（Oboe 自動 `close()` 完了後）で安全停止・リソース解放を完了させる。
3. **非 RT DSP ワーカースレッド（`DspWorkerThread`）**:
   - 録音 SPSC から入力ブロックを取り出し、実測ネイティブ SR に応じて `48,000 Hz Float32` へ正規化（`48k`: 直接変換、`44.1k`: `dsp_core::PolyphaseResampler`、`16k/8k/32k/96k`: 整数/有理ポリフェーズ変換、その他非対応 SR は `openStream` 時に `setSampleRate(48000)` + `SampleRateConversionQuality::Medium` へ明示フォールバック）。
   - **フロントエンド 1 回実行（二重 FFT 禁止）**: `dsp_core::FrameFrontend::analyze_frame()` を 1 hop あたり 1 回だけ実行し、同一の `FrameAnalysisResult` を `RealtimePitchTracker` と `IncrementalTakeAccumulator` の双方へ供給する（`10ms hop` 予算内で `p99 <= 6.0ms` 維持）。
4. **非 RT ストレージ I/O スレッド（`IoThread`）**:
   - `DspWorkerThread` から分離し、再生ダブルバッファの先読み充填（3 トラック）および `user.pcm` の `32–64 KiB` ユーザ空間集約書出（`write_all` / `fsync_checked`、`EINTR`・short write リトライ必須、10ms hop 毎の生 `write()` 禁止）を担当する。

## 2. 2 層状態機械・RAII・デッドロックフリー破棄

### 2.1 状態定義と抽象テスト境界（`MockAudioBackend`）
- **論理状態 (`LogicalState`)**: `Idle`, `Calibrating`, `RecordingSolo`, `RecordingWithTrack`, `Comparing`, `Stopping`
- **物理ストリーム状態 (`PhysicalState`)**: `Closed`, `Opening`, `Started`, `Stopping`, `Disconnected`
- **抽象バックエンド DI**: `IAudioBackend`（`openInput`, `openOutput`）、`IAudioStream`（`start`, `stop`, `close`, `read`, `getSampleRate`, `getChannelCount`, `getTimestamp`）、`IAudioCallback` を定義し、`AudioEngineSession` に `std::unique_ptr<IAudioBackend>` を注入する（本番: `OboeAudioBackend`、Linux `ctest`: `MockAudioBackend`）。
- **RAII & ロールバック**: ファイル FD は `UniqueFd`（`O_CLOEXEC`, ムーブ専用）、ストリームは RAII ラッパで管理。`Start*` の多段オープン途中失敗時は全リソース解放・部分 PCM 削除・`LogicalState = Idle` / `PhysicalState = Closed` へロールバックして `MW_ERR_AUDIO_OPEN_FAILED (-201)` を返す。

### 2.2 状態遷移表（禁止遷移は即座に `MW_ERR_INVALID_STATE = -102`）

| 現在 `LogicalState` | 入力コマンド / イベント | 許可条件 (`PhysicalState`) | 次 `LogicalState` / `PhysicalState` | 実行アクション |
| :--- | :--- | :--- | :--- | :--- |
| `Idle` | `ApplyCalibration` | `Closed` | `Idle` / `Closed` | `noise_floor_dbfs`, `latency_offset_samples` 更新 |
| `Idle` | `StartCalibration(phase)` / `StartMetronomePreview(bpm)` | `Closed` | `Calibrating` / `Opening -> Started` | 必要ストリーム起動（Phase 1/3/4: In, Phase 2: FullDuplex, `MANUAL_LATENCY_PREVIEW`: Out クリック送出） |
| `Idle` | `StartSolo` | `Closed` | `RecordingSolo` / `Opening -> Started` | In 起動・`PendingTakeAccumulator` 初期化・`user.pcm` 作成 |
| `Idle` | `StartKaraoke` | `Closed` | `RecordingWithTrack` / `Opening -> Started` | FullDuplex 起動・`PendingTakeAccumulator` 初期化・`user.pcm` 作成・ダブルバッファ初期充填（`refVocalPcmPath` 空文字可） |
| `Idle` | `StartCompare` | `Closed` | `Comparing` / `Opening -> Started` | Out 起動・3 トラックダブルバッファ初期充填 |
| `Calibrating` | `PhaseComplete` / `Stop` | `Started` / `Disconnected` | `Stopping -> Idle` / `Closed` | ストリーム停止・クローズ・`outMetrics[0..10]` 確定 |
| `RecordingSolo` / `RecordingWithTrack` | `StopAndFinalize` | `Started` / `Disconnected` | `Stopping -> Idle` / `Closed` | ストリーム停止・SPSC ドレイン・PCM `fsync`・`PendingTakeAccumulator` 凍結・`outCounts`/`outRatios` 返却 |
| `Idle`（自動停止直後 1 回限り） | `StopAndFinalize` | `Closed` | `Idle` / `Closed` | `has_pending_finalized_stats == true` ならキャッシュ済み `outCounts`/`outRatios` を冪等返却しフラグ解除（`-102` 競合を根絶） |
| `Comparing` | `SetCompareMix` / `Seek(epoch)` | `Started` | `Comparing` / `Started` | 目標ゲイン更新 / 最新 `seek_epoch` 集約＋高速 2 段階プライム＋8ms フェード |
| `Comparing` | `StopAndFinalize` / `EOF` | `Started` / `Disconnected` | `Stopping -> Idle` / `Closed` | Out 停止・クローズ |
| 任意アクティブ状態 | Oboe `ErrorDisconnected` | `Opening` / `Started` / `Stopping` / `Disconnected` | `Stopping -> Idle` / `Closed` | 既停止中なら冪等 no-op。録音中なら部分 PCM `fsync`＋`last_finalized_stats` 保持。`EngineEventQueue` へ `MW_ERR_AUDIO_DISCONNECTED (-202)` 投入 |
| 任意アクティブ状態 | `AudioFocusLost` / `BecomingNoisy` / `IOFailed` / `ZeroSilence` | `Opening` / `Started` | `Stopping -> Idle` / `Closed` | 安全停止・録音中なら部分確定保持・該当コード（`-203` / `-202` / `-401` / `-204`、`BecomingNoisy` は `MW_ERR_AUDIO_DISCONNECTED (-202)` へ明示マッピング）を `EngineEventQueue` へ投入 |
| 上記以外すべて | 任意の不正コマンド | 任意 | 変化なし | `MW_ERR_INVALID_STATE (-102)` 返却 |

- **`nativeDestroy` デッドロック防止手順**: (1) ハンドルテーブル `mutex` 下で `map.extract(handle)` → **即アンロック** → (2) ロック外で冪等 `session->shutdown()`（`atomic<bool> shutdown_started`）→ (3) 新規コマンド停止 → Oboe `requestStop()/close()` → 残存同期コマンド `-102` 応答 → `ControlThread::join()` → `DspWorkerThread::join()` → `IoThread::join()` → RAII `UniqueFd` クローズ（`~AudioEngineSession()` 内での暗黙 `join()` 禁止）。
- **`PendingTakeAccumulator` 連携契約**: `StartSolo`/`StartKaraoke` で `userPcmPath` キーの単一スロットを生成し、`StopAndFinalize` で凍結保持する。`nativeExtractUserTakeFeatures` はキー一致時に凍結データを消費（最終確定パス `< 40ms`）して解放し、不一致時（過去テイク再解析等）は `OfflineFeatureExtractor` へフォールバックする。別録音開始または `nativeDestroy` 時は旧スロットを破棄する。

## 3. 3 クロック分離・座標系・レイテンシ / Sing 描画補正

- **`monotonic_output_frame` (`int64_t`)**: 出力ストリーム開始からの単調カウンタ（`getTimestamp(CLOCK_MONOTONIC)` 計測用、OpenSL ES 等で `ErrorUnimplemented` 時は `getFramesWritten()/getFramesRead()` 差分へフォールバック）。
- **`media_frame_pos` (`int64_t`)**: 楽曲タイムライン上の 48kHz サンプル位置。`RecordingSolo` 時は `input_frame_pos` と同一。
- **`input_frame_pos` (`int64_t`)**: 48kHz 正規化後のユーザー収録サンプル位置。
- **原点規約 & 整列式**:
  - `user.pcm` は **テイク相対原点**（サンプル 0 = `take_start_media_frame`）とする。`Comparing` / `Seek` 時のユーザー読み出し位置は `user_read_frame = media_frame_pos - take_start_media_frame`（範囲外は無音出力）。
  - `aligned_input_frame = input_frame_pos - latency_offset_samples`（`latency_offset_samples in [-48000, +48000]`）。
  - `latency_offset_samples > 0`: 負の `aligned_input_frame`（先頭プリロール）を破棄。
  - `latency_offset_samples < 0`: 録音開始時に `|latency_offset_samples|` サンプルのゼロ埋め無音を `user.pcm` および `IncrementalTakeAccumulator` 先頭（`[0, |latency_offset_samples|)`）へ書き込む。
- **Sing Canvas 表示時刻補正**:
  - リアルタイムプレビュー描画位置: `display_frame_pos = max(0L, media_frame_pos - max(0L, latency_offset_samples) - 1504L)`（DSP 半窓 `1024` + 因果 3 フレーム中央値 `480` = `1504` サンプル = `31.3ms` + 推定入出力レイテンシ）。

## 4. SPSC リングバッファ・先読みダブルバッファ・メモリ予算（`<= 2 MiB` 厳密分離）

### 4.1 録音 SPSC リングバッファ（RT 入力 → `DspWorkerThread`）
- 容量: `65,536` サンプル（`2^16`、`I16` モノラル = **`128 KiB`**、48kHz 時 `1.365s` / 44.1kHz 時 `1.486s`）。`alignas(64)` の `write_pos` / `read_pos`（`acquire`/`release`、`index & 65535` マスク＋終端跨ぎ 2 分割 `memcpy`）。
- **オーバーラン（xrun）の位置厳密保持**: RT 側が空き不足を検知した場合、直前書き込み位置 `write_pos` と欠落ネイティブサンプル数を対応付けた欠落レコード（小型固定長ロックフリーリング、同一 `release`/`acquire` 契約）へ記録する。`DspWorkerThread` は **リサンプリング前（ネイティブ SR 領域）** で該当位置にゼロ埋め無音を挿入して `PolyphaseResampler` へ通す（44.1kHz 換算の端数ドリフトをゼロ化）とともに、`MAX_TOTAL_SAMPLES = 28,800,000` 上限クランプ・48kHz 換算 `discontinuity_samples += llround(dropped_native_samples * 48000.0 / sr)` 加算・`FLAG_DISCONTINUITY (0x10)` 付与を行う。

### 4.2 再生先読みダブルバッファ & 厳密メモリ予算表
- **モノラル必須契約**: 再生 3 トラック（`inst`, `ref_vocal`, `user_vocal`）はすべて **48kHz モノラル `Int16 LE`** とする。
- **バッファ状態機械 & RT 安全起床**: 各トラック 2 面（1 面 `65,536` サンプル = `128 KiB`）に `std::atomic<uint32_t> state`（`Empty`, `Filling`, `Ready`, `Reading`）、`uint32_t valid_samples`、`uint64_t media_start_frame`、`uint64_t seek_epoch` を持たせる。RT コールバックは `condvar` を一切呼ばず、`state` を `Empty` へ遷移（または `O_NONBLOCK eventfd` 書き込み、`EAGAIN` 無視）するのみとし、`IoThread` が 5–10ms 周期／`eventfd` で充填する。
- **高速 2 段階 `Seek` & アンダーラン保護**: `Seek` コマンドは `seek_epoch` で最新 1 件へ集約（coalesce）し、初回プライムは **`8,192` サンプル（`170ms`, `16 KiB/トラック`）** の小チャンクで即座に `Ready` 化（`Seek` 反映 `p95 <= 50ms`）したのち後続を満充填する。万一のバック面未準備（underrun）時は直前サンプルから `2ms`（96 サンプル）線形ランプで `0.0f` へ落としクリックを防ぐ。
- **メモリ予算内訳**:
  - **(a) エンジン常駐 RT / ストリーミング予算（`<= 2 MiB` 厳守対象）**:
    - 録音 SPSC (`65,536 * 2B`): `128.0 KiB`
    - 再生ダブルバッファ (`3 tracks * 2 faces * 65,536 * 2B`): `768.0 KiB`
    - `Seek` 退避クロスフェードバッファ (`3 tracks * 384 * 4B`): `4.5 KiB`
    - `user.pcm` ユーザ空間書出バッファ: `64.0 KiB`
    - `PolyphaseResampler` 係数（片方向/双方向）+ 4096pt FFT テーブル/スクラッチ: `~160.0 KiB`
    - **小計: `~1,124.5 KiB`（`1.10 MiB <= 2.0 MiB` 厳守）**
  - **(b) 録音/オフライン/校正一時領域（`BD-5` 別枠・終了即解放）**: `PendingTakeAccumulator` SoA (`2.75 MiB`) + Top-M 候補 (`3.66 MiB`) + バックポインタ (`527.3 KiB`)、単面 `DirectByteBuffer` (`3.25 MiB`)、および Phase 2 校正中のみの 65,536pt FFT 作業バッファ（`~1.0–1.5 MiB`、Phase 2 終了即解放）。

## 5. 3 トラックミキサー・ゲート付き RMS マッチング・8ms クロスフェード

- **出力リサンプリング**: 出力もネイティブ SR 運用を原則とし、48kHz 以外の端末では `IoThread` 側で `PolyphaseResampler` 変換する（非対応 SR のみ Oboe `SampleRateConversionQuality::Medium` へフォールバック）。
- **ゲート付き短期 RMS マッチング（再生出力経路のみ・バースト単位更新）**:
  - 300ms EMA（`alpha_ema = 1 - exp(-dt / 0.300)`）で `rms_ref` / `rms_user`（`Int16 / 32768.0f`）を計測。
  - **無音ポンピング防止ゲート**: `rms_ref >= -45 dBFS && rms_user >= -45 dBFS` を満たすときのみ目標 `match_gain = clamp(rms_ref / max(rms_user, 1e-4f), 0.25f, 4.0f)` を更新し、休符/無音時は直前値をホールドする。`sqrt`/除算は RT コールバックバースト（64–192 サンプル）につき 1 回だけ実行し、バースト内を線形補間する。
- **8ms（`384` サンプル）LUT クロスフェード**:
  - ゲイン・`lrSplit` 変更: `constexpr` LUT による **raised-cosine**（`0.5 * (1 - cos(pi * k / 384))`）。フェード途中の再更新時は現在の補間済みゲイン `current_gain` を新開始値としてリトリガーする。
  - 無相関の `Seek` 位置切替: `fadeout_buf[384]` に退避した旧位置と新位置を `constexpr` LUT による **equal-power**（`cos(pi * k / 768)` / `sin(pi * k / 768)`）でクロスフェードし `-3 dB` ディップを防ぐ。
- **L/R 分離 & 最終リミッタ**:
  - `lrSplit == true`: `out_L = 0.7071f * inst_scaled + ref_scaled`, `out_R = 0.7071f * inst_scaled + user_scaled`（`inst_scaled = instWeight * inst`）。
  - `lrSplit == false`: `out_L = out_R = 0.5f * (inst_scaled + ref_scaled + user_scaled)`（加算ヘッドルーム確保）。
  - 最終段に `DD-2` §7 の `-1 dBFS`（`0.89125f`）区分ソフトニーリミッタ（RT 内は有理 Padé 近似 `tanh` で超越関数コストを削減、`p99 <= 1.0ms` 維持）。

## 6. 4 フェーズキャリブレーション（`nativeRunCalibrationPhase`, `outMetrics[0..10]`）

オーディオ経路変更（`AudioDeviceCallback` で `route_fingerprint` 変化検知）時は保存済みプロファイルを自動無効化する。全フェーズ開始時に `outMetrics[0..10]` を `0.0f` 初期化する。

1. **Phase 1 (`SILENCE_NOISE_FLOOR`, `49,568` サンプル = `1.033s`)**:
   - 2048 サンプル窓・480 ホップでちょうど **100 フルフレーム**の `rms_dbfs` を算出し、`p10..p50` の中央値（`p30`）を `[-120.0f, 0.0f]` クランプして `outMetrics[0] = noise_floor_dbfs`、`-119.5f` 以下比率を `outMetrics[1] = floor_clamp_ratio` とする。
2. **Phase 2 (`LATENCY_LOOPBACK`, `1.2s` 計測窓・スピーカー時のみ / 自動計測範囲 `[0, 24000]`)**:
   - ※負値や `> 500ms` のオフセットは手動メトロノームスライダー（`nativeApplyCalibration` の `[-48000, +48000]`）のみ許可。
   - 開始 100ms プリロール後に両端 10ms Hann テーパー付き 200ms 対数チャープ（`500 -> 4000 Hz`, `-12 dBFS`、イヤホン誤装着保護）を送出し、残り 900ms（最大遅延 500ms＋残響 400ms）を受信。
   - 非 RT で `400–4500 Hz` バンドパス＋65,536pt FFT による **GCC-PHAT** を算出し、最大ピーク比 `0.70` 以上の最初期ピーク（leading-edge）を検出。`SNR_peak = 20 * log10(|peak| / rms_outside_±20ms) >= 12.0 dB` かつ `lag in [0, 24000]` を満たせば `outMetrics[2] = lag_samples`、`MW_OK` を返す。未達時は `outMetrics[2] = 0.0f` かつ **`MW_ERR_CALIBRATION_LOW_SNR (-205)`** を返す（`-1.0f` センチネル衝突を排除）。
3. **Phase 3 (`CHEST_BASELINE`, 3.0s 任意)** & **Phase 4 (`FALSETTO_BASELINE`, 3.0s 任意)**:
   - 終了後ただちに一時 3.0s バッファ（`562.5 KiB`）を解放。有声 `>= 500ms` で `outMetrics[3..10]` へ格納: `[3]=f0_median_midi, [4]=hnr_median_db, [5]=cpp_median_db, [6]=h1_h2_median_db (Phase 4 は常時 0.0f), [7]=rms_median_dbfs, [8]=f0_p10_midi, [9]=f0_p90_midi, [10]=voiced_duration_ms`。有声 `< 500ms` 時は `MW_OK`＋`outMetrics[3..10] = 0.0f`（Kotlin 側で `voiced_duration_ms < 500` により未確立と判定）。

## 7. 入力ガード・Tier-0 全項目マッピング・トリプルバッファテレメトリ

- **入力ソース**: `PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED == "true"` なら `InputPreset::Unprocessed`、非対応は `VoiceRecognition` / `Generic`。BT マイク（`TYPE_BLUETOOTH_SCO` / `TYPE_BLE_HEADSET` / `SR <= 16kHz`）時は `SYS_BT_MIC` 警告。
- **`nativeStopAndFinalize` 出力全 10 項目マッピング（分母 0 時はすべて `0.0f`）**:
  - `outCounts[0] = recorded_samples`（48kHz 整列後総サンプル数）、`[1] = discontinuity_samples`（48kHz 換算欠落サンプル数）、`[2] = non_finite_count`、`[3] = voiced_duration_ms`（`IncrementalTakeAccumulator` 集計）。
  - `outRatios[0] = raw_clip_ratio`（**リサンプリング前**のネイティブ `I16 -> F32` 直後、フレーム `rms >= -40 dBFS` 内で `|x| >= 0.99f` の比率、ギブス現象による偽クリップを回避）。
  - `outRatios[1] = clip_ratio_voiced`（`FLAG_VOICED` フレーム内の `|x| >= 0.99f` 比率）。
  - `outRatios[2] = agc_suspected`（有声 `>= 200` フレームかつ無声ポーズ `>= 2` 箇所で、有声 RMS SD `< 1.5 dB` かつポーズ間ノイズフロア変動 `> 6.0 dB` なら `1.0f`）。
  - `outRatios[3] = hpf_suspected`（共有 4096pt FFT の `M_t[k]^2` で `f0 < 200 Hz` 有声フレーム群の `10*log10(E(80..250)/max(E(250..1000), 1e-12)) < -18.0 dB` なら `1.0f`）。
  - `outRatios[4] = noise_floor_dbfs`（録音内無声区間の `p10..p50` 中央値、無声不足時は校正値）、`[5] = floor_clamp_ratio`。
  - **500ms ゼロ埋め無音検知**: 連続 `24,000` サンプル以上 `x == 0.0f` 継続で `ControlThread` 経由にて安全停止し `MW_ERR_AUDIO_ZERO_SILENCE (-204)` を通知。
- **ロックフリー・トリプルバッファ（`RealtimeFrameSnapshot` — C++17 / `TSan` 完全適合）**:
  - Seqlock による非 atomic データ競合（UB）および単純インデックス上書き競合を排し、`alignas(64) RealtimeFrameSnapshot slots[3]` に対し Writer 専用 `back_idx`・Reader 専用 `front_idx`・共有 `std::atomic<uint8_t> shared_idx`（上位ビット `0x80` が dirty フラグ）による **標準ロックフリー 3 スロット・トリプルバッファ**を採用する。Writer（`DspWorkerThread`）は `slots[back_idx]` へ書込後に `back_idx = shared_idx.exchange(back_idx | 0x80, std::memory_order_acq_rel) & 0x03` でスワップし、Reader（UI）は `shared_idx.load(relaxed) & 0x80` が立っている時のみ `front_idx = shared_idx.exchange(front_idx, std::memory_order_acq_rel) & 0x03` でスワップしてから `slots[front_idx]` を読む。これにより UI Reader が `> 20ms` プリエンプトされても Writer が Reader 保有スロットを上書きせず、C++17 / `TSan` 完全無競合を保証する。`nativePollRealtimeFrame` は更新なし時 `0`、新規取得時 `1` をゼロアロケーションで返す。
- **`EngineEventQueue`**: `ControlThread` 単一 Producer 専用の 16 スロットリング（`std::mutex` 保護、非 RT のみアクセス）から `nativePollEngineEvent` へ通知する。

## 8. 検証計画（Linux `ctest` + Android 実機定量ゲート）

1. **Linux ホスト `ctest`（`MockAudioBackend` DI、`ASan+UBSan` & `TSan`）**:
   - `test_state_machine_and_shutdown`: 全論理×物理遷移・不正遷移 `-102`・`Opening` 失敗ロールバック・二重 `ErrorDisconnected` 冪等性・自動停止直後の冪等 `StopAndFinalize`・同時 `nativeDestroy` デッドロック非発生。
   - `test_spsc_and_triple_buffer_tsan`: SPSC オーバーラン位置保持ゼロ埋め＋トリプルバッファ並行読み書きの `TSan` 競合ゼロ。
   - `test_mixer_seek_and_crossfade`: `seek_epoch` 集約・2 段階高速プライム・equal-power シーク補間・`-45 dBFS` ゲート付き RMS マッチング・`lrSplit` で `instWeight = 0` ミュート確認。
   - `test_calibration_and_tier0_guards`: GCC-PHAT 遅延計測（正常/低 SNR `-205`）・Phase 1/3/4 `outMetrics[0..10]`・`discontinuity_samples` 48kHz 換算（`2400`/`9600` 境界）・`raw_clip_ratio` / `agc_suspected` / `hpf_suspected` / `-204` ゼロ無音検知。
   - `test_jni_boundaries_and_cancel`: JNI 出力配列長不足（`-103`）・`jobId == 0L`（`-101`）・Lost-Cancel トゥームストーン（`-105`）・`nativeExtractUserTakeFeatures` の `handle` 経由 `PendingTakeAccumulator` 安全ムーブ取得を検証。
2. **Android 実機定量性能ゲート（M1 / M4）**:
   - RT コールバック実行時間 `p99 <= 1.0ms`（2〜4ms バースト予算内）、RT 内 `malloc` 0、5 分連続録音 xrun 0。
   - `DspWorkerThread` 10ms hop 処理時間（44.1kHz 入力・有声・`RecordingWithTrack` 最悪条件）`p99 <= 6.0ms`。
   - `Seek` 反映レイテンシ `p95 <= 50ms`。有線抜去・`AUDIOFOCUS_LOSS` 時の安全停止＆部分テイク確定。
