# M4-01 実機ハードニング検証チェックリスト

## 1. 対象デバイスマトリクス

| 区分 | OS / API | RAM / 構成 | オーディオ経路 | 備考 |
|---|---|---|---|---|
| 低容量端末 | Android 10 - 12 (API 29 - 31) | 4GB RAM / `arm64-v8a` | 有線 3.5mm / USB-C | `htdemucs` 無効・`umxhq` のみ選択可 |
| 標準〜上位端末 | Android 13 - 15 (API 33 - 35) | 6GB+ RAM / `arm64-v8a` | 有線 3.5mm / USB-C | `htdemucs` 利用可（モデル配置時）・`POST_NOTIFICATIONS` 確認 |
| ワイヤレス検証 | Android 12 - 15 (API 31 - 35) | 4GB+ RAM | Bluetooth A2DP / SCO (HFP) | BT マイク警告・ルート変更時の挙動確認 |
| 16KB ページ検証 | Android 15 (API 35) | 16KB ページサイズ端末 / エミュレータ | 任意 | `getconf PAGE_SIZE == 16384` での起動・分離・録音確認 |

---

## 2. 自動検証 (CI / VM) 済み項目

- `M401EndToEndHardeningTest`: コアフローの統合テスト（ソロ / カラオケ / 診断 / キャッシュ / 状態遷移）。
- `python3 scripts/ci/check_a11y_and_cvd.py`: `MiswolfTheme.kt` の `touchTargetMin >= 48.dp`、WCAG 2.1 AA コントラスト比（`inkMuted` on `surface` 含む）、Machado et al. (2009) severity=1.0 線形 RGB による 3 種色覚シミュレーション（Protanopia / Deuteranopia / Tritanopia）、全 7 種 `illus_*.xml` のパス数・viewport・sRGB アルファ合成後コントラスト静的検証。
- `python3 scripts/ci/check_static_guardrails.py`: 生 `.dp` / `.sp` 禁止・禁止文言・Unicode 絵文字ゼロ等の静的検証。
- `python3 scripts/ci/check_licenses.py`: MIT / Apache-2.0 準拠の 3 層ライセンス監査。
- `ctest` (`native-ctest-matrix`): `asan-ubsan`, `tsan`, `release-rt-zero-alloc` の 3 プロファイル。
- `elf-16kb-alignment`: R8 有効 + ABI 分割（`arm64-v8a` / `x86_64` / `universal`）全リリース APK の 16KB ELF アラインメントおよび `zipalign -P 16` 検証、`mapping.txt` アーカイブ。
- `MiswolfRoborazziTest`: `360dp` 幅での全 5 画面（Home / Karaoke / Growth / Sing / Diagnosis）、`CorrectionDetailSheet`（安全ガイド / 2択バリアント）、`CalibrationModal`、`SettingsSheet`（4GB RAM 制限注記含む）、`SeparationMiniBar`（進行中 / サーマル待機中）の `1.0x / 1.3x` ビジュアル回帰テスト。

---

## 3. 実機 E2E / サーマル / 耐久テスト手順・定量合否基準

### 3.1 ソロモード (Solo) とレイテンシ・キャリブレーション
1. ホームから「クイックスタート（ソロ）」をタップし、録音画面へ遷移する。
2. 15〜30 秒歌唱し、ピッチライン描画が途切れないことを確認する。
3. 停止後、診断画面にスコア・指標・音声再生が正しく表示されることを確認する。
4. キャリブレーションモーダルで有線イヤホン計測を 3 回連続実施し、オフセット再現性を確認する。

定量合否基準:
- 有線低レイテンシ経路（AAudio `LowLatency`）での往復レイテンシ: `<= 40 ms`（フォールバック経路でも `<= 150 ms`）。
- キャリブレーション連続 3 回計測のばらつき（最大値 - 最小値）: `<= 10 ms`（基準値 `±5 ms` 以内）。
- Bluetooth A2DP / HFP 切替時: オーディオフォーカス喪失・ルート変更検知により安全に停止または警告バナーが表示され、クラッシュおよびノイズ暴走が発生しないこと。

### 3.2 モデル導入・カラオケ + `.lrc` 同期
1. モデル未導入状態でカラオケ画面を開き、「モデルを読み込む」CTA から `model_manifest.json` + `.onnx` を取り込み、SHA-256 検証成功後に選択可能になること（改ざん `.onnx` は拒否され破損ファイルが残らないこと）を確認する。
2. カラオケ画面から音声ファイル（10 分以下）と同名 `.lrc` を取り込む。
3. 歌唱画面でガイドバー・歌詞ライン・ページ送りが音声進行と同期することを確認する。
4. AB ループ設定・解除およびオクターブシフト切替が破綻なく動作することを確認する。

定量合否基準:
- ガイドバー・歌詞表示と再生音声の視覚ズレ: `<= 50 ms`（キャリブレーション適用後）。
- 10 分超ファイルまたは 512 MiB 超ファイル投入時: 即時にエラー拒否され OOM / 無限待機にならないこと。

### 3.3 音源分離 FGS サーマル制御 (`adb`) とタイムアウト・通知権限
分離処理中に以下のコマンドで端末温度ステータスを疑似変更し、`ThermalGovernor` のクールダウン遷移・`SeparationMiniBar`・FGS の挙動を確認する。

`ThermalGovernor` のクールダウン仕様（定量合否基準）:
- `SEVERE -> MODERATE`: `60s`
- `MODERATE -> LIGHT`: `45s`（`SEVERE` からの計 `105s` で再開可能）
- `LIGHT -> NORMAL`: `45s`（`SEVERE` からの計 `150s`）
- `LIGHT` チャンク間クールダウン: `max(250ms, 前チャンク推論時間の 20%)`
- `MODERATE` / `SEVERE` 滞在中は再開ボタンが無効化され、強制再開できないこと。
- API 33+ で `POST_NOTIFICATIONS` を拒否しても FGS 分離自体がクラッシュ・ブロックせず進行すること。
- FGS 終了時（完了 / 停止 / `onTimeout`）に `PARTIAL_WAKE_LOCK` が確実に解放されること（`adb shell dumpsys power | grep miswolf` でリーク `0` 件）。

```bash
# MODERATE (2): 一時停止・再開ブロック表示の確認
adb shell cmd thermalservice override-status 2
adb shell dumpsys thermalservice

# SEVERE (3): 自動一時停止 & 「端末温度の低下待ち（再開できません）」表示・再開ボタン無効化を確認
adb shell cmd thermalservice override-status 3
adb shell dumpsys thermalservice

# LIGHT (1): 待機解除にはクールダウン（SEVERE -> MODERATE: 60s, MODERATE -> LIGHT: 45s = 計 105s）が必要
# クールダウン中に再度 override-status 3 を送るとタイマーがリセットされることを確認
adb shell cmd thermalservice override-status 1
adb shell dumpsys thermalservice

# NORMAL (0) へ復帰確認（LIGHT -> NORMAL: 45s、SEVERE からの計 150s）
adb shell cmd thermalservice override-status 0
adb shell dumpsys thermalservice

# WakeLock リーク確認（完了後に miswolf の PARTIAL_WAKE_LOCK が残っていないこと）
adb shell dumpsys power | grep -i miswolf || true

# テスト終了後は必ずリセット
adb shell cmd thermalservice reset
```

### 3.4 プロセス強制終了からのチェックポイント復帰
1. 音源分離を 30〜60% まで進めた状態でアプリプロセスを強制終了する。
   ```bash
   # デバッグビルド
   adb shell am crash com.miswolf.app

   # リリースビルド（手動再起動が必要）
   adb shell am force-stop com.miswolf.app
   ```
2. アプリを再起動し、一時ファイル・チェックポイントから破損なく再開または安全に再試行できることを確認する。

定量合否基準:
- 再開後の進捗が直前チェックポイント（5 チャンク / 30 秒間隔）以上から継続し、完了後の出力 PCM に境界クリックやファイルサイズ不整合が発生しないこと。

### 3.5 LRU キャッシュ退避と Growth 履歴の生存確認
1. 設定シートでキャッシュ上限を `512 MiB` に設定し、複数曲を取り込み・分離して上限を超過させる。
2. 退避対象の古いテイクについて、Growth 画面で以下を確認する:
   - ピン固定済み（`固定中`）のテイクが誤って退避されていないこと。
   - PCM 音声が退避されたテイクが「音声退避済み（サマリ閲覧可）」として表示され、スコアと推移グラフが維持されていること。

定量合否基準:
- 退避完了後のキャッシュ総容量 `<= 設定上限 (512 MiB)`、かつピン固定テイク残存率 `100%`。

### 3.6 フレームタイム計測 (`gfxinfo`)
歌唱画面・診断画面のスクロール／描画中に以下を実行し、端末のリフレッシュレートに応じたバジェットを判定する。

```bash
adb shell dumpsys display | grep -E "mActiveMode|renderFrameRate|refreshRate"
adb shell dumpsys gfxinfo com.miswolf.app reset
# 20〜30 秒操作・歌唱を行う
adb shell dumpsys gfxinfo com.miswolf.app framestats
```

定量合否基準:
- 120Hz 端末: `99th percentile < 8.33 ms`
- 90Hz 端末: `99th percentile < 11.11 ms`
- 60Hz 端末: `99th percentile < 16.67 ms`

### 3.7 ランタイムメモリ上限 (Runtime Memory Ceiling)
音源分離実行中およびピーク負荷後に以下でメモリ使用量と高水位（`VmHWM`）を計測する。

```bash
adb shell dumpsys meminfo com.miswolf.app
PID=$(adb shell pidof -s com.miswolf.app | tr -d '\r')
[ -n "$PID" ] && adb shell cat "/proc/$PID/status" | grep -E "VmRSS|VmHWM"
```

定量合否基準:
- 4GB RAM 端末（`umxhq` のみ、`htdemucs` 無効）: ピーク `TOTAL PSS <= 450 MiB`、`VmHWM <= 550 MiB`、OOM / LMK 強制終了 `0` 件。
- 6GB+ RAM 端末（`umxhq` / `htdemucs` 利用可）: ピーク `TOTAL PSS <= 1,100 MiB`、`VmHWM <= 1,350 MiB`、OOM / LMK 強制終了 `0` 件、分離完了後 10 秒以内の `VmRSS` がピーク比 `40%` 以上低下すること。

### 3.8 16KB ページサイズ端末での起動・ネイティブ動作検証
```bash
adb shell getconf PAGE_SIZE
# 出力が 16384 であることを確認
```
注記: CI で `MISWOLF_KEYSTORE_*` 未設定のまま生成されたリリース APK は未署名（`*-release-unsigned.apk`）のため、実機 `adb install` 前に `MISWOLF_KEYSTORE_*` 環境変数を設定して署名済みビルドを作成するか、`apksigner` で検証用署名を行うこと。

定量合否基準:
- `PAGE_SIZE == 16384` 環境で署名済みリリース APK（R8 + ABI 分割）をインストール・起動し、`libmiswolf_native.so` および `libonnxruntime.so` のロード失敗・`SIGBUS` / `dlopen` エラーが `0` 件であること。

---

## 4. 実機アクセシビリティ・色覚 (CVD) 検証手順

### 4.1 TalkBack 線形フォーカス巡回
1. Android 設定から TalkBack を有効化する。
2. 全 5 画面（Home / Karaoke / Growth / Sing / Diagnosis）、`CalibrationModal`、`SettingsSheet`、`SeparationMiniBar` を左右スワイプで巡回する。
3. 確認項目:
   - 見出し（`heading()`）が適切に読み上げられる。
   - エラー通知・サーマル待機通知・キャリブレーション進捗（`LiveRegionMode.Polite`）が自動通知される。
   - 装飾アイコンが冗長に読み上げられない（`contentDescription = null`）。
   - ピン固定ボタン等のカスタムコントロールのロールと選択状態が正しく通知される。

### 4.2 タッチターゲット `48dp` 検査
1. 開発者向けオプションの「レイアウト境界を表示」または Accessibility Scanner を有効化する。
2. すべてのタップ可能要素（アイコンボタン、フィルタチップ、ピン固定ピル、設定ラジオ行）が `48dp x 48dp` 以上であることを確認する。

### 4.3 フォントスケール `1.3x` / 幅 `360dp`
1. 端末のフォントサイズを約 `1.3x` に設定する（必要に応じて最小幅を `360dp` に設定）。
2. 全画面でテキストの重なり・欠落・ボタン操作不能がないことを確認する。

### 4.4 Android 色覚シミュレーション
1. 開発者向けオプション ->「色空間をシミュレート」を順に切り替える:
   - 赤緑色覚（緑弱 / Deuteranomaly）
   - 赤緑色覚（赤弱 / Protanomaly）
   - 青黄色覚（Tritanomaly）
2. 歌唱画面のガイドバー・ヒット表示（金）・ミス表示（コーラル）・白線、および全 7 種 `illus_*.xml` イラストが色だけに依存せず形状・破線・三角マーカーで識別できることを確認する。

---

## 5. 完了サインオフ記録

| 検証項目 | 端末 / OS | 実施日 | 担当者 | 結果 | 備考 |
|---|---|---|---|---|---|
| E2E ソロ / レイテンシ・キャリブレーション / BT 切替 | | | | PENDING | |
| モデル導入・カラオケ + `.lrc` 同期 | | | | PENDING | |
| FGS サーマル制御 (`override-status`) / WakeLock / 通知権限 | | | | PENDING | |
| プロセス復帰 / LRU 退避 | | | | PENDING | |
| `gfxinfo` P99 フレームタイム | | | | PENDING | |
| ランタイムメモリ上限 (4GB / 6GB+ PSS・VmHWM) | | | | PENDING | |
| 16KB ページサイズ実機/エミュレータ起動・分離 | | | | PENDING | |
| TalkBack / 48dp / 1.3x | | | | PENDING | |
| CVD 3 種シミュレーション | | | | PENDING | |
