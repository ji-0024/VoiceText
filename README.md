# VoiceText（ボイステキスト）

**オフライン（Haas-ja-v1.5 ONNX）＋オンライン低遅延ストリーミング対応の日本語特化 Android 音声入力キーボード（IME）** です。  
月額サブスクリプション不要で、オフライン推論（無料）または自分の API キーを使う **BYOK（Bring Your Own Key）** 構成で動作します。

> **PayPay・銀行アプリ互換の安全設計**  
> Android 標準の `InputMethodService` のみで完結しており、`SYSTEM_ALERT_WINDOW`（重ねて表示）および `BIND_ACCESSIBILITY_SERVICE`（ユーザー補助）は一切使用しません。要求権限は `INTERNET` / `RECORD_AUDIO` / `VIBRATE` のみです。

---

## 主な機能

### 1. 4択エンジン切替（デフォルト：Haas オフライン）
設定画面のプルダウンおよびキーボード右上のバッジから、4種類の音声認識エンジンを切り替えられます。プロバイダーごとに API キーを個別保存するため、切替時の再入力は不要です。

- **Haas-ja-v1.5（オフライン）【デフォルト】**: API キー不要・端末内 ONNX（INT8 量子化）推論。一括高速モード＋適応型無音トリミング＋長文の息継ぎ裏先読みにより、録音中 CPU 負荷を抑えつつ低遅延で確定します。
- **Google Gemini Live**: WebSocket 双方向ストリーミングによる高精度な日本語文字起こし（プリウォーム接続・`customVocabulary` 辞書対応）。
- **Deepgram（Nova-3 日本語）**: `model=nova-3&language=ja`（16kHz linear16）による超低遅延 WebSocket ストリーミング（`keyterm` 辞書送信対応）。
- **AmiVoice API（日本語特化）**: 国産 WebSocket（WRP / `LSB16K`）対応・ログ保存なし（`/v1/nolog/`）切替スイッチ＆`profileWords` 辞書送信付き。

### 2. RAM 容量に応じた Haas 自動チューニング
端末の搭載メモリ（`ActivityManager.MemoryInfo.totalMem`）に応じて、Haas モデルの常駐・スレッド設定を自動で最適化します。

| 端末 RAM クラス | アイドル解放時間（初期値） | 推論スレッド数（初期値） | 動作方針 |
| :--- | :--- | :--- | :--- |
| **12GB / 16GB クラス**（10.5GB 以上） | `0秒`（完全常駐） | `6` | モデルをメモリ常駐させ即時認識 |
| **8GB クラス**（6.5GB 以上） | `300秒`（5分未使用で自動解放） | `4` | レスポンスとメモリ消費のバランス重視 |
| **6GB 以下** | `60秒`（1分未使用で自動解放） | `2` | メモリ圧迫を防止 |

- キーボード表示時（`onStartInputView`）に非同期プリロードを実行し、強いメモリ逼迫時（`onTrimMemory`）のみ安全に `OrtSession` を解放します。

### 3. 第3層 `LocalTextFormatter`（オフライン対応・遅延ほぼ 0ms）
4つのエンジンどれを使用しても、`InputConnection.commitText()` 直前に必ず以下のローカル後処理を適用します。

1. **固定置換ルール（`applyFixedReplacements`）**
   - 漢字読みテーブル（Unicode UCD + Google Mozc 人名読み・6,714漢字）を使った単一パス最長一致＋長音正規化＋誤爆防止ガードにより、日常語を壊さずオフラインで専門用語・人名・固有名詞の同音誤変換を即時補正します。
   - 権限不要の Android 標準 SAF（Storage Access Framework）で、`.txt`（`誤表記=>正表記`）・`.csv`（`,`）・`.tsv`（`\t`）・BOM 付き UTF-8 ファイルの **マージ／上書きインポート・エクスポート** に対応。
   - **業界別プリセット（ビジネス一般／IT・開発／医療・看護／介護・福祉）** の重複防止付き追記・削除、および既存ルールの **1タップ重複一括整理** に対応。
   - 口語の「スペース／すぺーす」を 0ms で全角スペース（`　`）へ変換（「駐車スペース」等の一般名詞は保護）し、AI 整文後も全角スペースおよび日本語直後の全角 `？` / `！` を保持します。
2. **句点ごとの自動改行・空行整形（`formatReadability`）**
   - `なし` / `1行改行（。\n）` / `空行あり（。\n\n・デフォルト）` を選択可能。文末・閉じ括弧直前・既存改行での二重改行を自動防止します。

### 4. その他の便利機能
- **第2層 AI 整文（任意・デフォルト OFF）**: Gemini API を使った文脈誤変換補正・言い直し統合・箇条書き化・アプリ別トーン切替（ビジネス／チャット／メモ）・選択テキストへの音声編集モードに対応（詳細仕様: [`SPEC_AQUA_FORMATTER.md`](SPEC_AQUA_FORMATTER.md)）。キーボード上部の `✨` / `✨AI` ボタンから 1 タップで ON/OFF 切替でき、設定画面から Google AI Studio / Cloud 請求レポートへ直接アクセスできます。
- **ささやき集音モード（全エンジン共通）**: 小声増幅＋息ノイズ低減をキーボード右上の `🤫` ボタンから 1 タップ切替。
- **マイボイス（Haas 声紋フォーカス＋他人・テレビ音声ブロック・完全オンデバイス）**: 端末内のみで自分の声紋を登録し、ReDimNet2 の声紋一致度ゲートでテレビや別人の声を除外しつつ自分の声を優先認識。
- **片手向け IME 操作**: ワンタップ／長押し録音、自動録音開始、録音中の画面スリープ自動防止（追加権限不要）、確定後の元のキーボード（ATOK / Gboard 等）への自動復帰、録音中そのまま検索／改行、`⌫` 左スライド全削除＋`↶ 戻す`。

---

## 対応エンジンと検証状況

| エンジン | 内部ID | 方式 / キー要否 | 検証状況 |
| :--- | :--- | :--- | :--- |
| **Haas-ja-v1.5（オフライン）** | `haas_offline` | 端末内 ONNX / **APIキー不要**（モデル約685MBを初回DL） | **動作確認済み**（デフォルト） |
| **Google Gemini Live** | `gemini_live` | WebSocket / BYOK（Gemini APIキー） | **動作確認済み** |
| **Deepgram（Nova-3 ja）** | `deepgram` | WebSocket / BYOK（Deepgram APIキー） | **実装済み・単体テスト済み**（実機疎通は要APIキー検証） |
| **AmiVoice API（日本語特化）** | `amivoice` | WebSocket / BYOK（AmiVoice APPKEY） | **動作確認済み**（`/v1/nolog/` 実機検証済み） |

---

## セットアップ手順

### 動作環境
- Android 8.0（API 26）以上（推奨：Android 13〜15）
- ビルド環境（ソースからビルドする場合）：Android Studio（JDK 17） / `compileSdk = 35`

### 方法 A：GitHub Releases から APK を導入する
1. 本リポジトリの **Releases** ページから最新の `.apk` ファイルを Android 端末へダウンロードします。
2. ダウンロードした APK をタップし、案内に従って「不明なアプリのインストール」を許可してインストールします。
3. アプリ **「VoiceText」** を起動し、下の「初期設定」を実施します。

### 方法 B：Android Studio でソースからビルドする
```bash
git clone https://github.com/ji-0024/VoiceText.git
cd VoiceText
./gradlew :app:assembleDebug
```
1. Android Studio でプロジェクトルートを開き、Gradle Sync を完了させます。
2. 実機またはエミュレータを接続して **Run (`app`)** を実行するか、生成された `app/build/outputs/apk/debug/app-debug.apk` を `adb install -r app/build/outputs/apk/debug/app-debug.apk` でインストールします。

### アプリの初期設定
1. アプリ **「VoiceText」** を開き、マイク権限を許可します。
2. **「① 音声キーボードを有効にする」** から **VoiceText** を ON にします。
3. 利用するエンジンをプルダウンから選択し、準備します。
   - **Haas（オフライン・デフォルト）**: **「Haasモデルをダウンロード（約685MB）」** を実行（Wi-Fi 推奨・途中中断しても再開可能）。
   - **オンライン各エンジン**: 選択したプロバイダーの API キー（または APPKEY）を入力して保存。
4. 任意の入力欄を開き、画面右下のキーボード切替ボタン（🌐 / ⌨️）から **VoiceText** を選んで音声入力を開始します。

---

## プライバシー・セキュリティ方針

- **開発者サーバー非経由（BYOK 構成）**: 本アプリには開発者管理の中継サーバーや解析テレメトリは一切存在しません。音声データおよび API キーは、オンラインエンジン選択時にユーザーが選択した公式 API エンドポイント（Google / Deepgram / AmiVoice）へ端末から直接送信されます。
- **端末内ローカル保存**: API キー・カスタム辞書・置換ルール・マイボイス声紋データは端末内専用ストレージにのみ保存されます（`android:allowBackup="false"` 指定済み）。
- **パスワード欄保護ガード**: `EditorInfo.inputType` がパスワード系（`TYPE_TEXT_VARIATION_PASSWORD`、`VISIBLE_PASSWORD`、`WEB_PASSWORD`、`NUMBER_VARIATION_PASSWORD`）の入力欄では、**カーソル前後・選択テキストの取得、外部オンライン ASR 送信、および第2層 AI 整文送信をすべて遮断**します。
- **オフライン完全完結モード**: `Haas-ja-v1.5` を選択し第2層 AI 整文を OFF（デフォルト）にしている場合、モデル初回ダウンロード以外の認識・声紋フォーカス・固定置換・改行整形はすべて端末内で完結し、音声やテキストは一切外部へ送信されません。
- **最小限の権限**: 危険権限（オーバーレイ描画・ユーザー補助サービス）は不使用です。

---

## 開発・テスト

### 主なディレクトリ構成
```text
app/src/main/java/com/example/voicefloat/
├── StreamingAsrClient.kt     # 4プロバイダー定義 (AsrProvider) & 共通 WebSocket インターフェース
├── HaasOnnxEngine.kt         # Haas-ja-v1.5 ONNX INT8 オフライン推論エンジン
├── HaasModelManager.kt       # HuggingFace レジューム対応モデルダウンローダ
├── HaasVoiceprintManager.kt  # オンデバイス声紋フォーカス（マイボイス）
├── GeminiLiveAsrClient.kt    # Google Gemini Live クライアントラッパー
├── AmiVoiceAsrClient.kt      # AmiVoice WebSocket (WRP) クライアント
├── DeepgramAsrClient.kt      # Deepgram Nova-3 WebSocket クライアント
├── WhisperAudioProcessor.kt  # ささやき集音モード音声前処理
├── VoiceFloatImeService.kt   # IME 本体（UI・操作・3層パイプライン・メモリ解放）
├── MainActivity.kt           # 設定画面（4択プルダウン・モデル管理・SAF I/O）
├── Prefs.kt                  # 設定永続化・RAM自動チューニング
└── format/
    ├── TextContextCollector.kt # 第1層：アプリ種別判定・文脈収集・パスワード保護
    ├── PromptTemplates.kt      # 第2層：整文プロンプト（STANDARD / LIGHT）
    ├── GeminiPostFormatter.kt  # 第2層：Gemini 高速 SSE 整文
    └── LocalTextFormatter.kt   # 第3層：固定置換（最長一致単一パス）＆句点改行
```

### ビルド・ユニットテスト
```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

---

## コントリビューション（協力歓迎）

バグ報告・改善提案・Pull Request を歓迎します。特に以下の領域は着手しやすく、ご協力を募集しています。

1. **Deepgram の実機検証・AmiVoice 機能拡充のフィードバック**
   - `DeepgramAsrClient.kt`（Nova-3 日本語）の実機検証レポートや、`AmiVoiceAsrClient.kt` の専門エンジン切替（医療・ビジネス等）など、長期動作確認や改善 PR を募集しています。
2. **UI / UX デザイン改善**
   - 設定画面およびキーボード画面のレイアウト洗練、ダーク／ライトテーマの視認性向上、Material 3 / Jetpack Compose 化などのデザイン改善を歓迎します。
3. **対応エンジンの追加・業界別プリセット拡充**
   - 共通インターフェース [`StreamingAsrClient`](app/src/main/java/com/example/voicefloat/StreamingAsrClient.kt) を実装した新たな音声認識プロバイダーの追加や、[`LocalTextFormatter.kt`](app/src/main/java/com/example/voicefloat/format/LocalTextFormatter.kt) の業界別プリセット（法務・教育・建築など）の拡充も大歓迎です。

> Issue や PR は日本語・英語どちらでもお気軽にどうぞ！

---

## ライセンス・謝辞・免責事項

- **本アプリのライセンス**: 本リポジトリのソースコードは **MIT License** のもとで公開されています（詳細は [`LICENSE`](LICENSE) を参照）。
- **利用しているオープンソースモデル・ライブラリ**:
  - **[Haas-ja-v1.5-ONNX](https://huggingface.co/third-intelligence/Haas-ja-v1.5-ONNX)**（Third Intelligence）— **Apache License 2.0**
  - **ReDimNet2**（声紋抽出モデル `speaker.onnx`）— **MIT License**
  - **[ONNX Runtime](https://github.com/microsoft/onnxruntime)** — **MIT License**
  - **[OkHttp](https://github.com/square/okhttp)** / **AndroidX** — **Apache License 2.0**
  - **[Unicode UCD (Unihan_Readings.txt)](https://www.unicode.org/Public/UCD/latest/ucd/)**（漢字読みテーブル `kanji_readings.tsv` の元データ）— **Unicode-3.0 License**
  - **[Google Mozc (`single_kanji.tsv`)](https://github.com/google/mozc)**（日本語人名読み・名乗りデータの元データ）— **BSD-3-Clause License**
  - ※ 上記のモデルファイル本体は本リポジトリおよび APK には同梱しておらず、利用者の操作により各配布元から端末へ直接ダウンロードされます。
- **外部 API（BYOK）について**:
  - Google Gemini API / Deepgram API / AmiVoice API の利用に伴うアカウント登録・API キー管理・利用料金・利用規約の遵守は、すべて利用者ご自身の責任で行ってください。
- **免責事項**: 本ソフトウェアは現状有姿（AS IS）で提供され、動作の完全性・正確性・特定目的への適合性について一切の保証を行いません。本アプリおよび各外部 API の利用により生じた損害（誤変換・意図しない送信・API 課金等を含む）について、作者は一切の責任を負いません。
