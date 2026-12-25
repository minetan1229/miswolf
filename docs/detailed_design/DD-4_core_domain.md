# DD-4: `core-domain` 全診断ルールカタログ・閾値・固定パス `PhraseStats`・`message_key` 日本語辞書詳細設計

Target Repository Path: `docs/detailed_design/DD-4_core_domain.md`
Version: `1.1.0` (Frozen — Cross-Block 5-Panel Audited; Based on `docs/BASIC_DESIGN.md` v1.1.1, `DD-1` v1.1.0, `DD-2` v1.1.0 & `DD-3` v1.1.0)

## 1. モジュールアーキテクチャと純粋 JVM 不変条件

- **モジュール構成**: `kotlin("jvm")` 純粋 Kotlin モジュール（`android.*` 依存ゼロ、`DirectByteBuffer` 非露出）。
- **主要クラス**:
  - `RefFeaturesBinaryParser(reader: BinaryReader)`: `DD-1` §3.3 準拠の `format_version = 2` バイナリ共通パーサ（`ref` / `user` 100% DRY）。
  - `DiagnosisEngine(private val rules: List<DiagnosisRule>)`: コンストラクタ DI。純粋関数 `diagnose(input: DiagnosisInput): DiagnosisSummaryDto` のみ公開（副作用・時刻取得・乱数・グローバル状態ゼロ）。
  - `PhraseStatsBuilder`: 再利用可能プリミティブ作業領域 `PhraseStatsScratch`（合計 `< 500 KiB`）のみを用いた **固定少数パス（`<= 3` パス）`O(N + B)` 集計器**。フレーム単位のオブジェクトボックス化・`FloatArray.sorted()`・`copyOfRange` 禁止。デスクトップ JVM CI ゲートは 60,000 フレーム `< 25ms`（Android ART 30,000 フレーム `< 50ms` / 60,000 フレーム `< 100ms` 予算に対するマージン確保）。
  - `DiagnosisRule`:
    - `val ruleId: String`
    - `val category: RuleCategory`（`PRIORITY` / `TIMBRE` / `EXPRESSION_ADVICE`）
    - `val tier: Int`（`1..4`）
    - `val priority: Int`
    - `val scope: RuleScope`（`PHRASE` / `SONG_WIDE`）
    - `val requiresRef: Boolean`
    - `val isVocalSafetyLoad: Boolean`
    - `val baselineRequirement: BaselineRequirement`（`NONE` / `OPTIONAL_DEMOTE` / `REQUIRED_OR_STRICT_SAFETY`）
    - `val suppressedByWarnings: Set<Tier0Warning>`（§5.4 の単一抑止マトリクスで宣言的に管理）
    - `fun evaluate(ctx: DiagnosisContext): List<RuleFinding>`
  - `RuleFinding`: `DD-1` §5.1 の永続化フィールドに加え、内部ソート/重複排除専用の非シリアライズ項目 `val severityScore: Double`（各ルール固有の逸脱量絶対値）を保持する。

## 2. Tier-0 ガード評価順（厳格固定 1〜6）

`Tier0GuardInput` は `DD-3` `nativeStopAndFinalize` の `outCounts[0..3]`（`recorded_samples`, `discontinuity_samples` @ 48kHz, `non_finite_count`, `voiced_duration_ms`）・`outRatios[0..5]`・`isBtMic: Boolean` に加え、`core-domain` が `ExtractedFeaturesDto` の有声かつ `!FLAG_CLIPPED && !FLAG_DISCONTINUITY` フレームから算出する `voiced_rms_median_dbfs: Float`（該当 0 件時は `0.0f`）を受け取る。

**評価規約**:
- 以下の順序 1〜6 で厳格評価する。
- **`reject` 到達時**: 即座に後続ルールを全スキップし、`tier0_status = "reject"`, `tier0_reject_reason = <該当理由>`, `tier0_warnings = []`, `baseline_source = "fallback"`, `octave_shift = 0`, `karaoke_metrics = null`, `solo_metrics = SoloMetricsDto(voiced_duration_ms = input.voicedDurationMs, pitch_stability_score = 0.0, dynamics_range_db = 0.0, snr_db = 0.0)`, `priority_issues = []`, `timbre_options = []`, `expression_advice = []`, `suppressed_notes = []` を返す。
- **`warn` 到達時**: `tier0_warnings` は順序固定の重複排除リスト（`LinkedHashSet` 相当）として蓄積する。

| 順 | 判定条件 | 結果 (`tier0_status`) | `tier0_reject_reason` / `tier0_warnings` と抑止スコープ |
| :-: | :--- | :--- | :--- |
| 1 | `non_finite_count > 0L` | `reject` | `tier0_reject_reason = SYS_NON_FINITE`（即時サニタイズ＋全診断棄却） |
| 2 | `raw_clip_ratio >= 0.01f`（`>= 1%`） | `reject` | `tier0_reject_reason = SYS_CLIPPING`。<br>`0.005f <= r < 0.01f` は `warn` + `SYS_CLIP_WARN`（`expression_advice` 抑止） |
| 3 | `discontinuity_samples > 9600L`（200ms 超 @ 48kHz）または `discontinuity_samples.toDouble() / max(voiced_duration_ms * 48L, 1L).toDouble() > 0.05` | `reject` | `tier0_reject_reason = SYS_DISCONTINUITY_REJECT`。<br>`2400L < d <= 9600L`（50ms 超〜200ms 以下）は欠落区間マスク＋`warn` + `SYS_DISCONTINUITY_WARN`（`expression_advice` 抑止） |
| 4 | `voiced_duration_ms < 500L` または `phrases.isEmpty()` | `reject` | `tier0_reject_reason = SYS_INSUFFICIENT_VOICED_DATA` |
| 5 | `clip_ratio_voiced >= 0.02f`（`>= 2%`） | `reject` | `tier0_reject_reason = SYS_CLIPPING`。<br>`0.01f <= r < 0.02f` は `warn` + `SYS_CLIP_WARN`（重複排除、`expression_advice` 抑止） |
| 6 | 環境・OS 加工警告（複数同時発火可）: <br>(a) `snr_db = voiced_rms_median_dbfs - noise_floor_dbfs < 15.0f`<br>(b) `agc_suspected == true`<br>(c) `hpf_suspected == true`<br>(d) `isBtMic == true`<br>(e) `floor_clamp_ratio >= 0.80f` | `warn`（他に棄却なければ継続） | (a) `SYS_HIGH_NOISE`: §5.4 準拠（Tier 2–4・`expression_advice` 抑止）<br>(b) `SYS_AGC_SUSPECTED`: §5.4 準拠（強弱/音量・Shimmer・`expression_advice` 抑止）<br>(c) `SYS_HPF_SUSPECTED`: §5.4 準拠（重心・芯・低域 HNR 系抑止）<br>(d) `SYS_BT_MIC`: §5.4 準拠（音色・詳細リズム・`expression_advice` 抑止）<br>(e) `SYS_FLOOR_CLAMP_WARN`: フロア張り付き注記（ルール抑止なし） |

## 3. 楽曲比較アライメント（`core-domain` SSOT）

`ReferenceData.Present` 時のみ、デコード済み `user` / `ref` の `ExtractedFeaturesDto` および A/B ループ原点オフセット `takeStartFrame: Int = (takeStartMediaFrame / 480L).toInt()`（既定 `0`）を用いて以下を算出する。共通比較長は `alignedLen = min(user.frameCount, max(0, ref.frameCount - takeStartFrame))` とし、すべての `ref` フレーム参照は `ref[i + takeStartFrame]`（`0 <= i < alignedLen`）で行う。

### 3.1 `octave_shift` 認定（`DD-1` §1 正本符号・原点周り MSE 判定）

- **基準周波数の両側整合（片側バイアス禁止）**:
  - `user`・`ref` 双方の F0 は A4=440Hz 基準で抽出されているため、`ref_f0_aligned[i] = ref_f0[i] - ref.tuningOffsetCent / 100.0`、`user_f0_aligned(c)[i] = user_f0[i] - ref.tuningOffsetCent / 100.0 + c * 12.0` と定義する。両者の差 `e_i(c) = user_f0_aligned(c)[i] - ref_f0_aligned[i]` は `tuningOffsetCent` が相殺され `user_f0[i] - ref_f0[i] + c * 12.0` と一致する。
- **同時有声フレーム集合**: `V_both = { i in 0 until alignedLen | user_voiced[i] && ref_voiced[i + takeStartFrame] && !user_clipped[i] && !user_disc[i] && !ref_disc[i + takeStartFrame] }`。`|V_both| < 50` のときは常に `octave_shift = 0`。
- **候補抽出**: `e_i(0) = user_f0[i] - ref_f0[i + takeStartFrame]` の中央値 `M_diff = median(e(0))`（`PhraseStatsScratch` 内の固定 `0.1 st` ヒストグラム `[-36.0, +36.0] st` = `720` ビン = `2.81 KiB` で算出、追加ヒープ確保ゼロ）に対し、`M_diff in [11.0, 13.0]` → 候補 `-1`、`M_diff in [-13.0, -11.0]` → 候補 `+1`、それ以外は `0`。
- **原点周り MSE 減少判定（分散比較の禁止）**:
  - $\text{MSE}(c) = \frac{1}{|V_{\text{both}}|} \sum_{i \in V_{\text{both}}} (e_i(0) + 12.0 \cdot c)^2$ を `double` で積算する。
  - `candidate != 0` かつ `MSE(candidate) < MSE(0) * 0.85` を満たす場合のみ `octave_shift = candidate` を認定し、満たさない場合は `0` とする。

### 3.2 リズム相互相関（`rhythm_cross_corr`, `BD-3` 準拠 `±25 lags`・ゼロコピー）

- **添字・符号式（正 = ユーザー後走り）**:
  - 有声マスク適用済み 100fps `spectral_flux` 列 `u[t]`（user）, `r[t] = ref_flux[t + takeStartFrame]`（ref）に対し、スライス生成（`copyOfRange`）を禁止し、単一ループの `double` 積算で重複区間 `t in [max(0, -lag), min(alignedLen, alignedLen - lag))` にわたり以下を計算する:
    $$R(\text{lag}) = \frac{\sum_t u[t + \text{lag}] \cdot r[t]}{\sqrt{\left(\sum_t u[t + \text{lag}]^2\right) \left(\sum_t r[t]^2\right)}}$$
  - 分母 `< 1e-12` または重複有効フレーム `< 15` の場合は当該区間を無効とする。
- **グローバルラグ & 飽和検知**:
  - 曲全体で `lag in [-25, +25]` の最大ピーク `best_lag` を求める。有効区間なし、または `abs(best_lag) == 25` なら `rhythm_lag_saturated = true`（リズム課題化・グルーヴ判定を全抑止）。
  - 非飽和時は放物線補間（`denom = R(k-1) - 2R(k) + R(k+1) < -1e-12`, `delta = clamp(0.5 * (R(k-1) - R(k+1)) / denom, -0.5, 0.5)`）で `global_rhythm_lag_ms = (best_lag + delta) * 10.0` を得る。
- **フレーズ単位統計量**:
  - 長さ `>= 50` フレーム（500ms）の各フレーズで同様に局所 `best_lag` を算出し、分母 `>= 1e-12` かつ非飽和（`abs(best_lag) < 25`）の有効フレーズ集合（件数 `n`）のみ採用する。
  - `n == 0` のときは `rhythm_lag_saturated = true`、`rhythm_error_mean_ms = 0.0`, `rhythm_abs_error_mean_ms = 0.0`, `rhythm_error_sd_ms = 0.0` とする。
  - `n >= 1` のとき `rhythm_error_mean_ms = mean(lags)`、`rhythm_abs_error_mean_ms = mean(|lags|)`、母標準偏差 `rhythm_error_sd_ms = sqrt(sum((x - mean)^2) / n)` とする（`RHY_HIGH_VARIANCE` および `OPT_GROOVE_*` は `n >= 2` を必須条件とする）。

## 4. 固定パス `O(N + B)` `PhraseStats`・境界定義・ベースライン解決

### 4.1 ゼロアロケーション統計計算規約

- **ヒストグラム量子化（`O(N + B)`・`< 500 KiB` 厳守）**: パーセンタイル（`f0_p10`, `f0_p25`, `f0_p60`, `f0_p75`, `f0_p85`, `f0_p90`, `rms_p10`, `rms_p50`, `rms_p95`）および `octave_shift` の `M_diff` は `PhraseStatsScratch` 内の固定 `IntArray` ヒストグラム（F0: `1,440` ビン = `5.76 KiB`、RMS: `1,200` ビン = `4.8 KiB`、`M_diff`: `720` ビン = `2.81 KiB`）で算出し、フレーズ単位の中央値・MAD は単一の再利用 `FloatArray(60_000)`（`234.4 KiB`）上の非再帰 Quickselect（`O(L)`）で直列再利用する（`voicedPrefixSum` `234.4 KiB` と合算しても `~482 KiB < 500 KiB` 厳守）。
- **有声累積和（`O(1)` 重なり計算）**: `voicedPrefixSum: IntArray(frameCount + 1)` を構築し、任意区間 `[s, e)` の有声フレーム数を `voicedPrefixSum[e] - voicedPrefixSum[s]` の `O(1)` で参照する。
- **移動中央値 `W = 25`（250ms）**: 連続有声区間（`FLAG_VOICED != 0`）内の有声フレームのみを対象とし、無声フレーム（`0.0f`）を厳密除外する。各フレーム `i` に対し連続有声区間内にクランプした中心窓 `[max(runStart, i - 12), min(runEnd - 1, i + 12)]` を固定 `FloatArray(25)` の挿入ソートで維持する（ゼロアロケーション）。

### 4.2 境界定義とサマリメトリクス

- **`phrases`**: `ReferenceData.Present` 時は `ref.phraseBoundaries` のうち `[takeStartFrame, takeStartFrame + alignedLen)` に重なる区間（クリッピング済み・ユーザー相対添字 `s - takeStartFrame .. e - takeStartFrame` へ写像）、`Absent`（Solo）時は `user.phraseBoundaries`。
- **`high_register_threshold_midi`**: `f0_p75`（`Present` 時は `ref` 有声、`Absent` 時は `user` 有声の 75 パーセンタイル）。
- **`falsetto_register_threshold_midi`**: `CalibrationProfileDto.falsetto_baseline != null` のときは `falsetto_baseline.f0_p10_midi`（校正済み裏声域）。`falsetto_baseline == null` のときは `null`（未校正時は `f0_p85` のみで裏声と断定しない）。
- **`tail` 区間とノート本体**: 連続ノート（Solo 時は連続有声区間）`>= 25` フレーム（250ms）の末尾 `tail_frames = max(1, round(min(150.0, 0.25 * dur_ms) / 10.0))` フレームを `tail`、それより前の `[start_frame, end_frame - tail_frames)` をノート本体とする。
- **`solo_metrics`**:
  - `voiced_duration_ms`: `user` 有声フレーム数 × `10L`
  - `pitch_stability_score`: 定常部（しゃくり・ビブラート除外の連続有声ノート）のフレーム対中央値偏差 `MAD_cent` から `clamp(100.0 - 2.0 * MAD_cent, 0.0, 100.0)`（該当定常部 0 件時は `0.0`）
  - `dynamics_range_db`: 有声かつ `!FLAG_CLIPPED && !FLAG_DISCONTINUITY` フレームの `rms_dbfs` について `p95 - p10`（有効フレーム `< 2` 時は `0.0`）
  - `snr_db`: `voiced_rms_median_dbfs - noise_floor_dbfs`
- **`karaoke_metrics`（`Present` 時のみ）**:
  - `pitch_match_pct`: ユーザー有声 F0 の 250ms 移動中央値ビブラート中心線（`user_f0_aligned`）と、補正済み `ref` ターゲット（`guide_note.median_midi_f32 - tuning_offset_cent / 100.0`、ガイドノート外は `ref_f0 - tuning_offset_cent / 100.0`）との差が `abs(user_center_aligned - ref_target_aligned) * 100.0 <= 35.0` を満たすフレーム比率（`0.0..100.0`、評価分母 `0` 時は `0.0`）。

### 4.3 `baseline_source` 解決規則と安全ルール不変条件

1. **`"calibrated"`**: 有効な `CalibrationProfileDto`（`chest_baseline != null`）あり。`hnr_median_db`, `cpp_median_db`, `rms_median_dbfs` は `chest_baseline`（裏声域で `falsetto_baseline != null` なら `falsetto_baseline`）を使用。
2. **`"auto_inferred"`**: 校正なしだが、当該テイクの中音域定常母音（`f0_p25..f0_p60`, `!FLAG_CLIPPED && !FLAG_DISCONTINUITY`, `>= 100` フレーム）から暫定ベースライン（`hnr`, `cpp`, `rms`, `singer_core`, `centroid`）を自動推定可能。
   - **通常 `delta_*` ルール（`PRO_CORE_MUDDY` 等）**: `priority_issues` から `timbre_options` へ降格（対応する 2 択 `message_key` へ切替）。
   - **発声安全ルール（`VOC_STRAIN_HIGH`, `VOC_FALSETTO_PUSH`）**: **`priority_issues` のまま維持（降格・抑止禁止）**。ただし偽陽性防止のため厳格 AND 条件（§5.1 参照）を適用する。
3. **`"fallback"`**: 暫定推定も不可（中音域定常母音 `< 100` フレーム）。
   - 通常 `delta_*` ルール（`PRO_CORE_MUDDY`, `VOC_FALSETTO_AIRY`, `OPT_HUSKY_TIMBRE`, `OPT_CENTROID_LIFT`）は抑止。
   - 発声安全ルール（`VOC_STRAIN_HIGH`, `VOC_FALSETTO_PUSH`）は **`priority_issues` のまま絶対条件のみで評価**（`VOC_STRAIN_HIGH`: `(jitter_pct > 3.5 || shimmer_pct > 7.0) && mad_cent > 45.0`、`VOC_FALSETTO_PUSH`: `mad_cent > 45.0 && has_dropout`）。

## 5. 3 区分診断ルールカタログ（全 16 ルール・強制ノルマ禁止）

### 5.1 区分 1: `priority_issues`（土台直結・初回上限 3 件）

| `rule_id` | Tier / Pri | Scope | `ref` | `safety` | 発火条件（厳密括弧付け・`PHRASE` は反復ゲート適用） |
| :--- | :---: | :---: | :---: | :---: | :--- |
| `VOC_STRAIN_HIGH` | 1 / 98 | PHRASE | false | **true** | 高音域（`>= f0_p75` かつ裏声校正域を除外: `VOC_FALSETTO_PUSH` と排他）。<br>・`calibrated`: `(jitter_pct > 3.5 || (!SYS_AGC_SUSPECTED && shimmer_pct > 7.0)) && (cpp_db < chest_cpp_baseline - 2.5 || mad_cent > 45.0)`<br>・`auto_inferred`/`fallback`: `(jitter_pct > 3.5 || (!SYS_AGC_SUSPECTED && shimmer_pct > 7.0)) && (mad_cent > 45.0)`（AND 厳格化）。<br>**交差抑止**: 副次の `PIT_HIGH_FLAT` / `PIT_HIGH_SHARP` / `OPT_CENTROID_LIFT` を抑止し `suppressed_notes` 記録。休憩ガイド必須。 |
| `VOC_FALSETTO_PUSH` | 1 / 95 | PHRASE | false | **true** | `h1_h2_db` 不使用。<br>・`falsetto_baseline != null`: 裏声域（`>= falsetto.f0_p10_midi`）で `(cpp_db < falsetto.cpp_median_db - 3.0) && (mad_cent > 45.0 || has_dropout)`。<br>・`falsetto_baseline == null`: 高音域（`>= f0_p85`）で `(mad_cent > 45.0) && has_dropout` のみ発火（地声/ミックスのベルト誤爆防止）。<br>**交差抑止**: 同領域の `PIT_HIGH_FLAT` / `PIT_HIGH_SHARP` を抑止。休憩ガイド必須。 |
| `PIT_LANDING_UNSTABLE` | 1 / 88 | PHRASE | false | false | ノート開始 100ms（確定 `scoop_spans` 除外）の偏差が `abs(err_cent) > 40.0`（Karaoke は補正済 `ref` 基準、Solo はノート本体安定部中央値基準）。 |
| `RHY_HIGH_VARIANCE` | 1 / 86 | SONG | true | false | `!rhythm_lag_saturated && valid_rhythm_phrases >= 2` 下で `rhythm_error_sd_ms >= 45.0`（高分散のみ課題化）。 |
| `PIT_HIGH_FLAT` | 1 / 85 | PHRASE | true | false | 高音域ノートの中央値誤差が `<= -35.0 cent`（`VOC_STRAIN_HIGH` / `VOC_FALSETTO_PUSH` 発火時は抑止）。 |
| `PIT_TAIL_DROP` | 1 / 84 | PHRASE | false | false | `tail` 区間（`>= 250ms` ノート/有声末尾）の中央値がノート本体（`tail` 除外）中央値より `-150.0 < tail_delta_cent <= -35.0`（`-150.0` 未満の滑らかな意図的フォールオフは除外）。Karaoke 時は原曲側 `ref_tail_delta_cent > -25.0` を追加要求。 |
| `PIT_HIGH_SHARP` | 1 / 82 | PHRASE | true | false | 高音域ノートの中央値誤差が `>= +35.0 cent`（`VOC_STRAIN_HIGH` / `VOC_FALSETTO_PUSH` 発火時は抑止）。 |
| `VOC_FALSETTO_AIRY` | 2 / 78 | PHRASE | false | false | 破綻/力みなし。裏声域で `hnr_db < baseline_hnr - 4.0` かつ音量が中音域比 `-8.0 dB` 未満（Karaoke で原曲自体が `-6.0 dB` 以上落ちているウィスパー箇所は除外）。**`falsetto_baseline == null` または `pitch_stability_score >= 75.0` のときは `timbre_options`（`timbre.falsetto_airy_opt`）へ降格**。 |
| `DYN_FLAT_CONTRAST` | 2 / 72 | SONG | false | false | `dynamics_range_db < 6.0`（`is_song_wide = true`）。 |
| `PRO_CORE_MUDDY` | 2 / 70 | PHRASE | false | false | 2.5–4kHz の芯 `singer_core_ratio_db` が基準（中音域定常母音中央値 `mid_core_median_db`）比 `< -4.0 dB` かつ絶対値 `< -14.0 dB`（`calibrated` 時のみ `priority`、`auto_inferred` 時は `timbre_options` の `timbre.core_soft` へ降格、`fallback` 時は抑止）。 |

### 5.2 区分 2: `timbre_options`（声質・グルーヴ個性・初回上限 2 件・2 択必須）

| `rule_id` | Tier / Pri | Scope | `ref` | 発火条件（個性を欠点扱いせず「そのまま残す / 任意で調整する」2 択を提示） |
| :--- | :---: | :---: | :---: | :--- |
| `OPT_GROOVE_LAIDBACK` | 3 / 45 | SONG | true | `!rhythm_lag_saturated && valid_rhythm_phrases >= 2` 下で `rhythm_error_mean_ms in [+25.0, +85.0]` かつ `rhythm_error_sd_ms < 25.0`。 |
| `OPT_GROOVE_AHEAD` | 3 / 44 | SONG | true | `!rhythm_lag_saturated && valid_rhythm_phrases >= 2` 下で `rhythm_error_mean_ms in [-85.0, -25.0]` かつ `rhythm_error_sd_ms < 25.0`。 |
| `OPT_HUSKY_TIMBRE` | 3 / 40 | SONG | false | `baseline_source != "fallback"` 下で `pitch_stability_score >= 75.0` かつ中音域定常部の `hnr_db - baseline_hnr in [-6.0, -2.0]`（閉区間、安定したハスキー声質。`VOC_FALSETTO_AIRY` とは中音域 vs 裏声域で分離）。 |
| `OPT_CENTROID_LIFT` | 3 / 38 | PHRASE | false | `baseline_source != "fallback"` かつ `VOC_STRAIN_HIGH` 非発火下で、高音/サビ区間の `spectral_centroid_hz >= mid_centroid_median_hz + 300.0`（かつ絶対値 `>= 2200.0 Hz`）。 |

### 5.3 区分 3: `expression_advice`（任意・加点対象外・初回上限 2 件）

- **一意抑止式（初回上限 3 件切り詰め前の全発火ルール集合 `all_fired_rules` で評価）**:
  - `suppress = (ref is ReferenceData.Absent) || (tier0_warnings.any { it in {SYS_HIGH_NOISE, SYS_BT_MIC, SYS_AGC_SUSPECTED, SYS_CLIP_WARN, SYS_DISCONTINUITY_WARN} }) || (all_fired_rules.any { it.isVocalSafetyLoad })`
- **高速対応付け（2 ポインタ走査 `O(M + K)` + `voicedPrefixSum` `O(1)`）**:
  - 原曲の `[takeStartFrame, takeStartFrame + alignedLen)` 内に収まる高信頼ノート（`HIGH_CONF_NUANCE_ELIGIBLE`）配列と `ref_vibrato_spans` / `ref_scoop_spans`（`takeStartFrame` 減算でユーザー相対座標へ整合）および `user_vibrato_spans` / `user_scoop_spans`（すべて `start_frame` 昇順）を **2 ポインタ走査（ネストループ禁止）** で突合する。
  - 原曲ノート `[s, e)` に対するユーザー有声重なり率 `(voicedPrefixSum[e] - voicedPrefixSum[s]).toDouble() / (e - s) >= 0.50` かつ当該ノート上のユーザー中央値ピッチ誤差 `abs(err_cent) <= 50.0` の箇所のみ対象とする。

| `rule_id` | Tier / Pri | 発火条件（スコア・`priority_issues` 順序への関与ゼロ） |
| :--- | :---: | :--- |
| `ADV_REF_VIBRATO` | 4 / 20 | 原曲ノートに `ref_vibrato_spans` があり、ユーザー側に重複する `user_vibrato_spans` がない（ストレート歌唱）。`source_span` に原曲スパン時刻を記録。 |
| `ADV_REF_SCOOP` | 4 / 18 | 原曲ノートに `ref_scoop_spans` があり、ユーザー側に重複する `user_scoop_spans` がない。`source_span` に原曲スパン時刻を記録。 |

### 5.4 `Tier-0` 警告 × ルール単一抑止マトリクス（`suppressedByWarnings` SSOT）

| 対象ルール群 | `SYS_HIGH_NOISE` | `SYS_AGC_SUSPECTED` | `SYS_HPF_SUSPECTED` | `SYS_BT_MIC` | `SYS_CLIP_WARN` / `SYS_DISCONTINUITY_WARN` |
| :--- | :---: | :---: | :---: | :---: | :---: |
| `VOC_STRAIN_HIGH` | 継続（安全優先） | `shimmer` のみ無効 | 継続 | 継続 | 継続 |
| `VOC_FALSETTO_PUSH` | 継続（安全優先） | 継続（`cpp`+`MAD`） | 継続 | 継続 | 継続 |
| `PIT_LANDING_UNSTABLE`, `PIT_HIGH_FLAT`, `PIT_TAIL_DROP`, `PIT_HIGH_SHARP` | 継続 | 継続 | 継続 | 継続 | 継続 |
| `RHY_HIGH_VARIANCE`, `OPT_GROOVE_LAIDBACK`, `OPT_GROOVE_AHEAD` | 継続 | 継続 | 継続 | **抑止** | 継続 |
| `VOC_FALSETTO_AIRY` | **抑止** | **抑止** | **抑止** | **抑止** | 継続 |
| `DYN_FLAT_CONTRAST` | **抑止** | **抑止** | 継続 | **抑止** | 継続 |
| `PRO_CORE_MUDDY`, `OPT_CENTROID_LIFT` | **抑止** | 継続 | **抑止** | **抑止** | 継続 |
| `OPT_HUSKY_TIMBRE` | **抑止** | 継続 | **抑止** | **抑止** | 継続 |
| `ADV_REF_VIBRATO`, `ADV_REF_SCOOP` | **抑止** | **抑止** | 継続 | **抑止** | **抑止** |

## 6. `DiagnosisEngine.diagnose()` 厳格 10 ステップ実行パイプライン

1. **Tier-0 ガード（1〜6）**: `reject` 到達時は即座に §2 規定の固定空 DTO を返却。
2. **楽曲比較アライメント**: `Present` 時のみ `octave_shift`（MSE 判定）と `rhythm_cross_corr` を算出。
3. **固定パス `PhraseStats` & `baseline_source` 解決**: ヒストグラム + `voicedPrefixSum` + `W=25` 移動中央値 + `solo_metrics` / `karaoke_metrics` を構築。
4. **全ルール生評価**: `suppressedByWarnings` と `requiresRef` に該当しない全ルールを実行（`baseline_source` 降格時の区分・`message_key` 切替を含む）。
5. **対称反復ゲート（`PHRASE` ルールのみ）**: `eligible_phrases > 0 && matched_phrases >= 2 && matched_phrases.toDouble() / eligible_phrases.toDouble() >= 0.40` を満たさない `PHRASE` ルールを除外（`SONG_WIDE` ルールおよび `expression_advice` は対象外）。
6. **曲全体昇格（`PHRASE` ルールのみ）**: `matched_phrases.toDouble() / eligible_phrases.toDouble() >= 0.60` のとき `is_song_wide = true`, `start_ms = 0`, `end_ms = total_duration_ms` へ統合昇格。
7. **発声安全ルール交差抑止**: `VOC_STRAIN_HIGH` 発火時は `PIT_HIGH_FLAT`, `PIT_HIGH_SHARP`, `OPT_CENTROID_LIFT` を、`VOC_FALSETTO_PUSH` 発火時は同領域 `PIT_HIGH_FLAT`, `PIT_HIGH_SHARP` を除外し、`suppressed_notes` へ記録（`suppressed_notes` は `compareBy({ it.ruleId }, { it.messageKey })` で決定性ソート）。
8. **`all_fired_rules` 確定 & `expression_advice` 一意抑止**: ステップ 7 完了後の全残存ルール集合（初回表示切り詰め前）を `all_fired_rules` として §5.3 の抑止式を評価。`suppress == true` なら `expression_advice = []`。
9. **1,500ms ピン重複排除（`O(F log F)`）**: `is_song_wide == false` の所見を `(ruleId, startMs)` 昇順ソートし、同一 `ruleId` で直前統合済みアンカーの `startMs` との差が `<= 1,500 ms` の隣接所見を 1 件に統合（`end_ms = max(a.end_ms, b.end_ms)`、代表は `severityScore` 最大、同値時は早い `start_ms` を採用）。
10. **決定性ソート & JSON 上限整形**:
    - `priority_issues` / `timbre_options`: `compareBy<RuleFinding>({ it.tier }, { -it.priority }, { it.ruleId }, { it.startMs })`
    - `expression_advice`: `compareBy<ExpressionAdviceDto>({ it.tier }, { -it.priority }, { it.ruleId }, { it.sourceSpan.startMs })`
    - 各区分の上限は JSON 保持最大 10 件、UI 初回表示は `priority_issues <= 3`, `timbre_options <= 2`, `expression_advice <= 2`（残りは展開）。

## 7. `message_key` 日本語コピー辞書 & `params` 1:1 契約表（ゼロ絵文字・ゼロお世辞・観測事実ベース）

全 `ParamValue.Num` は小数点以下 1 桁丸め（`HALF_UP`、`duration_sec` 等秒数は小数 2 桁）、符号規約は「正 = 高い/遅い/増加、負 = 低い/早い/低下」に統一し、`DD-1` §5.1 と 1:1 一致させる。正値への `+` 符号付与は `MessageKeyResolver`（`DD-6` §6）が一元制御するため、テンプレート側へ `+` を直書きしない（`++` 重複防止）。

| `message_key` | 区分 | `params` 契約（キー: `ParamValue` 型 / 算出式） | 日本語コピーテンプレート |
| :--- | :---: | :--- | :--- |
| `issue.voc_strain_high` | priority | `note_name`: `Str`（代表 MIDI 音名）, `stability_drop_pct`: `Num`（`clamp((mad_cent - 20.0) / 0.8, 0.0, 100.0)`） | 高音域（`{note_name}` 付近）で波形揺らぎとピッチ不安定（`{stability_drop_pct}%`）を観測。喉に痛みや嗄れがある場合は休憩を優先してください。 |
| `issue.voc_falsetto_push` | priority | `note_name`: `Str`, `duration_sec`: `Num`（該当不安定区間の合計秒数、小数 2 桁） | 裏声域（`{note_name}` 付近）で倍音明瞭度の低下と不安定化を観測（`{duration_sec}秒`）。喉に違和感がある場合は無理をせず休憩してください。 |
| `issue.pit_landing_unstable` | priority | `error_cent`: `Num`（絶対値平均）, `phrase_count`: `IntVal` | 音の入り（アタック 100ms）で目標から平均 `{error_cent} cent` のズレを `{phrase_count}箇所` で観測。 |
| `issue.rhy_high_variance` | priority | `rhythm_sd_ms`: `Num`（`rhythm_error_sd_ms`） | 母音核のリズムばらつきが大きめ（標準偏差 `{rhythm_sd_ms} ms`）。拍の着地点を一定に揃えると安定します。 |
| `issue.pit_high_flat` | priority | `note_name`: `Str`, `median_error_cent`: `Num`（負値）, `phrase_count`: `IntVal` | 高音域（`{note_name}` 付近）で音程が平均 `{median_error_cent} cent` 低めになる傾向を `{phrase_count}箇所` で観測。 |
| `issue.pit_tail_drop` | priority | `tail_ms`: `IntVal`（代表 `tail_frames * 10`）, `drop_cent`: `Num`（負値）, `phrase_count`: `IntVal` | 語尾（末尾 `{tail_ms} ms`）で平均 `{drop_cent} cent` の音程低下を `{phrase_count}箇所` で観測。 |
| `issue.pit_high_sharp` | priority | `note_name`: `Str`, `median_error_cent`: `Num`（正値）, `phrase_count`: `IntVal` | 高音域（`{note_name}` 付近）で音程が平均 `{median_error_cent} cent` 高めになる傾向を `{phrase_count}箇所` で観測。 |
| `issue.voc_falsetto_airy` | priority | `rms_delta_db`: `Num`（負値） | 裏声域で息成分が増え音量が中音域比 `{rms_delta_db} dB` 低下しています。 |
| `issue.dyn_flat_contrast` | priority | `dynamics_range_db`: `Num` | 曲全体の強弱幅が `{dynamics_range_db} dB` と平坦です。サビと A メロの音圧差をつけると輪郭が出ます。 |
| `issue.pro_core_muddy` | priority | `core_delta_db`: `Num`（負値） | 2.5–4kHz の声の芯が基準比 `{core_delta_db} dB` 低下しています。 |
| `timbre.groove_laidback` | timbre | `rhythm_mean_ms`: `Num`（正値）, `rhythm_sd_ms`: `Num` | 平均 `{rhythm_mean_ms} ms` で一貫した後ノリ（ばらつき `{rhythm_sd_ms} ms`）。個性としてそのまま残すか、任意でオンビート寄りへ調整できます。 |
| `timbre.groove_ahead` | timbre | `rhythm_mean_ms`: `Num`（負値）, `rhythm_sd_ms`: `Num` | 平均 `{rhythm_mean_ms} ms` で一貫した前ノリ（ばらつき `{rhythm_sd_ms} ms`）。個性としてそのまま残すか、任意でオンビート寄りへ調整できます。 |
| `timbre.husky_stable` | timbre | `stability_score`: `Num`, `hnr_delta_db`: `Num`（負値） | 音程安定（`{stability_score}`）を保ったままハスキー寄りの倍音構成（基準比 `{hnr_delta_db} dB`）です。声質として残すか、任意でクリア寄りに調整できます。 |
| `timbre.centroid_lift` | timbre | `centroid_delta_hz`: `Num`（正値） | 明るめの声色傾向（重心 `{centroid_delta_hz} Hz`）です。個性として残すか、任意で落ち着いた響きへ調整できます。 |
| `timbre.core_soft` | timbre | `core_delta_db`: `Num`（負値） | 2.5–4kHz 帯が柔らかめの響き（基準比 `{core_delta_db} dB`）です。柔らかな声質として残すか、任意で芯を強める調整ができます。 |
| `timbre.falsetto_airy_opt` | timbre | `rms_delta_db`: `Num`（負値） | 高音・裏声域が息混じりの柔らかな響き（中音域比 `{rms_delta_db} dB`）です。繊細な表現として残すか、任意で輪郭を強められます。 |
| `advice.ref_vibrato_tail` | advice | `note_name`: `Str`, `ref_rate_hz`: `Num`, `ref_extent_cent`: `Num` | 任意ヒント（加点対象外）: 原曲は `{note_name}` 付近でビブラート（`{ref_rate_hz} Hz / ±{ref_extent_cent} cent`）を使用。真似したい場合は語尾から試せます。 |
| `advice.ref_scoop_onset` | advice | `note_name`: `Str`, `ref_depth_cent`: `Num`（正値） | 任意ヒント（加点対象外）: 原曲は `{note_name}` の入りでしゃくり（`{ref_depth_cent} cent`）を使用。ストレートでも問題なく、ニュアンスを寄せたい時だけ試せます。 |
| `suppress.strain_root_cause` | suppress | `primary_rule_id`: `Str` | 高音域の発声不安定（`{primary_rule_id}`）が一次要因のため、副次の音程/声色所見を統合しました。 |

## 8. `:core-domain:test` 検証スイート（全 10 テストクラス）

1. `Tier0GuardTest`: 評価順 1〜6 の境界値（`0.0099` vs `0.01`, `2400` vs `9600` samples, `discontinuity / voiced_samples > 0.05` 浮動小数点除算, `499ms` vs `500ms`, `14.9dB` vs `15.0dB`, `reject` 時固定空 DTO, 警告重複排除）。
2. `CrossTrackAlignmentTest`: `octave_shift`（`+12/-12 st` 原点周り MSE `< 0.85` 認定、両側 `tuning_offset_cent` 相殺、`±50 cent` 非バイアス）と `rhythm_cross_corr`（符号検証、分母ゼロ回避、`±25 lags` 飽和、放物線補間、`n < 2` 防御）。
3. `RuleCatalogAndSuppressionTest`: 全 16 ルールの発火/非発火、`VOC_STRAIN_HIGH` 交差抑止（`PIT_HIGH_FLAT`/`PIT_HIGH_SHARP`/`OPT_CENTROID_LIFT`）、`VOC_FALSETTO_PUSH` 発火時の `expression_advice = []` 強制抑止（4 件目発火含む）、`falsetto_baseline == null` 時の地声ベルト非誤爆、`PIT_TAIL_DROP` の意図的フォールオフ（`< -150 cent`）除外、`baseline_source` 降格と安全ルール非降格。
4. `ExpressionAdviceNonInterferenceTest`: `expression_advice` の有無で `solo_metrics` / `karaoke_metrics` / `priority_issues` の順序と内容が一切変化しないことを検証。
5. `AggregationAndDedupTest`: 対称反復ゲート（`>= 2 && >= 40%`）、曲全体昇格（`>= 60%`）、1,500ms アンカー重複排除、`severityScore` 優先・同値時早い `start_ms` の検証。
6. `DeterminismShuffleTest`: ルール登録順 100 通りシャッフルで `DiagnosisSummaryDto` JSON がビット完全一致。
7. `ContractFixturesRoundTripTest`: `contracts/v1/fixtures/*.json` 全件の `ignoreUnknownKeys = false` round-trip と `NaN`/`Inf` 拒否。
8. `RefFeaturesBinaryParserTest`: `contracts/v1/golden/ref_features_v2.bin` 完全一致とネガティブ破損バイナリ拒否。
9. `MessageKeyParamsContractTest`: 全 19 `message_key` のテンプレートプレースホルダと出力 `params` キー・型が 1:1 完全一致することを検証。
10. `PerformanceBudgetTest`: 30,000 フレーム `< 15ms`、60,000 フレーム `< 25ms`（デスクトップ JVM CI ゲート）のベンチマーク回帰検証。
