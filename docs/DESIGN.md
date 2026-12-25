---
version: 1.1.2
name: miswolf-design-system
inspiredBy: "Meta Design System (Deep Slate #1C2B33 + Scarce Meta Blue #0467DF) + Android 15 Edge-to-Edge (Pixel 9a 412dp)"
description: "A calm, WCAG 2.1 AA compliant pocket-instrument singing practice UI on pure white canvas ({colors.canvas}) and quiet cool-grey surface ({colors.surface}), anchored by Meta Deep Slate ink ({colors.ink}) with scarce Meta Blue ({colors.brand}). Zero boxed header bars, WindowInsets-driven top breathing clearance below punch-hole cameras, confident typographic scale contrast, and a 60–120fps zero-allocation dark karaoke stage ({colors.stage-bg}) with CVD-safe dual encoding."

colors:
  canvas: "#FFFFFF"
  surface: "#F5F6F8"
  surface-hover: "#ECEEF2"
  ink: "#1C2B33"
  ink-secondary: "#5A6570"
  ink-muted: "#646F7A"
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
  voice-hit-line: "#FFFFFF"
  voice-miss-line: "#F87171"
  nuance-marker: "#93C5FD"
  alert: "#B42318"
  alert-bg: "#FEF3F2"

typography:
  metric:
    fontFamily: "system-ui"
    fontSize: 40sp
    fontWeight: 700
    lineHeight: 44sp
    letterSpacing: -0.03em
    fontFeatureSettings: "tnum"
    maxLines: 1
  display:
    fontFamily: "system-ui"
    fontSize: 30sp
    fontWeight: 700
    lineHeight: 36sp
    letterSpacing: -0.025em
    maxLines: 2
  lyric:
    fontFamily: "system-ui"
    fontSize: 20sp
    fontWeight: 700
    lineHeight: 28sp
    letterSpacing: -0.01em
    maxLines: 2
  title:
    fontFamily: "system-ui"
    fontSize: 19sp
    fontWeight: 700
    lineHeight: 24sp
    letterSpacing: -0.015em
    maxLines: 2
  heading:
    fontFamily: "system-ui"
    fontSize: 17sp
    fontWeight: 700
    lineHeight: 23sp
    maxLines: 2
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
    maxLines: 1

spacing:
  xs: 4dp
  sm: 8dp
  md: 12dp
  lg: 16dp
  xl: 24dp
  xxl: 32dp
  screen-margin: 22dp
  section-gap: 28dp
  top-breathing-main: 12dp
  top-breathing-sub: 8dp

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

# DESIGN.md — miswolf Design System (v1.1.2)

## 1. Overview & Philosophy
`miswolf` は「歌がうまく聞こえる」ための完全オンデバイス Android 歌唱練習アプリである。UI クロームは一歩引き、主役である正解音程バー・自分の声の軌跡・診断の 1 アクションだけが明確に浮かび上がる設計とする。

- **Meta 系の静かなコントラスト（WCAG 2.1 AA 準拠）**: 純黒を使わず Deep Slate (`#1C2B33`) を基調とし、白キャンバス (`#FFFFFF`) と淡いサーフェス (`#F5F6F8`) で構成する。アクセントの Meta Blue (`#0467DF`) はテキストリンクと集中アクションに限定する。
- **「ヘッダー感」排除と Android 15 Edge-to-Edge 安全領域**: 境界線付きヘッダーバーを置かず、必ず `WindowInsets.safeDrawing`（`statusBars.union(displayCutout)`）を先に加算した上で、呼吸余白トークン（`top-breathing-main: 12dp` / `top-breathing-sub: 8dp`）を合成する（Pixel 9a の ~46dp パンチホール領域直下に約 58dp / 54dp で自然配置される）。
- **メリハリのあるスケール**: タイトル (`30sp`)・スコア数値 (`40sp` `tnum`)・歌詞 (`typography.lyric = 20sp`)・主ボタン (`56dp`)・録音トリガー (`72dp`) は迷わず大きく、補足テキストは静かに抑える。`360dp` × `fontScale = 1.3x` での切り詰めを防ぐため、`metric` と `nav` 以外の見出し・曲名は `maxLines = 2` + `TextOverflow.Ellipsis` を許可する。
- **お世辞ゼロ・個性保護**: 称賛定型文や水増し採点を禁止し、聴き手が「うまい」と感じる土台を優先課題、声質を個性オプション、ビブラートやしゃくり等の原曲差分を「加点対象外の任意アドバイス」として 3 区分で分離する。

## 2. Colors & Accessibility (CVD Dual-Encoding)

### Brand & Neutral
- **Canvas (`#FFFFFF`) / Surface (`#F5F6F8`)**: コンテナネストは最大 1 階層（カード内カード禁止）。
- **Ink (`#1C2B33`) / Secondary (`#5A6570`) / Muted (`#646F7A`)**: `ink-muted` は白上で **5.13:1**、`surface` 上で **4.74:1** を確保し、WCAG 2.1 AA (`>= 4.5:1`) を満たす。
- **Primary Pill (`#1C2B33` / `#FFFFFF`)**: Home の主 CTA など通常面の最重要ボタン。
- **Brand Blue (`#0467DF`)**: テキストリンクおよび集中フロー（`この課題で再試行`）専用。
- **Alert (`#B42318` on `#FEF3F2`, 6.05:1)**: クリッピング警告と声帯安全休憩ガイド専用。

### Karaoke Pitch Stage & Color-Vision Deficiency (CVD) Safeguards
- **Stage Background (`#101820`)**: Sing 画面の音程モニター専用暗色キャンバス。
- **Reference Guide Bar (`#2B3E52` fill / `#6E8FAE` stroke)**: 1 フレーズ（4〜8 秒クランプ）全体の正解音程バー（`360dp` 幅でも短音バーの最小描画幅 `>= 6dp` を保証）。
- **Matched Pitch Fill (`#FBBF24` gold) + White Voice Line (`#FFFFFF`, 暗色縁取り併用)**: ビブラート中心線（250ms 移動中央値）と A4=440Hz 未補正 `median_midi_f32`（比較時に 1 回のみ `- tuning_offset_cent / 100.0` 適用、`octave_shift` 時は `±12` 半音折りたたみ）の偏差が `<= ±35 cent` の区間のみ、ゴールドのソリッド塗りつぶし＋白縁取りで描画する（ビブラート中の山・谷で赤と高速明滅させない）。
- **Off-Pitch Trace (`#F87171` coral red + 破線/上下方向マーカー)**: 2 型・3 型色覚ではゴールドと赤の色差が接近するため、外れた区間は**色＋形状（破線およびバー上下端の方向ドット/三角マーカー）**の二重符号化で高低を一目で判別可能にする。
- **Original-Singer Nuance Markers (`#93C5FD`)**: 原曲ボーカルの高信頼ビブラート区間（細い正弦波パス）およびしゃくり（入りの上昇弧パス）を、ゴールド塗りと重ならないよう**ガイドバーの外側（上・左下）へオフセットした Canvas ベクターパス／専用 VectorDrawable XML** で描画する（Unicode 記号文字リテラル `〜`/`⤴` の直接描画は禁止）。任意 ON/OFF 切替可・加点強制なし。

## 3. Typography & Zero-Flattery Copy
- **Font Family**: システム標準サンセリフのみ（OFL フォント同梱禁止）。等幅数字は `fontFeatureSettings = "tnum"`。
- **ゼロお世辞コピー**: 観測事実・物理的原因・今すぐ試せる 1 アクションのみを書く。

| 区分 | NG 例 | OK 例 |
| :--- | :--- | :--- |
| スコア | 「素晴らしい歌唱です！」 | 「音程一致率 84.2%（前回比 +2.1%）」 |
| 優先課題 | 「少し惜しいですが頑張りましょう」 | 「ロングトーンの終わりで平均 -34 cent 下がる傾向があります」 |
| 個性 | 「ハスキー声を治しましょう」 | 「安定したハスキー質感です。そのまま残す / 調整するを選べます」 |
| 表現アドバイス | 「ビブラートが足りません（減点）」 | 「本人は後半 0.5 秒だけ揺らしています（加点対象外・任意のヒント）」 |

## 4. Layout & Navigation (Plan B: 3 Tabs + 2 Focused Screens)
- **常設 3 タブ**: `Home` / `Karaoke` / `Growth`（強調カプセルなし、アイコンと文字色の濃淡のみで切替）。
- **集中 2 画面（ボトムバー非表示）**: `Sing` → `Diagnosis`。
- **補完 UI**: 4 フェーズキャリブレーションモーダル、設定/モデル/キャッシュ管理シート、永続分離ミニバー（分離実行中のみ表示）。

### Screen Specifications
1. **Home**: 境界線なし上部余白下に `miswolf` (`30sp`)＋設定アイコン → 前回の結果サマリー帯（`40sp` 数値 2 分割）→ すぐ歌うフラットリスト（行全体タップ＋`›`）→ 親指ゾーン下端の `56dp` 主 CTA「伴奏なしで今すぐ計測」。
2. **Karaoke**: `+ 曲を追加`（SAF 取込、最大 10 分）とフラットな曲リスト。行タップで即 `Sing (比較)` へ遷移。
3. **Growth**: 軽量解析サマリ JSON ベースの音程一致率推移グラフと過去テイク一覧。
4. **Sing**:
   - **1 ページ完結型カラオケ音程モニター（比較モード）**: 1 フレーズ（4〜8 秒クランプ）全体の正解バーをページ切替時に事前キャッシュ描画。再生バー左→右進行に合わせ、一致区間のみゴールド塗りつぶし、外れた区間は赤い破線＋上下マーカーで表示。歌詞（`typography.lyric = 20sp`）は下部で左→右スイープ。原曲表現ガイド（ビブラート波線・しゃくり弧）は任意 ON/OFF。必要に応じてオクターブ自動追従（`±12` 半音）を控えめに表示。
   - **ソロモード**: 正解バーと歌詞を非表示にし、自分の声のピッチ軌跡をスクロール表示。
   - **下部片手操作ドック**: `1戻し` / `72dp` 録音トリガー / `A-B` ループを下部に集約。
5. **Diagnosis**:
   - **Tier-0 分岐**: `reject` 時は比較・リトライを抑止し原因と再録音/校正導線のみ表示。`warn` 時は Notice バナー併記。
   - **Karaoke 比較コントロール**: `Compare` / `Score` タブ、波形 `ImageBitmap`（`100fps rms_dbfs` から生成）、3 点切替（`原曲 / 50:50 / 自分`）＋ `L/R` 左右分離トグル。
   - **3 区分フィードバック**:
     1. **優先課題（初回最大 3 件）**: 土台（音程・リズム・発声負荷）に直結する観測事実。
     2. **個性オプション（初回最大 2 件）**: 安定した声質・リズム個性（「そのまま残す / 調整する」2 択）。
     3. **表現アドバイス（初回最大 2 件・任意・加点対象外）**: 原曲のビブラート・しゃくり・強弱との事実差分ヒント（Tier-0 警告や声帯負荷時は自動抑止）。
   - **`CorrectionDetail` ボトムシート**: Half/Peek 高さ。声帯負荷時は安全ガイドを最優先表示し、次に試す 1 アクション・再試行 CTA・A/B ループ再生（前後 1 秒）・折りたたみメトリクスを配置する。

## 5. 60–120fps Canvas Performance & CI Verification
- **Sing Canvas ゼロアロケーション規約**:
  - `media_frame_pos` を `withFrameNanos` で 1 フレーム 1 回読み、Draw フェーズのみへ遅延参照して Recomposition を 0 に保つ。
  - ページ切替時に正解ガイドバー群と原曲ニュアンスベクターパスを静的キャッシュし、Draw 内の再計算・オブジェクト確保を禁止する。
  - ゴールド塗りつぶしは `O(pixels)` の列ループや毎フレーム `clipRect` 連打を禁止し、**プリアロケート済み RLE スパン配列＋再生バー位置での単一 `clipRect(0, 0, playheadX, h)`** で描画する。歌唱ラインは固定長 `FloatArray` へフレーム差分のみ追記する。
- **Diagnosis 波形**: Int16 PCM を全量ロードせず、既存の `100fps rms_dbfs`（`< 240 KiB`）から `Dispatchers.Default` で `ImageBitmap`（`<= 2 MiB`）を 1 回生成する。
- **Don't**: `app/src/main/**` の生 `.dp`/`.sp` リテラル（トークン定義・テスト・`@Preview`・`0.dp`・`Dp.Hairline` 除外）、Unicode 絵文字（`U+2934` 等含む）、カード内カード、お世辞コピー、ビブラート等の強制加点ノルマ。
- **CI ゲート**: detekt / Android Lint（生 `.dp`/`.sp`・絵文字・ゼロお世辞チェック）および Roborazzi（`ubuntu-latest`, `360dp` × `1.0x / 1.3x`）。
