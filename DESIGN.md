---
version: alpha
name: miswolf-design-system
inspiredBy: "VoltAgent/awesome-design-md (Miro + Apple principles, MIT)"
description: "A pocket-instrument light-mode singing practice interface built on a crisp white canvas ({colors.canvas}) and quiet cool-grey chrome ({colors.surface}), anchored by deep ink ({colors.ink}) so the voice curves speak first. Reference vocals run in cobalt blue ({colors.ref-blue}), the singer's live voice runs in high-contrast canary/amber yellow ({colors.voice-line} / {colors.voice-fill}), and alert red ({colors.alert}) appears strictly for clipping or vocal safety. Zero decorative gradients, zero drop-shadows on chrome, zero emojis, zero flattery copy — every divider is a 1dp hairline and every screen obeys an 8dp grid."

colors:
  canvas: "#FFFFFF"
  surface: "#F7F8FA"
  surface-subtle: "#F1F5F9"
  ink-deep: "#050038"
  ink: "#1C1C1E"
  ink-secondary: "#475569"
  hairline: "#E0E2E8"
  hairline-interactive: "#64748B"
  primary: "#1C1C1E"
  on-primary: "#FFFFFF"
  ref-blue: "#1D4ED8"
  ref-blue-pressed: "#1E40AF"
  ref-blue-tint: "#DBEAFE"
  voice-fill: "#FFD02F"
  voice-line: "#B87D00"
  voice-text: "#746019"
  voice-tint: "#FFF4C4"
  alert: "#C81E1E"
  notice-bg: "#F1F5F9"
  notice-border: "#64748B"

typography:
  metric:
    fontFamily: "system-ui"
    fontSize: 40sp
    fontWeight: 700
    lineHeight: 48sp
    letterSpacing: -0.02em
    fontFeatureSettings: "tnum"
  title:
    fontFamily: "system-ui"
    fontSize: 22sp
    fontWeight: 600
    lineHeight: 28sp
    letterSpacing: -0.015em
    maxLines: 2
  section:
    fontFamily: "system-ui"
    fontSize: 16sp
    fontWeight: 600
    lineHeight: 22sp
    letterSpacing: 0
    maxLines: 1
  body:
    fontFamily: "system-ui"
    fontSize: 14sp
    fontWeight: 400
    lineHeight: 20sp
    letterSpacing: 0
  caption:
    fontFamily: "system-ui"
    fontSize: 12sp
    fontWeight: 500
    lineHeight: 16sp
    letterSpacing: 0

spacing:
  xs: 4dp
  sm: 8dp
  md: 12dp
  lg: 16dp
  xl: 24dp
  xxl: 32dp
  xxxl: 48dp
  screen-margin: 24dp
  canvas-margin: 0dp
  section-gap: 32dp

rounded:
  card: 16dp
  control: 8dp
  pill: 999dp

heights:
  primary-min: 56dp
  standard-min: 48dp
  chip-visual-min: 36dp
  touch-target-min: 48dp

icons:
  family: "Material Symbols Rounded (individual VectorDrawable XML only)"
  sizes: [20dp, 24dp, 32dp]

components:
  button-primary:
    backgroundColor: "{colors.primary}"
    textColor: "{colors.on-primary}"
    minHeight: "{heights.primary-min}"
    rounded: "{rounded.pill}"
    padding: "14dp 24dp"
  button-reference:
    backgroundColor: "{colors.ref-blue}"
    textColor: "{colors.on-primary}"
    minHeight: "{heights.standard-min}"
    rounded: "{rounded.pill}"
    padding: "12dp 20dp"
  button-secondary:
    backgroundColor: "{colors.canvas}"
    textColor: "{colors.ink}"
    border: "1dp solid {colors.hairline-interactive}"
    minHeight: "{heights.standard-min}"
    rounded: "{rounded.control}"
    padding: "12dp 16dp"
  highlight-chip:
    backgroundColor: "{colors.voice-fill}"
    textColor: "{colors.ink}"
    border: "1dp solid {colors.voice-line}"
    minHeight: "{heights.chip-visual-min}"
    minTouchTarget: "{heights.touch-target-min}"
    rounded: "{rounded.pill}"
  notice-banner:
    backgroundColor: "{colors.notice-bg}"
    textColor: "{colors.ink}"
    borderLeft: "3dp solid {colors.notice-border}"
    padding: "12dp 16dp"
  sheet-surface:
    backgroundColor: "{colors.canvas}"
    borderTop: "1dp solid {colors.hairline}"
    nestingLevel: 0
---

# DESIGN.md — miswolf Design System

## Overview
`miswolf` は「ポケット楽器」のように静かで正確に反応する、完全オンデバイスの Android 歌唱練習アプリである。UI クロームは一歩引き、主役である声のピッチ軌跡・タイムライン・診断の1アクションだけが明確に浮かび上がる設計とする。ライトテーマを MVP 固定とし（ダークテーマはスコープ外）、AI 生成特有の過剰な装飾・カード多重ネスト・グラデーション・お世辞コピーを構造的に排除する。

## Colors

### Brand & Accent
- **Primary Action (`{colors.primary}` = `#1C1C1E` / `{colors.on-primary}` = `#FFFFFF`)**: 主要 CTA（0秒ソロ開始・録音・再試行）は黒ピルで引き締め、青・黄の音声データと視認性が衝突しないようにする。
- **Reference Blue (`{colors.ref-blue}` = `#1D4ED8`, tint `{colors.ref-blue-tint}` = `#DBEAFE`)**: 原曲リファレンスボーカルの軌跡とカラオケ関連操作にのみ割り当てる。
- **Singer Voice Yellow (`{colors.voice-line}` = `#B87D00`, fill `{colors.voice-fill}` = `#FFD02F`, text `{colors.voice-text}` = `#746019`, tint `{colors.voice-tint}` = `#FFF4C4`)**: ユーザー自身の発声軌跡と注目ハイライト専用。`{colors.voice-line}` は白背景で 3.52:1 / `{colors.surface-subtle}` 上で 3.21:1 を満たし、`{colors.voice-fill}` を面塗りする際は必ず `1dp` の `{colors.voice-line}` 枠線を付与する。テキスト用途は `{colors.voice-text}`（全背景 5.1:1 超）または `{colors.ink}` に限定する。

### Surface & Hairlines
- **Canvas (`{colors.canvas}` = `#FFFFFF`)** と **Surface (`{colors.surface}` = `#F7F8FA`)** で 70:25:5 の静かな画面比率を作る。
- **装飾区切り (`{colors.hairline}` = `#E0E2E8`)** と **操作境界 (`{colors.hairline-interactive}` = `#64748B`, 白上 4.76:1)** を厳密に分離し、入力枠・ボタン枠・フォーカスリングには後者のみを使う。

### Semantic
- **Alert (`{colors.alert}` = `#C81E1E`, `{colors.surface-subtle}` 上 5.24:1)**: クリッピング警告と声帯安全休憩ガイドのみに使用する。D型色覚で黄と接近するため、必ずアイコン＋形状差を併用する。
- **Notice (`{colors.notice-bg}` + `{colors.notice-border}` 左3dp線 + `{colors.ink}`)**: BT マイク警告・低信頼度・読込失敗などの非安全通知に使い、Alert や Voice Yellow と意味衝突させない。

## Typography
- **Font Family**: システム標準サンセリフのみ（OFL フォント同梱禁止・MIT/Apache-2.0 厳守）。等幅数字は `fontFeatureSettings = "tnum"` で適用する。
- **5固定サイズ**: `metric` (`40sp` / `48sp` / Bold / `tnum`), `title` (`22sp` / `28sp` / SemiBold / 最大2行), `section` (`16sp` / `22sp` / SemiBold / 最大1行), `body` (`14sp` / `20sp` / Regular), `caption` (`12sp` / `16sp` / Medium)。
- **ゼロお世辞コピー**: 称賛定型文・煽り・水増し採点を禁止し、観測事実・物理的原因・1アクションのみを簡潔に書く。

| 区分 | NG 例 | OK 例 |
| :--- | :--- | :--- |
| スコア | 「素晴らしい歌唱です！」 | 「音程一致率 84.2%（前回比 +2.1%）」 |
| 課題 | 「少し惜しいですが頑張りましょう」 | 「高音フレーズ末尾で -35 cent 下がる傾向があります」 |
| 個性 | 「ハスキー声を治しましょう」 | 「安定したハスキー質感です。個性として残す / 明瞭度を上げる選択肢があります」 |

## Layout
- **Spacing System**: 厳格な 8dp グリッド（`4 / 8 / 12 / 16 / 24 / 32 / 48dp`）。
- **Grid & Margins**: 画面左右 `24dp`（Sing Canvas のみ全幅 `0dp`）、カード内側 `16dp` または `24dp`、セクション間 `32dp`、全画面 Edge-to-Edge `WindowInsets` 準拠。
- **コンテナネスト最大1階層**: 画面ルートとボトムシート本体を「階層 0（サーフェス）」と定義し、カード内カード・シート内カードを禁止する。内部は `1dp` `{colors.hairline}` と余白で区切る。

## Elevation & Depth
- **フラット設計**: UI クロームにドロップシャドウ・ぼかし・グロー・意味のないグラデーションを使わない。階層は背景コントラスト（`{colors.canvas}` vs `{colors.surface}`）と `1dp` ヘアラインのみで表現する。

## Shapes & Visual Assets
- **Corner Radius**: Card `16dp` / Control・Input `8dp` / Primary CTA・Chip `999dp`（Pill）。
- **Icons**: Material Symbols Rounded（`20 / 24 / 32dp`）を使用アイコンのみ個別 `VectorDrawable` XML で配置（Variable Font 約 14.8MB の同梱禁止、`isShrinkResources = true`、`THIRD_PARTY_NOTICES` に Apache-2.0 記載）。
- **Diagrams**: 7 種のフラット 3 色（青・黄・濃紺）`16:9` アウトライン化済み `VectorDrawable` XML。
- **Album Art**: `cover.webp` は `256x256` `HARDWARE` Bitmap へダウンサンプリングデコード（Coil LRU 上限ヒープ 15–20%）。不在時は Bitmap を生成せず、曲 ID シードのフラット幾何パターンを `drawWithCache` で直接描画する。

## Components & 5-Screen Navigation (Plan B)

### Navigation
- **常設 3 タブ**: `Home` / `Karaoke` / `Growth`
- **集中 2 画面（ボトムバー非表示）**: `Sing` → `Diagnosis List`
- **補完 UI**: 初回・設定から開く 4 フェーズキャリブレーションモーダル、Home 右上 `48dp` 設定ボタンから開く設定/モデル/キャッシュ管理シート、他タブ移動中も操作可能な永続分離ミニバー（`minHeight = 48dp`）。

### Screen Specifications
1. **Home**: 初回起動（0曲・0モデル）時は主 CTA を「マイク確認して 0 秒ソロ開始」としてキャリブレーションモーダルへ接続。通常時は「今すぐソロ診断（0秒）」＋直近テイク要約。設定シートでは「一時ファイルのみ削除」と「分離済み音源を削除（容量・再処理目安併記）」を分離する。
2. **Karaoke**: SAF 取込（最大 10 分、対応形式・完全ローカル処理を Empty State に明記）、1:1 アルバムアート、永続分離ミニバー（進捗・残り目安・確認ダイアログ付きキャンセル）。
3. **Growth**: 軽量解析サマリ JSON による過去テイク推移と `Diagnosis List` への再アクセス（PCM が LRU 退避済みでも閲覧可能）。
4. **Sing**:
   - **片手操作（Thumb Zone）**: 録音/停止・A-B ループ・1 フレーズ戻しを画面下部 25% に集約（`minHeight = 56dp`、間隔 `16dp` 以上、やり直し/破棄は長押しまたは 2 段階確認）。上部は曲名・戻り・設定のみ。
   - **全幅 Canvas（高さ 55% 以上）**: デフォルトは音高（Y軸）＋状態色（青=参照 / 黄=ユーザー、重なり色覚対策の白ハロー `1–2dp` 外縁付き）の 2 次元表示。Solo 時は青線と `.lrc` を非表示（任意でベースライン帯）、`1-phrase back` は無音境界（`>= 350ms`）または `-5秒`。ブレスキューはギャップ `G < 500ms` 非表示、`500 <= G < 1200ms` は前フレーズ終了時刻で開始クランプし `1.2s` 前予告 → `0.5s` 前強調。
   - **Tier-0 表示**: クリッピングは非ブロッキング `{colors.alert}` インジケーター、声帯負荷は即時停止提案＋休憩ガイドシート。
5. **Diagnosis List**:
   - **Tier-0 分岐**: `reject` 時は A/B 比較・リトライを抑止し原因と再録音/校正導線のみ表示。`warn` 時は Notice バナー併記。
   - **Solo / Karaoke 分岐**: Karaoke 時のみ `Karaoke Score` / `Compare` タブ、波形 `ImageBitmap`、3 点クイック切替（`Aのみ / 50:50 / Bのみ`）＋中央スナップ付きクロスフェーダー、「左右分離」L/R トグルを表示。Solo 時は自己テイクタイムライン＋2 セクション診断のみ。
   - **2 セクション診断**: 優先課題（初回最大 3 件）＋個性オプション（初回最大 2 件、各項目に「個性として残す / 任意で調整する」切替必須）。超過分は「すべて表示（+N件）」で展開。
   - **`CorrectionDetail` ボトムシート**: デフォルト **Half / Peek 高さ**（上部タイムラインを操作可能に維持）。必須スロット順: (1) 1 アクション＋主 CTA（`56dp`: 通常時は「この課題で再試行」で Sing へ復帰、声帯安全ガイド該当時はデフォルトを「休憩・脱力リセット確認」へ切替）→ (2) A/B ループ再生（前後 1 秒バッファ・短期 RMS マッチング済み）→ (3) 16:9 図解 → (4) 安全休憩ガイド（声帯負荷時は 1 直下へ繰り上げ）→ (5) 折りたたみメトリクス（交差抑止の 1 行注記含む）。

## Do's and Don'ts

### Do
- `media_frame_pos` を `withFrameNanos` で 1 フレーム 1 回読み、Draw/Layer フェーズのラムダのみへ遅延参照して Sing Canvas の Recomposition を 0 に保つ。
- Diagnosis タイムライン（最大 60,000 フレーム）は `Dispatchers.Default` で min/max/mean エンベロープへ事前ダウンサンプリングし、`ImageBitmap`（約 864KB）に 1 回だけオフスクリーン描画する。
- 全高さを固定 `height` ではなく `minHeight` で定義し、視覚 `36dp` のチップにも `48x48dp` のタッチ領域を付与する。

### Don't
- `app/src/main/**` の UI コードに生の `.dp` / `.sp` リテラルを書かない（除外: トークン定義・テスト・`@Preview`・`0.dp`・`Dp.Hairline`）。
- UI 文字列・`strings.xml` に Unicode 絵文字（`Emoji_Presentation` / `Extended_Pictographic`）を入れない。
- 毎フレームの `PathEffect.dashPathEffect` 適用、意味のないグラデーション、カード内カード、お世辞コピーを書かない。

## Responsive Behavior & CI Verification
- **基準検証サイズ**: `360dp` 幅 × `fontScale = 1.0f / 1.3f`。`360dp` 以下または `fontScale >= 1.2` では並列カードを最大 2 列とする（3 列必須時は 4 文字以内ラベル＋`Card16`）。
- **CI ゲート**:
  1. AST ベース Lint（detekt / Android Lint）で生 `.dp`/`.sp` 禁止・Unicode 絵文字禁止・全 `message_key` のゼロお世辞チェック。
  2. **Roborazzi（`@GraphicsMode(NATIVE)`）** を `ubuntu-latest` (`x86_64`) で実行し、全 5 画面＋主要シートを `360dp` × `1.0x / 1.3x` で回帰検証。

## Known Gaps
- ダークテーマ用カラートークンは MVP スコープ外（将来の暗所 Sing 画面向けにトークン層は分離維持）。
- 7 種の 16:9 図解の個別構図仕様は詳細設計 DD-6 で確定する。
