# VoiceText（ボイステキスト）整文パイプライン 実装仕様書（SPEC_AQUA_FORMATTER.md）

## 1. 目的・設計方針
既存の Android 音声入力キーボード（IME）アプリに、**「口語の雑多な発話を、そのまま送信・保存できる自然な日本語の完成文へ整える」3層パイプライン** を組み込む。

- **既存互換性の維持**:
  - `InputMethodService`（IME）方式を維持する（`SYSTEM_ALERT_WINDOW` / `BIND_ACCESSIBILITY_SERVICE` は一切使用しない）。
  - 既存の `Gemini Live` / `Haas-ja-v1.5（ONNX INT8）` の切替構造、ワンタップ録音／長押し録音、パスワード欄ガードを壊さないこと。
- **役割分担（3層アーキテクチャ）**:
  1. **第1層：文脈・辞書収集**（入力中アプリのパッケージ名、カーソル直前テキスト、ユーザー辞書）
  2. **第2層：AI整文（Gemini）**（フィラー除去、言い直し統合、箇条書き等の自動構造化、アプリ別トーン切替）
  3. **第3層：ローカル後処理（Kotlin）**（句点ごとの改行・空行整形 `formatReadability()`。遅延0ms・AIのブレ防止）

---

## 2. ディレクトリ構成（追加・変更対象）
```text
app/src/main/java/com/example/voicefloat/
├── format/
│   ├── TextContextCollector.kt   # 第1層：アプリ種別判定・カーソル直前テキスト取得（パスワード欄保護）
│   ├── GeminiPostFormatter.kt    # 第2層：Gemini API による高速整文（thinkingBudget=0, temperature=0.0）
│   ├── LocalTextFormatter.kt     # 第3層：formatReadability()（句点改行・空行整形）
│   └── PromptTemplates.kt        # System Instruction（標準版／超軽量版）
├── VoiceFloatImeService.kt       # 3層パイプライン呼び出し統合
├── Prefs.kt                      # 設定項目追加
└── MainActivity.kt               # 設定UI追加
```

---

## 3. 各層の詳細仕様

### 3.1 第1層：文脈・辞書収集 (`format/TextContextCollector.kt`)
- **パスワード欄保護（必須）**:
  - `EditorInfo.inputType` を確認し、パスワード系（`TYPE_TEXT_VARIATION_PASSWORD`、`TYPE_TEXT_VARIATION_VISIBLE_PASSWORD`、`TYPE_TEXT_VARIATION_WEB_PASSWORD`、`TYPE_NUMBER_VARIATION_PASSWORD`）の場合は、カーソル前テキスト取得および外部API送信を一切行わない。
- **アプリ種別判定（`AppTone` enum）**:
  - `currentInputEditorInfo?.packageName` から以下の4カテゴリへマッピングする。
    - `BUSINESS`: `com.google.android.gm`, `com.microsoft.office.outlook`, `com.Slack`, `com.microsoft.teams`, `jp.co.cybozu.*` 等
    - `CHAT`: `jp.naver.line.android`, `com.google.android.apps.messaging`, `com.whatsapp`, `com.discord` 等
    - `NOTE`: `md.obsidian`, `com.google.android.keep`, `notion.id`, `com.google.android.apps.docs.editors.docs` 等
    - `DEFAULT`: 上記以外
- **カーソル直前テキスト取得**:
  - `currentInputConnection?.getTextBeforeCursor(100, 0)?.toString()` で最大100文字を取得する。
  - 取得したテキストは「重複や接続を自然にするための参照のみ」に使い、出力に含めないようプロンプトで制約する。
- **ユーザー辞書**:
  - `Prefs.customDict` を改行分割し、空行・前後空白を除去してプロンプトへ注入する。

### 3.2 第2層：AI整文 (`format/GeminiPostFormatter.kt`)
- **呼び出し条件**:
  - `Prefs.apiKey` が設定されており、パスワード欄ではなく、かつ以下のいずれかに該当する場合に実行する。
    - `asr_engine == "gemini_live"` で「高精度整文（`enable_post_format`）」がONのとき
    - `asr_engine == "haas_onnx"` で「Haas出力をGeminiで再整文する（`post_format_with_gemini`）」がONのとき
    - 選択テキストに対する編集モード起動時
  - **オフライン／APIキー未設定／通信失敗時のフォールバック**:
    - クラッシュさせず、元の認識テキストをそのまま第3層（`LocalTextFormatter`）へ通して入力欄へ挿入する。
- **APIパラメータ（低遅延最優先）**:
  - モデル名: `Prefs.formatModelName`（既存の整文用モデル設定を利用）
  - `temperature`: `0.0`
  - `thinkingBudget`: `0`（対応モデルの場合、思考トークンを抑制して最速化）
  - タイムアウト: 接続 `5秒` / 読み取り `8秒`（タイムアウト時は元テキストへフォールバック）
- **System Instruction (`format/PromptTemplates.kt`)**:
  - 標準版（`STANDARD` — 精度重視、デフォルト）と超軽量版（`LIGHT` — 速度・トークン節約重視）を切り替え可能。

### 3.3 第3層：ローカル後処理 (`format/LocalTextFormatter.kt`)
- **句点ごとの改行整形（全エンジン共通・遅延0ms）**:
  - AI整文を通した場合も通さない場合も、`InputConnection.commitText()` の直前に必ず `formatReadability()` を通す。
  - 箇条書き行や既存の改行と二重にならないようガードする。

---

## 4. `Prefs.kt` への追加・確認項目
既存キー名は変更せず、不足分のみ追加する。

| キー名 | 型 | デフォルト値 | 用途 |
| :--- | :--- | :--- | :--- |
| `prompt_mode` | String | `"STANDARD"` | `"STANDARD"` / `"LIGHT"` |
| `line_break_mode` | String | `"BLANK_LINE"` | `"NONE"` / `"SINGLE"` / `"BLANK_LINE"` |
| `enable_context_before_cursor` | Boolean | `true` | カーソル直前100文字を文脈参照するか |
| `enable_auto_app_tone` | Boolean | `true` | アプリ別トーン切替を有効にするか |
| `post_format_with_gemini` | Boolean | `false` | Haas利用時に後段でGemini整文を通すか |

---

## 5. 設定画面 (`MainActivity.kt`) への追加UI
1. **整文プロンプトモード**: ラジオボタン（`標準版（精度重視）` / `超軽量版（速度・トークン節約）`）
2. **句点ごとの改行設定**: ラジオボタン（`なし` / `1行改行（。\n）` / `空行あり（。\n\n）`）
3. **文脈・トーン連携スイッチ**:
   - `カーソル直前の文脈を参照する`（ON/OFF）
   - `アプリ別にトーンを自動切替する`（ON/OFF）
   - `Haas出力をGeminiで再整文する`（ON/OFF、デフォルトOFF）
4. **カスタム辞書入力欄**（改行区切り）

---

## 追加仕様：第3層 固定置換ルール・インポート機能（オフライン対応）

### 目的
Gemini API（第2層）を通さない**完全オフライン運用時（Haas単体）でも遅延ほぼ0ms**で、専門用語・固有名詞などの決まりきった誤変換を確実に補正できるようにする。また、大量のルールを手入力せずに済むよう、テキスト／CSVファイルのインポート（およびバックアップ用エクスポート）機能を追加する。

### 1. 処理順序（`LocalTextFormatter.kt`）
`InputConnection.commitText()` の直前に、必ず以下の順序で実行する。

1. **固定置換ルール適用（`applyFixedReplacements()`）**（`enable_fixed_replacements == true` のとき）
2. **句点改行・空行整形（`formatReadability()`）**

### 2. 置換ルールのフォーマット仕様
1行につき1ルールとし、コメント行（`#` 始まり）および空行は無視する。

- **基本形式**: `誤表記=>正表記`（例: `ぎじろく=>議事録`、全角 `＝＞` や `→` にも対応）
- **インポート時の互換形式**: CSV（`誤表記,正表記`）および TSV（`誤表記\t正表記`）も自動判別して取り込む。
  - `from,to` や `誤表記,正表記` 等のヘッダー行はスキップする。
  - BOM付きUTF-8（先頭 `\uFEFF`）を除去して読み込む。

### 3. `LocalTextFormatter.kt` の実装仕様
- 設定文字列キャッシュによりルール変更時のみ再構築（遅延ほぼ0ms）。
- `誤表記` の文字数が長い順（降順）の単一パス正規表現で最長一致優先・連鎖置換防止。
- 空キー除外、重複時は後発優先。

### 4. `Prefs.kt` への追加項目
| キー名 | 型 | デフォルト値 | 用途 |
| :--- | :--- | :--- | :--- |
| `enable_fixed_replacements` | Boolean | `true` | 第3層の固定置換を有効にするか |
| `fixed_replacement_rules` | String | `""` | 改行区切りの固定置換ルール本体 |

### 5. インポート／エクスポートUI（`MainActivity.kt`）
Storage Access Framework（SAF：`OpenDocument` / `CreateDocument`）を使用し、ストレージ権限不要でマージ／上書きインポート、エクスポート、業界別プリセット（ビジネス一般／IT・開発／医療・看護／介護・福祉）追記を提供する。

---

## 追加仕様：音声認識エンジン 4択プルダウン切替（`StreamingAsrClient`）

### 目的
デフォルトを **Haas-ja-v1.5（完全オフライン・常駐）** とし、オンラインの日本語リアルタイム WebSocket ストリーミング API を 3 種（Google Gemini Live / AmiVoice API / Deepgram Nova-3）からプルダウン（`Spinner`）で切り替えられるようにする。全4エンジンで第3層（固定置換＋句点改行）を共通適用する。

### 1. 4択プロバイダー（`AsrProvider`）
- `haas_offline`（デフォルト）: Haas-ja-v1.5（オフライン・RAM容量別自動チューニング＋`onTrimMemory`解放）
- `gemini_live`: Google Gemini Live（既存実装ラップ）
- `amivoice`: AmiVoice API（WebSocket `/v1/nolog/` 優先、`lsb16k`、`-a-general`）
- `deepgram`: Deepgram Nova-3 日本語（WebSocket `model=nova-3&language=ja&encoding=linear16&sample_rate=16000`）

### 2. `Prefs.kt` キー（プロバイダー別保存）
- `asr_provider`（デフォルト `"haas_offline"`）
- `gemini_api_key`（既存 `api_key` と互換引き継ぎ）
- `amivoice_api_key` / `amivoice_nolog`（デフォルト `true`）
- `deepgram_api_key`
- `enable_post_format` / `post_format_with_gemini`（デフォルト `false`）


