# AGENTS.md — miswolf 開発運用憲法

Target Repository Path: `AGENTS.md`
Version: `1.1.0` (Basic Design v1.1.0 Frozen after 5-Panel Audit)

## 1. プロジェクト概要
`miswolf` は、完全オンデバイスで動作する Android 向け OSS 歌唱練習アプリである（GitHub OSS 公開のみ、Play Store 配布予定なし）。
- 0秒ソロ即時診断（楽曲ファイル不要）と、ローカル楽曲インポートによるオンデバイス音源分離・原曲ボーカル比較のハイブリッド構成。
- 誇張やお世辞を排し、観測された事実・物理的原因・今すぐ試せる1アクションのみを提示する。
- 歌唱者の固有の歌声（個性）を不当に矯正せず、明確な課題（`priority_issues`）・個性オプション（`timbre_options`）・任意の表現アドバイス（`expression_advice`、加点対象外）の **3区分** で分離提示する。

## 2. 参照ドキュメント（Single Source of Truth）
作業開始前に必ず以下を確認すること。
1. `.agents/rules.md`: コーディング規約・データ契約・ライセンス制約・CI ゲート（v1.1.0）。
2. `docs/BASIC_DESIGN.md`: BD-1〜BD-6 および T-07 横断統合・v1.1.0 改訂を凍結した基本設計マスター。
3. `docs/DESIGN.md`: UI トークン（WCAG 2.1 AA / CVD 対応）・画面仕様・60–120fps Canvas 規約・UI CI ガードレール（v1.1.1）。
4. `docs/TODO.md`: 詳細設計（DD-T01〜DD-T08）および M0〜M4 マイルストーンと検証基準。

## 3. 設計・開発の基本原則
- **SOLID / KISS / YAGNI / DRY**: 責務を1つに絞り、境界には必ず DI（コンストラクタ注入）を用いる。不要な抽象化や将来予測だけのコードを書かない。
- **ゼロプレースホルダ**: ダミー実装・空スタブ・`TODO` 残置・ハードコード仮値でのコミットを禁止する。
- **コメント規約**: 「何をしているか（What）」のコメントを書かない。必要な場合のみ「なぜそうするか（Why / 物理的・OS制約上の根拠）」を簡潔に記す。
- **ステップ・バイ・ステップ実行**: 着手前に完了条件（検証コマンド・期待結果）を固定し、1ステップ完了ごとに実測検証する。

## 4. Git・ブランチ・レビュー運用
- **Worktree 分離**: 機能開発・修正は必ず `git worktree` で独立ブランチを切って作業する。
- **コミット粒度**: 1コミット = 1変更理由。規約変更・リファクタ・機能追加を混在させない。
- **ナイーブサブエージェント監査**: PR マージ前および重要設計変更時は、コンテキストを隔離した独立レビュー（全体・部分・分野別・コード・最適化の5視点、3点フォーマット `該当箇所 / 根拠 / 具体的な改善案`）を通過させること。
- **契約優先変更**: C++ (`cpp/dsp_core`) と Kotlin (`core-domain`) の境界を変更する場合は、先に `contracts/v1/fixtures/*.json` とバイナリゴールデンヘッダ仕様を更新し、両側の round-trip テストを緑にしてから上位層を変更する。

## 5. ローカル検証ハーネス（マージ前必須）
変更内容に応じ、以下をローカルおよび CI で通過させること。
1. **C++ DSP 単体・サニタイザ検証**: Linux 上で `ctest` を `ASan+UBSan` ビルドと `TSan` ビルドの2系統で実行（合成波形回帰・ノート量子化/ビブラート/しゃくり境界・`format_version = 2` バイナリ検証・RT非アロケーション検証含む）。
2. **純粋 Kotlin JVM 診断エンジン検証**: `:core-domain:test`（3区分ルール順序シャッフル決定性テスト、`expression_advice` 非加点・Tier-0/声帯負荷抑止テスト、契約フィクスチャ round-trip テスト、`ignoreUnknownKeys = false`）。
3. **UI / 静的解析 / スクリーンショット検証**: detekt / Android Lint（生 `.dp`/`.sp` 禁止、Unicode 絵文字禁止、ゼロお世辞コピー検証）および Roborazzi（`ubuntu-latest` `x86_64`, `360dp` x `fontScale 1.0f / 1.3f`）。
4. **16KB ページサイズ・ライセンス検証**: 全 ABI の全 `.so` に対する `llvm-readelf -l`（`Align >= 0x4000`）、APK `zipalign` 16KB 境界チェック、依存ライセンス検査（MIT / Apache-2.0 のみ許可）および `THIRD_PARTY_NOTICES` 整合確認。
