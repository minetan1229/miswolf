# DD-5: `ml-separation` モデルマニフェスト・FGS チェックポイント・`ActiveTakeLease`・`ThermalGovernor`・排他詳細設計

Target Repository Path: `docs/detailed_design/DD-5_ml_separation.md`
Version: `1.1.0` (Frozen — Cross-Block 5-Panel Audited; Based on `docs/BASIC_DESIGN.md` v1.1.1, `DD-1` v1.1.0, `DD-2` v1.1.0 & `DD-3` v1.1.0)

## 1. モジュール境界と依存・DI 不変条件

- **`:ml-separation`（純粋推論・OLA モジュール）**:
  - 依存方向: `:ml-separation -> :core-domain`（`ModelManifestDto` 参照）および ONNX Runtime Mobile（Apache-2.0）のみ。
  - 責務: `ModelManifestValidator`、抽象 `InferenceSession : Closeable` / `InferenceSessionFactory` 経由の XNNPACK EP セッション管理、Tukey 窓 OLA チャンク結合器。
  - 禁止事項: `cpp/dsp_core` / `cpp/audio_engine` 依存、`android.app.ActivityManager` / `Service` / `MediaCodec` / `PowerManager` への直接依存、`DirectByteBuffer` の外部露出。RAM 容量判定は `:app` 側から `DeviceMemoryProvider`（`totalRamBytes`, `availRamBytes`, `isLowMemory`）を注入して行う。
- **`:app`（オーケストレーション・永続化・排他層）**:
  - 責務: `SeparationForegroundService`（FGS）、`MediaCodecSequentialDecoder`、`SeparationOrchestrator`、`AudioSeparationExclusivityCoordinator`、`ThermalGovernor`、`ActiveTakeLeaseManager`、`StorageLruManager`、`RefFeaturesRegenerator`、`DiagnosticRingLogger`。

## 2. モデルマニフェスト契約（`ModelManifestDto`）と 2 モデル仕様

`DD-1` §5.2 準拠の `manifest.json` をロードし、以下を全項目検証する（1 つでも違反時はロード即拒否）:
- `schema_version == 1`、`model_id` が `^[a-z0-9_]+$`（パストラバーサル禁止）、`source_type in {1, 2}`
- `license in {"MIT", "Apache-2.0"}`（クローズド enum）、`sha256` が 64 桁小文字 hex
- `sample_rate == 44100`、`chunk_samples > 0`、`0 < overlap_samples <= chunk_samples / 2`、`min_ram_gb > 0`
- `nuance_pitch_conf_threshold` が有限かつ `[0.5f, 1.0f]`、入出力テンソル名・形状 `[1, 2, chunk_samples]`・dtype（Float32 I/O）がセッションメタデータと一致

| 項目 | デフォルトモデル (`umxhq_vocals_v1`) | オプトインモデル (`htdemucs_fp16weights_v1`) |
| :--- | :--- | :--- |
| `schema_version` / `source_type` | `1` / `1`（`umxhq`） | `1` / `2`（`htdemucs`） |
| `license` / `nuance_pitch_conf_threshold` | `"MIT"` / `0.75f` | `"MIT"` / `0.75f` |
| サイズ / 推論ピーク RAM | ~35.6 MB / ~320 MB | ~166 MB / ~1.1 GB |
| RAM ゲート（実機予約領域考慮） | `totalMem >= 3_500_000_000L` かつ `availMem >= 512 MiB` | `totalMem >= 5_500_000_000L`（物理 6GB 端末許容）かつ `availMem >= 1,400 MiB`（未満は UI 無効化＋実行拒否） |
| `sample_rate` / `chunk_samples` / `overlap_samples` | `44100` / `264,600` (6.0s) / `44,100` (1.0s) | `44100` / `343,980` (7.8s) / `44,100` (1.0s) |
| 出力ステムと `inst` 生成 | `vocals` のみ → `DD-2` §7 位相整合減算＋`-1 dBFS` リミッターで `inst` 生成 | `vocals` + `no_vocals` 直接出力（`no_vocals` を `-1 dBFS` 経由で `inst` 化） |

- **モデル整合性検証**: 配置時は `models/<model_id>/model.onnx.tmp` へストリーミング書込しつつ SHA-256 を算出し、一致時のみ `fsync -> rename -> fsync(dir)` で確定。起動時/ロード前はファイルサイズと `lastModified` を検証し、変化検知時・初回時は必ず SHA-256 再計算を強制する。変換元出典・ライセンス原文は `THIRD_PARTY_NOTICES.md` に記録する。

## 3. ONNX Runtime Mobile XNNPACK EP と Tukey 窓 OLA

### 3.1 ORT セッション設定・並行排他・4GB RAM 解放不変条件
- **スレッド分離規約（ORT vs XNNPACK EP）**:
  - ORT 側: `setIntraOpNumThreads(1)`, `setInterOpNumThreads(1)`, `addConfigEntry("session.intra_op.allow_spinning", "0")`, `setMemoryPatternOptimization(true)`, `setOptimizationLevel(OptLevel.BASIC_OPT)`。
  - XNNPACK EP 登録オプション: `intra_op_num_threads = min(2, physicalCores)`（`ThermalLevel.LIGHT` 時は `1` へ縮退）。XNNPACK 未対応 Op（1D 畳み込み/STFT/RNN 等）は CPU EP へ自動フォールバックし、EP 登録自体が失敗した場合は CPU EP（`intra_op_num_threads = min(2, physicalCores)`）で安全継続する。
- **単一オーナー排他とネイティブメモリリーク防止**:
  - `OrtSessionHolder` は内部に単一 `Mutex` と `closed: AtomicBoolean` を保持し、`runChunk()` と冪等な `close()` を完全排他する（UAF / SIGSEGV 防止）。
  - 全チャンク推論ループで入力 `OnnxTensor` と出力 `OrtSession.Result` を必ず `.use {}` で即時解放し、チャンク入力・窓・出力・OLA バッファはセッション初期化時に 1 回のみ事前確保して再利用する（`umxhq` 合計 `~8.1 MiB`、`htdemucs` 合計 `~13.1 MiB`）。
  - `ON_TRIM_MEMORY` / `ActivityManager.MemoryInfo.lowMemory == true` 受信時は即座にチェックポイント保存＋`OrtSession.close()` で安全一時停止し、同時に `cover.webp` 用の `LruCache.evictAll()` を実行する（分離開始時にも `evictAll()` で 8 MiB のピーク RAM を事前に解放する）。

### 3.2 Tukey 窓 OLA（完全再構成 COLA・超短尺/端数長定義）
- 入力ステレオフレーム総数 `N`（`N == 0` は `MW_ERR_INVALID_ARG` で即拒否）、チャンク長 `C = manifest.chunk_samples`、オーバーラップ `O = manifest.overlap_samples`、ホップ `H = C - O`。
- 総チャンク数: `totalChunks = if (N <= C) 1 else 1 + ceil((N - C) / H.toDouble()).toInt()`。
- 重み窓 `w[n]`（`0 <= n < C`）:
  - 通常時: `[0, O)` は $0.5(1 - \cos(\pi n / O))$、`[O, C - O)` は `1.0`、`[C - O, C)` は $0.5(1 + \cos(\pi (n - (C - O)) / O))$。
  - **独立 2 条件の境界特例（`else if` 禁止）**: `if (chunkIdx == 0)` で `[0, O)` を `1.0`、`if (chunkIdx == totalChunks - 1)` で `[C - O, C)` を `1.0` とする。したがって `totalChunks == 1`（超短尺曲 `N <= C`）では全区間 `w[n] = 1.0` となり `ola_tail` は書き出さない。
- **確定コミット長**: 通常チャンクは先頭 `H` ステレオフレームを `.f32` へ確定追記して末尾 `O` ステレオフレームを OLA テールへ退避。最終チャンクは `N - chunkStart` ステレオフレームを確定追記する。

### 3.3 デコード・ストリーミング後処理パイプライン（48kHz ステレオ一時ファイル禁止）
1. **事前 `StatFs.availableBytes` 容量ゲート**:
   - `umxhq`: `availableBytes >= ceil(est_sec * 44100 * 8 * 2.6) + 128 MiB`（10 分曲で `~653 MiB`）
   - `htdemucs`: `availableBytes >= ceil(est_sec * 44100 * 8 * 3.6) + 128 MiB`（10 分曲で `~855 MiB`）
   - VBR MP3 等で `est_sec` が不正確な場合に備え、書込中も `ENOSPC` を `MW_ERR_IO_FAILED (-401)` として安全停止する。
2. **`MediaCodec` 順次デコード（同期プル型・最大 2 チャンク有界バッファ）**:
   - `MediaExtractor` で最初の `audio/` MIME トラックを選択し、`getDrmInitData() != null` または暗号化フラグ検出時は `MW_ERR_FORMAT_CORRUPT (-304)` で即時拒否。`finally` で `codec` / `extractor` / `ParcelFileDescriptor` を確実解放。
   - VBR MP3 の `seekTo` 禁止。`INFO_OUTPUT_FORMAT_CHANGED` を受けるたびに `codec.outputFormat` から `KEY_SAMPLE_RATE` / `KEY_CHANNEL_COUNT` / `KEY_PCM_ENCODING`（未設定時は `ENCODING_PCM_16BIT`）を再取得し、`ENCODING_PCM_16BIT` / `ENCODING_PCM_FLOAT` を `ByteOrder.nativeOrder()` で Float32 正規化（非対応エンコーディング・3ch 以上・デコード途中の SR/チャネル変更は `MW_ERR_FORMAT_CORRUPT (-304)` で即時拒否、1ch は L/R 複製）。
   - 累計長が **10 分（`600.0` 秒）** を超えた時点で即時中止し `MW_ERR_SONG_TOO_LONG (-104)` を返す。
3. **44.1kHz 正規化 & チャンク分離 & オンライン相関累積**:
   - 入力 SR が 44.1kHz 以外の場合は `DD-2` §7 ポリフェーズ FIR で 44.1kHz ステレオ Float32 へ変換し、`umxhq` 時は `staging/<job_id>/orig_44k.f32` にも逐次保存する。
   - チャンク単位で `ml-separation` 推論＋Tukey OLA を実行し、`staging/<job_id>/vocals_44k.f32`（`htdemucs` 時は `no_vocals_44k.f32` も）へ `44.1kHz stereo interleaved float32 LE` で逐次追記しながら、L/R 相関統計（`double` 型）をオンライン累積する。
4. **単一ネイティブストリーミング後処理（`DD-1` §4.3 `nativeFinalizeSeparatedStems`）**:
   - **48kHz ステレオ中間ファイルのディスク実体化を禁止**し、`cpp/dsp_core` 内の 1 秒ストリーミングチャンクで以下を連続実行する（`nativeCancelJob(jobId)` で中断可能）:
     (a) `44.1kHz -> 48kHz` 連続ポリフェーズ FIR リサンプリング（`DD-2` §7、群遅延補正）＋オンライン確定済み相関係数によるモノラルダウンミックス → ここで厳密な `total_samples_48k` と `song_id` が確定。
     (b) `umxhq` 時は `orig` と `vocals` から `DD-2` §7 位相整合減算＋`-1 dBFS` ソフトリミッターで `inst` 生成（`htdemucs` 時は `no_vocals` を `-1 dBFS` 通過）。
     (c) ディザ前の Float32 モノラルボーカルから `ref_features.bin`（`format_version = 2`, CRC32 付）を生成。
     (d) TPDF ディザ＋Int16 LE 量子化で `48kHz モノラル Int16 LE` の `ref_vocal.pcm` / `inst.pcm` を `staging/<job_id>/out/` へ書出。
5. **ディレクトリ単位アトミック確定**: `staging/<job_id>/out/` 配下（`ref_vocal.pcm`, `inst.pcm`, `ref_features.bin`, `cover.webp`, `meta.json`）を全 `fsync` した後、ディレクトリ単位で `songs/<song_id>/` へ原子的 `rename` → `fsync(songs_dir)`。

## 4. Android 14/15 Foreground Service と `SeparationCheckpointDto` 再開

- **マニフェスト & ランタイム権限分岐**:
  - マニフェストに `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_MEDIA_PROCESSING`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS`（API 33+）を宣言し、`<service android:foregroundServiceType="mediaProcessing|dataSync">` とする。
  - `ServiceCompat.startForeground()` には API 35+ で `ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING`、API 29–34 で `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` を渡す。
  - 6 時間/24 時間クォータ枯渇時の `ForegroundServiceStartNotAllowedException` を捕捉し、アプリ前面での再開を案内する。`POST_NOTIFICATIONS` 未許可時はアプリ内永続ミニバーを主導線とする。
- **`Service.onTimeout(startId: Int, fgsType: Int)` と `PauseReason` 分離（API 35+ 専用・ANR ゼロ保証）**:
  - 一時停止契機を `PauseReason { USER_PAUSE, AUDIO_PREEMPT, THERMAL, TIMEOUT }` で明示分離する。
  - `TIMEOUT` 時は **進行中チャンクの完了待機および追加 `fsync`/チェックポイント書出を禁止**し、`nativeCancelJob(jobId)` ＋ `RunOptions.setTerminate(true)` のみ実行して直前に確定済みの `checkpoint.json` をそのまま維持し、`stopSelf(startId)` を `< 500ms` 以内に完了する（`OrtSession.close()` はワーカースレッド終了時に非ブロッキング解放）。`USER_PAUSE` / `AUDIO_PREEMPT` / `THERMAL` 時のみ `finally` + `withContext(NonCancellable)` で直近チャンクをチェックポイント保存する。API 34 以下では `onTimeout` が呼ばれないため、強制停止時も次回起動時に直近チェックポイントから再開する。
- **`SeparationCheckpointDto`（`DD-1` §5 `snake_case` JSON 準拠）**:
  - フィールド: `schema_version = 1`, `job_id: String`, `stage: String`（`"inferring"` | `"finalizing"`）, `song_id: String? = null`（ステップ 4 完了後に確定）, `model_id: String`, `model_sha256: String`, `source_type: Int`（`1` or `2`）, `input_sha256: String`, `total_frames_44k: Long`（44.1kHz ステレオフレーム数）, `chunk_samples: Int`, `overlap_samples: Int`, `completed_chunks: Int`, `total_chunks: Int`, `written_frames_44k: Long`（`8 bytes/frame`）, `vocals_tail_file: String`, `no_vocals_tail_file: String? = null`。
- **チェックポイント確定順序と Write Amplification 抑制**:
  - 通常時は **5 チャンクごと（または 30 秒ごと）**、全チャンク完了直前（`stage = "finalizing"` 遷移時）、および `USER_PAUSE`/`AUDIO_PREEMPT`/`THERMAL` 時は即時に以下の固定順で確定する:
    1. `vocals_44k.f32`（`source_type == 1` 時は `orig_44k.f32`、`source_type == 2` 時は `no_vocals_44k.f32` も同時）追記＋`fsync`
    2. `ola_tail_vocals.bin.tmp`（および `ola_tail_no_vocals.bin.tmp`）書込＋`fsync`＋`rename`（`stage == "finalizing"` 時は不要）
    3. `checkpoint.json.tmp` 書込＋`fsync`＋`rename` → `fsync(stagingDir)`
- **再開検証と切り詰め回復（Step 4 再開対応）**:
  - `schema_version == 1`、`input_sha256` / `model_id` / `model_sha256` / `source_type` / `chunk_samples` / `overlap_samples` 完全一致、`0 < completed_chunks <= total_chunks` を検証する。
  - `stage == "finalizing"`（`completed_chunks == total_chunks`）かつ `vocals_44k.f32`（および `source_type == 1` の `orig_44k.f32` / `source_type == 2` の `no_vocals_44k.f32`）のサイズが `expected = total_frames_44k * 8L` と一致する場合は、`OrtSession` を一切開かず直接 Step 4（`nativeFinalizeSeparatedStems`）へ再開する。
  - `stage == "inferring"`（`0 < completed_chunks < total_chunks`）時は `written_frames_44k == completed_chunks * (chunk_samples - overlap_samples)` および `ola_tail_*.bin.length == overlap_samples * 8L` を検証し、`vocals_44k.f32`（`source_type == 1` の `orig_44k.f32` / `source_type == 2` の `no_vocals_44k.f32` 含む）のサイズが `expected = written_frames_44k * 8L` を **超過** している場合は途中クラッシュ残骸とみなし `FileChannel.truncate(expected)` で回復する。`expected` 未満または上記不一致時は `staging/<job_id>/` を破棄してチャンク 0 から再実行する。

## 5. BD-2 排他制御（`AudioSeparationExclusivityCoordinator`・デッドロックフリー）

- **ロック設計不変条件**: 単一 `Mutex` は **非ブロッキングな状態検査・遷移と `CompletableDeferred<Unit>` 登録のみ** に使用し、必ず `Mutex` を解放してから `withTimeoutOrNull(3_000L) { pauseCompleted.await() }` を待機する。`pauseSignal` は共有せず、分離セッション単位の `SeparationSessionScope` に閉じ込める。

| 現在状態 | イベント | 遷移先 | 必須アクション |
| :--- | :--- | :--- | :--- |
| `IDLE` | `requestStartSeparation()` | `SEPARATING` | 分離 FGS 開始許可 |
| `IDLE` | `requestStartAudio()` | `AUDIO_ACTIVE` | `audio_engine` 起動許可 |
| `SEPARATING` | `requestStartAudio()` | `PAUSING_FOR_AUDIO` → 成功時 `AUDIO_ACTIVE` | (1) `Mutex` 下で `PAUSING_FOR_AUDIO` 遷移＋`pauseCompleted` 登録＋`sessionScope.pauseSignal.set(true)`（後処理中なら `nativeCancelJob(jobId)`）<br>(2) **`Mutex` 解放後**に `withTimeoutOrNull(3_000L) { pauseCompleted.await() }`。<br>(3) 完了確認後に `Mutex` 下で `AUDIO_ACTIVE` 遷移。<br>(4) **`3,000ms` タイムアウト時は絶対に `AUDIO_ACTIVE` へ遷移せず** `AudioStartResult.BusyPausing` を返却（UI は「分離処理を一時停止中…」表示）。 |
| `PAUSING_FOR_AUDIO` | `requestStartAudio()` | `PAUSING_FOR_AUDIO` | 既存の `pauseCompleted` へ合流して待機（二重中断禁止） |
| `PAUSING_FOR_AUDIO` | `onSeparationStopped()` | `IDLE` | `OrtSession.close()` 完了通知を受けて `pauseCompleted.complete(Unit)` ＋ `IDLE` 遷移（デッドロック防止） |
| `SEPARATING` | `onSeparationStopped()` | `IDLE` | 正常完了・キャンセル・失敗・`ThermalGovernor` 停止による終了 |
| `AUDIO_ACTIVE` | `requestStartSeparation()` | `AUDIO_ACTIVE`（保留） | 録音/再生/Diagnosis 中は新規分離を開始せず待機キューへ保留 |
| `AUDIO_ACTIVE` | `onAudioStopped()` | `IDLE` | Diagnosis 閲覧中は自動再開せず、明示タップまたは Home 復帰後の任意再開のみ許可 |

## 6. 統合 `ThermalGovernor`（初期値同期・即時降格・仮想時計テスト対応）

- **DI とライフサイクル**: `Application` スコープの単一シングルトンとして保持し、`StateFlow<ThermalLevel>` を公開する。コンストラクタで `scope: CoroutineScope` と `thermalSource: ThermalStatusSource` を注入する。`register()` 時に重複登録を防ぎつつ専用 `Executor` で `PowerManager.addThermalStatusListener` を登録し、直後に **`powerManager.currentThermalStatus` を同期取得**して初期 `ThermalLevel` を確定する。破棄時は `removeThermalStatusListener` を確実に呼ぶ。
- **クールダウンと世代ガード**: 復帰待機はコルーチン `delay()`（`TestCoroutineScheduler` 検証可能）で行い、`transitionEpoch: Long` をインクリメントして途中再悪化時の古いタイマー確定を完全抑止する。

| OS 熱ステータス | `ThermalLevel` | Canvas 制御 | 分離推論制御 | 復帰クールダウン |
| :--- | :---: | :--- | :--- | :---: |
| `NONE` | `NORMAL` | 端末標準（60/120fps） | 通常（XNNPACK `min(2, cores)`） | — |
| `LIGHT` | `LIGHT` | **60fps 上限固定**（`Modifier.requestedFrameRate(60f)` / フォールバック `withFrameNanos >= 14.0ms`） | XNNPACK `1` スレッド縮退＋チャンク間 `max(250ms, 前チャンク所要時間の 20%)` 待機 | `NORMAL` 連続 `45s` |
| `MODERATE` | `MODERATE` | 60fps 上限固定 | **推論一時停止**（チェックポイント保存＋`OrtSession.close()`） | `LIGHT` 以下連続 `45s` |
| `SEVERE` / `CRITICAL` / `EMERGENCY` / `SHUTDOWN` | `SEVERE` | 60fps 上限固定 | **推論強制停止＋`OrtSession.close()` 即時解放**＋冷却案内バナー | `MODERATE` 以下連続 `60s` |

## 7. ストレージ構成・`ActiveTakeLease`・LRU・`ref_features.bin` 再生成

### 7.1 ディレクトリ構成・`song_id` SSOT・Auto Backup / D2D 完全除外
- **Auto Backup & D2D 除外**: Android 11 以下向け `res/xml/backup_rules.xml`（`<full-backup-content>`）および Android 12+ 向け `res/xml/data_extraction_rules.xml`（**`<cloud-backup>` と `<device-transfer>` の両方**）に `<exclude domain="file" path="miswolf/"/>` を明記し、`android:allowBackup="false"` と併用する。
- **`song_id` SSOT**: `<sha256_8bytes_16hex>_<decoded_duration_ms>`（元入力ファイルの `input_sha256` 先頭 8 バイト = 16 桁小文字 hex、`decoded_duration_ms = total_samples_48k / 48L`、`DD-1` §5.1 と完全一致）。別モデルで同一曲を再分離した場合は同一 `song_id` ディレクトリをアトミック置換し `meta.json` の `source_type` / `model_id` を更新する。
- **パス一覧**: `models/<model_id>/`, `songs/<song_id>/` (`inst.pcm`, `ref_vocal.pcm`, `ref_features.bin`, `cover.webp` [256x256], `meta.json`), `takes/<song_id>/<take_id>/` (`user.pcm`, `take_summary.json`), `takes/_solo/<take_id>/`, `staging/<job_id>/`, `deleting/<uuid>/`, `logs/diag_0.log` & `diag_1.log`。
- **`DiagnosticRingLogger`**: 呼び出し元をブロックしない有界 `Channel<LogEntry>(256, BufferOverflow.DROP_OLDEST)` + 単一 I/O コルーチンによる周期バッチ書込（`1〜5s` または `16 KiB`、`fsync` なし、512 KiB × 2 ローテーション）。連続 I/O 失敗 3 回でサーキットブレーカーを開放し、`5 分` 後に 1 回だけ half-open 再試行する。

### 7.2 `ActiveTakeLeaseManager` と 2 段階削除（TOCTOU ゼロ）
- **単一 `Mutex` 排他**: `acquire(key)`、`release(key)`、および「`refCount == 0` 検証〜`deleting/<uuid>/` への原子的 `rename`」を **同一の `Mutex` 下** で直列化する（削除中キーへの `acquire` は即失敗）。参照カウントが `0` に戻ったエントリは同 `Mutex` 下でマップから除去する。
- **冪等 `LeaseToken` とグローバルロック順序**: `LeaseToken : Closeable` は `AtomicBoolean.compareAndSet(false, true)` で二重 `close()` によるアンダーフローを防止し、コルーチンキャンセル時は `withContext(NonCancellable)` で確実に解放する。グローバル取得順を **`ActiveTakeLease(song_id)` → `ActiveTakeLease(take_id)` → `DirectByteBufferPool`** に厳密固定し、`song_id` 取得後に `take_id` 取得が失敗した場合は `try/finally` で直ちに `song_id` リースをロールバック解放する。
- **起動時回収**: `AudioSeparationExclusivityCoordinator` 上でアクティブでない `deleting/` 残骸、一時停止チェックポイント不在または 7 日超経過した孤児 `staging/`、および `staging/<job_id>/out/*.tmp` 残骸を同 `Mutex` 下で回収する。

### 7.3 ライフサイクル分離型グローバル LRU（512 MiB 既定 / 1 GiB 拡張可）
- **メタデータ正本**: `ext4`/`f2fs` の `atime` に依存せず、軽量 SQLite（または単一メタデータインデックス）で `last_accessed_utc`, `size_bytes`, `is_pinned` を管理し、フルディレクトリ走査は起動時バックグラウンド整合性チェックのみに限定する。
- **上限対象と保護**: `512 MiB`（設定で最大 `1,024 MiB`）の対象は `songs/` + `takes/` の大容量ファイルのみとし、`models/` とアクティブな `staging/` は除外する。`take_summary.json`・`CalibrationProfileDto`・ピン留め済みアイテムは **永久保護**。
- **退避優先順**: (1) カラオケ 1 曲あたり未ピン留め `user.pcm` が 10 件超なら最古の未リース `user.pcm` から 2 段階削除（`takes/_solo/` は 10 件上限対象外としグローバル LRU のみ適用）→ (2) グローバル上限超過中は未リース未ピン留め `user.pcm` を古い順に削除 → (3) なお超過時は未リース未ピン留め楽曲の `inst.pcm` / `ref_vocal.pcm` / `ref_features.bin` をセットで削除（`meta.json` / `take_summary.json` 残置）。

### 7.4 `ref_features.bin` オンデマンド再生成フロー
- `MW_ERR_CRC_MISMATCH (-301)` / `MW_ERR_VERSION_MISMATCH (-302)` / `MW_ERR_NON_FINITE_DETECTED (-303)` / `MW_ERR_FORMAT_CORRUPT (-304)` または `meta.json`（`SongMetaDto`: `schema_version`, `song_id`, `source_type`, `model_id`, `total_samples_48k`, `duration_ms`, `input_sha256`）の `source_type` 不一致検知時に起動する（診断遷移 `p95 < 250ms` SLA 計測対象外）。
- `songs/<song_id>/ref_vocal.pcm` が存在する場合、`ActiveTakeLease(song_id)` を保持して進捗・キャンセル可能な非同期ジョブで `nativeBuildRefFeaturesBin(jobId, refVocalPcmPath, sampleFormat = PCM_I16_LE, sourceType = meta.sourceType, outBinPath)` を実行する。
- `ref_vocal.pcm` が LRU 退避済みで不在の場合は、ソロ相当の `ReferenceData.Absent` へフォールバックするか、ユーザーへ再分離を案内する。

## 8. 例外ハンドリング契約とテスト・検証スイート

### 8.1 例外マッピング（握りつぶし禁止）
- `CancellationException`: **必ず再送出**（`PauseReason != TIMEOUT` の場合のみ `finally` + `withContext(NonCancellable)` でチェックポイント保存＋`OrtSession.close()`、`TIMEOUT` 時は追加 `fsync` せず即時終了）。
- `OutOfMemoryError`: 推論境界で捕捉し `OrtSession.close()` 即時解放後に `MW_ERR_OUT_OF_MEMORY (-402)`（`htdemucs` なら `umxhq` 切替案内）。
- `OrtException`: セッション解放後に `MW_ERR_FORMAT_CORRUPT (-304)` または `MW_ERR_INTERNAL (-500)`。
- `MediaCodec.CodecException`: `finally` で全ネイティブデコーダ解放し明示エラー化。
- `IOException`（`ENOSPC` 含む）: `staging/<job_id>/` を破棄せず `MW_ERR_IO_FAILED (-401)`（空き容量確認・再試行案内）。

### 8.2 単体・結合テストスイート
1. `:ml-separation:test`（純粋 JVM）:
   - `TukeyOlaReconstructionTest`: 定数/正弦波 100% COLA 再構成（誤差 `< 1e-6`）、`totalChunks == 1` 超短尺、`N = C + 1` 端数長、`N == 0` 拒否。
   - `ModelManifestValidationTest`: `schema_version`, `model_id` パストラバーサル拒否、MIT/Apache-2.0 許可、GPL/BSD 拒否、6GB RAM 実機マージン（`5.4GB` 拒否 vs `5.5GB` 許可）。
   - `OrtSessionLifecycleTest`: モック `InferenceSession` で完了・キャンセル・`OOM`・二重 `close()` 冪等性を検証。
2. `:app:test`:
   - `CheckpointResumeTest`: `umxhq`（1 ステム）および `htdemucs`（2 ステム）の途中中断→`truncate` 回復→再開で無中断とビット一致（`< 1e-6`）。
   - `ExclusivityCoordinatorTest`: `Mutex` 非保持待機（デッドロックなし）、多重 `requestStartAudio()` 合流、`3,000ms` タイムアウト時の `AUDIO_ACTIVE` 非遷移と遅延完了後の `IDLE` 復帰。
   - `ThermalGovernorHysteresisTest`: 初期状態同期取得、`TestCoroutineScheduler` による `45s` / `60s` クールダウンと途中再悪化時の世代トークン抑止。
   - `ActiveTakeLeaseLruTest`: 並行 `acquire` vs 2 段階削除の TOCTOU ゼロ、二重 `close()` 耐性、512 MiB 超過時の `user.pcm` 優先退避と `take_summary.json` 永久保護。
