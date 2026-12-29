# DD-2: `cpp/dsp_core` アルゴリズム・具体数式・ポリフェーズ FIR・`ctest` 合成波形テスト詳細設計

Target Repository Path: `docs/detailed_design/DD-2_dsp_core.md`
Version: `1.1.0` (Frozen — Cross-Block 5-Panel Audited — Based on `docs/BASIC_DESIGN.md` v1.1.1, `DD-1` v1.1.0 & `.agents/rules.md` v1.1.0)

## 1. モジュール責務・ライセンス・決定性・実行モデル

- **責務**: 48kHz モノラル PCM（Float32 / Int16）から 12ch SoA 特徴量・`frame_flags`・フレーズ境界・ガイドノート・高信頼ビブラート/しゃくりスパンを抽出し、`DD-1` v1.0.0 準拠の `format_version = 2` バイナリおよびリアルタイム Sing フレームを生成する。さらに `44.1kHz <-> 48kHz` ポリフェーズ FIR リサンプリングおよび `umxhq` 位相整合減算を提供する。
  - ※ 楽曲比較の `octave_shift` および `rhythm_cross_corr` は `core-domain` がデコード済み `ExtractedFeaturesDto` 上で直接算出する（DD-4 で詳細規定、JNI 追加不要・二重実装防止）。
- **非依存性 & ライセンス（`.agents/rules.md` §1 厳守）**:
  - `Android.h` / `JNI` / `Oboe` に一切依存せず、Linux ホスト上で `cmake && ctest`（`ASan+UBSan` / `TSan`）が完結する。
  - **外部 FFT 依存ゼロ**: BSD-3-Clause 依存（PocketFFT / PFFFT 等）を排除するため、4096 点固定長の実数 Radix-2 Cooley-Tukey FFT / IFFT を **Pure C++17 で `cpp/dsp_core` 内に内製**する（リポジトリ本体と同じ MIT ライセンス、内部ヒープ確保ゼロ、`-ffp-contract=off -fno-fast-math` で完全決定性）。逆 FFT は `1 / N_fft` 正規化を適用する。
- **入口サニタイズ & 浮動小数点規約**:
  - **Sticky NaN 防止**: 入力 PCM はフロントエンド入口（窓掛け・YIN エネルギー累積・FFT 投入前）で全サンプル `std::isfinite` 検査を行い、非有限値を `0.0f` へ置換すると同時に `non_finite_count` を加算する。さらに出力前にも `std::isfinite` 最終ガードを通す。
  - 長期累積和・自己相関エネルギー累積は `double` で行い、100 フレーム毎に再計算して累積誤差ドリフトを防ぐ。
- **2 経路実行モデル（`p95 < 250ms` 遷移 SLA 達成）**:
  - **録音中インクリメンタル蓄積（`IncrementalTakeAccumulator`）**: 60,000 フレームの 4096 点 FFT を録音停止後に一括実行すると `< 90ms` SLA を物理的に超過するため、録音中の非 RT ワーカースレッドで 10ms hop ごとにフレーム単位特徴量（12ch 基礎値＋YIN Top-M 候補）をインクリメンタル蓄積する。録音停止後の `nativeExtractUserTakeFeatures` は **最終確定パス（Top-M Viterbi `< 2ms`＋適応有声マスク＋ノート分割＋しゃくり/ビブラート＋Jitter/Shimmer＋`h1_h2`＋`DirectByteBuffer` シリアライズ）のみ**を実行し、60,000 フレームでも `< 40ms`（`< 90ms` 予算内）で完了させる。
  - **オフラインバッチ生成（`OfflineFeatureExtractor`）**: `nativeBuildRefFeaturesBin`（`ref_features.bin` 生成・再生成）は **1 秒ストリーミングチャンク（`48,000 + 2,048` オーバーラップ ≈ `196 KiB`）** で逐次処理し、10 分 PCM（Float32 109.9 MiB）の全量展開を禁止する（非同期バッチであり `< 90ms` 遷移 SLA 対象外）。

## 2. C++17 クラス・API・スレッド安全・キャンセル契約

全クラスはグローバル / `static` な可変状態・ワークバッファを持たない（複数 `jobId` の並列実行に対して完全に再入可能）。

- `RealtimePitchTracker`: 1 インスタンス 1 スレッド専用。`init()` で FFT テーブル・スクラッチ・25 フレーム中央値リングバッファを全量事前確保し、`process_frame()` 内の `malloc` / `new` / ロックを完全禁止。
- `IncrementalTakeAccumulator`: 録音中非 RT ワーカースレッドからフレーム毎に `push_frame(const float* samples_2048, bool discontinuity)` を呼び出し、64 フレーム単位の L1 常駐 AoS ステージングバッファ（`64 * 12 * 4 = 3 KiB`）経由で 12ch SoA へ一括書き出しする。
- `OfflineFeatureExtractor`:
  - `mw_status_t extract_streaming(PcmReader& reader, const ExtractConfig& cfg, const std::atomic<bool>* cancel_flag, std::atomic<int32_t>* progress_pct, ExtractedFeaturesNative* out)`
  - `ExtractConfig` には `source_type` (`1/2/3`), `noise_floor_dbfs`, `agc_suspected`, `const uint8_t* discontinuity_mask`（任意）を含む。
  - 128 フレーム毎および各フェーズ境界で `cancel_flag->load(std::memory_order_relaxed)` を確認し、`true` なら即座に `MW_ERR_CANCELLED (-105)` を返す。`progress_pct->store(..., std::memory_order_relaxed)` で `0..100` を更新する。
- `RefFeaturesSerializer`:
  - `mw_status_t write_v2(const ExtractedFeaturesNative& feat, uint8_t* dst, size_t cap, size_t* out_written, bool include_crc32)`
  - `DD-1` §3 準拠で値初期化 `{}`・4-byte 整列 `0x00` パディング・IEEE 802.3 CRC32（`0xEDB88320`）を出力する。
- `PolyphaseResampler` / `VocalSubtractor`: それぞれストリーミングチャンク API を提供。

## 3. 共有フロントエンド（48kHz / `N = 2048` / `H = 480` / `N_fft = 4096`）

- **フレーム数と境界エラー**:
  - `total_samples < 2048` → `MW_ERR_INVALID_ARG (-101)`（`DD-1` の `frame_count >= 1` 契約を厳守）。
  - `total_samples > 28,800,000` または `frame_count > 60,000` → `MW_ERR_SONG_TOO_LONG (-104)`。
  - `frame_count = (total_samples - 2048) / 480 + 1`（`28,800,000` サンプル時の実測最大は `59,996` フレーム、`MAX_FRAMES = 60,000` はハード上限）。窓中心時刻は `t * 480 + 1024`。
- **窓関数 & 1 フレーム FFT 実行回数**:
  - 周期 Hann 窓 `w[n] = 0.5f * (1.0f - cosf(2.0f * pi * n / 2048.0f))`（`0 <= n < 2048`）、4096 点実数 FFT（`df = 11.71875 Hz`）。
  - 1 フレームあたりの 4096 点 FFT/IFFT 実実行回数: **Hann 順 FFT (1) + YIN 非窓掛け相互相関 (2 fwd + 1 inv) + 有声候補時のみ CPP 逆 FFT (1 inv) = 無声時 4 回 / 有声候補時 5 回**（HNR は時間領域直接内積で IFFT 廃止）。
- **共有特徴量チャネル算出式**:
  1. **`rms_dbfs` (ch 3)**: 窓掛け前生フレームから `rms = sqrt(sum(x[n]^2) / 2048.0)`、`rms_dbfs = clamp(20.0f * log10f(max(rms, 1e-6f)), -120.0f, 0.0f)`。`|x[n]| >= 0.99f` が 1 点以上あれば `FLAG_CLIPPED (0x08)`。
  2. **`spectral_flux` (ch 6)**: `M_t[k] = |X_t[k]|`（`k = 1..2048`）を L2 ノルム `norm_t = max(sqrt(sum M_t[k]^2), 1e-6f)` で正規化した `M_hat_t[k] = M_t[k] / norm_t` から、`flux_t = clamp(sqrt(sum_{k=1}^{2048} max(0.0f, M_hat_t[k] - M_hat_{t-1}[k])^2), 0.0f, 1e6f)`（`t = 0` は `0.0f`）。
  3. **`spectral_centroid_hz` (ch 8)**: `sum_{k=1}^{2048} (k * df * M_t[k]) / max(sum_{k=1}^{2048} M_t[k], 1e-12f)`（有声時のみ有効、無声時 `0.0f`）。
  4. **`singer_core_ratio_db` (ch 7)**: `E_core = sum_{f_k in [2500, 4000]} M_t[k]^2`、`E_band = sum_{f_k in [80, 8000]} M_t[k]^2`（`BASIC_DESIGN.md` BD-3 の `2.5–4kHz` に一致）。`clamp(10.0f * log10f(max(E_core, 1e-12f) / max(E_band, 1e-12f)), -40.0f, 20.0f)`。
  5. **`cpp_db` (ch 5)**: **有声候補（`rms_dbfs >= -65.0f && pitch_confidence >= 0.50f`）のみ実行**。`L[k] = 20.0f * log10f(max(M_t[k], 1e-6f))` の `1/4096` 正規化逆 FFT から実ケプストラム `c[q]` を算出。探索範囲 `q in [23, 738]`（`65..2087 Hz`、ソプラノ/裏声高音 MIDI 96 まで網羅）。最小二乗直線係数の `sum(q)` / `sum(q^2)` / 分母は `constexpr` 事前計算し、`cpp_db = clamp(c[q_peak] - c_hat[q_peak], 0.0f, 30.0f)`。
  6. **`hnr_db` (ch 4, Boersma 1993 窓自己相関補正・IFFT 不使用)**: 確定 `f0_hz` の単一ラグ `tau_0 = clamp(round(48000.0f / f0_hz), 23, 738)` に対し、時間領域直接内積 `R[tau_0] = sum_{n=0}^{2047-tau_0} x_w[n] * x_w[n+tau_0]` と `R[0]` を算出（最大 2,025 MACs）。事前計算済み正規化 Hann 窓自己相関テーブル `r_w[tau]` で除算補正した `r_corr = clamp((R[tau_0] / max(R[0], 1e-12)) / max(r_w[tau_0], 1e-6), 0.0099f, 0.9999f)` から `hnr_db = clamp(10.0f * log10f(r_corr / (1.0f - r_corr)), -20.0f, 40.0f)` を得る。
  7. **`h1_h2_db` (ch 9)**: `source_type == 3`（ユーザー生歌唱）、`2 <= t < frame_count - 2`、前後含む全 5 フレームが `FLAG_VOICED && !FLAG_CLIPPED && !FLAG_DISCONTINUITY && !FLAG_GAP_FILLED`、`f0_hz in [150.0f, 350.0f]`、かつ 5 フレームの `|f0_midi[t+d] - f0_midi[t]| < 0.25f` を満たす定常母音のみで算出して `FLAG_H1_H2_VALID` を立てる（共有 4096 点 FFT の `L_t[k] = 20*log10(max(M_t[k], 1e-6f))` で `f0` / `2*f0` の `±1` ビン放物線補間、`denom < -1e-12` ガード＋`delta in [-0.5, 0.5]` クランプ）。※低 F1 母音（`/i/`, `/u/`）でのフォルマント干渉限界があるため、ルール側は個人ベースライン差分のみで使用する。

## 4. ピッチ抽出（YIN FFT 高速化・リアルタイム因果 vs オフライン Top-M Viterbi）

- **YIN 差分関数 (`O(N log N)`)**:
  - `W_yin = 1024`。`d(tau)` を **`tau in [1, 739]`** に対して算出（`W_yin + 739 = 1763 <= 2048`）。累積和 `running_sum = sum_{j=1}^{tau} d(j)` が `<= 1e-12`（無音）なら `d'(tau) = 1.0`。
  - `d'(tau)` を **`tau in [22, 739]`** で算出し、極小探索・放物線補間対象を `tau in [23, 738]` とする（端点外参照を完全防止）。
  - 放物線補間共通規約: `denom = d'(tau-1) - 2*d'(tau) + d'(tau+1)` に対し `denom > 1e-12` の場合のみ `delta = clamp(0.5 * (d'(tau-1) - d'(tau+1)) / denom, -0.5, 0.5)` を適用し `tau_hat = max(tau + delta, 1.0)`。`f0_midi` が `[36.0, 96.0]` 外ならクランプせず無効（`0.0f`, `FLAG_VOICED = 0`）。
  - ※低音域（`65–100 Hz`）は `W_yin = 1024`（`1.4–2.1` 周期）のため、下記オクターブ事前バイアス＋フレーズ一貫性検査で補完する。
- **リアルタイム Sing 経路（`RealtimePitchTracker`）**:
  - 絶対閾値 `0.15` 未満の最初の極小を採用。因果 3 フレーム中央値フィルタ（遅延 10ms、`BD-2` 描画補正合計 = 半窓 `21.3ms` + `10.0ms` = `31.3ms`）で `smoothed_f0_midi` を生成し、有声直近 `25` フレーム（250ms）の因果移動中央値（固定長挿入ソート）でビブラート中心線を算出する。
- **オフライン経路（Top-M 候補 Viterbi — 省メモリ `O(T)`）**:
  - 各フレームで YIN 局所極小の上位 `M = 8` 候補＋1 無声状態（最大 9 状態）を保持。ピーク作業メモリはバックポインタ `60,000 * 9 * 1 B = 527.3 KiB`＋候補バッファ `60,000 * 8 * 8 B = 3.66 MiB`（`DirectByteBuffer` 外の一時領域、抽出完了即解放）。
  - 出力コスト: 有声候補 `m` は `-4.0 * log(max(conf_m, 1e-3))` に、`d'(tau) < 0.15` を満たす最小 `tau`（基本周期候補）へ `-0.6` の事前バイアスを付与（下倍音 `2*tau` へのロックイン防止）。無声状態は `max_conf_c = min(max_conf, 0.95)` を用いて `-4.0 * log(1.0 - max_conf_c)` としコスト飽和を防止する。
  - 遷移コスト: 有声→有声 `delta <= 2.0`: `0.8 * delta`、`delta > 2.0`: `1.6 + 2.5 * (delta - 2.0)`、`(|delta - 12.0| <= 0.6)` 追加 `+6.0`、有声↔無声 `1.5`。さらに各フレーズ単位で中央値から `±12 st` 外れた孤立オクターブ候補を候補群内から再選択する一貫性補正を行う。

## 5. 適応有声マスク・短ギャップ補完・疑似 Jitter/Shimmer

- **適応有声マスク（`BASIC_DESIGN.md` BD-3 完全準拠）**:
  - 曲全体の RMS `p90`（`p90_rms_dbfs`）を算出し、`rms_thresh_dbfs = max({noise_floor_dbfs + 10.0f, p90_rms_dbfs - 28.0f, -55.0f})` とする。
  - 一次有声条件: `rms_dbfs >= rms_thresh_dbfs && pitch_confidence >= 0.65f && f0_midi in [36.0f, 96.0f] && !FLAG_DISCONTINUITY`。
  - 1–2 フレーム短無声ギャップの両端が一次有声かつ `|f0_R - f0_L| <= 1.5f` 半音なら線形補間し `FLAG_VOICED | FLAG_GAP_FILLED` を設定。
  - 補完後、連続有声長 `< 8` フレーム（80ms 未満）の孤立スパイクを無声化（`FLAG_VOICED = 0`, `f0_midi = 0.0f`, `voiced_mask = 0.0f`）する。
- **疑似（100fps フレームベース）Jitter / Shimmer（ch 10, 11）**:
  - ※声門 1 周期ごとではなく 100fps フレーム間変動の近似指標。
  - 対象区間: `FLAG_VOICED && !FLAG_CLIPPED && !FLAG_DISCONTINUITY && !FLAG_GAP_FILLED` が連続 `>= 20` フレーム（200ms）以上、かつ `!agc_suspected`、かつ確定済み `vibrato_spans` と非重複。
  - 振幅は単発スパイク耐性のためフレーム RMS `A_k = rms_linear[k]`、周期 `T_k = 1.0 / f0_hz[k]` を使用。前後 5 フレーム（計 11 フレーム）すべてが区間内に収まる中心フレームのみで、窓内 `i = 1..10` の 10 ペア差分から `jitter_pct = clamp(100.0 * mean(|T_i - T_{i-1}|) / max(mean(T_i), 1e-12), 0.0, 20.0)`、`shimmer_pct = clamp(100.0 * mean(|A_i - A_{i-1}|) / max(mean(A_i), 1e-12), 0.0, 30.0)` を算出し `FLAG_JITTER_SHIMMER_VALID` を立てる（端部 5 フレームはフラグ `0`）。

## 6. 2系統分離ノート骨格・ニュアンス抽出（`cpp/dsp_core` SSOT）

- **フレーズ境界（`MwPhraseBoundary`）**: 連続無声 `>= 40` フレーム（400ms）で分割。最小長 `>= 8` フレーム、上限 `2,048` 件、半開区間 `[start_frame, end_frame)`・昇順非重複。
- **Stream 1: チューニング偏差推定 & ガイドノート骨格（`MwGuideNote`）**:
  - **チューニング偏差**: `source_type in {1, 2}` のみ算出（`source_type == 3` は常に `tuning_offset_cent = 0.0f`, `global_valid_flags` bit 0 = `0`）。`FLAG_VOICED && pitch_confidence >= 0.75f` の最近接半音残差 `r_i in [-50, +50]` cent を円周平均し、有効 `>= 100` フレームで `global_valid_flags |= 0x01`。
  - **ノート分割（BD-3 同期）**: フレーズ内移動中央値 `W = 15` の `f0_smooth` に対し、現行ノート中央値との差 `> 0.55f` が連続 3 フレームで分割（再入 `<= 0.45f`）。同音連打分割は `t_start = max(phrase_start, t - 5)` の範囲で **(a) `spectral_flux[t] > median_flux + 3.0 * MAD_flux` または (b) `>= 6.0 dB` の局所 RMS 谷、または (c) 無声ギャップ `>= 3` フレーム（30ms）** のいずれかで分割（BD-3 準拠）。
  - **短音（`< 8` フレーム = 80ms）処理**: 前後いずれかのノートと同一量子化半音なら隣接ノートへ吸収し、異半音ならガイドノート配列から除外する（上限 `8,192` 件）。
  - **`median_midi_f32` & `target_midi_q`**: `DD-1` §1 SSOT 準拠で `median_midi_f32` は未補正生値、`target_midi_q = clamp(round(median_midi_f32 - tuning_offset_cent / 100.0f), 36, 96)`。
  - **`HIGH_CONF_NUANCE_ELIGIBLE` (`note_flags bit 0`)**: `mean_pitch_conf >= 0.75f` AND `note_rms_median - local_rms_floor >= 15.0f` AND 最大隣接跳躍 `<= 3.0f` 半音（`umxhq`/`htdemucs`/`user_take` 共通算出、分離ボーカル側のニュアンス出力ゲートに使用）。
- **Stream 2: 生 100fps ニュアンス抽出（しゃくり先行 → 残差ビブラート）**:
  - **しゃくり（`MwScoopSpan`, 上限 `8,192` 件）**: 対象ノート長 `>= 30`（分離ボーカルは `HIGH_CONF_NUANCE_ELIGIBLE` 必須）。生 F0 に 3 フレーム中央値 `f0_m3` 適用。`target_f0` は語尾ビブラート回避のため `[start_frame + 22, min(end_frame, start_frame + 60))` の中央値。探索窓は `int64_t` 演算で `w_start = max({phrase_start, prev_note_end, int64_t(start_frame) - 22})`, `w_end = min(end_frame, start_frame + 22)`。`delta_cent(s) in [-300, -80]` から累積ドローダウン `< 15.0f` で単調上昇し、`|delta_cent(t)| <= 25.0f` が連続 3 フレーム収束した **最初のフレーム `t0`** を `end_frame` とする。`end_frame - s >= 5` かつ全フレーム `pitch_confidence >= 0.72f`。
  - **ビブラート（`MwVibratoSpan`, 上限 `2,048` 件・厳密 `O(N)`）**: 対象ノート長 `>= 50`（分離ボーカルは `HIGH_CONF_NUANCE_ELIGIBLE` 必須）。`scoop_spans` 除外後の残余区間に対し、エッジ複製境界処理の 200ms 移動平均を減算して `r_cent[t]` を得る。固定スライド窓 **`win = 45`（450ms）**, `hop = 5`, **`lag = 12..23`（12 点算出、ピーク探索は `13..22`）** で正規化自己相関 `ACF(lag)`（分子・分母とも `i = 0 .. win - 1 - lag` で計算）を算出。`ACF_peak >= 0.55f`・放物線補間（`denom < -1e-12`, `delta in [-0.5, 0.5]`）後 `rate_hz = 100.0f / lag_hat in [4.5f, 7.5f]`、`extent_cent = (p90 - p10) / 2 in [20.0f, 120.0f]`、全フレーム `pitch_confidence >= 0.72f`。隣接合格窓をマージし、継続 `>= 45` フレーム（450ms）・総周期数 `>= 2.0`・`±5 cent` ヒステリシス付きゼロ交差の連続周期比 `in [0.75, 1.33]`（`T <= 0`/非有限ガード）を満たす区間を確定出力する。上限到達時は時系列先着順で安全打ち切りし、完了時 `global_valid_flags |= 0x02`。

## 7. ポリフェーズ FIR リサンプラ & `umxhq` 位相整合減算

- **ポリフェーズ FIR リサンプラ（`44,100 Hz <-> 48,000 Hz`）**:
  - 厳密有理比 `48000 / 44100 = 160 / 147`。
  - 方向別に専用プロトタイプを保持し、1 位相あたり **`97` タップ（奇数）**・Kaiser 窓 `beta = 8.6`・カットオフ `f_c = 0.895 * min(0.5 / L, 0.5 / M)`（18 kHz 通過帯域 SNR `> 85 dB` と 22,050 Hz 阻止帯域減衰 `>= 85 dB` を両立）とする:
    - `44.1k -> 48k`（`L = 160, M = 147`）: 総タップ `160 * 97 = 15,520`（`~60.6 KiB`）、`22,050 Hz` 減衰 `>= 85 dB`。
    - `48k -> 44.1k`（`L = 147, M = 160`）: 総タップ `147 * 97 = 14,259`（`~55.7 KiB`）、`22,050 Hz` 減衰 `>= 85 dB`。
  - 群遅延補償: 初期位相アキュムレータ `phase_init` をフィルタ中心 `(N - 1) / 2` に厳密整合させ、入出力間の群遅延誤差を `<= 0.5` サンプル（実質ゼロ遅延）に抑える。線形補間は禁止。
- **相関モノラルダウンミックス（ステレオ → モノラル SSOT）**:
  - 分離出力 44.1kHz ステレオ全フレームにわたり `double` で `sum_ll += L * L`, `sum_rr += R * R`, `sum_lr += L * R` をオンライン累積する。
  - 全曲確定相関係数: `corr_lr = (sum_ll <= 1e-12 || sum_rr <= 1e-12) ? 1.0 : clamp(sum_lr / sqrt(sum_ll * sum_rr), -1.0, 1.0)`。
  - ダウンミックス分岐: `corr_lr >= -0.25` なら `0.5f * (L + R)`、`corr_lr < -0.25`（逆相ステレオステム）なら位相打ち消し防止のためエネルギー優位チャネル `(sum_ll >= sum_rr) ? L : R` を採用する。
- **`umxhq` 位相・遅延整合減算（`htdemucs` は `no_vocals` 直接使用のためスキップ）**:
  - 48,000 サンプル（1s）チャンクに前後 `>= 64` サンプルのハローおよび境界 `1,024` サンプルの Hann クロスフェード（OLA）を適用し、チャンク境界クリックを防止する。
  - 遅延推定 `d_hat`: チャンク先頭 `8,192` サンプルの FFT 相互相関（`±64` ラグ抽出、`~0.5 MFLOPs/s` で総計算量 1/20 以下）＋放物線補間による **サブサンプル遅延 `d_hat`** を算出し、3 次 Lagrange 補間で `v(n - d_hat)` を生成する。
  - ゲイン `alpha`: ボーカル RMS `>= -50 dBFS` のチャンクのみ `alpha = clamp(dot(m, v_shift) / max(dot(v_shift, v_shift), 1e-12), 0.5, 1.2)` を EMA 平滑化適用（無声・間奏チャンクは `alpha = 0.0f` で伴奏痩せ防止）。
  - `-1 dBFS`（`T = 0.89125f`）区分ソフトニーリミッタ: `T_knee = 0.80f` 以下は完全線形透過 `y = x`、`|x| > T_knee` は `y = sign(x) * (T_knee + (T - T_knee) * tanh((|x| - T_knee) / (T - T_knee)))`（厳密上限 `|y| < 0.89125f`）。

## 8. `ctest` 合成波形検証スイート（`ASan+UBSan` / `TSan` / 非サニタイザ 0-alloc 検証）

1. `test_yin_pitch_accuracy`: `82.4Hz (E2)` / `100Hz` / `220Hz` / `440Hz` / `880Hz` の高調波複合音＋基音欠落音（ミッシングファンダメンタル）で `440Hz <= 0.5 Hz`（全帯域 `< 2.0 cent`）、`pitch_confidence >= 0.95`。
2. `test_hnr_boersma_window_correction`: `100Hz` / `440Hz` の無雑音正弦波で窓補正後 `hnr_db >= 30.0 dB`（低音バイアス解消の回帰検証）。
3. `test_tuning_and_voiced_mask`: A4=448Hz / 432Hz の `tuning_offset_cent` 誤差 `< 2.0 cent`、SNR 6dB 固定シードノイズ耐性、無音・クリップ・`< 8` フレーム孤立スパイク除去を検証。
4. `test_guide_note_boundaries`: 隣接半音・ビブラート非分割・同音連打（RMS 谷 `>= 6 dB` / オンセット / `>= 30ms` ギャップ）・`70ms` vs `80ms` 短音吸収/除外境界を検証。
5. `test_scoop_boundaries`: `-150 cent / 180ms` 検出、および `14 cent`（合格）vs `16 cent`（棄却）ドローダウン境界・フレーム先頭 `start_frame < 22` 非アンダーフローを検証。
6. `test_vibrato_boundaries`: `5.5 Hz / ±45 cent / 700ms` 検出、および境界棄却（`4.0 Hz`, `8.0 Hz`, `15 cent`, `400 ms`, `pitch_confidence < 0.72`）を全件検証。
7. `test_polyphase_fir_resampler`: `44.1kHz <-> 48kHz` で `1kHz / 8kHz / 18kHz` 通過帯域 SNR `> 80 dB`、`22.5–23.5 kHz` 折り返し抑圧 `>= 80 dB`、インパルス重心群遅延誤差 `<= 0.5` サンプルを検証。
8. `test_umxhq_fractional_delay_subtraction`: 整数 `+17` および分数 `+17.5` サンプル遅延・無声間奏チャンク混在でボーカル残差抑圧 `> 35 dB`・チャンク境界クリックなし・リミッタ出力 `< 0.89125f` を検証。
9. `test_non_finite_cancel_and_corrupt`: 入口 `NaN`/`Inf` 混入で Sticky NaN 非発生＆`non_finite_count > 0`、`cancel_flag` 発火で `MW_ERR_CANCELLED (-105)`、破損バイナリ/CRC 不一致拒否を検証。
10. `test_tsan_spsc_and_parallel_extractor`: SPSC ロックフリーリングバッファ（Producer/Consumer 2 スレッド負荷）および `OfflineFeatureExtractor` 2 並列ジョブの `TSan` データ競合ゼロを検証。
11. `test_rt_zero_alloc`（非サニタイザ専用ターゲット）: `RealtimePitchTracker::process_frame` 中の `operator new` / `malloc` フック呼び出し回数 `== 0`。
12. `test_ref_features_v2_golden_roundtrip`: 合成 10 秒メロディから生成した `format_version = 2` バイナリのヘッダ・整数・フラグ完全一致および浮動小数点 `eps` 一致（`-ffp-contract=off`）。
13. `test_correlation_mono_downmix`: 同相（`corr_lr ≈ +1.0` → `0.5*(L+R)`）、逆相（`L = -R`, `corr_lr < -0.25` → 位相打ち消しなし優位チャネル採用）、および無音ゼロエネルギー（`sum_ll <= 1e-12` → `corr_lr = 1.0`, NaN ゼロ）を検証。
