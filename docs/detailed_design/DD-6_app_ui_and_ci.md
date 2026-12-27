# DD-6: `app` 全画面 `UiState`/`UiEvent`・NavGraph・60–120fps Canvas・7 種 16:9 図解・Lint/Roborazzi CI 詳細設計

Target Repository Path: `docs/detailed_design/DD-6_app_ui_and_ci.md`
Version: `1.1.0` (Frozen — Cross-Block 5-Panel Audited; Based on `docs/BASIC_DESIGN.md` v1.1.1, `docs/DESIGN.md` v1.1.2, `DD-1`..`DD-5` v1.1.0)

## 1. デザインシステム実装 (`MiswolfTheme`)・Edge-to-Edge・アクセシビリティ規約

- **トークン正本 (`docs/DESIGN.md` v1.1.2 完全準拠)**:
  - `MiswolfColors`, `MiswolfTypography`（システム標準サンセリフのみ、OFL フォント同梱禁止、`metric = 40sp` に `fontFeatureSettings = "tnum"`・`maxLines = 1`、`nav = 11sp` に `maxLines = 1`、`lyric = 20sp`、その他見出しは `maxLines = 2` + `TextOverflow.Ellipsis`）、`MiswolfSpacing`（`screenMargin = 22.dp`, `sectionGap = 28.dp`, `topBreathingMain = 12.dp`, `topBreathingSub = 8.dp`）、`MiswolfRadius`（`16.dp / 12.dp / 999.dp`）、`MiswolfHeights`（`56.dp / 48.dp / 72.dp`, `touchTargetMin = 48.dp`）、アイコン（`Material Symbols Rounded` 個別 VectorDrawable XML のみ、`20/22/24dp`）を `CompositionLocal` で提供する。
- **Android 15 Edge-to-Edge（上下インセット & 二重パディング防止）**:
  - `ComponentActivity.enableEdgeToEdge()` を必須とし、境界線付きヘッダーバーを禁止する。
  - ルート `Scaffold` は `contentWindowInsets = WindowInsets(0, 0, 0, 0)` を明示して二重余白を防ぐ。
  - **上部・左右**: 全画面共通ラッパーに `WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)` を適用し、メインタブは `topBreathingMain (12dp)`、集中画面は `topBreathingSub (8dp)` を加算する。
  - **下部**: 最下部コンポーネント（常設 3 タブボトムバー、`HomeRoute` 下端 CTA、`SingRoute` 下部片手操作ドック、`SeparationMiniBar`）の背景を最下端まで引き延ばした内側に `Modifier.navigationBarsPadding()`（入力時は `imePadding()` 併用）を適用し、3 ボタンナビ（`48dp`）とジェスチャーナビの双方で干渉ゼロを保証する。
  - **モーダル・シート**: `ModalBottomSheet` / `CalibrationModal` / `SettingsSheet` は別ウィンドウ描画のため、`contentWindowInsets = { WindowInsets.safeDrawing }` と内部 `verticalScroll` を必須化する。
- **アクセシビリティ & `360dp × fontScale 1.3x` 耐性**:
  - 全操作要素に `48dp × 48dp` 以上のタップ領域と、`Role`・`selected`/`toggleableState`・`stateDescription`・セクション見出し `heading()` を必須化する。
  - `SingRoute` 録音中は高頻度数値を読み上げず、重要警告（クリップ/BT/熱制限）のみ `LiveRegionMode.Polite` で通知する。
  - `HomeRoute` の `metric (40sp)` 2 分割帯は `fontScale >= 1.25f` 時（または幅不足時）に `TextAutoSize` 縮小または 1 列縦積みへ自動切替する。コンテナネストは最大 1 階層（カード内カード禁止）。

## 2. Navigation Graph（Plan B）・バックスタック・`SavedStateHandle` 契約

Type-Safe Navigation Compose（`@Serializable`）を採用し、`@Serializable enum class SingMode { SOLO, KARAOKE }` で型安全を保証する。

| ルート / コンポーネント | ボトムバー | 引数・不変条件 / 役割 |
| :--- | :---: | :--- |
| `HomeRoute` | 表示 | `miswolf (30sp)`＋設定アイコン、前回結果サマリー帯、すぐ歌うフラットリスト、`56dp` 主 CTA「伴奏なしで今すぐ計測」 |
| `KaraokeRoute` | 表示 | `+ 曲を追加`（SAF・最大 10 分）、曲リスト（`LazyColumn(key, contentType)`、1:1 `cover.webp` 256x256 / フラット幾何フォールバック） |
| `GrowthRoute` | 表示 | `take_summary.json` ベース推移グラフ・過去テイク一覧（PCM 退避済みも安全閲覧） |
| `SingRoute` | **非表示** | `mode: SingMode`, `songId: String? = null`, `focusRuleId: String? = null`, `loopStartMs: Long? = null`, `loopEndMs: Long? = null`, `octaveShift: Int = 0`（`{-2..+2}`、前回テイク継承または Sing 内手動切替）。`init` で `KARAOKE => songId != null`、`SOLO => songId == null`、`octaveShift in -2..2`、および `loopStartMs`/`loopEndMs` の対指定＋`0 <= start < end` を検証。 |
| `DiagnosisRoute` | **非表示** | `takeId: String`, `mode: SingMode`, `songId: String? = null` |
| `CalibrationModal` | モーダル | 4 フェーズ校正（Phase 1 無音 1s → Phase 2 遅延計測/手動スライダー → 任意 Phase 3 地声 3s → 任意 Phase 4 裏声 3s） |
| `SettingsSheet` | シート | モデル選択（`umxhq` / 6GB+ `htdemucs`）、キャッシュ上限（512 MiB / 1 GiB）、一時ファイル削除 vs 分離済み音源削除の分離操作 |
| `CorrectionDetailSheet` | Half/Peek | 標準 `ModalBottomSheet(skipPartiallyExpanded = false)`（50% 高さ）。声帯安全ガイド・次に試す 1 アクション・`この課題で再試行` CTA を 50% 折れ目より上へ配置。シート `Hidden` 時に A/B ループ再生を確実停止。 |
| `SeparationMiniBar` | 常駐バー | 分離実行中・一時停止中・熱待機中のみ表示（進捗 `%`・一時停止/再開・キャンセル、`ThermalLevel.SEVERE` 時は再開無効化） |

- **バックスタック & 双方向リトライ規約**:
  - `SingRoute` → 録音停止で `DiagnosisRoute` へ遷移する際は `popUpTo<SingRoute> { inclusive = true }; launchSingleTop = true` を必須とし、`SingRoute` をスタックに残さない。
  - `DiagnosisRoute`（`CorrectionDetailSheet`）→「この課題で再試行」で `SingRoute` へ遷移する際は `popUpTo<DiagnosisRoute> { inclusive = true }` で旧 `Diagnosis` を確実に破棄する。
  - `SingRoute` で `isRecording == true` のまま戻る操作を受けた場合は `BackHandler` で抑止し、安全停止/破棄確認を行う。
- **`CorrectionDetailSheet` A/B ループ前後 1 秒境界クランプ**:
  - `loopStartMs = (finding.startMs - 1_000L).coerceAtLeast(0L)`、`loopEndMs = (finding.endMs + 1_000L).coerceAtMost(totalDurationMs)`（`totalDurationMs` はカラオケ時 `meta.json.duration_ms`、ソロ時 `recorded_samples / 48L`）。
  - `finding.isSongWide == true` または `loopEndMs <= loopStartMs` の場合は区間ループを無効化し、曲全体再試行（`loopStartMs = null, loopEndMs = null`）へフォールバックする。
- **プロセス死（`SavedStateHandle`）耐性**:
  - `SingViewModel`: `mode`, `songId`, `focusRuleId`, `abLoopRangeMs`, `showNuanceMarkers`, `currentPageIndex`, `activeTakeId` を保持（再起動時の中断テイク検出・安全回収）。未知の `focusRuleId` はバナー非表示へフォールバック。
  - `DiagnosisViewModel`: `takeId`, `mode`, `songId`, `selectedTab`, `mixPreset`, `lrSplit`, `expandedSections` を保持し、再起動時に `take_summary.json` 再読込＋`ActiveTakeLease` 再取得を行う。

## 3. 全画面 `UiState` / `UiEvent` / `UiEffect` 契約（UDF）

全 `ViewModel` は `StateFlow<UiState>` と、単一コンシューマ向けの **`Channel<UiEffect>(Channel.BUFFERED).receiveAsFlow()`**（`Dispatchers.Main.immediate` + `repeatOnLifecycle(STARTED)` で収集、サイレントドロップ防止）を公開する。

- **共通 Enum & Compare 重みマッピング（`DD-1` `nativeSetCompareMix` 準拠）**:
  - `DiagnosisTab { COMPARE, SCORE }`
  - `CompareMixPreset`: `REF_ONLY` (`ref=1.0f, user=0.0f, inst=0.7f`), `BALANCED` (`0.7f, 0.7f, 0.7f`), `USER_ONLY` (`0.0f, 1.0f, 0.7f`)
- **画面別 `UiState` / `UiEvent`**:
  - **`HomeUiState` / `HomeUiEvent`**: `lastTakeSummary`, `quickSingSongs`, `needsCalibration`, `separationBanner` ／ `ClickQuickStartSolo`, `ClickSong(songId)`, `ClickLastTake(takeId, mode, songId)`, `ClickOpenSettings`, `ClickOpenCalibration`, `MiniBarAction(action)`。
  - **`KaraokeUiState` / `KaraokeUiEvent`**: `songs`, `importError`, `separationBanner` ／ `ClickAddSong`, `OnSafUriSelected(uri)`, `DismissImportError`, `ClickSong(songId)`, `MiniBarAction(action)`。
  - **`GrowthUiState` / `GrowthUiEvent`**: `trendPoints`, `historyTakes`（`hasPcmAudio: Boolean`） ／ `SelectTake(takeId, mode, songId)`, `TogglePin(takeId)`, `RefreshHistory`。
  - **`SingUiState` / `SingUiEvent`**（高頻度フレーム値は絶対に含めない）: `mode`, `songTitle`, `isRecording`, `isBusyPausingSeparation`（`DD-5` §5 `BusyPausing` 表示）, `showNuanceMarkers`, `octaveShift`（`Int`, `{-2..+2}`）, `octaveShiftLabel`, `currentPageIndex`, `totalPages`, `currentLyricLine`, `abLoopRangeMs`, `btMicWarning`, `thermalWarning`, `audioError`（`Int?`, `DD-1` §4.2 `mw_status_t`）, `focusBannerRuleId` ／ `ToggleRecording`, `ClickStepBack`, `ToggleAbLoop`, `ClearAbLoop`, `ToggleNuanceMarkers`, `CycleOctaveShift`, `SelectPage(index)`, `ClickBack`, `ConfirmDiscardOnBack`, `DismissBtMicWarning`, `DismissAudioError`。
  - **`DiagnosisUiState` / `DiagnosisUiEvent`**（sealed interface）:
    - `LoadingSkeleton(takeId, mode)`: 録音停止タップでメインスレッドから**即座に遷移発行**（`< 16ms`）。`< 250ms` 遷移 SLA を厳守するため、カラオケ時は `SingRoute` 開始時に `ref_features.bin` を事前デコード済み `ExtractedFeaturesDto` としてキャッシュしておき（停止時のディスク読込・CRC32・単面 `DirectByteBuffer` 競合を排除）、`user.pcm` の `fsync` 完了待機は `ActiveTakeLease` 保護下のポスト `Ready` 非同期永続化へ分離する。
    - `RegeneratingRefFeatures(songId, progressPct)`: `DD-5` §7.4 オンデマンド再生成進捗＋キャンセル UI。
    - `Tier0Rejected(rejectReason, actionHint)`: 比較・リトライ抑止、再録音/校正導線のみ。
    - `Error(statusCode: Int, actionHint: String, canRetry: Boolean)`: `DD-1` §4.2 の全 `mw_status_t`（`-201..-205`, `-401`, `-402`, `-500` 等）をユーザー向け復旧導線へ写像する。
    - `Ready(summary, tier0Warnings, selectedTab, mixPreset, lrSplit, isPlaying, expandedSections, activeDetailFinding, hasUserPcm, hasSongAudio)`: `tier0_status == "warn"` 時は Notice バナー併記、初回表示上限 `3/2/2`（最大 10 件展開）、`timbre_options` 2 択 UI、`expression_advice` 任意バッジ。`hasUserPcm == false` 時は比較再生・波形描画を無効化するが、`hasSongAudio == true` なら「この課題で再試行」は有効維持する。**高頻度 `playheadMs` と `waveformBitmap` は `Ready` 外の独立ホルダー（Draw-phase 読取）へ分離**する。
  - **非同期エンジンイベントポーリング**: `SingViewModel` および `DiagnosisViewModel` は `STARTED` ライフサイクル中に `50–100ms` 周期コルーチンで `nativePollEngineEvent` をドレインし、`-202`（切断/BecomingNoisy）・`-203`（フォーカス喪失）・`-204`（ゼロ無音）・`-401`（I/O 失敗）を `audioError` / `DiagnosisUiState.Error` へ即時反映する。
    - `DiagnosisUiEvent`: `SelectTab`, `SelectMixPreset`, `ToggleLrSplit`, `TogglePlayPause`, `SeekTo(ms)`, `ToggleSection(category)`, `OpenFindingDetail`, `DismissFindingDetail`, `SelectTimbreChoice`, `ToggleAbLoopPlayback`, `RetryWithFocus`, `ClickRerecord`, `ClickOpenCalibration`, `CancelRegeneration`, `ClickBack`。
  - **`CalibrationUiState` / `CalibrationUiEvent`**: `currentPhase`, `phaseStatus`（`Idle`/`Running`/`Succeeded`/`LowSnrFallback`/`Skipped`/`Error(code)`）, `noiseFloorDbfs`, `floorClampRatio`, `latencyOffsetSamples`（`[-48000, +48000]`）, `chestBaseline`, `falsettoBaseline`, `isRouteInvalidated` ／ `StartPhase`, `SkipOptionalPhase`, `UpdateManualLatency`, `ApplyAndClose`, `Dismiss`。
  - **`SettingsUiState` / `SettingsUiEvent`**: `selectedModelId`, `isHtDemucsAvailable`, `cacheLimitMib`（`512`/`1024`）, `usedCacheBytes`, `tempFilesBytes`, `separatedAudioBytes`, `pendingDeleteTarget`（`TEMP_FILES`/`SEPARATED_AUDIO`）, `isDeleting` ／ `SelectModel`, `SelectCacheLimit`, `RequestDelete(target)`, `ConfirmDelete`, `DismissDelete`。
  - **`UiEffect`**: `NavigateTo(route)`, `NavigateBack`, `ShowSnackbar(message)`, `LaunchSafAudioPicker`, `ShowDiscardRecordingDialog`。
- **`ActiveTakeLease` ライフサイクル不変条件（`onCleared` 罠回避）**:
  - `SingRoute`（Karaoke）は `song_id`、`DiagnosisRoute` は固定順 `song_id` → `take_id` でリースを取得する。
  - `ViewModel.onCleared()` 時点では `viewModelScope` が既にキャンセル済みのため、`viewModelScope.launch` での解放を禁止し、**同期・冪等な `LeaseToken.close()`**（または `applicationScope.launch(Dispatchers.IO + NonCancellable)`）で確実に解放する。

## 4. 60–120fps ゼロアロケーション Sing Canvas・波形・カバー画像最適化

### 4.1 Sing Canvas Draw-Phase 駆動（Recomposition 0 回/秒）
- `SingCanvas` は低頻度 `SingUiState` を丸ごと受け取らず不変パラメータのみ受け取る独立 Composable とし、`SingCanvasFrameState`（JNI 用 `LongArray(2)`, `FloatArray(7)`、100fps タイムスロット基準の SoA 固定長リングバッファ `timesMs = LongArray(1024)`, `midiValues = FloatArray(1024)`, `flags = ByteArray(1024)`、作業用 `FloatArray(25)`、RLE スパン配列 `IntArray(400 * 3)`）を `remember` で 1 回のみ確保する。
- **フレームレート制御とライフサイクル**: `LaunchedEffect` は `repeatOnLifecycle(Lifecycle.State.STARTED)` 内で実行。`ThermalLevel.LIGHT` 以上時は API 35+ で `Modifier.requestedFrameRate(60f)`（`NORMAL` 復帰時は `0f` に戻す）、フォールバックとして `frameDeltaNanos < 14_000_000L`（90Hz/120Hz での 40fps 落ち回避マージン）で 60fps へペーシングする。
- **遅延補正 & 重複フレーム抑止（`DD-3` §3 正本一致）**:
  - `NativeBridge.nativePollRealtimeFrame`（lock-free triple buffer）を呼び、同一 `dspFrameSeq` の重複フレームはリングバッファ追記をスキップする。
  - 表示時刻は負値クランプ付きの `val displayFrame = maxOf(0L, mediaFramePos - maxOf(0L, latencyOffsetSamples) - 1504L)`（DSP 半窓 `1024` + 因果 3 フレーム中央値 `480`）を正本とする。
  - `drawTick: MutableLongState` のみ更新し、`DrawScope` 内でのみ読むことで Recomposition 0 回/秒を保証（テストで `SideEffect` カウント 0 を検証）。実機目標: FrameTime P99 `< 8.3ms` @120Hz / `< 16.6ms` @60Hz。

### 4.2 1 ページ型カラオケ音程モニター（4〜8 秒クランプ）・CVD 二重符号化
- **事前構築（ページ切替時・非 Draw パス）**:
  - ガイドバー最小幅 `drawW = maxOf(rawW, 6.dp.toPx())`、右端 `minOf(x + drawW, canvasW)` へクランプ。
  - 原曲 `ref_vibrato_spans`（1 周期あたり最大 2 `quadTo` の正弦波パス）と `ref_scoop_spans`（上昇弧パス）を事前確保 `Path` へ構築し、バー外側へオフセット配置（Unicode 記号文字リテラル描画禁止）。
- **一致判定（`DD-1` §1 / `DD-4` §4.2 正本式）**:
  - 事前確保 `FloatArray(25)` のインプレース挿入ソートで 100fps 有効有声（`>= 3` フレーム）の 250ms 移動中央値を算出し、`user_f0_aligned = user_center_midi - tuning_offset_cent / 100.0f + octave_shift * 12.0f` と `guide_note.median_midi_f32 - tuning_offset_cent / 100.0f` の差が `<= 35.0 cent` の区間を RLE 配列（上限 `MAX_RLE_SPANS = 400` クランプガード付き、超過時は末尾スパンへ安全結合）へ追記する（`~125ms` 遡及更新、先端ヘッド線は低遅延 `smoothedF0Midi` で追従）。
- **Draw パス（ゼロアロケーション）**:
  - 背景 `#101820` → ガイドバー（`#2B3E52` / `#6E8FAE`）→ RLE ゴールド塗り（`#FBBF24`、`startX > playheadX` で早期 `break` + 単一 `clipRect(0f, 0f, playheadX, h)`）。
  - 軌跡と CVD 二重符号化: 一致区間は白実線（`#FFFFFF`、`2.5dp`）＋ `#101820` 暗色縁取り（`+2dp`）。外れ区間は GPU テッセレーション回避のため事前確保セグメント描画（擬似破線）＋ガイドバー上下端に `>= 6dp` の上向き/下向き三角マーカー（`#F87171`）を付与。
  - ブレスキュー: 次フレーズまでの残り `remMs in 0..1200` かつギャップ `>= 500ms` のとき、`cueDur = gapMs.coerceIn(500L, 1200L)` で進行度を描画（`< 500ms` は非表示）。
- **Solo モード**: 正解バー・歌詞非表示、100fps 基準 600 スロット（6 秒）をリング表示。

### 4.3 Diagnosis 波形 `ImageBitmap` & `cover.webp` キャッシュ
- **波形 `ImageBitmap`**: バイナリ由来の `100fps rms_dbfs` `FloatArray`（JSON パース禁止）から `Dispatchers.Default` で `ImageBitmap(1024, 128, ARGB_8888)`（`512 KiB <= 2 MiB`）をバケット最大ピーク（`[-60f, 0f]` dBFS クランプ、非有限値は `0.0f`）で 1 回生成し、`DiagnosisViewModel.onCleared()` で参照破棄する（`< 25ms`）。
- **`cover.webp` 256×256**: 外部画像ライブラリを増やさず Android 標準 `ImageDecoder`（API 28+、`RGB_565` = `128 KiB`/枚）＋ `LruCache<String, ImageBitmap>(8 MiB)` ＋ `LaunchedEffect(songId)`（`Dispatchers.IO`、スクロールアウト自動キャンセル）で描画する。

## 5. 7 種 16:9 VectorDrawable 図解仕様（WCAG 1.4.11 非テキストコントラスト `>= 3.0:1`）

全 7 ファイルを `app/src/main/res/drawable/illus_*.xml`（`viewportWidth="320" viewportHeight="180"`, `< 25` パス/ファイル, ゼロ絵文字, TalkBack は本文と同義のため装飾 `contentDescription = null`）として配置する。
- **コントラスト保証**: 通常 6 種は暗色背景 `#101820`（`stage-bg`）上に `#FFFFFF` / `#FBBF24` / `#93C5FD` / `#F87171` / `#6E8FAE` を描画して全ストローク `>= 3.0:1` を満たす。声帯安全専用 `illus_vocal_rest.xml` は `DESIGN.md` §2 準拠で `#FEF3F2`（`alert-bg`）上に `#B42318`（`alert`, 6.05:1）と `#1C2B33`（`ink`）のみを使用する。

| リソース名 | 対応 `rule_id`（全 16 ルール 100% 網羅） | 視覚要素（16:9 図解） |
| :--- | :--- | :--- |
| `illus_vocal_rest.xml` | `VOC_STRAIN_HIGH`, `VOC_FALSETTO_PUSH` | 緊張ピーク波形から休息・呼気解放へ落ち着く曲線（`#B42318` on `#FEF3F2`） |
| `illus_pitch_landing.xml` | `PIT_LANDING_UNSTABLE` | ノート先頭 100ms 窓での目標バー着地軌跡（ブレ線 vs 安定着地線） |
| `illus_pitch_register.xml` | `PIT_HIGH_FLAT`, `PIT_HIGH_SHARP` | 高音域目標バーに対する上振れ/下振れ偏差と中心合わせのガイド線 |
| `illus_tail_sustain.xml` | `PIT_TAIL_DROP` | ロングトーン語尾 150ms までの水平維持ライン vs 語尾落ち曲線 |
| `illus_rhythm_pocket.xml` | `RHY_HIGH_VARIANCE`, `OPT_GROOVE_LAIDBACK`, `OPT_GROOVE_AHEAD` | 拍グリッドに対する不規則ばらつき vs 一定オフセット（ポケット）の対比 |
| `illus_dynamics_core.xml` | `DYN_FLAT_CONTRAST`, `PRO_CORE_MUDDY`, `VOC_FALSETTO_AIRY`, `OPT_HUSKY_TIMBRE`, `OPT_CENTROID_LIFT` | A メロ/サビの波高コントラストおよび 2.5–4kHz 芯のスペクトル輪郭図 |
| `illus_expression_nuance.xml` | `ADV_REF_VIBRATO`, `ADV_REF_SCOOP` | ストレート基準線と任意の原曲ビブラート波線・しゃくり上昇弧の対比図 |

## 6. 日本語 `message_key` リゾルバ (`MessageKeyResolver`)

- `DD-4` §7 定義の全 19 `message_key` を解決する。数値書式は **`BigDecimal.setScale(scale, RoundingMode.HALF_UP)` + `Locale.ROOT`**（通常 1 桁、`duration_sec` は 2 桁）で統一し、丸め後の `abs == 0.0` は `-0.0` を禁止して `0.0` へ正規化する。
- 符号重複（`++` / `+-`）を防ぐため、符号付き項目はリゾルバのフォーマット定義で一元制御し、テンプレート側の直書き `+` と二重にならないことをテストで強制する。
- 未知キー・欠落キー・`ParamValue` 型不一致・非有限値（`NaN`/`Inf`）時はクラッシュさせず安全な汎用フォールバック文言を返却して `DiagnosticRingLogger` へ記録する。

## 7. GitHub Actions CI ガードレール（並列 DAG・キャッシュ・全 7 ジョブ）

全ワークフローで `concurrency`（古い PR run 自動キャンセル）、`timeout-minutes`、`gradle/actions/setup-gradle` キャッシュ、`ccache` を必須とする。

| ジョブ名 | 実行内容（重複排除・並列化） | 合格条件（FAIL ゲート） |
| :--- | :--- | :--- |
| `native-ctest-matrix` | `strategy.matrix`: `[asan-ubsan, tsan, release-rt-zero-alloc]` の 3 並列 Linux CMake ビルド＋`ctest`（`DD-2` 12 テスト・`-ffp-contract=off` バイナリ再現性 + `DD-3` `MockAudioBackend`） | 全テスト PASS・サニタイザ警告 0・非サニタイザ RT ゼロアロケーション PASS |
| `jvm-unit-tests` | `:core-domain:test`（10 クラス）+ `:ml-separation:test`（3 クラス）+ `:app:testDebugUnitTest`（`CheckpointResumeTest`, `ExclusivityCoordinatorTest`, `ThermalGovernorHysteresisTest`, `ActiveTakeLeaseLruTest`, `RefFeaturesRegeneratorTest`, `MediaCodecDecoderGuardTest`, `FgsOnTimeoutTest`, `MessageKeyResolverTest`, `ViewModelLifecycleAndLeaseTest`, `SingCanvasZeroRecompositionTest`、Roborazzi タスクは別ソースセット/タグで除外し重複実行ゼロ） | 全テスト PASS・計算量/ゼロアロケーション不変条件 PASS（`PhraseStats < 25ms` はウォームアップ後中央値＋警告閾値でフレーク防止） |
| `static-lint-guardrails` | detekt + カスタム Android Lint（AST + `res/**/*.xml` 検査） | (1) 全 UI モジュールの生 `.dp`/`.sp`・`Dp(...)`・`TextUnit(...)`・`dimens.xml` 0 件（トークン定義・`0.dp`/`0.sp`・`Dp.Hairline`・`@Preview` 除外）<br>(2) Unicode 絵文字（`U+200D`, `U+20E3`, `U+2300..U+23FF`, `U+2600..U+27BF`, `U+2934..U+2935`, `U+2B00..U+2BFF`, `U+1F000..U+1FAFF`, `U+FE0F`、エスケープ展開済）0 件<br>(3) `config/lint/banned_flattery_words.txt` 照合 0 件<br>(4) `DrawScope` 内 `Paint`/`Path`/`PathEffect.`/`Brush.`/`Rect(` 新規生成 0 件（`drawWithCache` 初期化ブロック除外） |
| `build-release-apk` | リリース相当 APK（未署名または CI 検証署名、`arm64-v8a` + `x86_64`）を 1 回ビルドしてアーティファクト共有 | APK 生成成功 |
| `license-audit` | `needs: [build-release-apk]`。3 層分離検査: (a) `models/*/manifest.json`（`MIT`/`Apache-2.0` のみ）、(b) 配布 APK 同梱 `releaseRuntimeClasspath` + 共有 APK 内 `.so`（厳格 **`MIT` / `Apache-2.0` allowlist**、GPL/LGPL/AGPL/BSD-3-Clause/OFL 0 件）、(c) `THIRD_PARTY_NOTICES.md` 整合確認（ビルド/テスト専用ツールは配布外として分離） | 違反 0 件 |
| `elf-16kb-alignment` | `needs: [build-release-apk]`。共有リリース相当 APK の全 `.so` 検証 | 全 `.so` で `llvm-readelf -l` `PT_LOAD Align >= 0x4000`、`zipalign -c -P 16 -v 4`、`extractNativeLibs=false` PASS |
| `roborazzi-visual-regression` | `ubuntu-latest`（`fonts-noto-cjk` バージョン固定、ゴールデン生成を Linux CI に一本化）で Pixel 9a カットアウト＋3 ボタン `48dp` `WindowInsets` を注入し、全 5 画面 + `CorrectionDetailSheet`（安全ガイド/2択バリアント）+ `CalibrationModal` + `SettingsSheet` + `SeparationMiniBar` を `360dp` × `1.0x / 1.3x` で撮影 | `changeThreshold` 以内・テキスト見切れ 0・CVD 破線/三角マーカー視認性確認 |
