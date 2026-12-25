---
version: 1.1.0
name: miswolf-design-system
inspiredBy: "Meta Design System (Deep Slate #1C2B33 + Scarce Meta Blue #0467DF) + Android 15 Edge-to-Edge (Pixel 9a 412dp)"
description: "A calm, legible, pocket-instrument singing practice UI on pure white canvas ({colors.canvas}) and quiet cool-grey surface ({colors.surface}), anchored by Meta Deep Slate ink ({colors.ink}) with scarce Meta Blue ({colors.brand}) reserved for links and focused actions. Zero boxed header bars, zero fake chrome, generous top clearance below punch-hole cameras, confident typographic scale contrast, and a dark high-contrast karaoke pitch stage ({colors.stage-bg}) where guide bars light up in gold ({colors.karaoke-hit}) strictly during matched pitch intervals."

colors:
  canvas: "#FFFFFF"
  surface: "#F5F6F8"
  surface-hover: "#ECEEF2"
  ink: "#1C2B33"
  ink-secondary: "#5A6570"
  ink-muted: "#8A949E"
  hairline: "#EEF0F3"
  border: "#E2E6EA"
  primary: "#1C2B33"
  on-primary: "#FFFFFF"
  brand: "#0467DF"
  brand-hover: "#0356B8"
  stage-bg: "#101820"
  guide-bar-fill: "#2B3E52"
  guide-bar-stroke: "#6E8FAE"
  karaoke-hit: "#FBBF24"
  voice-hit-line: "#FEF08A"
  voice-miss-line: "#F87171"
  nuance-marker: "#93C5FD"
  alert: "#D92D20"
  alert-bg: "#FEF3F2"

typography:
  metric:
    fontFamily: "system-ui"
    fontSize: 40sp
    fontWeight: 700
    lineHeight: 44sp
    letterSpacing: -0.03em
    fontFeatureSettings: "tnum"
  display:
    fontFamily: "system-ui"
    fontSize: 30sp
    fontWeight: 700
    lineHeight: 36sp
    letterSpacing: -0.025em
    maxLines: 1
  title:
    fontFamily: "system-ui"
    fontSize: 19sp
    fontWeight: 700
    lineHeight: 24sp
    letterSpacing: -0.015em
    maxLines: 1
  heading:
    fontFamily: "system-ui"
    fontSize: 17sp
    fontWeight: 700
    lineHeight: 23sp
    maxLines: 1
  body:
    fontFamily: "system-ui"
    fontSize: 16sp
    fontWeight: 400
    lineHeight: 24sp
  sub:
    fontFamily: "system-ui"
    fontSize: 13sp
    fontWeight: 400
    lineHeight: 19sp
  nav:
    fontFamily: "system-ui"
    fontSize: 11sp
    fontWeight: 500
    lineHeight: 14sp

spacing:
  xs: 4dp
  sm: 8dp
  md: 12dp
  lg: 16dp
  xl: 24dp
  xxl: 32dp
  screen-margin: 22dp
  section-gap: 28dp
  top-clearance-main: 58dp
  top-clearance-sub: 52dp

rounded:
  card: 16dp
  control: 12dp
  pill: 999dp

heights:
  primary-min: 56dp
  standard-min: 48dp
  rec-trigger: 72dp
  touch-target-min: 48dp

icons:
  family: "Material Symbols Rounded (individual VectorDrawable XML only)"
  sizes: [20dp, 22dp, 24dp]
---

# DESIGN.md — miswolf Design System

## 1. Overview & Philosophy
`miswolf` は「歌がうまく聞こえる」ための完全オンデバイス Android 歌唱練習アプリである。UI クロームは一歩引き、主役である正解音程バー・自分の声の軌跡・診断の 1 アクションだけが明確に浮かび上がる設計とする。

- **Meta 系の静かなコントラスト**: 純黒を使わず Deep Slate (`#1C2B33`) を基調とし、白キャンバス (`#FFFFFF`) と淡いサーフェス (`#F5F6F8`) で構成する。アクセントの Meta Blue (`#0467DF`) はテキストリンクと集中アクションに限定する。
- **「ヘッダー感」と過剰な区切りの排除**: 画面上部に境界線付きヘッダーバーを置かず、Android 15 Edge-to-Edge（Pixel 9a のパンチホールカメラ領域約 `48dp`）を安全に避ける上部余白（`WindowInsets.statusBars` + 呼吸余白、`58dp` 相当）の下に、大きな画面タイトルを直接配置する。
- **メリハリのあるスケール**: タイトル (`30sp`)・スコア数値 (`40sp` `tnum`)・主ボタン (`56dp`)・録音トリガー (`72dp`)・カラオケ歌詞 (`20sp`) は迷わず大きく、補足テキストは静かに抑える。
- **お世辞ゼロ・個性保護**: 称賛定型文や水増し採点を禁止し、聴き手が「うまい」と感じる土台（音程・リズム・発声の余裕・抜け・強弱）を優先課題とし、声質やビブラート・しゃくり等の表現は「強制加点しない任意の選択肢・ヒント」として分離する。

## 2. Colors

### Brand & Neutral
- **Canvas (`#FFFFFF`) / Surface (`#F5F6F8`)**: 画面の大部分を白と淡いグレーで構成し、カード多重ネストを禁止する（コンテナネスト最大 1 階層）。
- **Ink (`#1C2B33`) / Secondary (`#5A6570`) / Muted (`#8A949E`)**: 最小文字サイズでも読みやすい高コントラストを維持する。
- **Primary Pill (`#1C2B33` / `#FFFFFF`)**: Home の主 CTA など通常面の最重要ボタン。
- **Brand Blue (`#0467DF`)**: テキストリンク（`詳しく見る ›` / `+ 曲を追加` / `再歌唱`）および集中フロー（`この課題で再試行`）のみに使用する。

### Karaoke Pitch Stage & Semantic
- **Stage Background (`#101820`)**: Sing 画面の音程モニターのみ暗色キャンバスとし、音程バーと声の軌跡の視認性を最大化する。
- **Reference Guide Bar (`#2B3E52` fill / `#6E8FAE` stroke)**: 1 フレーズ全体の正解音程バー。
- **Matched Pitch Fill (`#FBBF24` gold / `#FEF08A` voice line)**: 再生バー通過中、実際に `|自分の声 - 正解音程| <= 35 cent` で一致していた区間だけをピクセル列単位で塗りつぶす。
- **Off-Pitch Trace (`#F87171` coral red)**: 正解バーから外れた区間の歌唱ライン。バーの上下に実測高さで描画し、高いか低いかを一目で示す。
- **Original-Singer Nuance Markers (`#93C5FD`)**: 原曲ボーカルから検出したビブラート（語尾の細い波線）およびしゃくり（入りの小さな弧）の任意ガイド。加点強制はせず ON/OFF 切替可能とする。
- **Alert (`#D92D20` / `#FEF3F2`)**: クリッピング警告と声帯安全休憩ガイドのみに使用する。

## 3. Typography
- **Font Family**: システム標準サンセリフのみ（OFL フォント同梱禁止・MIT / Apache-2.0 厳守）。等幅数字は `fontFeatureSettings = "tnum"` を適用する。
- **ゼロお世辞コピー**: 観測事実・物理的原因・今すぐ試せる 1 アクションのみを書く。

| 区分 | NG 例 | OK 例 |
| :--- | :--- | :--- |
| スコア | 「素晴らしい歌唱です！」 | 「音程一致率 84.2%（前回比 +2.1%）」 |
| 優先課題 | 「少し惜しいですが頑張りましょう」 | 「ロングトーンの終わりで平均 -34 cent 下がる傾向があります」 |
| 個性 | 「ハスキー声を治しましょう」 | 「安定したハスキー質感です。そのまま残す / 調整するを選べます」 |
| 表現アドバイス | 「ビブラートが足りません（減点）」 | 「本人は後半 0.5 秒だけ揺らしています（加点対象外・任意のヒント）」 |

## 4. Layout & Navigation (Plan B: 3 Tabs + 2 Focused Screens)

- **基準端末・検証サイズ**: Pixel 9a (`412 × 916 dp`, 6.3 インチ 20:9, パンチホールカメラ) を主設計ターゲットとし、CI 回帰は `360dp` × `fontScale = 1.0f / 1.3f` で崩れを検証する。
- **常設 3 タブ**: `Home` / `Karaoke` / `Growth`。ボトムナビは強調カプセルを置かず、アイコンと文字色の濃淡のみで静かに切り替える。
- **集中 2 画面（ボトムナビ非表示）**: `Sing` → `Diagnosis`。
- **補完 UI**: 4 フェーズキャリブレーションモーダル、設定/モデル/キャッシュ管理シート、他タブ移動中も操作可能な永続分離ミニバー（分離実行中のみ表示）。

### Screen Specifications
1. **Home**:
   - 境界線なしの上部余白下に `miswolf` (`30sp`)＋設定アイコン。
   - 前回の結果サマリー帯（`40sp` 数値 2 分割、タップで Diagnosis へ）→ すぐ歌うフラットリスト（行全体タップ＋`›`、行ごとのボタン連打なし）→ 親指ゾーン下端に自然に配置した `56dp` 主 CTA「伴奏なしで今すぐ計測」。
2. **Karaoke**:
   - `+ 曲を追加`（SAF 取込、最大 10 分）とフラットな曲リスト。行タップで即 `Sing (比較)` へ遷移。分離実行中のみ下部にミニバーを表示。
3. **Growth**:
   - 音程一致率の推移グラフ（軽量解析サマリ JSON ベース、PCM 退避済みでも閲覧可）と過去テイク一覧。
4. **Sing**:
   - **1 ページ完結型カラオケ音程モニター（比較モード）**: 1 フレーズ全体の正解バーを最初から表示し、再生バーが左から右へ進行。音程が合っていた間だけバーがゴールドに塗られ、外れた区間は赤い歌唱ラインで上下のズレを表示する。歌詞は下部で左から右へスイープする。
   - **本人表現ガイド（任意 ON/OFF）**: 原曲ボーカルの F0 曲線から抽出したビブラート区間（`〜`）としゃくり（`⤴`）を正解バー上に控えめに表示（加点強制なし）。
   - **ソロモード**: 正解バーと歌詞を非表示にし、自分の声のピッチ軌跡をスクロール表示。
   - **下部片手操作ドック**: `1戻し` / `72dp` 録音トリガー / `A-B` ループを下部に集約。
5. **Diagnosis**:
   - **Tier-0 分岐**: `reject` 時は比較・リトライを抑止し原因と再録音/校正導線のみ表示。`warn` 時は Notice バナー併記。
   - **Karaoke 比較コントロール**: `Compare` / `Score` タブ、波形 `ImageBitmap`、3 点切替（`原曲 / 50:50 / 自分`）＋ `L/R` 左右分離トグル。
   - **3 区分フィードバック**:
     1. **優先課題（最大 3 件）**: 音程・リズム・発声負荷など「うまさの土台」に直結する観測事実。
     2. **個性オプション（最大 2 件）**: ハスキーさなど安定した声質特徴。「そのまま残す / 調整する」の 2 択を提供。
     3. **表現アドバイス（任意・加点対象外）**: 原曲のビブラート・しゃくり・強弱などとの差分を「真似したい時のヒント」として提示。
   - **`CorrectionDetail` ボトムシート**: Half/Peek 高さ。声帯負荷時は安全ガイドを最優先表示し、次に試す 1 アクション・再試行 CTA・A/B ループ再生（前後 1 秒）・折りたたみメトリクスを配置する。

## 5. Do's, Don'ts & CI Verification
- **Do**: `media_frame_pos` を `withFrameNanos` で 1 フレーム 1 回読み Draw フェーズのみへ遅延参照して Sing Canvas の Recomposition を 0 に保つ。Diagnosis 波形は `Dispatchers.Default` で事前ダウンサンプリングし `ImageBitmap` へ 1 回描画する。全ボタンに `minTouchTarget = 48dp` を確保する。
- **Don't**: `app/src/main/**` の UI コードに生の `.dp`/`.sp` リテラルを書かない（トークン定義・テスト・`@Preview`・`0.dp`・`Dp.Hairline` は除外）。Unicode 絵文字、カード内カード、お世辞コピー、ビブラート等の強制加点ノルマを入れない。
- **CI ゲート**: detekt / Android Lint（生 `.dp`/`.sp` 禁止・絵文字禁止・ゼロお世辞チェック）および Roborazzi（`ubuntu-latest`, `360dp` × `1.0x / 1.3x`）。
