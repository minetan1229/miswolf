# DD-1: データ契約・`ref_features.bin` バイトレイアウト・JNI 境界・エラーコード詳細設計

Target Repository Path: `docs/detailed_design/DD-1_contracts_and_jni.md`
Version: `1.1.0` (Frozen — Cross-Block 5-Panel Audited — Based on `docs/BASIC_DESIGN.md` v1.1.1 & `.agents/rules.md` v1.1.0)

## 1. 共通規約（数値・エンディアン・時間軸・チューニング・特殊値）

- **バイトオーダー**: 全バイナリ契約（`ref_features.bin`, JNI `DirectByteBuffer`, Int16 PCM）は **Little-Endian (`LE`)** とする。Kotlin 側は `ByteOrder.LITTLE_ENDIAN` を明示指定し、端末ネイティブオーダーに依存しない。
- **時間軸統一**:
  - サンプリング周波数: `48,000 Hz` モノラル
  - 解析フレーム: `frame_size = 2048`（42.67ms）、`hop_samples = 480`（10.0ms = 100fps）
  - 窓中心時刻（サンプル）: `frame_timestamp_samples(i) = i * 480 + 1024`
  - 区間規約: すべての区間（`phrase_boundaries`, `guide_notes`, `vibrato_spans`, `scoop_spans`）は **半開区間 `[start_frame, end_frame)`**（`0 <= start_frame < end_frame <= frame_count`）とする。
- **チューニング偏差とオクターブ折りたたみ規約（二重適用防止 SSOT）**:
  - `tuning_offset_cent = 1200.0f * log2f(estimated_a4_hz / 440.0f)`（値域 `[-50.0, +50.0]`）。`source_type == 3 (user_take)` では常に `0.0f` 固定。
  - `soa_features[MW_CH_F0_MIDI]` (`f0_midi`) は **A4=440Hz 基準の未補正生 MIDI ピッチ**を格納する。値域 `[36.0, 96.0]` 外のフレームはクランプせず `FLAG_VOICED = 0` かつ `f0_midi = 0.0f` とする。
  - `MwGuideNote.median_midi_f32` は **A4=440Hz 基準の未補正ノート中央値**を格納し、`target_midi_q = clamp(round(median_midi_f32 - tuning_offset_cent / 100.0f), 36, 96)` を保持する。
  - 比較・一致判定（`±35 cent`）時は `user_f0_aligned = user_f0_midi - tuning_offset_cent / 100.0f + octave_shift * 12.0f` を 1 回のみ適用する。`octave_shift` の許容整数値は `{-2, -1, 0, +1, +2}`（自動判定の既定候補は `{-1, 0, +1}`）。
- **特殊浮動小数点禁止**:
  - バイナリおよび JSON に `NaN` / `+Inf` / `-Inf` を書き出すことを禁止する。
  - バイナリ内で未定義・無効な値は原則 `0.0f` とする（例外: `rms_dbfs` のみ `-120.0f`）。有効性は必ず `frame_flags[i]` ビットまたは `pitch_confidence == 0.0f` で判定する（`h1_h2_db == 0.0f` 等の正当なゼロ値との衝突を防ぐため）。
  - JSON 内で未定義・該当なしのフィールドは `null`（`explicitNulls = false` により省略）とする。
- **上限値（DoS / OOM 防御）**:
  - `MAX_FRAMES = 60,000`（10 分 = 600 秒、`MAX_TOTAL_SAMPLES = 28,800,000`）
  - `MAX_PHRASES = 2,048`
  - `MAX_GUIDE_NOTES = 8,192`
  - `MAX_VIBRATO_SPANS = 2,048`
  - `MAX_SCOOP_SPANS = 8,192`
  - **理論最大バイナリサイズ**: `128 + 2,880,000 + 60,000 + 16,384 + 163,840 + 40,960 + 131,072 + 4 = 3,292,388 bytes`（`3.140 MiB`）。
  - **再利用 `DirectByteBuffer` 容量**: `3,407,872 bytes`（`3.25 MiB`、単面再利用プール、理論最大に対し `+115,484 bytes` 余剰、4GB RAM 予算 `<= 6 MiB` を厳守）。

## 2. 12ch SoA 特徴量チャネルマップ（`channel_major_soa_f32_le`）

メモリ配置はチャネル優先（Channel-Major Structure of Arrays）とする:
`offset_floats(ch, frame) = ch * frame_count + frame`（総要素数 = `12 * frame_count`、`48 * frame_count` バイト、60,000 フレーム時 `2,880,000 bytes = 2.747 MiB`）。

| ch | C++ Enum (`MwChannel`) | 名前 (`snake_case`) | 単位 | 値域 | 無効時値 | 有効性判定ビット / 条件 |
| :-: | :--- | :--- | :--- | :--- | :-: | :--- |
| 0 | `MW_CH_F0_MIDI` | `f0_midi` | MIDI 半音 | `[36.0, 96.0]` | `0.0f` | `frame_flags & FLAG_VOICED`（A4=440Hz 未補正） |
| 1 | `MW_CH_PITCH_CONF` | `pitch_confidence` | 無次元 | `[0.0, 1.0]` | `0.0f` | 常時有効（`clamp(1 - yin_cmnd_min, 0, 1)`） |
| 2 | `MW_CH_VOICED_MASK` | `voiced_mask` | bool-f32 | `0.0f` / `1.0f` | `0.0f` | 常時有効（`(frame_flags & FLAG_VOICED) != 0` と完全一致必須） |
| 3 | `MW_CH_RMS_DBFS` | `rms_dbfs` | dBFS | `[-120.0, 0.0]` | `-120.0f` | 常時有効 |
| 4 | `MW_CH_HNR_DB` | `hnr_db` | dB | `[-20.0, 40.0]` | `0.0f` | `frame_flags & FLAG_VOICED` |
| 5 | `MW_CH_CPP_DB` | `cpp_db` | dB | `[0.0, 30.0]` | `0.0f` | `frame_flags & FLAG_VOICED` |
| 6 | `MW_CH_SPECTRAL_FLUX` | `spectral_flux` | 無次元 | `[0.0, 1e6]` | `0.0f` | 常時有効（有限非負値のみ、`> 1e6` はクランプ） |
| 7 | `MW_CH_SINGER_CORE_DB` | `singer_core_ratio_db` | dB | `[-40.0, 20.0]` | `0.0f` | `frame_flags & FLAG_VOICED` |
| 8 | `MW_CH_CENTROID_HZ` | `spectral_centroid_hz` | Hz | `[0.0, 24000.0]` | `0.0f` | `frame_flags & FLAG_VOICED` |
| 9 | `MW_CH_H1_H2_DB` | `h1_h2_db` | dB | `[-30.0, 30.0]` | `0.0f` | `frame_flags & FLAG_H1_H2_VALID`（分離ボーカルは常時 0） |
| 10 | `MW_CH_JITTER_PCT` | `jitter_pct` | % | `[0.0, 20.0]` | `0.0f` | `frame_flags & FLAG_JITTER_SHIMMER_VALID` |
| 11 | `MW_CH_SHIMMER_PCT` | `shimmer_pct` | % | `[0.0, 30.0]` | `0.0f` | `frame_flags & FLAG_JITTER_SHIMMER_VALID` |

### `frame_flags` ビット定義（`uint8_t`, 1 バイト/フレーム）
- `bit 0 (0x01)` `FLAG_VOICED`: 適応有声マスク成立
- `bit 1 (0x02)` `FLAG_H1_H2_VALID`: 中音域定常母音（150–350Hz）かつユーザー生歌唱で `h1_h2_db` 有効（前提: `FLAG_VOICED && !FLAG_CLIPPED && !FLAG_DISCONTINUITY`）
- `bit 2 (0x04)` `FLAG_JITTER_SHIMMER_VALID`: 定常ロングトーン `>= 200ms`（4–8Hz ビブラート除外・非 AGC）で `jitter_pct` / `shimmer_pct` 有効（前提: `FLAG_VOICED && !FLAG_CLIPPED && !FLAG_DISCONTINUITY`）
- `bit 3 (0x08)` `FLAG_CLIPPED`: 当該フレーム窓内に `|x| >= 0.99f` を含む
- `bit 4 (0x10)` `FLAG_DISCONTINUITY`: xrun / 欠落パディングを含む
- `bit 5 (0x20)` `FLAG_GAP_FILLED`: 1–2 フレーム短ギャップ補完により有声化されたフレーム
- `bit 6..7`: 予約（`0` 固定）

## 3. `ref_features.bin`（`format_version = 2`）厳密バイナリレイアウト

※ `BASIC_DESIGN.md` BD-5 の可変長 4 セクション記述を拡張し、`sec_soa_features`・`sec_frame_flags` を含めた **6 セクション記述子固定テーブル** として正規化する。
全体構成:
`[FixedHeader (128 bytes)] [Section 0..5 Payloads (隙間なし連続配置・各 4-byte 境界整列、`sec_soa_features` は 16-byte 整列)] [Trailer CRC32 (4 bytes)]`

### 3.1 固定長ヘッダ（`MwRefHeaderV2`, 128 bytes exact, Little-Endian, 自然整列・パディング 0）

| Offset | Size | Type | Field | 仕様・制約 |
| :---: | :---: | :--- | :--- | :--- |
| `0x00` | 4 | `char[4]` | `magic` | `"MWRF"` (`0x4D, 0x57, 0x52, 0x46`) |
| `0x04` | 2 | `uint16_t` | `format_version` | `2` 固定 |
| `0x06` | 2 | `uint16_t` | `header_size` | `128` 固定 |
| `0x08` | 4 | `uint32_t` | `dsp_algo_version` | 現行 `1`（DSP アルゴリズム互換バージョン） |
| `0x0C` | 4 | `uint32_t` | `sample_rate` | `48000` 固定 |
| `0x10` | 2 | `uint16_t` | `frame_size` | `2048` 固定 |
| `0x12` | 2 | `uint16_t` | `hop_samples` | `480` 固定 |
| `0x14` | 2 | `uint16_t` | `window_center_offset` | `1024` 固定 |
| `0x16` | 2 | `uint16_t` | `num_channels` | `12` 固定 |
| `0x18` | 1 | `uint8_t` | `layout` | `1` (`channel_major_soa_f32_le`) |
| `0x19` | 1 | `uint8_t` | `source_type` | `1 = umxhq_vocals`, `2 = htdemucs_vocals`, `3 = user_take`（永続 `ref_features.bin` は `{1, 2}` のみ、インメモリ `user_take` は `3` のみ） |
| `0x1A` | 2 | `uint16_t` | `reserved0` | `0` 固定 |
| `0x1C` | 4 | `uint32_t` | `frame_count` | `1..60000` |
| `0x20` | 4 | `uint32_t` | `global_valid_flags` | bit0: `tuning_estimated`, bit1: `nuance_extracted`, bit2..31: `0` 固定 |
| `0x24` | 4 | `float` | `tuning_offset_cent` | 楽曲全体の A4 基準偏差 `[-50.0, +50.0]`（有限値、`user_take` は `0.0f`） |
| `0x28` | 12 | `MwSectionDesc` | `sec_soa_features` | `{ offset_bytes = 128, count = frame_count * 12, stride_bytes = 4 }`（16-byte 整列） |
| `0x34` | 12 | `MwSectionDesc` | `sec_frame_flags` | `{ offset_bytes, count = frame_count, stride_bytes = 1 }` |
| `0x40` | 12 | `MwSectionDesc` | `sec_phrase_boundaries` | `{ offset_bytes, count <= 2048, stride_bytes = 8 }` |
| `0x4C` | 12 | `MwSectionDesc` | `sec_guide_notes` | `{ offset_bytes, count <= 8192, stride_bytes = 20 }` |
| `0x58` | 12 | `MwSectionDesc` | `sec_ref_vibrato_spans` | `{ offset_bytes, count <= 2048, stride_bytes = 20 }` |
| `0x64` | 12 | `MwSectionDesc` | `sec_ref_scoop_spans` | `{ offset_bytes, count <= 8192, stride_bytes = 16 }` |
| `0x70` | 4 | `uint32_t` | `payload_total_bytes` | 全セクション合計（4-byte 整列パディング含む、`% 4 == 0`、`file_size == 128 + payload_total_bytes + 4`） |
| `0x74` | 4 | `uint32_t` | `total_samples` | 元 PCM 総サンプル数（`1..28,800,000`、`song_id` の `dur_ms = floor(total_samples / 48.0)` と完全一致） |
| `0x78` | 8 | `uint32_t[2]` | `reserved1` | `{0, 0}` 固定 |

### 3.2 セクション記述子・レコード構造体・C++17 POD 静的表明

全構造体は自然整列（暗黙パディング 0 バイト）とし、書出し時は値初期化 `{}`、読込時は `reinterpret_cast` を禁止し `std::memcpy`（または LE ヘルパー）を用いる。

- **`MwSectionDesc` (12 bytes)**: `uint32_t offset_bytes; uint32_t count; uint32_t stride_bytes;`
  - セクション 0..5 は `offset = 128` から昇順に隙間なく連続配置する（`sec[k+1].offset_bytes == align4(sec[k].offset_bytes + sec[k].count * sec[k].stride_bytes)`）。`count == 0` の場合も `offset_bytes` は直前セクション終端（4-byte 整列位置）を指す。
- **Section 0 (`soa_features`)**: `float[12 * frame_count]`（`stride = 4`, `offset_bytes == 128`）
- **Section 1 (`frame_flags`)**: `uint8_t[frame_count]`（`stride = 1`, 末尾は 4-byte 境界まで `0..3 bytes` の `0x00` パディング）
- **Section 2 (`MwPhraseBoundary`, 8 bytes)**: `uint32_t start_frame; uint32_t end_frame;`（厳密昇順・非重複: `prev.end_frame <= curr.start_frame < curr.end_frame <= frame_count`）
- **Section 3 (`MwGuideNote`, 20 bytes)**: `uint32_t start_frame; uint32_t end_frame; int16_t target_midi_q; uint16_t note_flags; float median_midi_f32; float mean_pitch_conf;`
  - `target_midi_q in [36, 96]`、`note_flags`: `bit0 (0x01) = HIGH_CONF_NUANCE_ELIGIBLE`、`bit1..15 = 0` 固定。
- **Section 4 (`MwVibratoSpan`, 20 bytes)**: `uint32_t note_index; uint32_t start_frame; uint32_t end_frame; float rate_hz; float extent_cent;`
  - 制約: `note_index < guide_notes.count`、`rate_hz in [4.5, 7.5]`、`extent_cent in [20.0, 120.0]`。
- **Section 5 (`MwScoopSpan`, 16 bytes)**: `uint32_t note_index; uint32_t start_frame; uint32_t end_frame; float depth_cent;`
  - 制約: `note_index < guide_notes.count`、`depth_cent in [-300.0, -80.0]`。

C++ ヘッダ必須 `static_assert`:
- `sizeof(float) == 4 && std::numeric_limits<float>::is_iec559`
- 全 6 構造体（`MwRefHeaderV2` 128B, `MwSectionDesc` 12B, `MwPhraseBoundary` 8B, `MwGuideNote` 20B, `MwVibratoSpan` 20B, `MwScoopSpan` 16B）について `sizeof` / `alignof` / 主要 `offsetof` / `std::is_trivially_copyable_v` / `std::is_standard_layout_v` を検証。

### 3.3 末尾トレーラ・共通パーサ（`core-domain`）・検証手順

- **トレーラ (`4 bytes`)**: `uint32_t crc32`（IEEE 802.3 多項式 `0xEDB88320`）。対象は `0x00` 〜 `file_size - 4` の全バイト。
- **共通パーサ配置（DRY & ゼロコピー）**:
  - パーサ本体 `RefFeaturesBinaryParser` と読み取り専用インターフェース `BinaryReader` を **`core-domain`** に配置する。
  - テスト・純粋 JVM 用は `ByteArrayBinaryReader`（`core-domain`）、本番 Android 用は `DirectByteBufferBinaryReader`（`app` 層）を渡し、`DirectByteBuffer` を `core-domain` へ露出させずに **中間 `ByteArray` コピー（3.14 MiB）をゼロ**にする。
  - パース結果 `ExtractedFeaturesDto`（`core-domain`）は `sourceType`, `frameCount`, `totalSamples`, `globalValidFlags`, `tuningOffsetCent`, `soaFeatures: FloatArray`, `frameFlags: ByteArray`, `phraseBoundaries`, `guideNotes`, `vibratoSpans`, `scoopSpans` をすべて保持する。
- **読込・検証手順（`verifyCrc32: Boolean` — ディスク `ref_features.bin` は `true`、インプロセス JNI `user_take` は `false` で 1 パス統合）**:
  1. サイズ検証: `132 <= byte_size <= 3,407,872`（`3.25 MiB`、理論最大 `3,292,388 B` 超過または `4 MiB` ハード上限超過は即拒否 `MW_ERR_FORMAT_CORRUPT`）。
  2. `verifyCrc32 == true` 時: `FileChannel.read(directBuf)` でプール 1 面へ一括ロードし、`java.util.zip.CRC32.update(ByteBuffer)` で 1 パス検証（不一致時 `MW_ERR_CRC_MISMATCH`）。
  3. ヘッダ固定値検証: `magic == "MWRF"`, `format_version == 2`, `header_size == 128`, `dsp_algo_version == CURRENT`, `sample_rate == 48000`, `frame_size == 2048`, `hop_samples == 480`, `window_center_offset == 1024`, `num_channels == 12`, `layout == 1`, `source_type == expected`（ディスクは `{1, 2}`、インメモリ `user_take` は `3`）, `reserved0 == 0`, `reserved1 == {0, 0}`, `(global_valid_flags & ~0x3u) == 0`, `tuning_offset_cent` 有限かつ `in [-50.0, +50.0]`（`user_take` は `0.0f`）, `total_samples in 1..28,800,000`。
  4. セクション整合検証（すべて `uint64_t` / `Long` 演算）: `frame_count in 1..60000`, `payload_total_bytes % 4 == 0`, `128 + payload_total_bytes + 4 == byte_size`, `sec_soa_features.offset_bytes == 128`, 各 `stride_bytes`・`count` 上限一致、セクション 0..5 の隙間なし連続配置（`sec_frame_flags` 末尾の `0..3 B` パディングはすべて `0x00` 必須）。
  5. デコード同時 1 パス検証: 全 `float` の `isFinite()` およびチャネル値域、`(frame_flags & 0xC0) == 0`、`voiced_mask == ((frame_flags & FLAG_VOICED) != 0 ? 1.0f : 0.0f)`、`phrase_boundaries` の厳密昇順・非重複、`guide_notes` の `target_midi_q in [36, 96]`・`(note_flags & ~0x1u) == 0`、`vibrato_spans` / `scoop_spans` の `note_index < guide_notes.count`・値域・`start_frame < end_frame <= frame_count`。

## 4. ABI・16KB ページサイズ・JNI 境界・エラーコード体系

### 4.1 ABI・ビルド・JNI 安全契約
- **ABI / 16KB ページサイズ**: 対象 ABI は `arm64-v8a` および `x86_64`（NDK `>= r28`）。全 `.so` に `-Wl,-z,max-page-size=16384`、APK は `extractNativeLibs=false` + 16KB `zipalign` を適用し、CI で `llvm-readelf -l` 検証を行う。
- **ハンドル安全（UAF / 二重解放防止）**: C++ 側で世代付き `uint64_t` ハンドルテーブル（`std::mutex` + `std::unordered_map<uint64_t, std::shared_ptr<AudioEngineSession>>`）を管理する。実行中の他スレッドが `shared_ptr` を保持している間は実体を破棄せず、`0L` や破棄済みハンドルに対しては `MW_ERR_INVALID_STATE` (`-102`) を返す。
- **ジョブレジストリ & Lost-Cancel トゥームストーン**: オフライン系 `jobId` は単調増加・非再利用の正整数（`0L` は不正引数 `MW_ERR_INVALID_ARG (-101)`）とし、有界な `std::mutex` 保護 `JobRegistry` で `cancel_flag` / `progress_pct` を管理する。ジョブ開始前に `nativeCancelJob(jobId)` が呼ばれた場合はトゥームストーンを記録し、ジョブ入口で即座に `MW_ERR_CANCELLED (-105)` を返す（Lost-Cancel 防止）。`nativeGetJobProgress(jobId)` は未知/掃除済み ID に対し `-1`、完了時に `100` を返す。
- **例外・Null・UTF-8 パス安全**: 全 JNI 入口は `try { ... } catch (...) { return MW_ERR_INTERNAL; }` で囲み C++ 例外を JVM へ漏らさない。すべてのポインタ・配列長（`GetArrayLength`）・`DirectByteBuffer`（`GetDirectBufferAddress != nullptr`, `GetDirectBufferCapacity >= required`）を入口で検証する。`String` パスは Modified UTF-8 回避のため `GetStringChars`（UTF-16）から標準 UTF-8 へ RAII 変換する（アプリ内部パス自体は ASCII `filesDir/miswolf/` + hex ID 固定）。
- **`DirectByteBuffer` プール所有権**: `app` 層が単面 `3.25 MiB`（`3,407,872 B`）の再利用 `DirectByteBuffer` を `Mutex` 付き Lease で管理する。`ref_features.bin` ロードと `user_take` 抽出は直列化し、`RefFeaturesBinaryParser` のデコード完了（純粋 Kotlin `ExtractedFeaturesDto` 生成完了）まで返却を禁止する。C++ は常にバッファ先頭（offset `0`）から書き込み、Kotlin 側で `buf.order(ByteOrder.LITTLE_ENDIAN).position(0).limit(writtenBytes)` とする。

### 4.2 統一エラーコード（`mw_status_t : int32_t`）

| Code | 定数名 | 分類 | Kotlin 側挙動 |
| :---: | :--- | :--- | :--- |
| `0` | `MW_OK` | 正常 | 成功 |
| `-101` | `MW_ERR_INVALID_ARG` | 引数不正 | 呼び出しバグとして記録・安全中止 |
| `-102` | `MW_ERR_INVALID_STATE` | 状態遷移不正 / 無効ハンドル | 2層状態機械が拒否（UI へ状態再同期） |
| `-103` | `MW_ERR_BUFFER_TOO_SMALL` | バッファ/配列長不足 | リトライ不可・エラーログ記録 |
| `-104` | `MW_ERR_SONG_TOO_LONG` | 10分超過 | インポート拒否ダイアログ表示 |
| `-105` | `MW_ERR_CANCELLED` | ユーザーキャンセル | 途中一時ファイル削除・正常中断 |
| `-106` | `MW_ERR_BUSY` | 処理競合 / 実行中 | 進行中処理の完了待ち・多重起動抑止 |
| `-201` | `MW_ERR_AUDIO_OPEN_FAILED` | Oboe 起動失敗 | マイク権限/経路確認案内 |
| `-202` | `MW_ERR_AUDIO_DISCONNECTED` | デバイス切断 | 安全停止＋録音確定/再試行案内 |
| `-203` | `MW_ERR_AUDIO_FOCUS_LOST` | フォーカス喪失 | 安全停止 |
| `-204` | `MW_ERR_AUDIO_ZERO_SILENCE` | 500ms 連続ゼロ無音 | 安全停止＋マイク/ミュート確認案内 |
| `-205` | `MW_ERR_CALIBRATION_LOW_SNR` | Phase 2 遅延自動計測不可 / Phase 3・4 有声不足 | 手動調整または再計測・スキップ案内 |
| `-206` | `MW_ERR_AUDIO_TIMEOUT` | 音声デバイス応答タイムアウト | 安全停止＋接続確認・再試行案内 |
| `-301` | `MW_ERR_CRC_MISMATCH` | CRC32 不一致 | `ref_features.bin` オンデマンド再生成 |
| `-302` | `MW_ERR_VERSION_MISMATCH` | バージョン不一致 | `ref_features.bin` オンデマンド再生成 |
| `-303` | `MW_ERR_NON_FINITE_DETECTED` | NaN/Inf 検出 | サニタイズ＋Tier-0 棄却 |
| `-304` | `MW_ERR_FORMAT_CORRUPT` | ヘッダ/セクション破損 | `ref_features.bin` オンデマンド再生成 |
| `-401` | `MW_ERR_IO_FAILED` | ファイル I/O 失敗 | 空き容量/再試行案内 |
| `-402` | `MW_ERR_OUT_OF_MEMORY` | メモリ確保失敗 | ONNX 解放後リトライまたは中止 |
| `-403` | `MW_ERR_DISK_FULL` | ストレージ空き容量不足 | 一時ファイル削除・容量確保案内 |
| `-500` | `MW_ERR_INTERNAL` | 想定外内部例外 | 安全停止＋診断ログ記録 |

### 4.3 JNI 関数一覧（`app` 層 `NativeBridge` のみ公開・`core-domain` 非露出）

1. **ライフサイクル・校正・非同期イベント**
   - `nativeCreate(sampleRateHint: Int): Long`（世代付きハンドル返却、`0L` で失敗）
   - `nativeDestroy(handle: Long): Unit`（`@WorkerThread`）
   - `nativeApplyCalibration(handle: Long, noiseFloorDbfs: Float, latencyOffsetSamples: Long): Int`（`noiseFloorDbfs in [-120.0, 0.0]`, `latencyOffsetSamples in [-48000, +48000]`）
   - `nativeRunCalibrationPhase(handle: Long, phase: Int, outMetrics: FloatArray): Int`（`@WorkerThread`, `outMetrics.size >= 11`）
     - `phase`: `1 = SILENCE_NOISE_FLOOR`, `2 = LATENCY_LOOPBACK`, `3 = CHEST_BASELINE`, `4 = FALSETTO_BASELINE`
     - `outMetrics[0..10]`: `[0]=noise_floor_dbfs, [1]=floor_clamp_ratio, [2]=latency_offset_samples_f32, [3]=f0_median_midi, [4]=hnr_median_db, [5]=cpp_median_db, [6]=h1_h2_median_db, [7]=rms_median_dbfs, [8]=f0_p10_midi, [9]=f0_p90_midi, [10]=voiced_duration_ms`（各フェーズ未使用項目は `0.0f`）
   - `nativeStartMetronomePreview(handle: Long, bpm: Float): Int`（`bpm in [40.0f, 240.0f]`、Phase 2 `-205` フォールバック時の手動メトロノームスライダー用クリック音送出。`Calibrating` の `MANUAL_LATENCY_PREVIEW` サブフェーズで Oboe 出力を起動し、`nativeStopAndFinalize` で停止する）
   - `nativePollEngineEvent(handle: Long, outEvent: IntArray): Int`（非ブロッキング、`outEvent.size >= 1`、`1` = イベント取得・`outEvent[0]` に `MW_ERR_AUDIO_DISCONNECTED` 等の `mw_status_t`、`0` = イベントなし、`< 0` = `mw_status_t`［`MW_ERR_BUFFER_TOO_SMALL` / `MW_ERR_INVALID_STATE`］）
2. **録音・再生・3トラックミキサー**
   - `nativeStartSolo(handle: Long, outUserPcmPath: String): Int`
   - `nativeStartKaraoke(handle: Long, instPcmPath: String, refVocalPcmPath: String, outUserPcmPath: String, startMediaFrame: Long): Int`（`startMediaFrame >= 0`、`refVocalPcmPath` は空文字可）
   - `nativeStopAndFinalize(handle: Long, outCounts: LongArray, outRatios: FloatArray): Int`（`@WorkerThread`）
     - `outCounts.size >= 4`: `[0]=recorded_samples, [1]=discontinuity_samples (48kHz samples), [2]=non_finite_count, [3]=voiced_duration_ms`
     - `outRatios.size >= 6`: `[0]=raw_clip_ratio, [1]=clip_ratio_voiced, [2]=agc_suspected (0.0f/1.0f), [3]=hpf_suspected (0.0f/1.0f), [4]=noise_floor_dbfs, [5]=floor_clamp_ratio`
   - `nativeStartCompare(handle: Long, instPcmPath: String, refVocalPcmPath: String, userPcmPath: String, startMediaFrame: Long): Int`
   - `nativeSetCompareMix(handle: Long, refWeight: Float, userWeight: Float, instWeight: Float, lrSplit: Boolean): Int`（全 weight は有限かつ `[0.0f, 1.0f]`、違反時 `MW_ERR_INVALID_ARG`）
   - `nativeSeekMediaFrame(handle: Long, mediaFrame: Long): Int`（`mediaFrame >= 0`）
3. **リアルタイム Sing Canvas 取得（ゼロアロケーション・UI Draw-phase 呼び出し可）**
   - `nativePollRealtimeFrame(handle: Long, outMediaFrame: LongArray, outPitch: FloatArray): Int`
   - 必須配列長: `outMediaFrame.size >= 2`、`outPitch.size >= 7`（不足時は `MW_ERR_BUFFER_TOO_SMALL`）。呼び出し側メンバ変数でプリアロケート。
   - `outMediaFrame`: `[0] = media_frame_pos`, `[1] = dsp_frame_seq`
   - `outPitch`: `[0] = current_f0_midi`, `[1] = smoothed_f0_midi`, `[2] = pitch_confidence`, `[3] = voiced_flag (0.0f/1.0f)`, `[4] = rms_dbfs`, `[5] = clipping_flag (0.0f/1.0f)`, `[6] = discontinuity_flag (0.0f/1.0f)`
   - 戻り値: `1 = 新規フレーム取得`, `0 = 更新なし`, `< 0 = mw_status_t`。
   - **C++ 実装禁止事項**: `Get*ArrayElements` / `GetPrimitiveArrayCritical` / `New*Array` / `FindClass` を禁止し、スタック配列から **`SetLongArrayRegion` / `SetFloatArrayRegion`** のみで転送する。
4. **オフライン解析・バイナリ生成（`@WorkerThread` 専用）**
   - `nativeBuildRefFeaturesBin(jobId: Long, vocalPcmPath: String, sampleFormat: Int, sourceType: Int, outBinPath: String): Int`
     - `sampleFormat`: `1 = PCM_I16_LE`（オンデマンド再生成用）, `2 = PCM_F32_LE`。`sourceType` は `{1, 2}` のみ許可（その他は `MW_ERR_INVALID_ARG`）。`*.tmp` へ書き出し→`fsync`→アトミック `rename` を行う。キャンセル検知時は一時ファイルを削除し `MW_ERR_CANCELLED` (`-105`) を返す。
   - `nativeFinalizeSeparatedStems(jobId: Long, orig44kPath: String?, vocals44kPath: String, noVocals44kPath: String?, sourceType: Int, corrLr: Double, outDirPath: String, outTotalSamples48k: LongArray): Int`
     - `outTotalSamples48k.size >= 1` 必須（不足時 `MW_ERR_BUFFER_TOO_SMALL (-103)`）。`44.1kHz -> 48kHz` 連続ポリフェーズ FIR リサンプリング・相関モノラルダウンミックス・`umxhq` 位相整合減算＋`-1 dBFS` リミッター・Float32 からの `ref_features.bin` 生成・TPDF ディザ＋`48kHz mono Int16 LE`（`ref_vocal.pcm`, `inst.pcm`）書出を 1 秒ストリーミングチャンクで完結する（`nativeCancelJob` 対応）。
   - `nativeCancelJob(jobId: Long): Unit` / `nativeGetJobProgress(jobId: Long): Int`（`0..100`、未知 ID は `-1`、`std::atomic` 参照、Java コールバック不使用）
   - `nativeExtractUserTakeFeatures(handle: Long, jobId: Long, userPcmPath: String, noiseFloorDbfs: Float, agcSuspected: Boolean, outDirectBuf: ByteBuffer, outWrittenBytes: IntArray): Int`
     - `handle`（過去テイク再解析等のオフライン専用フォールバック時は `0L` 許可）経由で `AudioEngineSession` の `shared_ptr`＋`mutex` 下から凍結済み `PendingTakeAccumulator` を安全にムーブ取得し（`Start*`/`nativeDestroy` との UAF 防止）、`source_type = 3 (user_take)` で `outDirectBuf`（`3.25 MiB` 再利用バッファ、`isDirect == true` 必須、`outWrittenBytes.size >= 1`）へ直接シリアライズする。

## 5. Cold Path JSON 契約（`schema_version = 1`, `snake_case`）

- **シリアライズ規約**:
  - 全プロパティおよび全 enum エントリに `@SerialName("snake_case")` を必須とし、全 nullable プロパティの既定値は `null` に統一する。
  - 契約テスト用 `Json`: `Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = false; allowSpecialFloatingPointValues = false; isLenient = false }`
  - 本番永続化読込用 `Json`: `Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = true; allowSpecialFloatingPointValues = false; isLenient = false }`（将来の後方互換フィールド追加で既存保存データがクラッシュしないようにする）。
- **多態・型付きパラメータ契約**:
  - `ReferenceData`: `@JsonClassDiscriminator("kind")` を固定し、`@SerialName("absent") data object Absent` / `@SerialName("present") data class Present(...)` の 2 サブクラスのみ許可する。
  - `params: Map<String, ParamValue>`: `@Serializable(with = ParamValueSerializer::class) sealed interface ParamValue`（`Str(String)`, `Num(Double)`, `IntVal(Long)`, `Bool(Boolean)`）とし、`JsonNull`・`NaN`・`Infinity`・ネストした配列/オブジェクトをエンコード/デコード双方で拒否する。
- **正規 Enum 値域**:
  - `mode`: `"solo"` | `"karaoke"`
  - `tier0_status`: `"pass"` | `"warn"` | `"reject"`
  - `tier0_reject_reason`: `null` | `"SYS_NON_FINITE"` | `"SYS_CLIPPING"` | `"SYS_DISCONTINUITY_REJECT"` | `"SYS_INSUFFICIENT_VOICED_DATA"`（`tier0_status == "reject"` 時のみ非 null）
  - `tier0_warnings[]`: `"SYS_HIGH_NOISE"` | `"SYS_BT_MIC"` | `"SYS_AGC_SUSPECTED"` | `"SYS_HPF_SUSPECTED"` | `"SYS_CLIP_WARN"` | `"SYS_DISCONTINUITY_WARN"` | `"SYS_FLOOR_CLAMP_WARN"`
  - `category`: `"priority"` | `"timbre"` | `"expression_advice"`
  - `baseline_source`: `"calibrated"` | `"auto_inferred"` | `"fallback"`
  - `ModelManifestDto.license`: `"MIT"` | `"Apache-2.0"`（クローズド enum、`sha256` は 64 桁小文字 hex、`created_at_utc` / `calibrated_at_utc` は ISO 8601 UTC `Z` 終端）

### 5.1 `DiagnosisSummaryDto`（`take_summary.json` / Growth 履歴用軽量 JSON）

```json
{
  "schema_version": 1,
  "take_id": "20261225T143000Z_a1b2c3d4",
  "song_id": "9f86d081884c7d65_326000",
  "created_at_utc": "2026-12-25T14:30:00Z",
  "mode": "karaoke",
  "baseline_source": "calibrated",
  "tier0_status": "pass",
  "tier0_warnings": [],
  "octave_shift": 0,
  "take_start_media_frame": 0,
  "solo_metrics": {
    "voiced_duration_ms": 184200,
    "pitch_stability_score": 82.4,
    "dynamics_range_db": 14.8,
    "snr_db": 26.5
  },
  "karaoke_metrics": {
    "pitch_match_pct": 84.2,
    "rhythm_error_mean_ms": 12.4,
    "rhythm_abs_error_mean_ms": 28.0,
    "rhythm_error_sd_ms": 19.6,
    "rhythm_lag_saturated": false
  },
  "priority_issues": [
    {
      "rule_id": "PIT_HIGH_FLAT",
      "category": "priority",
      "tier": 1,
      "priority": 85,
      "is_vocal_safety_load": false,
      "message_key": "issue.pit_high_flat",
      "params": { "note_name": "C5", "median_error_cent": -42.0, "phrase_count": 3 },
      "start_ms": 74000,
      "end_ms": 75400,
      "is_song_wide": false
    }
  ],
  "timbre_options": [
    {
      "rule_id": "OPT_HUSKY_TIMBRE",
      "category": "timbre",
      "tier": 3,
      "priority": 40,
      "is_vocal_safety_load": false,
      "message_key": "timbre.husky_stable",
      "params": { "stability_score": 82.4, "hnr_delta_db": -2.4 },
      "start_ms": 0,
      "end_ms": 326000,
      "is_song_wide": true
    }
  ],
  "expression_advice": [
    {
      "rule_id": "ADV_REF_VIBRATO",
      "category": "expression_advice",
      "tier": 4,
      "priority": 20,
      "is_vocal_safety_load": false,
      "message_key": "advice.ref_vibrato_tail",
      "params": { "note_name": "A4", "ref_rate_hz": 5.6, "ref_extent_cent": 32.0 },
      "source_span": { "start_ms": 40000, "end_ms": 41800, "is_song_wide": false }
    }
  ],
  "suppressed_notes": []
}
```

- `song_id` および `karaoke_metrics` は `mode == "solo"` 時に `null`（省略）。
- `take_start_media_frame: Long = 0L`（既定値 `0L` で後方互換維持）は A/B ループ再試行テイク（`loopStartMs > 0`）の楽曲原点オフセット（48kHz サンプル数）を永続化し、`DD-4` の区間アライメントおよび `Growth -> Compare` 再生同期に用いる。
- `expression_advice` の既定値は `[]`（`schema_version: 1` 後方互換維持）。`source_span` は原曲側の参照区間を表す。スコア算出・`priority_issues` ソートには一切関与しない。
- **`SuppressedNoteDto`（`suppressed_notes[]` 要素スキーマ）**: `@SerialName("snake_case")` の 3 フィールド `rule_id: String`, `message_key: String`, `params: Map<String, ParamValue>` で構成する（例: `{ "rule_id": "PIT_HIGH_FLAT", "message_key": "suppress.strain_root_cause", "params": { "primary_rule_id": "VOC_STRAIN_HIGH" } }`）。

### 5.2 `CalibrationProfileDto` / `VoiceBaselineDto` / `ModelManifestDto`
- `VoiceBaselineDto`: `f0_median_midi: Float`, `f0_p10_midi: Float`, `f0_p90_midi: Float`, `hnr_median_db: Float`, `cpp_median_db: Float`, `h1_h2_median_db: Float?`, `rms_median_dbfs: Float`, `voiced_duration_ms: Long`（裏声ベースライン時は `h1_h2_median_db = null`）。
- `CalibrationProfileDto`: `schema_version = 1`, `route_fingerprint: String`, `calibrated_at_utc: String`, `noise_floor_dbfs: Float`, `floor_clamp_ratio: Float`, `latency_offset_samples: Long`, `chest_baseline: VoiceBaselineDto? = null`, `falsetto_baseline: VoiceBaselineDto? = null`。
- `ModelManifestDto`: `schema_version = 1`, `model_id: String`, `source_type: Int`（`1` or `2`）, `license: ModelLicense`（`"MIT"` / `"Apache-2.0"`）, `sample_rate: Int`, `chunk_samples: Int`, `overlap_samples: Int`, `min_ram_gb: Int`, `sha256: String`, `nuance_pitch_conf_threshold: Float = 0.75f`。
- `SongMetaDto` (`songs/<song_id>/meta.json`): `schema_version = 1`, `song_id: String`, `source_type: Int`, `model_id: String`, `total_samples_48k: Long`, `duration_ms: Long`, `input_sha256: String`。
- `SeparationCheckpointDto` (`staging/<job_id>/checkpoint.json`): 詳細は `DD-5` §4 準拠（`schema_version = 1`, `snake_case`, 1/2 ステム両対応）。

## 6. 契約フィクスチャ & CI 検証マトリクス（`contracts/v1/`）

1. `contracts/v1/fixtures/diagnosis_karaoke_pass.json`: 非負荷系 `priority_issues` + `timbre_options` + `expression_advice` の 3 区分共存ケース（契約テスト `ignoreUnknownKeys = false` round-trip）。
2. `contracts/v1/fixtures/diagnosis_karaoke_v1_compat.json`: `expression_advice` キーを省略した旧 `schema_version: 1` JSON が既定値 `[]` で安全にデコードされる後方互換テスト。
3. `contracts/v1/fixtures/diagnosis_solo_pass.json`: `song_id = null`, `karaoke_metrics = null`, `expression_advice = []`。
4. `contracts/v1/fixtures/diagnosis_tier0_reject.json`: `tier0_status = "reject"`, 全 3 区分空。
5. `contracts/v1/fixtures/diagnosis_safety_suppress.json`: `VOC_FALSETTO_PUSH` (`is_vocal_safety_load = true`) 発火により `expression_advice = []` が強制抑止され、かつ非空の `suppressed_notes`（`SuppressedNoteDto` 契約検証用）を含むケース。
6. `contracts/v1/fixtures/calibration_profile_v1.json` & `model_manifest_umxhq.json`: `CalibrationProfileDto` / `ModelManifestDto` の正常系および不正ライセンス・`NaN` 拒否テスト。
7. `contracts/v1/golden/ref_features_v2.bin` + `ref_features_v2_expected.json`:
   - **(a) バイナリデコード完全一致テスト**: コミット済み `ref_features_v2.bin` を `core-domain` の `RefFeaturesBinaryParser` で読み取り、全 12ch・`frame_flags`・`guide_notes`・`vibrato_spans`・`scoop_spans`・`crc32` がビット完全一致することを検証。
   - **(b) C++ 生成再現性テスト**: `ctest`（`-ffp-contract=off`）が合成波形から生成したバイナリをヘッダ/整数/フラグ完全一致・浮動小数点チャネル許容誤差 `eps` で検証。
   - **(c) ネガティブ破損バイナリテスト**: CRC32 不一致・不正 magic/version・セクション間ギャップ/重複・4-byte アライメント違反・予約ビット非ゼロ・`NaN`/`Inf` 混入がすべて所定の `mw_status_t` で拒否されることを検証。
