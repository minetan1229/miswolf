# M4-01 実機ハードニング検証チェックリスト

## 1. 対象デバイスマトリクス

| 区分 | OS / API | RAM / 構成 | オーディオ経路 | 備考 |
|---|---|---|---|---|
| 低容量端末 | Android 10 - 12 | 4GB RAM | 有線 3.5mm / USB-C | `htdemucs` 無効・`umxhq` のみ選択可 |
| 標準〜上位端末 | Android 13 - 15 | 6GB+ RAM | 有線 3.5mm / USB-C | `htdemucs` 利用可（モデル配置時） |
| ワイヤレス検証 | Android 12 - 15 | 4GB+ RAM | Bluetooth A2DP / SCO | BT マイク警告・ルート変更時の挙動確認 |

---

## 2. 自動検証 (CI / VM) 済み項目

- `M401EndToEndHardeningTest`: コアフローの統合テスト（ソロ / カラオケ / 診断 / キャッシュ / 状態遷移）。
- `python3 scripts/ci/check_a11y_and_cvd.py`: `MiswolfTheme.kt` の `touchTargetMin >= 48.dp`、WCAG 2.1 AA コントラスト比（`inkMuted` on `surface` 含む）、Machado et al. (2009) severity=1.0 線形 RGB による 3 種色覚シミュレーション（Protanopia / Deuteranopia / Tritanopia）、全 7 種 `illus_*.xml` のパス数・viewport・sRGB アルファ合成後コントラスト静的検証。
- `python3 scripts/ci/check_static_guardrails.py`: 生 `.dp` / `.sp` 禁止・禁止文言・Unicode 絵文字ゼロ等の静的検証。
- `python3 scripts/ci/check_licenses.py`: MIT / Apache-2.0 準拠の 3 層ライセンス監査。
- `ctest` (`native-ctest-matrix`): `asan-ubsan`, `tsan`, `release-rt-zero-alloc` の 3 プロファイル。
- `MiswolfRoborazziTest`: `360dp` 幅での全 5 画面（Home / Karaoke / Growth / Sing / Diagnosis）、`CorrectionDetailSheet`（安全ガイド / 2択バリアント）、`CalibrationModal`、`SettingsSheet`（4GB RAM 制限注記含む）、`SeparationMiniBar`（進行中 / サーマル待機中）の `1.0x / 1.3x` ビジュアル回帰テスト。

---

## 3. 実機 E2E / サーマル / 耐久テスト手順

### 3.1 ソロモード (Solo)
1. ホームから「クイックスタート（ソロ）」をタップし、録音画面へ遷移する。
2. 15〜30 秒歌唱し、ピッチライン描画が途切れないことを確認する。
3. 停止後、診断画面にスコア・指標・音声再生が正しく表示されることを確認する。

### 3.2 カラオケ + `.lrc` 同期
1. カラオケ画面から音声ファイル（10 分以下）と同名 `.lrc` を取り込む。
2. 歌唱画面でガイドバー・歌詞ライン・ページ送りが音声進行と同期することを確認する。
3. AB ループ設定・解除およびオクターブシフト切替が破綻なく動作することを確認する。

### 3.3 音源分離 FGS サーマル制御 (`adb`)
分離処理中に以下のコマンドで端末温度ステータスを疑似変更し、`ThermalGovernor` のクールダウン遷移・`SeparationMiniBar`・FGS の挙動を確認する。

`ThermalGovernor` のクールダウン仕様:
- `SEVERE -> MODERATE`: `60s`
- `MODERATE -> LIGHT`: `45s`（`SEVERE` からの計 `105s` で再開可能）
- `LIGHT -> NORMAL`: `45s`（`SEVERE` からの計 `150s`）
- `LIGHT` チャンク間クールダウン: `max(250ms, 20%)`

```bash
# MODERATE (2): 処理レート抑制または警告表示の確認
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

### 3.5 LRU キャッシュ退避と Growth 履歴の生存確認
1. 設定シートでキャッシュ上限を `512 MiB` に設定し、複数曲を取り込み・分離して上限を超過させる。
2. 退避対象の古いテイクについて、Growth 画面で以下を確認する:
   - ピン固定済み（`固定中`）のテイクが誤って退避されていないこと。
   - PCM 音声が退避されたテイクが「音声退避済み（サマリ閲覧可）」として表示され、スコアと推移グラフが維持されていること。

### 3.6 フレームタイム計測 (`gfxinfo`)
歌唱画面・診断画面のスクロール／描画中に以下を実行し、端末のリフレッシュレートに応じたバジェットを判定する。

```bash
adb shell dumpsys display | grep -E "mActiveMode|renderFrameRate|refreshRate"
adb shell dumpsys gfxinfo com.miswolf.app reset
# 20〜30 秒操作・歌唱を行う
adb shell dumpsys gfxinfo com.miswolf.app framestats
```

合否基準:
- 120Hz 端末: `99th percentile < 8.33ms`
- 90Hz 端末: `99th percentile < 11.11ms`
- 60Hz 端末: `99th percentile < 16.67ms`

### 3.7 ランタイムメモリ上限 (Runtime Memory Ceiling)
音源分離実行中およびピーク負荷後に以下でメモリ使用量と高水位（`VmHWM`）を計測する。

```bash
adb shell dumpsys meminfo com.miswolf.app
adb shell cat /proc/$(adb shell pidof com.miswolf.app)/status | grep -E "VmRSS|VmHWM"
```

確認プロファイル:
- 4GB RAM 端末（`umxhq` のみ、`htdemucs` 無効）: OOM / LMK 強制終了が発生せず、安定した RSS / `VmHWM` 上限内に収まること。
- 6GB+ RAM 端末（`umxhq` / `htdemucs` 利用可）: 分離ピーク時も OOM / LMK 強制終了が発生せず、処理完了後にメモリが適切に解放されること。

---

## 4. 実機アクセシビリティ・色覚 (CVD) 検証手順

### 4.1 TalkBack 線形フォーカス巡回
1. Android 設定から TalkBack を有効化する。
2. 全 5 画面（Home / Karaoke / Growth / Sing / Diagnosis）、`CalibrationModal`、`SettingsSheet`、`SeparationMiniBar` を左右スワイプで巡回する。
3. 確認項目:
   - 見出し（`heading()`）が適切に読み上げられる。
   - エラー通知・サーマル待機通知（`LiveRegionMode.Polite`）が自動通知される。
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
| E2E ソロ / カラオケ | | | | PENDING | |
| FGS サーマル制御 (`override-status`) | | | | PENDING | |
| プロセス復帰 / LRU 退避 | | | | PENDING | |
| `gfxinfo` P99 フレームタイム | | | | PENDING | |
| TalkBack / 48dp / 1.3x | | | | PENDING | |
| CVD 3 種シミュレーション | | | | PENDING | |
