# miswolf

<p align="center">
  <img src="assets/icon_miswolf.png" alt="miswolf icon" width="144" />
</p>

<p align="center">
  完全オンデバイスで動作する Android 向け OSS 歌唱練習アプリ。<br />
  0秒ソロ即時診断とローカル楽曲のオンデバイス音源分離・同期比較を両立します。
</p>

## コンセプト

- **0秒ソロ即時診断**: 楽曲ファイルなしですぐに録音し、音程・安定度・発声負荷をその場で確認できます。
- **オンデバイス音源分離（カラオケ比較）**: 手元のローカル音源を端末内で分離し、原曲ボーカルと自分の歌声を同期比較できます（外部送信なし）。
- **お世辞ゼロ・個性保護**: 水増し採点や誇張を排し、観測された事実・物理的原因・1アクションだけを提示します。ハスキーさやグルーヴなど安定した特徴は「個性として残す / 任意で調整する」の2択で分離表示します。
- **厳格な OSS ライセンス**: コア実装・依存ライブラリは **MIT / Apache-2.0 のみ**で構成します（GPL / LGPL / FFmpeg / `libFLAC` / OFL フォント同梱を禁止）。

## システム全体構成

### 5層アーキテクチャとモジュール境界

```mermaid
flowchart TB
    APP["1. app (Jetpack Compose / FGS / MediaCodec / ThermalGovernor / DI)"]
    DOM["2. core-domain (Pure Kotlin JVM · android.* ゼロ)"]
    ML["3. ml-separation (Pure Kotlin JVM · Tukey OLA / ONNX Session契約)"]
    AUD["4. cpp/audio_engine (Oboe + JNI → libmiswolf_native.so)"]
    DSP["5. cpp/dsp_core (Pure C++17 STATIC · Linux ctest)"]

    APP -->|"FloatArray / DTO"| DOM
    APP -->|"44.1kHz chunks"| ML
    APP -->|"JNI (DirectByteBuffer閉塞)"| AUD
    AUD -->|"Static Link"| DSP
    ML -. "直接リンク禁止" .-> DSP
```

### 2経路パイプラインと排他・サーマル制御

```mermaid
flowchart LR
    subgraph SOLO["経路 A: 0秒ソロ即時診断"]
        MIC["マイク (Oboe FAST/MMAP)"] --> RT["リアルタイム DSP (YIN)"]
        RT --> VIT["オフライン解析 (Banded Viterbi)"]
    end

    subgraph KARAOKE["経路 B: ローカル楽曲分離 (最大10分)"]
        SAF["SAF / MediaCodec + ポリフェーズFIR"] --> ONNX["ONNX 分離 (umxhq / htdemucs)"]
        ONNX --> CACHE["48kHz Int16 PCM + ref_features.bin"]
    end

    VIT --> DIAG["3区分診断エンジン (Tier-0 ガード → 優先課題≤3 + 個性選択肢≤2 + 任意表現アドバイス≤2)"]
    CACHE --> DIAG
    MIC -. "録音/再生開始 → 分離を一時停止" .-> ONNX
```

### 画面遷移（Plan B: 3タブ + 2集中画面）

```mermaid
flowchart LR
    H["1. Home (0秒ソロ / 設定・キャッシュ)"] --> S["4. Sing (全幅Canvas + 下部25%片手操作)"]
    K["2. Karaoke (SAF取込 / 永続分離ミニバー)"] --> S
    S -->|"< 250ms"| D["5. Diagnosis List (3区分: 優先課題≤3 + 個性選択肢≤2 + 任意表現アドバイス≤2 + Half/Peek CorrectionDetail)"]
    D -->|"この課題で再試行"| S
    G["3. Growth (軽量サマリ推移)"] -. "過去テイク再閲覧" .-> D
```

## 主要スペックと設計予算

| 項目 | 仕様・予算 |
| :--- | :--- |
| 対象 SDK / ビルド | `compileSdk = 35` / `targetSdk = 35` / `minSdk = 29` (Android 10+)・`AGP 8.7.3`・`NDK 28.0.13004108`・`CMake 3.22.1`・16KB ページ対応 |
| DSP 統一時間軸 | 48,000 Hz モノラル・`frame = 2048`・`hop = 480`（100 fps）・共有 4096 実 FFT |
| 音源分離モデル | デフォルト: `umxhq` vocals-only（~35.6 MB, MIT・アプリ非同梱） / オプトイン（6GB+ RAM 限定）: `htdemucs`（~166 MB, MIT・アプリ非同梱） |
| ピーク RAM 予算 | `docs/BASIC_DESIGN.md` 基準: `htdemucs` オプトイン時 `~1.1 GB RAM`（6GB+ 端末限定）、Oboe `<= 2 MiB`、SoA DirectByteBuffer `<= 6 MiB`、診断波形 `ImageBitmap <= 2 MiB` |
| 診断遷移 SLA | UI スケルトン `< 16ms`・Viterbi + 1パス診断 + 波形 `ImageBitmap` 描画 **p95 < 250ms** |
| キャッシュ保護 | `ActiveTakeLease` 参照カウント＋2段階削除・512 MiB（最大 1 GiB）PCM LRU（軽量サマリ JSON は独立保持） |

## 設計ドキュメント

- [`AGENTS.md`](AGENTS.md) — 開発運用憲法・Git ワークフロー・検証ハーネス
- [`.agents/rules.md`](.agents/rules.md) — コーディング規約・データ契約・ライセンス制約・CI ゲート
- [`docs/BASIC_DESIGN.md`](docs/BASIC_DESIGN.md) — 基本設計マスター仕様（BD-1〜BD-6 + 横断統合 T-07 凍結版）
- [`docs/DESIGN.md`](docs/DESIGN.md) — UI / UX デザインシステム（`awesome-design-md` 形式準拠・WCAG 2.1 AA・CI ガードレール）
- [`docs/ui-preview.html`](docs/ui-preview.html) — Pixel 9a 向けインタラクティブ UI プロトタイプ（単一 HTML）
- [`docs/TODO.md`](docs/TODO.md) — 詳細設計（DD-T01〜DD-T08）および実装ロードマップ（M0〜M4）
- [`docs/verification/M4-01_device_hardening_checklist.md`](docs/verification/M4-01_device_hardening_checklist.md) — 実機ハードニング・サーマル・アクセシビリティ検証チェックリスト
- [`CONTRIBUTING.md`](CONTRIBUTING.md) — 開発環境・モジュール境界・ライセンス規約・PR 手順
- [`CHANGELOG.md`](CHANGELOG.md) — リリースノート（`v0.1.0`）
- [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) — 同梱依存ライブラリ・モデル・開発ツールのライセンス一覧

## ステータス

現在 **`v0.1.0`（M0〜M4 実装・オフライン CI 検証完了）** です。[`docs/verification/M4-01_device_hardening_checklist.md`](docs/verification/M4-01_device_hardening_checklist.md) の実機検証 6 項目は現在すべて **未実施（`PENDING`）** です。また、`v0.1.0` の `release` ビルドは未署名（unsigned）かつ `isMinifyEnabled = false` です。

## License

MIT License — 詳細は [`LICENSE`](LICENSE) を参照してください。
