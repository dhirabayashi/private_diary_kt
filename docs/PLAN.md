# private_diary_kt 計画書（作るもの／作らないもの）

元プロジェクト: https://github.com/dhirabayashi/private_diary_go
（Go + React/TS、約 7,000 行。SQLite・chi・uuid・React・TanStack Query・Tailwind 等に依存）

## 0. 基本ルール

| 区分 | ルール |
|---|---|
| 本体（バックエンド・フロントエンドの実行時コード） | **Kotlin 標準ライブラリ**と**プラットフォーム標準ライブラリ**（JDK / ブラウザ API）以外の依存を禁止する |
| 対象外（自由に使える） | ビルドツール（Gradle, GraalVM native-image, webpack 等 Kotlin/JS ツールチェーン）、テストツール（kotlin.test, JUnit, ファジング, 静的解析）、CI |
| 配布形態 | 元プロジェクトと同じく **単一バイナリ**（フロントエンド成果物を埋め込み）を起動するだけで動作する |
| 最終目標 | 段階的に、**インターネットに公開しても問題ない**セキュリティ水準へ引き上げる |

### 0.1 「外部依存」の定義と強制

**本体に外部依存を一つも入れない。** 本体とは、配布するバイナリに入るものすべて（埋め込むフロントエンドのバンドルを含む）を指す。

| 区分 | 該当するもの | 本体での扱い |
|---|---|---|
| 許可 | `kotlin-stdlib`（JVM / JS）、JDK（GraalVM native-image のランタイムを含む）、ブラウザ API | 使ってよい（0.2 節の境界に従う） |
| 許可（stdlib の一部として扱う） | `org.jetbrains:annotations`（`kotlin-stdlib` が依存している、実行時に何もしない注釈だけのライブラリ。`./gradlew dependencies` で確認済み）、`kotlin-dom-api-compat`（元は Kotlin/JS の stdlib に入っていた DOM の宣言を切り出したもの。**M0 で確認済み: Kotlin/JS の Gradle プラグインが自動で追加する**）。なお Kotlin/JS では `kotlin-stdlib` が `kotlin-stdlib-js` に解決されるので、これも stdlib として許可する | 許可リストに明記する。これ以外の推移的依存が増えたらチェックで落とす |
| 許可 | このリポジトリ内の自作モジュール（`lib/*`、`framework/*`、`shared` など） | Gradle の**プロジェクト依存**としてだけ参照する |
| **禁止** | `kotlin-reflect`、kotlinx 系（coroutines、serialization、datetime、html、browser、io）、kotlin-wrappers、npm パッケージ、Maven Central のあらゆるライブラリ | — |
| **禁止** | 実行時ライブラリを必要とするコンパイラプラグイン（kotlinx.serialization など） | — |
| **禁止** | 自作フレームワークを別リポジトリに分け、成果物（jar）として取り込むこと | フレームワークもこのリポジトリ内のモジュールとして持つ |
| 対象外 | テストだけで使うもの（kotlin.test、JUnit、ファジングツール、jsdom 等）、ビルドツールとその Gradle プラグイン、CI | 使ってよい。**ただし本体に漏れてはいけない** |

ルールの強制（M0 で用意し、CI で毎回実行する。実装は `build-logic/`）:

- **JVM**: `runtimeClasspath` を解決した結果が、`kotlin-stdlib`・`org.jetbrains:annotations`・自作モジュールだけであることを検証する。それ以外があればビルドを失敗させる。
- **JS**: Kotlin/JS が生成する `package.json` の実行時依存が空であることを確認する。バンドルに含まれるモジュールの一覧が、Kotlin の stdlib（`kotlin-dom-api-compat` を含む）と自作モジュールだけであることを確認する。**JS 側の検査はこの依存チェックまでとする。** 0.2 節の禁止 API の検査（forbidden-apis）は JVM のバイトコードだけが対象で、JS には同等の手段を用意しない。JS の本体から呼べるのは stdlib・自作モジュール・ブラウザ API だけなので、依存チェックが通れば境界は守られる。
- **バイナリ**: native-image のビルドレポートに含まれるパッケージを許可リストと照合する。
  - 実装（M0）: native-image が出力する `reports/used_packages_*.txt`（バイナリに入ったパッケージの一覧）を `checkNativeImagePackages` で照合する。許可は JDK と GraalVM のランタイム、`kotlin`、`org.jetbrains.annotations`、このリポジトリのパッケージ（`diary`）だけ。JDK には macOS 版の java.base にある `apple.security`（キーチェーンの KeyStore）も含める（M6 で `KeyStore` を使い始めて入った）。
  - 解析の段階で定数に畳み込まれて消えたコードは、バイナリに入らないので一覧にも出ない（検査の対象はバイナリに実際に入ったコード）。依存そのものは JVM のクラスパスの検査で別に止まる。
- **テスト用の依存**: `testImplementation` 系の構成だけに置く。本体側の構成へ追加しようとするとチェックで落ちるようにする。

### 0.2 「プラットフォーム標準ライブラリ」の使用境界

JDK は巨大で、制限なく使うと「自作」の意味が薄れる。そこで JDK は **OS・暗号・並行性との境界** だけに使い、**プロトコル・データ形式・アプリ層はすべて自作**する、という線を引く。

| 区分 | JDK の機能 | 扱い |
|---|---|---|
| ✅ 使う（OS 境界） | ソケットとアドレスのクラスに限る（`ServerSocketChannel`・`SocketChannel`・`ServerSocket`・`Socket`・`InetAddress`・`InetSocketAddress`・`UnixDomainSocketAddress`）、`java.nio.file` / `FileChannel`（`force`・`lock`）、FFM（`java.lang.foreign`。`fcntl` の呼び出し用）、スレッド（仮想スレッド）、`java.util.concurrent` のロック・アトミック・スレッドプール、環境変数、シャットダウンフック、時計 | 自作不可能、または自作しても OS 呼び出しのラッパーになるだけ |
| ✅ 使う（暗号） | `SecureRandom`、`MessageDigest`、`Mac`（HMAC）、`SecretKeyFactory`（PBKDF2）、`Cipher`（AES-GCM）、`javax.net.ssl`（TLS） | **セキュリティ目標と矛盾するため、暗号の基本部品と TLS は自作しない**（後述） |
| ❌ 使わない（自作する） | `java.util.zip`（Inflater/Deflater/CRC32/Zip*Stream）、`java.net` のソケット以外（`URI`・`URL`・`URLEncoder`・`URLDecoder`・`IDN`・`HttpCookie` など）、`com.sun.net.httpserver`、`java.net.http`、`java.time`、`java.text`、`javax.imageio`、`java.util.logging`、`java.util.regex` の直接利用、JDBC、`java.nio.charset` の直接利用（`CharsetDecoder` など）、`java.util` のソート済みコレクション（`TreeMap`・`ConcurrentSkipListMap` など）、リフレクションに頼るシリアライズ | 自作の対象 |
| 補足 | `java.util` の基本的なコレクション | Kotlin の stdlib の `ArrayList`・`HashMap` などは JVM では `java.util` そのものなので、**stdlib の API を通して使う分は許可**する。`java.util` を直接 import して使うのは、上の「使う」に挙げたものだけにする |
| Kotlin stdlib | `Regex`、`kotlin.io.encoding.Base64`、`kotlin.uuid.Uuid`、`kotlin.time`（`Instant`/`Clock` を含む）、`encodeToByteArray` / `decodeToString` | stdlib なので使ってよい。ただし ReDoS を避けるため、入力を解析するところでは `Regex` を使わず手書きの字句解析器にする。UTF-8 の検証は `decodeToString(throwOnInvalidSequence = true)` を使うか自作する |

この境界は **Gradle のチェックで強制**する（禁止 API の検査は forbidden-apis などのビルドツールで行う。これはルールの対象外）。

実装（M0）は 2 つの検査を組み合わせる:

- **バイトコードの禁止リスト**（forbidden-apis。`build-logic/src/main/resources/forbidden/jdk-boundary.txt`）: 上の ❌ をクラス・パッケージ単位で禁止する。stdlib のインライン関数が展開されたコードも対象になる。`encodeToByteArray` / `decodeToString`・`Regex`・`uppercase`・stdlib のコレクションが引っかからないことは確認済み。
- **ソースの import の許可リスト**（`checkJdkImports`）: `java.*` などを直接 import してよいのは ✅ の範囲だけにする。バイトコードでは、stdlib の `ArrayList`（実体は `java.util.ArrayList`）と直接 import したものを区別できないため、こちらで補う。完全修飾名で書いた場合はこの検査をすり抜けるが、❌ の API はバイトコードの検査で止まる。

## 1. 技術方針（主要な決定）

### 1.1 バックエンドの実行基盤: Kotlin/JVM（JDK 25）＋ GraalVM native-image

| 選択肢 | 長所 | 短所 |
|---|---|---|
| **Kotlin/JVM + native-image（採用）** | JDK の暗号・TLS・仮想スレッドが使える。native-image で単一ネイティブバイナリになる。開発中は普通の JVM で速く回せる | native-image はクロスコンパイルできない（配布は macOS のみなので問題にならない）。リフレクションを使うと設定が要る（自作 JSON はリフレクションを使わないので問題にならない） |
| Kotlin/Native | 元から単一バイナリ。「純 Kotlin」度が高い | 標準の暗号・TLS・ZIP がない → **暗号と TLS も自作することになり、公開できる水準のセキュリティと両立しない** |
| fat-jar + jlink | 簡単 | 単一バイナリではない（予備の配布形態としては用意してよい） |

**保険として**、ドメインロジック・JSON・HTTP パーサ・ZIP・DB エンジンの中核は Kotlin Multiplatform の `commonMain` に置き、I/O 部分だけを `jvmMain` に置く。こうしておけば、将来 Kotlin/Native へ移す余地が残り、さらに**同じコードをフロントエンド（Kotlin/JS）と共有できる**（日付の検証、URL 検出、プレビュー生成、API の型と JSON 変換）。

### 1.2 フロントエンド: Kotlin/JS（ライブラリなし）

React・Router・TanStack Query・React Hook Form・Zod・Tailwind はすべて使わない。必要な分だけ自作する。

- DOM 操作には**ブラウザ API**（プラットフォーム標準）を直接使う。DOM の宣言は `kotlin-dom-api-compat`（0.1 節で許可）を使う。自動で追加されることは M0 で確認済み（`kotlinx.browser.document` などもここに入っている）。足りない API は、その分だけ `external` 宣言を自分で書く。
- **CSP との関係**: `style` 属性を `setAttribute` で書き換えると、CSP（`style-src` に `'unsafe-inline'` を入れない）で止められる。見た目の切り替えはクラスの付け外しを基本にし、どうしても必要な所だけ CSSOM（`element.style.setProperty`）を使う。
- CSS は手書きする（CSS カスタムプロパティでデザイントークンを定義する）。

### 1.3 配布対象: macOS（Apple Silicon / arm64）のみ

- 配布するバイナリは **macOS arm64** の 1 種類だけにする。Intel Mac・Linux・Windows 向けには作らない。CI も macOS（arm64）のランナーだけで回す。
- 本体の中で OS ごとに分岐するコードは書かない。ただし `commonMain` に置いたコードは OS に依存しないので、将来ほかの OS に広げる余地は残る。
- macOS ならではの注意点:
  - **耐久性（fsync）**: macOS の `fsync` は、ディスク装置の書き込みキャッシュまでは書き出さない。書き出すには `fcntl(F_FULLFSYNC)` が必要になる。
    - **M0 で確認済み: `FileChannel.force` は `F_FULLFSYNC` を発行する。** JDK 25 のソース（`src/java.base/macosx/native/libnio/ch/FileDispatcherImpl.c` の `force0`）は、まず `fcntl(fd, F_FULLFSYNC)` を呼ぶ。失敗した場合、ローカルでないボリュームに限って `fsync` に切り替える。`tools/probe` で時間を測ると、`force` も `F_FULLFSYNC` もおよそ 4ms、素の `fsync` は 0.03〜0.1ms だった。JVM でも native-image でも同じ結果。
    - よって耐久性のために FFM は使わず、`FileChannel.force(true)` を使う（`lib/fs` の `Durability`）。
    - FFM（`open`・`pwrite`・`fsync`・`fcntl` のダウンコール）が native-image で動くことも確認した。必要なのは `-H:+ForeignAPISupport` と、`reachability-metadata.json` の `foreign.downcalls` への登録。今は使う予定がない。
  - **ディレクトリの fsync**: ファイルの新規作成や `rename` の後は、親ディレクトリも fsync しないと、電源断でディレクトリの変更が失われうる。
    - **M0 で確認済み: `FileChannel.open(dir, READ).force(true)` でディレクトリを fsync できる。** 変更のないディレクトリでは 0.1ms 未満、ファイルを作った直後では 3〜4ms かかる。実際に書き出していると判断した。JVM でも native-image でも同じ。`lib/fs` の `Durability.syncDirectory` にした。
  - **ファイル名**: APFS は既定で大文字と小文字を区別しない。また、ファイル名の Unicode 正規化の扱いが OS によって違う。保存名は小文字の UUID だけにして、利用者が付けたファイル名はファイルシステムに使わない（DB の `original_name` にだけ入れる）。
  - **配布物の署名**: ダウンロードしたバイナリは Gatekeeper に止められる。Developer ID で署名し、公証（notarization）を受ける。これは Apple のビルドツールで行うので、ルールの対象外。署名しない場合は、README に回避手順を書く。→ **見送り**（2026-12-17。5 章の 23）。ほかの Mac に配ると決めたら、署名するか、README に回避手順を書く。
  - **常駐させる方法**: launchd の plist の例を同梱する（任意）。スリープ中は止まることを README に書く。

### 1.4 互換性の方針

- **REST API を、エラーメッセージの文言まで元プロジェクトと互換にする**（詳細は 1.5 節）。同じブラックボックス API テストを Go 版と Kotlin 版の両方に流して、挙動の差分を検出する（テストツールなので制約の対象外）。
- 設定用の環境変数（`DIARY_PORT` / `DIARY_DB_PATH` / `DIARY_IMAGE_DIR`）も互換にする。ただし **待ち受けアドレスのデフォルトは `127.0.0.1` に変更**する（元は全インターフェースで待ち受け）。`DIARY_BIND` を追加する。
  - **保存場所のデフォルトも変更**する（2026-12-14）: 元は起動したフォルダの `./diary.db` と `./data/images` で、別のフォルダから起動すると空の日記が開いた。`~/.private_diary_kt/diary.db` と `~/.private_diary_kt/images` にし、`~/.private_diary_kt` は無ければ所有者だけの権限（0700）で作る。環境変数で指定した場所は作らない（打ち間違いで空の日記を作らないため）。`diary passwd`・`diary totp`・`diary sql` の `--db` のデフォルトも同じ。
- **データ移行**: SQLite のファイル形式は読まない（SQLite のリーダーを作ることになるため）。移行は元プロジェクトの ZIP エクスポートを取り込む形で行う。元のインポートはテキストのみ対応なので、**ZIP インポートを拡張して `images/yyyyMMdd/` も取り込めるようにする**（エクスポートと対称になる。仕様は 2.6 節）。

### 1.5 API 互換の詳細（エラーメッセージの文言まで）

#### 比べる対象

- ステータスコード、エラーの `code`、**`message` の文字列（完全一致）**、`current_version` などの追加フィールド
- 成功時の JSON の構造、フィールド名、値の型、`null` と省略の区別、配列の順序
- `Content-Type`、`Content-Disposition`（ダウンロードのファイル名）
- JSON の比べ方は「意味が同じなら一致」とする。キーの順序、空白、`\u003c` のようなエスケープの違い、末尾の改行は差分にしない（ただし Go と同じ出力に揃えておく）

#### エラーメッセージの一覧（元のコードから抽出）

| code | ステータス | message |
|---|---|---|
| `FUTURE_DATE` | 400 | 未来日には投稿できません |
| `DUPLICATE_DATE` | 409 | その日付にはすでに日記が存在します |
| `NOT_FOUND` | 404 | 日記が見つかりません |
| `INVALID_DATE` | 400 | 日付の形式が正しくありません |
| `INVALID_FILE` | 400 | 不正なファイル名です ／ zip ファイルのみ対応しています |
| `INVALID_ZIP` | 400 | ZIPファイルが読み込めません |
| `INVALID_IMAGE` | 400 | 対応していない画像形式です |
| `VERSION_CONFLICT` | 409 | 他の変更と競合しました。最新の内容を確認してください（＋`current_version`） |
| `ALREADY_EXISTS` | 409 | その日付にはすでに日記が存在します。上書きしますか？ |
| `FILE_TOO_LARGE` | 413 | ファイルサイズが大きすぎます（上限10MB）／（上限32MB） |
| `INVALID_REQUEST` | 400 | failed to parse form ／ failed to parse multipart form ／ file field required ／ image field required ／ **JSON の解析エラー（下記）** |
| `INVALID_ID` | 400 | invalid image ID |
| `INTERNAL_ERROR` | 500 | **元は内部エラーの文字列そのもの（下記）** |

メッセージはサーバー側の 1 か所（メッセージカタログ）に集め、上の表と同じ文字列をテストで固定する。

#### そのままでは合わせられない所と、その扱い

| 箇所 | 元の挙動 | 扱い |
|---|---|---|
| `INVALID_REQUEST` の JSON 解析エラー | Go の `encoding/json` のエラー文字列をそのまま返す（`EOF`、`unexpected EOF`、`invalid character 'x' looking for beginning of value`、`json: cannot unmarshal number into Go struct field .body of type string` など） | **Go と同じ文言を再現する。** JSON パーサ（lib/json）は汎用のエラー情報（位置、種類、期待した型）を返す。それを Go の文言に変換する層を `server` に置く。対象とする文言は、Go 版から採取したゴールデンデータで決める |
| Go の JSON の解釈の癖 | 先頭の値だけを読み、後ろに続くデータは無視する。キー名は大文字と小文字を区別せずに照合する。不明なキーは無視する。キーが欠けていれば型のゼロ値（`version` がなければ `0`）になる | **再現する**（同じ変換層で）。これをやらないと、同じリクエストで結果が変わる |
| `INTERNAL_ERROR` の message | SQLite やファイル I/O の内部エラーの文字列をそのまま返す | **例外として合わせない。** 実装が違うので同じ文字列にならないうえ、S0 の「エラー応答に内部の詳細を含めない」に反する。固定の文言（`内部エラーが発生しました`）を返し、詳細はログにだけ出す。互換テストでは `code` とステータスだけを比べる |
| `/api/import/zip` の `FILE_TOO_LARGE` | 上限 32MB | 上限を変えたので（2.6 節）、数値だけ変えて同じ書式にする（`ファイルサイズが大きすぎます（上限2GB）`）。上限を設定で変えた場合は、その値を表示する |
| ルーティングと HTTP 層のエラー | chi と Go の `net/http` が返す応答（存在しないパスの 404 のテキスト、405、壊れたリクエストへの 400、ヘッダーが大きすぎる場合の 431 など） | **ゴールデンデータで採取して合わせる**。ただし S0 のサイズ上限やタイムアウトが Go 版より厳しい所は、ステータスと本文だけを揃える |
| 日時の書式 | Go の `time.Time` を JSON にしたもの（RFC3339。作成直後の応答ではナノ秒が付き、DB から読んだ値では付かない）。`time.Now()` は**サーバーのローカルタイムゾーン**で出力される | Kotlin 版は常に `+09:00` で出力する（タイムゾーンデータベースを持たないため）。ゴールデンデータは `TZ=Asia/Tokyo` に固定して記録し、ナノ秒の有無の規則も合わせる |
| 画像の形式判定 | 拡張子だけで判定する（`.jpg` `.jpeg` `.png` `.gif` `.webp`） | 拡張子の判定は同じ条件で行い、**さらにマジックバイトでも判定する**。拡張子は正しいが中身が違う場合、Go 版は受け付けるが Kotlin 版は `INVALID_IMAGE`（文言は同じ）を返す。意図した差分 |
| 画像アップロードのサイズ | 上限なし（`ParseMultipartForm(32 << 20)` はメモリに置く量のしきい値で、上限ではない） | S0 で上限（既定 20MB）を設ける。超えたら `FILE_TOO_LARGE`（`ファイルサイズが大きすぎます（上限20MB）`）。意図した差分 |
| ZIP エクスポートの送り方 | ZIP をメモリ上で全部作ってから、`Content-Length` を付けて返す。失敗したら 500 の JSON | **一時ファイルに ZIP を作り終えてから**、`Content-Length` を付けて返す（メモリに載らない大きさでも動き、途中で失敗しても 500 の JSON を返せる）。chunked でのストリーミング送信はしない |
| ZIP エクスポート内の画像の名前 | `images/yyyyMMdd/<original_name>`。同じ日に同じ名前の画像があると、ZIP のエントリ名が重複する | 重複したときだけ、2 つ目以降の名前の拡張子の前に ` (2)` などを付けて一意にする。重複しないときは Go 版と同じ名前。意図した差分 |
| ZIP インポートのエラー | `already_exists` のスキップだけを `skipped: [{date, reason}]` で返す。それ以外のエラーでは処理を止めて 500 を返す（それより前の件はコミット済み） | テキストについては**同じ挙動にする**（2.6 節）。画像の取り込みで起きた問題は、追加したフィールドで報告し、処理は止めない |
| 検索（LIKE） | `body LIKE ?` に `"%" + q + "%"` を渡していて、`q` の中の `%` と `_` をエスケープしない（ワイルドカードとして効く）。SQLite の LIKE は ASCII の範囲だけ大文字と小文字を区別しない | **両方とも再現する。** 自作 DB の LIKE を SQLite と同じ意味にし（2.3 節）、アプリ側も `q` をエスケープせずに渡す |
| 画像の並び順 | `ORDER BY sort_order` だけで、`sort_order` は常に 0。同じ値どうしの順序は SQLite 任せ（実際には挿入順） | `ORDER BY sort_order, id` にして、挿入順に固定する |
| 一覧のプレビュー | 前後の空白を `strings.TrimSpace` で除き、**コードポイント**で 100 文字まで。超えたら `...` を付ける | Kotlin の `String.length`（UTF-16 単位）や `trim()`（空白の定義が違う）は使わない。Go の `unicode.IsSpace` と同じ空白の定義と、コードポイント単位の数え方を `shared` に自作する |
| `/data/images/` | `http.FileServer` で配信する。ディレクトリの一覧も返す | 画像のパスは互換にする。**ディレクトリの一覧は返さない**（画像のファイル名が全部見えてしまうため。互換の例外というよりセキュリティの修正）。Range には対応しない |
| ZIP インポートの対象 | パスの階層を無視して、ファイル名が `yyyyMMdd.txt` のものをすべてテキストとして読む | `images/` の下にあるものはテキストとして扱わない（2.6 節）。Go 版のエクスポートには `.txt` の画像は入らない（アップロード時の拡張子の判定で弾かれる）ので、実際の影響はない |
| chunked のリクエスト | Go の `net/http` は `Transfer-Encoding: chunked` のリクエストボディを受け付ける | **受け付けず 411 を返す**（2.2 節。リクエストスマグリング対策で、受信側の実装も減らせる）。意図した差分。ブラウザの `fetch` / XHR は `Content-Length` を付けて送るので、通常の操作には影響しない。互換テストでは差分を許す一覧に入れる |
| SPA の配信 | `/api` の下以外の GET は、ファイルがなければすべて `index.html` を返す（`/missing.js` にも HTML を返す）。`http.FileServer` なので、ディレクトリの一覧も返し、`…/index.html` は `./` へリダイレクトする | 最後のセグメントに拡張子のないパスにだけ `index.html` を返し、ファイル名らしいパスは 404 にする。ディレクトリの一覧は返さない。配信するのは拡張子の一覧表にある種類だけ。強い ETag を付ける。意図した差分（API ではないので互換テストの対象外） |
| エラー JSON のキーの順序 | `map` を `encoding/json` で書くので、キーがアルファベット順になる（`code`・`current_version`・`message`） | **同じ順序で書く**（framework/web の `renderError`。比べ方は順序を無視するが、出力も揃える） |
| 環境変数が空のとき | `getenv` が空文字列を未設定として扱い、既定値を使う | **同じにする**（framework/config で、空の環境変数は未設定として扱う） |
| HTTP 層のエラー応答の形 | `400 Bad Request` などを `text/plain`、`Connection: close` で返す。`Content-Length` と `Date` は付けない。一部は理由を後ろに付ける（`400 Bad Request: missing required Host header`、`too many Host headers`、`505 HTTP Version Not Supported: unsupported protocol version`） | **本文は理由まで合わせた**（M2b でゴールデンデータと比べて決定）。`Content-Length` と `Date` は付けたままにする（応答の長さが明確になり、害はない。互換テストはヘッダーのうち `Content-Type`・`Content-Disposition`・`Allow` だけを比べる） |
| 405 と HEAD | chi は登録のないメソッドに 405 と `Allow` を返す。GET のルートへの HEAD も 405。`Allow` は複数の行で、順序は実行のたびに変わる（map から作るため） | **HEAD も 405 にする**（framework/web の `autoHead` を切る）。`Allow` は 1 行にまとめる。互換テストは `Allow` を集合として比べる |
| リクエスト行の非 ASCII | `GET /api/entries?q=日記` のように生の UTF-8 を送っても受け付ける | **400 を返す**（RFC 9112 どおり ASCII だけ。M1 の厳格な解析を保つ）。意図した差分。ブラウザはパーセントエンコードして送るので、通常の操作には影響しない |
| JSON のリクエストボディの大きさ | 上限なし | 1 MiB を上限にする（S0）。超えたら 413 `PAYLOAD_TOO_LARGE`（`リクエストが大きすぎます（上限1MB）`）。意図した差分 |
| Go 1.27 の JSON のエラー文言 | 旧来の `encoding/json` と一部が違う（`invalid escape sequence `\x` in string`、`invalid character '\t' in string`、小数点や指数の後の誤りもすべて `in numeric literal`、エラー位置の文字は UTF-8 として読めればその文字、読めなければ `'\xNN'`） | **記録したゴールデンデータの文言に合わせた**。旧来の文言ではない |
| 日付の検査 | `time.Parse("2006-01-02")` なので、西暦 0000 年も受け付ける | **同じにする**（`shared` の `EntryDate`。0 年は閏年として扱う） |
| 記事の削除と画像のファイル | 画像のファイルを先に消してから、記事の行を消す | **行を先に消し（画像の行も連動して消える）、その後でファイルを消す**。途中で失敗しても、参照されないファイルが残るだけで、画像の欠けた記事は残らない。API の応答は同じ |
| 画像の削除の画面 | 確認なしで消す | 確認してから消す（画面だけの変更。API は同じ） |
| `/data/images/` の応答 | `http.FileServer` の応答（`Last-Modified`、`Accept-Ranges` など） | `Content-Type` は同じ（形式判定済みの拡張子から）。`Cache-Control: private, max-age=600` を付ける（M4 では 1 年の `immutable` にしたが、M7 の ASVS レビューで、ブラウザに長く残さないように短くした。ログアウトで `Clear-Site-Data` が消す）。`HEAD` にも答える。保存した名前（UUID と既知の拡張子）以外のパスは開かずに 404 |
| `overwrite` の値の取り方（テキストのインポート） | `r.FormValue("overwrite")`。URL のクエリが multipart の欄より先に見られる | **同じにする**（ゴールデンデータで確かめた。クエリに `overwrite=true` があれば、欄が `false` でも上書きする） |
| 読まなかったボディがある接続の閉じ方 | 応答の後、送信側を閉じてしばらく待ってから閉じる（相手のリセットで応答が消えないように） | **同じ考え方にする**（lib/http。送信側を閉じ、相手が送り終えるまで最大 1 秒読み捨ててから閉じる）。M5 の互換テストで、413 の本文が届かないことから見つかった |
| ZIP エクスポートの形式 | Deflate で圧縮する | 無圧縮（STORED）。中身と名前は同じ。圧縮は M9 以降（Deflate の実装が要るため）。互換テストは ZIP を中身で比べる |
| ZIP インポートの上限 | 32MB をメモリで読む | 既定 2GB を一時ファイルにスプール（2.6 節）。`DIARY_ZIP_MAX_BYTES`・`DIARY_ZIP_MAX_ENTRIES` で変えられる。テキスト 1 件が 10MB を超える ZIP は、何も取り込む前に 413 で断る。空きが足りなければ 507 `INSUFFICIENT_STORAGE`（`ディスクの空き容量が足りません`） |
| `images/` の下のテキスト | `path.Base` だけを見るので、`images/20240101.txt` もテキストとして取り込む | 取り込まない（2.6 節）。画像の報告に `invalid_path` として出る。意図した差分 |
| ZIP インポートの応答 | `imported` と `skipped` | 同じ。後ろに `images_imported` と `images_skipped`（`path`・`reason`）を足す（2.6 節）。互換テストは足した欄を除いて比べる |
| 不正な UTF-8 のテキストのインポート | バイト列のまま保存する（JSON では U+FFFD に見える） | U+FFFD に置き換えて保存する（DB のテキストは Unicode）。API の応答は同じ。エクスポートでは置き換えた後の文字になる |
| ログイン（S1） | なし | `tls` と `proxy` ではログインが要る。`local` では既定でなし（`DIARY_AUTH=on` で使える。2.4 節）。`/api/auth/` の下を新しく足した。互換テストは `local` モードで `DIARY_AUTH=off` を明示して流す |
| Host と Origin の検査（S1） | なし | `local` モードでログインなしでも、`localhost` / `127.0.0.1` / `[::1]` 以外のホスト名へのリクエストは 400、別のオリジンからの変更は 403 にする（DNS リバインディングと CSRF の対策。2.4 節）。互換テストのリクエストはどちらにも当たらない |
| 新しく増えるエラー | 認証（401）、CSRF（403）、レート制限（429）、画像のサイズ上限（413）、リクエストボディの上限（413）、ディスクの空き（507）、画像取り込みの理由（2.6 節） | 元にはないので、元と同じ形と文体（日本語の文）で新しく決める。互換テストの対象外 |

#### 互換テストの仕組み

- Go 版を起動して、テストのリクエストに対する応答を**ゴールデンデータとして記録**する（記録用のスクリプトはテストツールなので、何で書いてもよい）。
- 記録の条件を固定し、ゴールデンデータと一緒に保存する: Go のバージョン（`go.mod` の `toolchain go1.27.3`）、`GOEXPERIMENT` を設定しないこと（`encoding/json` のエラー文言は Go のバージョンや実験的機能で変わりうる）、`TZ=Asia/Tokyo`、元リポジトリのコミット。
- Kotlin 版のテストでは、記録した応答と比べる。差分を許す箇所は、上の表に対応する一覧としてテストのコードに明記する。
- Go 版の更新に追従するときは、記録し直して差分を見直す。
- **実装（M2b）**: `compat-tests` モジュール（テストのコードだけで、本体には入らない）。
  - シナリオ（`Scenario.kt`）は、空の DB から順に流す 199 の手順。日付は実行した日の JST の「今日」「明日」を埋め込む。
  - `compat-tests/record-go.sh` が、上の条件で Go 版をビルドして起動し、`compat-tests/golden/entries.json` に記録する（Go と git が必要。CI では記録しない）。
  - `CompatTest` は、このサーバーを実際のソケットで起動して同じ手順を流し、ステータス・3 つのヘッダー・本文（JSON は意味で比べる）を比べる。比べる前に、時刻は形（小数部の有無とオフセット）に、その日の日付は記号に置き換える。
  - 生のソケットで送るので、壊れたリクエストや HTTP 層のエラーも比べられる。

## 2. 作るもの

### 2.1 モジュール構成（案）

```
private_diary_kt/
├── lib/
│   ├── text/        [common] UTF-8 検証、文字列ユーティリティ、URL/パーセントエンコード
│   ├── time/        [common] 暦日（LocalDate 相当）、JST 固定オフセット、RFC3339 の書式化と解析
│   ├── json/        [common] JSON パーサ／ライタ、型付きコーデック DSL（リフレクションなし）
│   ├── zip/         [common] CRC32、Inflate（RFC 1951）、Deflate、ZIP リーダー／ライター
│   ├── http/        [common] HTTP/1.1 パーサ／シリアライザ、multipart、PEM の解析
│   │                [jvm]    ソケットでの待ち受け（仮想スレッド。TCP と Unix ドメインソケット）、TLS（JSSE）と証明書の再読み込み
│   ├── collections/ [common] 永続的なソート済みマップ（変更しても古い版が残る木。DB のスナップショット読み取りに使う）
│   ├── concurrent/  [common] ロックなどの expect 宣言  [jvm] `java.util.concurrent` による actual
│   ├── db/          [common] SQL の処理系とストレージエンジン（2.3 節）  [jvm] FileChannel による実装
│   ├── log/         [common] 構造化ログ（JSON Lines）
│   ├── image/       [common] 画像の形式判定（マジックバイト）とメタデータの除去（M4 で追加）
│   ├── fs/          [jvm]    耐久性の基本部品（ファイルとディレクトリの fsync）。DB と画像の保存の両方で使う（M0 で追加）
│   ├── security/    [jvm]    パスワードハッシュ、セッションの保管、失敗回数の制限、定数時間の比較（JDK 暗号の薄いラッパー。M6 で追加。Cookie・CSRF・Origin の検査は framework/web のプラグイン）
│   └── fuzz/        [jvm]    （テスト専用）変異によるファザー。各モジュールのテストから使う（M7 で追加。2.4 節）
├── framework/       （2.5 節）アプリに依存しない汎用フレームワーク
│   ├── di/          [common] DI コンテナ（リフレクションなし、Kotlin DSL）
│   ├── config/      [common] 型付き設定（環境変数・CLI 引数・既定値・検証）
│   ├── web/         [common+jvm] Web フレームワーク（ルーティング DSL、パイプライン、プラグイン、テスト用クライアント）
│   ├── data/        [common] データアクセス層（テーブル定義 DSL、型付きクエリ、トランザクション、マイグレーション）
│   └── ui/          [js]     UI フレームワーク（コンポーネント、リアクティブ、ルーター、データ取得、フォーム）
├── shared/          [common] Model、Domain（日付・ファイル名・URL・プレビュー）、API DTO と JSON コーデック
├── server/          [jvm]    framework/web・di・data の上に Handler / Service / Repository / main
├── web/             [js]     framework/ui の上にページ・コンポーネント・自動保存
├── compat-tests/    （テスト専用）Go 版と Kotlin 版に同じ API テストを流す
├── tools/probe/     （配布しない）M0 の調査用ツール（fsync の計測、native-image での FFM の確認）
└── build-logic/     （ビルドツール）Gradle の規約プラグインと、0.1 節・0.2 節の検査
```

パッケージ名の起点は `diary`（`diary.server`、`diary.lib.fs` など）。モジュールは必要になった時点で作る。M7 の時点であるのは `lib/text`・`lib/time`・`lib/json`・`lib/log`・`lib/http`・`lib/fs`・`lib/collections`・`lib/concurrent`・`lib/zip`・`lib/db`・`lib/image`・`lib/security`・`lib/fuzz`・`framework/di`・`framework/config`・`framework/web`・`framework/data`・`framework/ui`・`shared`・`server`・`web`・`compat-tests`・`tools/probe`。`lib/zip` の CRC32 は、DB の WAL とスナップショットの検査に使うため M2a で先に作った。Inflate と ZIP の読み書きは M5 で足した（Deflate による圧縮はまだない）。

アーキテクチャ（Handler → Service → Domain / Repository → Infra）は元の IMPLEMENTATION.md を踏襲する。

### 2.2 部品ごとの作業範囲

| 部品 | 作る範囲 | 作らない範囲 | 主な検証方法 |
|---|---|---|---|
| **JSON** | RFC 8259 準拠のパーサ（深さ・サイズ上限付き）、ライタ、型付きコーデック（DTO ごとに手書きするか小さな DSL を使う） | リフレクションでの自動マッピング、コード生成、JSON5 などの拡張 | JSONTestSuite（テストデータ） |
| **暦日・時刻** | 年月日の算術（days-from-civil）、JST（+09:00 固定）、`yyyy-MM-dd` / `yyyyMMdd` / RFC3339 | タイムゾーンデータベース、夏時間、ロケール | 境界値（うるう年、月末）のテスト |
| **HTTP/1.1 サーバー** | 厳格なリクエスト解析、keep-alive、`Content-Length` 付きのボディ、ファイルからの送信（ZIP エクスポートは一時ファイルから `Content-Length` 付きで送る）、タイムアウト（ヘッダー・ボディ・アイドル）、各種サイズ上限、同時接続数の上限、正常終了処理 | HTTP/2・HTTP/3、WebSocket、chunked の受信（411 を返す）と送信、Range、圧縮 | 不正入力のテスト、リクエストスマグリングのケース（CL と TE の併存は拒否、obs-fold は拒否）、ファジング |
| **ルーティング・ミドルウェア** | framework/web の一部（2.5 節） | | |
| **multipart/form-data** | 境界の解析、パートごとのヘッダー、サイズ・パート数の上限、**大きなパートの一時ファイルへのスプール**（画像入り ZIP のインポート用。2.6 節） | | ファジング |
| **静的ファイル配信** | 埋め込みリソースの配信、SPA のフォールバック、ETag、MIME の対応表 | | |
| **ZIP** | CRC32、Inflate（インポート用、必須）、ZIP ライター（まず無圧縮の STORED、後で Deflate を足す）、セントラルディレクトリの解析、**ZIP64 の読み書き**（画像込みのエクスポートは 4GB を超えうるため） | 暗号化 ZIP、マルチボリューム | `unzip` で生成物を検証、zlib のテストベクター、ZIP 爆弾のケース |
| **画像**（M4 で実装。`lib/image`） | 拡張子とマジックバイトでの形式判定（JPEG/PNG/GIF/WebP）、**メタデータ（位置情報など）の除去**、UUID によるファイル名の付与。除去の対象: JPEG の APP1（EXIF・XMP）・APP13（IPTC）・COM、PNG の eXIf・tEXt・iTXt・zTXt・tIME、WebP の EXIF・XMP チャンク（VP8X のフラグと RIFF のサイズも直す）、GIF のコメント拡張。**残すもの**: 色の情報（JPEG の APP2 の ICC、PNG の iCCP、WebP の ICCP）と **Orientation**（ブラウザは Orientation を見て画像を回転させるので、消すと iPhone の写真が横向きになる。Orientation だけを残した最小の EXIF に置き換える） | デコード、リサイズ、サムネイル生成（表示は CSS でトリミングする）、回転の焼き込み | 実ファイルのテスト（各機種の写真、Orientation の 1〜8） |
| **DB** | 2.3 節 | 2.3 節 | 2.3 節 |
| **ログ** | JSON Lines、レベル、リクエスト ID | **日記本文はログに出さない** | |
| **設定** | framework/config（2.5 節） | | |
| **UI** | framework/ui（2.5 節） | | |
| **画面** | 元と同じ 7 画面、ドラッグ&ドロップでのアップロード（進捗表示は XHR で）、URL の自動リンク化（`textContent` と `<a>` のみ）、自動保存（version 付き・保存の直列化） | 独自のカレンダー UI（`<input type="date">` を使う） | |

### 2.3 DB（SQL を受け付ける組み込み RDBMS）

元のアプリが DB に求めている機能は次のとおり。

- テーブル 2 つ（`entries`・`images`）と自動採番 ID
- `entry_date` の UNIQUE 制約
- 日付の範囲指定、日付降順、ページング、総件数
- 本文の部分一致検索（LIKE 相当）
- 条件付き更新（`WHERE version = ?`、楽観ロック）
- 親の削除に合わせた子（images）の削除
- 起動時のスキーマ移行（列の追加）
- 原子的なコミット、クラッシュからの復旧、二重起動の防止

これを踏まえて、**SQL を受け付ける組み込み RDBMS** を作る。アプリは最初から SQL の処理系を通して DB を使う。

DB は、2.5 節の「アプリの要求から機能を足し、使われない機能は作らない」という原則の**例外**とする。RDBMS を作ること自体が目標なので、SQL の範囲は RDBMS としての完成度で決める。ただし作る順番は、アプリが使う範囲（単一テーブル）を先にする（M2a）。それ以外は M9 以降に回す。

#### 層の構成

```
 SQL 文字列 ──→ [字句解析・構文解析] ──┐
                                         ├─→ SQL の AST ─→ [意味解析] ─→ 論理プラン ─→ [プランナ] ─→ 物理プラン ─→ [実行器]
 framework/data の DSL ─────────────────┘   （名前解決・型検査）        （ルールベース）               （イテレータ方式）
                                                                                                             │
                                                     カタログ（スキーマもテーブルとして DB 内に保存）  ←───┤
                                                                                                             ↓
                                                     ストレージ層（v1: メモリ＋WAL → v2: B+ 木）。トランザクション
```

- framework/data の DSL は、SQL の文字列ではなく **AST を直接組み立てる**。これで SQL で書いても DSL で書いても、意味解析より後ろはすべて同じ経路を通る。文字列を連結しないので、インジェクションが構造上起きない。
- ストレージ層は、テーブルの全件走査・索引の範囲走査・行の挿入／更新／削除・トランザクションという**狭いインターフェース**だけを上に見せる。v1 から v2 への差し替えは、この境界で行う。

#### SQL の範囲

| 分類 | 対応する | 対応しない |
|---|---|---|
| 型 | `NULL`、`INTEGER`（64bit）、`TEXT`（UTF-8）、`BLOB`、`BOOLEAN`。静的な型検査（列の型と値の型が合わなければエラー） | 浮動小数点、`DECIMAL`、日付型（日付は `TEXT` の ISO 8601 で持つ）、SQLite 流の動的型 |
| DDL | `CREATE TABLE`（`PRIMARY KEY`、`AUTOINCREMENT`、`NOT NULL`、`UNIQUE`、`DEFAULT`、`CHECK`、`FOREIGN KEY … ON DELETE CASCADE`）、`CREATE [UNIQUE] INDEX`、`DROP TABLE` / `DROP INDEX`、`ALTER TABLE ADD COLUMN`、`IF [NOT] EXISTS` | `ALTER TABLE` のその他の変更、ビュー、トリガー |
| DML | `INSERT`（複数行、`RETURNING`）、`UPDATE`（`SET version = version + 1` のような式）、`DELETE`、影響した行数の返却 | `UPSERT`／`MERGE` |
| 問い合わせ（M2a） | 単一テーブルの `SELECT`、`WHERE`、`ORDER BY`（複数キー、`ASC` / `DESC`）、`LIMIT` / `OFFSET`、`COUNT(*)` | |
| 問い合わせ（M9 以降） | `INNER JOIN` / `LEFT JOIN`、`GROUP BY` と `COUNT` / `SUM` / `MIN` / `MAX`、`IN`（値の並び）、`EXISTS` を含むスカラ副問い合わせ、`DISTINCT`、さらに後で CTE・集合演算 | ウィンドウ関数、相関副問い合わせの最適化 |
| 式 | 比較演算、`AND` / `OR` / `NOT`（**三値論理**）、`BETWEEN`、`LIKE … ESCAPE`（**SQLite と同じ意味**: ASCII の範囲だけ大文字と小文字を区別しない。1.5 節の互換のため）、`IS [NOT] NULL`、算術演算、`||`、`COALESCE`、`LENGTH`、`LOWER` / `UPPER`、`SUBSTR` | 正規表現、ユーザー定義関数 |
| パラメータ | `?` と `:name` のプレースホルダ、プリペアドステートメント（解析結果のキャッシュ） | |
| トランザクション | `BEGIN` / `COMMIT` / `ROLLBACK`、書き込みは 1 本ずつで直列化（分離レベルは SERIALIZABLE 相当）、読み取りはスナップショット | 複数の書き込みの並行実行、`SAVEPOINT`（必要になったら追加） |
| プランナ | ルールベース: 等価条件や範囲条件があれば索引を選ぶ、`ORDER BY` が索引の順なら並べ替えを省く、`LIMIT` の押し下げ、結合は入れ子ループ（内側に索引があれば索引を使う。M9 以降） | コストベースの最適化、統計情報、ハッシュ結合・マージ結合 |
| 補助 | `EXPLAIN`（物理プランの表示）、`PRAGMA` 相当の整合性検査 | |

#### ストレージ層の段階

| 段階 | 内容 | ねらい |
|---|---|---|
| **ストレージ v1（機能が揃う時点で採用）** | メモリ上のテーブル＋索引（**自作の永続的なソート済みマップ**。Kotlin の common の stdlib にはソート済みマップがないため。永続的な木なので、読み取りは開始時点の根を持つだけでスナップショットになる）、書き込みの直列化（`lib/concurrent` のロック）、**WAL**（追記ログ。CRC 付き、コミットごとに `fsync`）、スナップショットとログの圧縮、起動時のリプレイ、`FileChannel.tryLock` による二重起動の防止 | 日記のデータ量は 10 年分でも数 MB なので、全件メモリに載せても足りる。**SQL の処理系の開発と並行できるよう、下の層を早く安定させる** |
| **ストレージ v2（本命）** | ページ単位のファイル形式、バッファプール、**B+ 木**（主キー・二次索引）、オーバーフローページ（長い本文用）、WAL（REDO）とチェックポイント、ページのチェックサム、空きページの管理 | ディスク上の RDBMS として完成させる。SQL のテスト群がそのまま通ることを差し替えの条件にする |

#### 利用の窓口

- **組み込み API**: `Database.open(path)` → `Connection` → `prepare(sql)` → `bind` / `execute` / `query`（結果は行ごとに読み出す）。JDBC（`java.sql`）の実装はしない（インターフェースが広すぎるため）
- **SQL シェル**: `diary sql` サブコマンドで、ローカルの端末から DB に対話的に SQL を投げる（管理・調査用）。**HTTP からは SQL を受け付けない**
  - シェルは DB のファイルを直接開くので、サーバーと同じ `tryLock` を取る。複数プロセスからの同時アクセスは作らない（下記）ため、**サーバーが動いている間はシェルを使えない**。これは意図した制約とする。ロックを取れなかったときは、待たずに「サーバーが起動中なので DB を開けません」という旨のエラーで終了する。
- **マイグレーション**: 版番号付きの DDL（SQL 文）をバイナリに埋め込み、起動時に未適用の分を適用する

**作らないもの**: 複数プロセスからの同時アクセス、ネットワーク越しのプロトコル、レプリケーション、コストベースのオプティマイザ、ストアドプロシージャ、FTS（元も LIKE 検索）、JDBC ドライバ、SQLite とのファイル互換。

**検証**:
- 構文解析: SQL の文法テスト、ファジング
- 意味と実行: **差分テスト** — 同じ SQL を SQLite（テストツールとしてのみ使う。本体には入れない）にも流して結果を比べる。三値論理・NULL の並び順など、仕様を決めた所は差分を許す一覧に明記する
- ストレージ: 障害注入テスト（任意の書き込み位置で中断 → 復旧後の整合性を確認）、モデルとの照合テスト（同じ操作列をメモリ上の単純な実装と比較）、`fsync`（macOS では `F_FULLFSYNC`）の順序のレビュー（ファイルの作成と `rename` の後の**ディレクトリの fsync** を含む）

#### M2a で決めた細部（実装済み）

- **ストレージの単位**: 「木」（永続的なソート済みマップ）の集まり。SQLite の b-tree 層と同じ形にした。テーブルは rowid をキーにした木、索引は（列の値…, rowid）をキーにした木。WAL には木への操作（木の作成・削除、行の書き込み・削除、カウンタの設定）を記録する。v2 ではこの「木」を B+ 木に差し替える。
- **ファイル**: `<path>`（スナップショット。ある時点の DB 全体）、`<path>-wal`（それ以降のコミット）、`<path>-tmp`（スナップショットの書き換え途中。開くときに消す）。スナップショットは一時ファイルに書いて `fsync` → `rename` → ディレクトリの `fsync` で置き換える。
- **ロック**: `<path>-wal` に `FileChannel.tryLock` をかける。スナップショットは `rename` で置き換わる（別のファイルになる）ので、ロックには使えない。このロックは POSIX のレコードロックで、プロセスがそのファイルの記述子を**どれか 1 つでも**閉じると外れる。そのため、同じプロセスで同じ DB をもう一度開こうとしたときは、WAL のファイルを開く前に断る（プロセス内で開いている DB を、ディレクトリの実パスとファイル名で覚えておく）。
- **WAL の記録**: 1 コミット 1 レコード（長さ・CRC-32・コミット番号・操作）。コミットごとに `fsync` する。開くときは、スナップショットのコミット番号より後のレコードを順に適用する。**最初の不完全なレコード（長さが足りない、CRC が合わない）から後ろは捨てる**。コミットは 1 つずつ `fsync` するので、壊れうるのは最後のレコードだけだから（SQLite の WAL と同じ考え方）。
- **チェックポイント**: WAL が 4 MiB を超えたコミットの後と、閉じるとき。スナップショットを書いてから WAL を空にする。その間に落ちても、WAL の古いレコードはコミット番号で読み飛ばす。チェックポイントの失敗はコミットの失敗にしない（コミットは WAL で既に確定している）。WAL を空にした後、先頭の目印を書く前に失敗したときは、次のコミットが目印を書き直してから追記する。
- **SQLite のファイル**: `<path>` の先頭が `SQLite format 3\0` なら、何も作らず、ロックも取らずにエラーにする（6.1 節）。
- **カタログ**: `db_schema` テーブル（type, name, tbl_name, tree, sql）に、各オブジェクトの CREATE 文を持つ。SQL 文は自作の書き出し器で正規化したもの（ALTER TABLE ADD COLUMN では文を書き換える）。PRIMARY KEY と UNIQUE の索引は SQL を持たず、`db_autoindex_<表>_<n>` という名前で表の定義から作り直す。`db_` で始まる名前は予約。
- **ALTER TABLE ADD COLUMN**: 既存の行は書き換えない。短い行は、読むときに足りない列を既定値（定数に限る）で補う（SQLite と同じ）。
- **型**: 静的に検査する（列と値の型が合わなければエラー）。`INTEGER PRIMARY KEY` は rowid の別名（SQLite と同じ）。プレースホルダの型は使われる場所から推論し、推論できなければエラー（PostgreSQL と同じ）。
- **トランザクション**: `BEGIN`（DEFERRED）はスナップショットで始まり、最初の書き込みで書き込みロックを取る。その間に別の接続がコミットしていたら `DbBusyException`（古いスナップショットの上に書くと、そのコミットが失われるため）。`BEGIN IMMEDIATE` はすぐにロックを取る。組み込み API の `transaction { }` は IMMEDIATE。失敗した文はその文だけを取り消し、トランザクションは続く。書き込みロックの待ち時間は 5 秒。ロックはスレッドではなく接続のものなので、再入しない（同じスレッドの別の接続も待たされる）。**DB を閉じる処理も書き込みロックを取る**（同じく 5 秒まで待つ）。閉じる処理がコミットと並んで走ると、古い状態をスナップショットに書いて WAL を空にし、成功と返したコミットを消しうるため。待ちきれなかったときは、最後のスナップショットを書かずにファイルを手放す（遅れたコミットは失敗するか、WAL に届いていれば次に開いたときに適用される）。
- **外部キー**: 常に有効（元も `foreign_keys=ON`）。`ON DELETE CASCADE` / `RESTRICT` / `NO ACTION`。ON UPDATE の動作は作らない（親のキーを変えると、子が残っていればエラー）。
- **SQLite との意図した差分**（差分テストの `intendedDifferences` に列挙）: 型の自動変換をしない（`'1' = 1`、`'n' || 1`、`WHERE 1` などはエラー）。浮動小数点がない。整数のあふれはエラー（SQLite は実数になる）。集計（`COUNT(*)`）と素の列を混ぜるとエラー。主キーの列に NULL を入れられない（SQLite は INTEGER 以外の主キーで許す）。`LIMIT NULL` はエラー。`NO ACTION` を文の終わりでなく行ごとに検査する。`LENGTH` は NUL 文字で止まらない。
- **検証の結果**: 差分テストは、手書きの例と、ランダムに作った 3,000 件の問い合わせと 300 件の書き込み（索引のあるテーブルとないテーブルの両方）で、5 万行以上を比べて一致。障害注入は、最後のコミットのレコードを全バイト位置で切ったもの・全ビットを反転したもの・チェックポイントの各段階での中断を、すべて復旧できることを確かめた。モデルとの照合は、400 回の操作の間にクラッシュ（その時点のファイルの写し）と再オープンを挟んで一致。

### 2.4 セキュリティ（段階的に強化）

元は「セキュリティを考慮していない、ローカル専用」の設計。これを段階的に引き上げる。

| 段階 | 内容 | この段階で許す公開範囲 |
|---|---|---|
| **S0: 安全な既定値**（機能が揃う時点で必須） | `127.0.0.1` で待ち受け、すべての入力にサイズ上限とタイムアウト、パスの組み立てに利用者の入力を使わない（画像は ID → UUID ファイル名）、セキュリティヘッダー（CSP `default-src 'self'`・インラインのスクリプトとスタイル属性なし、`X-Content-Type-Options: nosniff`、`frame-ancestors 'none'`、`Referrer-Policy: no-referrer`）、アップロードした画像は判定した Content-Type で返す（SVG は受け付けない）、ZIP 爆弾とパス巡回への対策、エラー応答に内部の詳細を含めない | 自分の PC のみ |
| **S1: 認証と通信の暗号化** | 1 ユーザー。初期パスワードは CLI で設定する（**既定のパスワードは持たない**）。PBKDF2-HMAC-SHA256（反復回数は OWASP の推奨値）でハッシュ化。セッション Cookie（`__Host-` 接頭辞、`HttpOnly`、`Secure`、`SameSite=Strict`）、無操作と絶対時間のタイムアウト、ログアウト、CSRF 対策（`Origin` の検証とトークン）、ログイン試行のレート制限とロックアウト、定数時間での比較。**あわせて TLS を入れる**: 単体での TLS とリバースプロキシの両方に対応する（下の「動作モード」）。HSTS。Cookie に `Secure` を付けるので、TLS なしでは LAN で動かないため、認証と TLS は同時に入れる | LAN 内（TLS またはプロキシが必須） |
| **S2: 公開に向けた強化** | 自作パーサすべてのファジング、OWASP ASVS L2 を基準にした自己レビュー、監査ログ（ログインと削除）、バックアップとリストアの手順、脆弱性の報告窓口（SECURITY.md）、リリースバイナリの~~署名・公証~~（見送り。5 章の 23）とチェックサムの公開（配布するとき） | 公開リリース |
| S3（任意） | ~~TOTP による二要素認証~~（M7 の ASVS レビューで S2 に前倒しした。2.4 節の「M7 で決めた細部: ASVS レビュー」）、Argon2id の自作（RFC 9106 のテストベクターで検証）、保存データの暗号化（AES-GCM） | |

#### 動作モード（S1 で導入）

起動時に、設定からモードを 1 つに決める。どのモードに当てはまるか曖昧な設定は、起動時にエラーにする。

| モード | 使う場面 | 待ち受け | 通信の暗号化 |
|---|---|---|---|
| `local`（既定） | 自分の Mac だけで使う | ループバック（`127.0.0.1` / `::1`）のみ | なし |
| `tls` | 単体でインターネットや LAN に公開する | 任意のアドレス | **バイナリ内の TLS（JSSE）** |
| `proxy` | リバースプロキシ（Caddy・nginx など）の後ろに置く | ループバック、または **Unix ドメインソケット**（JDK 標準の `UnixDomainSocketAddress`） | プロキシが終端する |

**`tls` モード**

- 証明書チェーンと秘密鍵を PEM ファイルで渡す（`DIARY_TLS_CERT` / `DIARY_TLS_KEY`）。PEM の解析は自作する（Base64 は stdlib を使う）。解析した結果から、メモリ上で `KeyStore` を組み立てて JSSE に渡す。
  - 鍵の形式は PKCS#8（RSA / ECDSA）。暗号化された鍵ファイルには対応しない。
  - 鍵ファイルの権限が所有者だけ（`0600`）でなければ起動を拒否する。
- プロトコルは **TLS 1.3 を既定**にする。TLS 1.2 は設定で明示したときだけ有効にし、その場合も AEAD の暗号スイートに限る。
- 証明書の更新: 証明書ファイルの更新を定期的に検知して、再起動せずに読み込み直す。読み込みに失敗したときは古い証明書を使い続け、エラーをログに出す。
- 任意で HTTP 用のポートも待ち受け、HTTPS へリダイレクトだけを返す。
- 証明書の取得・自動更新（ACME）は作らない。certbot など外部のツールで取得したファイルを読むだけにする。

**`proxy` モード**

- 信頼するプロキシのアドレスを明示的に設定する（`DIARY_TRUSTED_PROXIES`。Unix ドメインソケットの場合は不要）。
- `Forwarded`（RFC 7239）と `X-Forwarded-For` / `X-Forwarded-Proto` / `X-Forwarded-Host` を解釈するのは、**信頼するプロキシから来た接続だけ**にする。それ以外から来たこれらのヘッダーは無視する。
- クライアントのアドレス（ログ、レート制限に使う）は、転送ヘッダーを右から順にたどり、信頼するプロキシではない最初のアドレスとする。
- プロキシが `https` を伝えてこないリクエストは拒否する（Cookie の `Secure` 属性と HSTS の前提が崩れるため）。
- Caddy と nginx の設定例を README に載せる。

**安全側の起動チェック（全モード共通）**

- `local` 以外のモードで認証（S1）が無効なら起動を拒否する。
- ループバック以外のアドレスで、TLS もプロキシもなしに待ち受ける設定は、起動を拒否する。**これを回避する設定は用意しない**（平文ではパスワードが流れるうえ、`Secure` の Cookie も使えないため）。
- `local` モードで `__Host-` 接頭辞付きの `Secure` Cookie を `http://localhost` にどう扱うかはブラウザごとに違う（特に Safari）。これは S1 で確かめ、必要なら `local` モードだけ Cookie の設定を分ける。

#### M6 で決めた細部（実装済み）

- **パスワード**: `diary passwd [--db パス]` で設定する（端末では表示せずに 2 回、それ以外は標準入力の 1 行）。12 文字以上 1024 文字以内、制御文字なし。DB の `credentials` テーブル（マイグレーション 2）に `pbkdf2-sha256$<反復回数>$<salt>$<hash>` の形で 1 行だけ持つ。反復回数は 600,000（OWASP）。保存した値の回数が少なければ、次のログインで掛け直す。計算は同時に 2 件まで。ネイティブバイナリで 1 回のログインに約 1 秒かかる。
- **ログインが要るか**: `tls` と `proxy` では必ず要る（`DIARY_AUTH=off` はエラー）。`local` では既定でなし（2026-12-08 に変更。当初は既定で要るとしたが、手元で使うだけでもパスワードの設定と毎回のログインが要り、利用者から面倒だと指摘された。`local` はループバックでしか待ち受けないので、計画どおり任意にした）。`DIARY_AUTH=on` で使える。パスワードが未設定なら、要る設定では起動しない（既定のパスワードを持たない）。
- **セッション**: メモリ上に持つ。ID は 256 ビットの乱数で、Cookie にだけあり、サーバーはその SHA-256 を持つ。無操作 30 分・ログインから 12 時間で切れる（`DIARY_SESSION_IDLE_MINUTES`・`DIARY_SESSION_MAX_HOURS`）。最大 64 個。ログインのたびに新しい ID にする。再起動ですべて切れる（パスワードの変更にはサーバーの停止が要るので、変更すればすべて切れる）。
- **Cookie**: `tls` と `proxy` では `__Host-diary_session`（`Secure; HttpOnly; SameSite=Strict; Path=/`、ブラウザを閉じるまで）。**`local` では `diary_session` にし、`Secure` も接頭辞も付けない。** `http://localhost` の `Secure` Cookie の扱いはブラウザで違うため、それに頼らないように分けた（ループバックの平文では `Secure` で守れるものもない）。Safari での動作は確かめていない。
- **CSRF**: 変更のリクエスト（GET・HEAD・OPTIONS 以外）は 2 段で確かめる。(1) `Origin` があれば自分のオリジン（スキーム＋`Host`）と一致すること。なければ `Sec-Fetch-Site` が `same-origin` か `none` であること（どちらもなければ通す。curl など）。(2) セッションがあれば `X-CSRF-Token` がセッションのトークンと一致すること（定数時間で比べる）。ログインの送信だけは (2) の対象外（まだトークンがないため。(1) で守る）。
- **Host の検査**: `DIARY_HOSTS` 以外のホスト名へのリクエストは 400 `INVALID_HOST`（ポートは比べない）。DNS リバインディング（悪意のある名前をこのサーバーのアドレスに向け、ブラウザに同じオリジンだと思わせる攻撃）への対策。`local` の既定は `localhost`・`127.0.0.1`・`[::1]` で、ログインなしでも効く。`/healthz` だけは対象外。
- **守る範囲**: `/api/` の下（`/api/auth/` を除く）と `/data/`（画像）。ページ（静的ファイル）は公開する（ログイン画面を含むため）。
- **ログイン試行の制限**: クライアントのアドレスごとに、15 分で 5 回失敗すると 15 分ロックする。全体でも 15 分に 50 回で同じ（所有者も締め出されうるが、再起動で解ける。オンラインで当てられる回数を 1 日に約 4,800 回までに抑える）。429 `TOO_MANY_ATTEMPTS` と `Retry-After`。ログにはクライアントのアドレスだけを出し、パスワードは出さない。
- **API**（新しく足した）: `GET /api/auth/session`（`{"data":{"auth_required","authenticated","csrf_token"}}`。トークンはログイン中だけ）、`POST /api/auth/login`（`{"password"}`。応答は同じ形）、`POST /api/auth/logout`（204）。エラーは 401 `UNAUTHORIZED`（`ログインしてください`）・401 `INVALID_PASSWORD`（`パスワードが正しくありません`）・429 `TOO_MANY_ATTEMPTS`（`ログインの試行が多すぎます。しばらくしてから試してください`）・403 `CSRF_FAILED`（`リクエストを確認できませんでした。ページを読み込み直してください`）・403 `CROSS_ORIGIN`（`別のサイトからのリクエストは受け付けません`）・400 `INVALID_HOST`（`このホスト名では利用できません`）・400 `HTTPS_REQUIRED`（`HTTPS で接続してください`）・400 `INVALID_REQUEST`（`リクエストの形式が正しくありません`）。
- **画面**: 最初にセッションの状態を聞き、ログインが要ればログイン画面を出す（URL はそのままで、ログインするとそのページを出す）。API が 401 を返したら、ページを残したままログインのダイアログを重ねる（書きかけの内容を失わない）。ログアウトは、未保存の変更があれば確認してから行い、読み込んだデータのキャッシュも捨てる。
- **TLS**: PEM を自作で解析し、PKCS#12 の `KeyStore` をメモリ上で作って JSSE の PKIX の `KeyManager` に渡す。その `KeyManager` を差し替えられる形で包み、更新を再起動なしで反映する。鍵が証明書のものかは、署名して検証して確かめる。更新の検知は 60 秒ごとで、大きさ・更新時刻・inode（シンボリックリンクの先。certbot の `live/` に対応）を見る。期限切れと 14 日以内の期限は起動時にログで警告する。ハンドシェイクはヘッダーの時間制限（10 秒）以内に終える。HTTP のポートは 308 で HTTPS へ送る（`DIARY_HOSTS` の名前にだけ。オープンリダイレクトにしない）。
- **HSTS**: `tls` と `proxy` で `max-age=31536000`。`includeSubDomains` は付けない（同じドメインの別のサービスに影響するため）。
- **`proxy` モード**: `Forwarded` があればそれを、なければ `X-Forwarded-*` を使う。プロトコルとホストは一番右の値（信頼するプロキシが足したもの）。Unix ドメインソケットは所有者だけの権限（0600）で作り、止めるときに消す。前回のソケットのファイルが残っていれば、つながらないことを確かめてから消す（つながれば起動しない）。
- **設定の検査**: モードに合わない設定（`local` で `DIARY_TLS_CERT` など）はエラーにする。黙って無視しない。
- **検証**: JVM のテストで、openssl で作った RSA と ECDSA の鍵での TLS 1.3、TLS 1.2 の拒否と AEAD だけの許可、証明書の差し替え（鍵が合わない途中の状態は使わない）、平文や無言の接続の切断、鍵と証明書の誤りの文言、Unix ドメインソケットを確かめた。ネイティブバイナリで、`local`・`tls`（再読み込みとリダイレクトを含む）・`proxy`（ソケットと TCP）を curl で確かめた。ログイン画面の描画はヘッドレスの Chrome で確かめた。

#### M7 で決めた細部: 監査ログ（実装済み）

- **出し先**: 通常のログと同じ標準出力（JSON Lines）に混ぜ、`"logger":"audit"` で見分ける。`msg` が出来事の名前（`entry.deleted` など）。別のファイルや DB のテーブルにはしない（2026-12-12 に利用者が選んだ。残し方は動かし方に任せ、README に `tee` と launchd の `StandardOutPath` を書いた）。
- **記録する出来事**: 起動と停止（`server.started` にモード・ログインの有無・パスワードを設定した日時）、ログインの成功・失敗・ロックによる拒否・混雑による拒否、ログアウト（セッションがあったときだけ）、CSRF トークンの不一致と別オリジンの拒否（メソッドとパス）、記事の削除（一緒に消えた画像の数）、画像の削除、テキストのインポート（上書きしたか）、ZIP のインポート（件数）、ZIP のエクスポート（範囲と件数）、記事 1 件のダウンロード。成功したものだけを記録する（存在しない記事の削除などは記録しない。アクセスログには残る）。`INVALID_HOST` と `HTTPS_REQUIRED` は記録しない（スキャナーで大量に出うるため。アクセスログには残る）。
- **書くもの・書かないもの**: 時刻と、リクエストなら接続元のアドレス（`proxy` モードでは信頼するプロキシが伝えたもの）。対象は日付・画像の ID・件数だけ。**日記の本文・パスワード・セッション ID・CSRF トークンは書かない**。クライアントがそのまま送る文字列（エクスポートの範囲、拒否したリクエストのパス）は 200 文字で切る。ログの注入は JSON の書き出しのエスケープで防ぐ。
- **パスワードの変更**: `diary passwd` はサーバーを止めて実行するので、そのときには記録しない。代わりに `server.started` の `password_set_at` で分かるようにした。ログイン時の反復回数の掛け直しでは、この日時を変えない（変更と見分けるため）。
- **ログインの記録の移動**: これまで `AuthService` が `auth` の名前で出していたログイン成功・失敗のログは、監査ログに移した（二重に出さない）。
- **検証**: `AuditTest` で、出来事の順と中身、本文・パスワード・トークン・セッション ID が出ないこと、長い値の切り詰めを確かめた。ネイティブバイナリで、起動・ログインの失敗と成功・CSRF の拒否・削除・ログアウト・停止の行が出て、本文とパスワードが出ないことを確かめた。

#### M7 で決めた細部: ファジング（実装済み）

- **方式**: 依存を足さず、テストだけで使うモジュール `lib/fuzz` に、変異によるファザーを自作した（カバレッジは測らない）。正しい入力（見本）を、ビットの反転・範囲の削除と繰り返し・辞書の語の挿入・他の入力との継ぎ合わせなどで 1〜4 回壊して渡す。代わりの手がかりとして、今までにない結果（例外の種類とメッセージ、または対象が返す要約）を出した入力を、次の変異の元に加える。Jazzer などのカバレッジ誘導のファザーは、これで見つかりにくい所が出てきたら考える（2026-12-12 に利用者と決めた）。
- **失敗とするもの**: 対象ごとに決めた「断るときの例外」以外の例外、`StackOverflowError` や `OutOfMemoryError`（断る例外に含めていても失敗）、1 件ごとの時間制限（既定 5 秒）を超えること。1 件ずつ別のスレッドで動かし、止まらない入力も見つける。
- **対象と、確かめる性質**: 対象は 14。
  | 対象 | モジュール | 断る例外 | 加えて確かめること |
  |---|---|---|---|
  | `http-connection` | lib/http | なし（応答で断る） | 1 バイトずつ渡しても一度に渡しても同じ応答。通したヘッダーに CR・LF・NUL がない |
  | `media-type`・`multipart` | lib/http | `MultipartException` | multipart を細かく分けて読んでも、まとめて読んでも同じ結果 |
  | `pem`・`pkcs8` | lib/http | `PemException` | |
  | `json` | lib/json | `JsonSyntaxException` | 書き戻して読み直すと同じ値 |
  | `inflate` | lib/zip | `ZipException` | JDK（zlib）と、受け付けるかどうかも展開の結果も同じ |
  | `zip` | lib/zip | `ZipException` | 取り出した大きさが、頼んだ上限と中央ディレクトリの値に合う |
  | `image` | lib/image | `InvalidImageException` | 除去の結果が同じ形式で、もう一度通しても変わらない |
  | `sql` | lib/db | 構文・意味・制約・実行のエラー | 実行の後の `PRAGMA integrity_check` が `ok` |
  | `db-snapshot`・`db-wal` | lib/db | `DbCorruptException` | 開けたら、すべての表を読める |
  | `app-local`・`app-proxy` | server | なし（応答で断る） | どんなリクエストでも 500 にならない（ログインなしの `local` と、ログインありの `proxy` の 2 構成） |
- **CRC と長さの付け直し**: DB のファイルは CRC-32 で守られているので、壊した後に CRC を正しく付け直してから開く（その奥の読み取りまで届かせるため）。同じ考えで、サーバー全体の対象では `Content-Length` と必須のヘッダー（ログインありでは Cookie・CSRF トークン・転送ヘッダー）をテストの側で付け、リクエスト行のパスの送れないバイトはパーセントエンコードする。HTTP の先頭部分の壊れ方は `http-connection` で試す。
- **回す量**: 普段のテスト（`./gradlew build`）では対象ごとに 3,000 件、決まった種で回す。`-Pfuzz.iterations=N` と `-Pfuzz.seed=N` で変えられる。週に 1 回と手動で、GitHub Actions が 30 万件ずつ、実行番号を種にして回す（`.github/workflows/fuzz.yml`）。
- **見つかった入力**: `build/fuzz-failures/<対象>/` に保存する。修正の後は `src/jvmTest/fuzz/<対象>/`（JVM だけのモジュールでは `src/test/fuzz/`）に置き、毎回再生する。
- **見つかって直したもの**（2026-12-12）:
  1. **Inflate**: 動的ブロックの不完全なハフマン符号を受け付けていた（zlib と JDK は拒否する）。zlib と同じ規則（過剰でないこと、長さ 1 の符号が 1 つだけの場合と符号がない距離の表を除いて完全なこと）にした。
  2. **DB のファイル**: 保存された表の定義の SQL が壊れていると、「壊れている」ではなく SQL の構文エラーになっていた。カタログの読み込みで出た DB のエラーは `DbCorruptException` にした。
  3. **DB のファイル**: 表や索引が存在しないデータの木を指していると、後の問い合わせで `IllegalStateException` になっていた。開くときに、すべての表と索引が自分の木を持つことを確かめるようにした。
  4. **DB のファイル**: 件数の可変長整数が負だと、配列の確保で `IllegalArgumentException` になっていた。負の値も壊れているとした。
  5. **DB のファイル**: 外部キーの参照先の列がなくなる壊れ方で、後の問い合わせが `SqlSemanticException` になっていた。開くときに、保存されたすべての表に作ったときと同じ検査をかけるようにした（参照されている表は消せないので、正しい DB では必ず通る）。
  6. **framework/web**: リクエストのボディが `Content-Length` より前に終わる（クライアントが送信の途中でやめる）と、500 とスタックトレース付きの ERROR のログになっていた。400 を返して接続を閉じ、ログは INFO にした。
  7. **lib/security**: セッションの数が上限を超えたとき、最後に使われた時刻が同じセッションがあると、作ったばかりのセッションを消すことがあった（ログインに成功した直後に 401 になる）。作ったばかりのセッションは整理の対象から外した。
- **確かめていないこと**: 読み込みの速さを落とす入力（計算量の攻撃）は、時間制限より短いものは見つけない。メモリの使い方も、`OutOfMemoryError` にならない限り見ない。

#### M7 で決めた細部: ASVS レビュー（実装済み）

OWASP ASVS 5.0.0 の L1 と L2 の要件 253 件を照らした。判定と根拠、方針の文書、外れとした要件の理由は `docs/ASVS.md` にある（満たす 159、一部 11、満たさない 2、対象外 81）。レビューで足りなかった所のうち、次を直した（2026-12-12。判断が要ったものは利用者が決めた）。

- **TOTP（S3 から前倒し）**: `tls` と `proxy` では、パスワードに加えて TOTP（RFC 6238、6 桁、30 秒、HMAC-SHA1）が要り、登録するまで起動しない。`local` では登録したときだけ要る。登録は `diary totp`（サーバーを止めて行う。鍵を端末に QR コードと文字で出し、アプリのコードが合ったときだけ保存する）、外すのは `diary totp --off`。秘密は 160 ビットで `credentials` に Base32 で持つ（マイグレーション 3）。前後 1 つの区切りまで受け付け、使った区切りを記録して同じコードを 2 度使わせない。パスワードとコードのどちらが誤っても同じ答え（401）で、試行回数にも同じく数える。QR コードの符号化は自作し（バイトモード、レベル M、型番 1〜10）、テストだけの依存の ZXing で読み戻して確かめる。HMAC-SHA1 は認証アプリの互換のため（ASVS 付録 C では「L」。未決）。
- **弱いパスワードの拒否**: SecLists（MIT）の 3 つの一覧（漏えいしたパスワードの上位 100 万件、xato の 100 万件、英国 NCSC の 10 万件）から 12 文字以上の 72,980 件を、小文字にして Deflate で圧縮し（約 470KB）、バイナリに入れる。照らし合わせるときだけ展開する。アプリの名前（`diary`・`nikki`・`日記`・`にっき`・`ニッキ`）を含むものも拒否する。一覧は `tools/passwords/make-list.py` で作り直す。
- **画面の「設定」**: パスワードの変更（今のパスワードが要る。成功するとほかのセッションはすべて切れ、変えた端末も新しい ID になる）と、ログイン中のセッションの一覧（ログインした時刻・最後の操作・接続元）と切断（1 つずつか、ほかのすべて。パスワードを入れ直す）。API は `POST /api/auth/password`、`GET /api/auth/sessions`、`POST /api/auth/sessions/end`。セッションには一覧用の名前（96 ビットの乱数。セッション ID とは別）と接続元を持たせた。
- **キャッシュ**: `/api/` の応答はすべて `Cache-Control: no-store`。画像は `private, max-age=600`。ログアウトの応答に `Clear-Site-Data: "cache"`。
- **TLS**: 鍵は RSA 3072 ビット以上か ECDSA P-256 以上でなければ起動しない。鍵交換のグループは X25519MLKEM768（JDK が対応すれば）・x25519・secp256r1・x448・secp384r1・secp521r1 だけ。ハンドシェイクの失敗を INFO で記録する。HTTP のポートは画面への GET と HEAD だけをリダイレクトし、API・画像・ほかのメソッドは 400 で断る。HSTS の `includeSubDomains` は `DIARY_HSTS_SUBDOMAINS=true` で付ける（既定は付けない）。
- **CSP**: `object-src 'none'` を明示した。
- **重い処理**: ZIP のインポートとエクスポートは、それぞれ同時に 1 件まで（2 件目は 429 `BUSY`）。
- **ファイルの権限**（レビュー中に見つけた）: DB・WAL・スナップショット・画像のファイルは `0600`、画像のディレクトリは `0700` で作り、前からあるものは開くときに絞る（`lib/fs` の `OwnerOnly`）。それまでは umask の既定（`0644`）で、同じ Mac のほかの利用者が日記とパスワードのハッシュを読めた。
- **脆弱性の報告窓口**: `SECURITY.md`（GitHub の非公開の報告）。
- **新しいエラー**（1.5 節の「新しく増えるエラー」と同じ形）: 400 `WEAK_PASSWORD`（`PasswordPolicy` の文）、400 `CURRENT_SESSION`（`今使っているセッションはログアウトで終えてください`）、404 `NOT_FOUND`（`そのセッションはありません`）、429 `BUSY`（`ほかのインポートを処理しています。終わってから試してください`。エクスポートも同じ形）。TOTP を登録しているときのログインの失敗は 401 `INVALID_PASSWORD` で `パスワードまたは確認コードが正しくありません`。

**暗号を自作しない理由**: 「公開できる安全性」という目標と、自作の暗号（特にサイドチャネル対策）は両立しない。プラットフォーム標準の範囲に入っているので、ルールにも違反しない。暗号の上に乗るプロトコルの部分（セッション、CSRF、TOTP の計算、PEM の解析）は自作する。

#### M7 で決めた細部: バックアップ（実装済み）

手順の文書だけでなく、コマンドにした（2026-12-15）。どちらも DB を自分で開くので、サーバーを止めて使う（動いていればロックで断る）。

- **`diary backup <フォルダ>`**: `diary_backup_<日付>_<時刻>.zip`（日本時間、権限 `0600`）を作る。中身は `manifest.json`（形式の名前と版、件数、ファイルのなかった画像）、`diary.db`、`images/<保存名>`。DB は `Database.snapshotBytes()` でメモリ上の最後のコミットから書くので、WAL にだけある変更も入る。WAL のファイルを別に開いて写す方法は使わない（POSIX のロックは、同じプロセスが同じファイルの別の記述子を閉じただけで外れるため）。
- **確かめ方**: 一時ファイルに書いて fsync し、読み直して全エントリの CRC を照らしてから、名前を付ける。
- **`diary restore <ファイル>`**: DB か WAL があれば断る。仮のフォルダに DB を出し、サーバーと同じ検査（チェックサム・移行・スキーマ）と `integrity_check` を通し、DB が指す画像がそろっているかと全画像の CRC を見てから、画像、DB の順に置く。DB が最後なので、途中で止まっても同じコマンドをもう一度実行できる。同じ名前で中身の違う画像があれば断る。
- **途中で止めたとき**: 書きかけのファイル（日記の本文を含む）は、Ctrl-C と SIGTERM ではその場で消す。強制終了や停電で残った分は、次の実行の初めに消す。名前の決まったものだけを消し、ほかのファイルには触れない。
- **画像のファイルがないとき**: バックアップは止めず、注意を出して manifest に記録する。記録のない不足は、破損として断る。
- 画面のエクスポートとの違いは、ID・版・日時・ログインの設定まで戻ること。暗号化はしない（README に書いた）。

### 2.5 フレームワーク

アプリ（server / web）は、自作のフレームワークの**最初の利用者**という位置づけにする。

#### 共通の設計原則

- **リフレクション・アノテーション処理・実行時のコード生成を使わない。** 代わりに Kotlin の型付き DSL、`reified` 型パラメータ、ラムダで組み立てる。native-image で設定なしに動かすため、そして何が起きているかをコードから追えるようにするため。
- **フレームワークはアプリに依存しない。** `framework/*` から `shared` / `server` / `web` への依存はビルドで禁止する。日記固有の概念を入れない。
- **安全側の既定値を組み込む。** サイズ上限、タイムアウト、セキュリティヘッダー、CSRF、エスケープは「入れ忘れると危ない」ので、外すときに明示する方式（opt-out）にする。
- **テストのしやすさを機能として持つ。** 各フレームワークにテスト用の部品を付ける（ソケットを使わない HTTP クライアント、メモリ上の DB、DOM なしで描画できる仕組みなど）。
- **並行処理のモデル**: 仮想スレッド上でブロッキングな書き方をする。kotlinx.coroutines はライブラリなので使えない。stdlib の `kotlin.coroutines`（言語の基本部品）を使って自前のコルーチン実行基盤を作る案は M9 以降の検討とする。
- **公開 API の安定性**: v1.0 までは破壊的な変更を許す。アプリ側の要求から機能を足していき、使われない機能は作らない。

#### framework/di — DI コンテナ

- `module { single { EntryService(get(), get()) }; factory { … } }` のような Kotlin DSL
- 型をキーにする（`reified` ＋ `KClass`）。名前付きの束縛
- スコープ: シングルトン、リクエスト単位
- ライフサイクル: 起動時の初期化順序と、終了時に逆順で `close()`
- 起動時の検証: 未解決の依存や循環を、起動した直後に検出してエラーにする
- 作らないもの: アノテーションによる注入、プロパティへの注入、AOP やプロキシ

#### framework/config — 設定

- 型付きの設定定義（`val port by int("DIARY_PORT", default = 8080, range = 1..65535)`）
- 読み込み元: 環境変数、CLI 引数（優先順位は固定）
- 起動時に一括で検証し、エラーをまとめて報告する。秘密値はログに出すときに伏せる

#### framework/web — Web フレームワーク（サーバー）

- **ルーティング DSL**: `route("/api/entries") { get { … }; route("{date}") { put { … } } }`。パスパラメータは型付きで取り出す（`call.path<EntryDate>("date")`）。木構造でマッチングし、ルートの衝突は起動時に検出する
- **パイプライン**: 処理の前後に割り込む仕組み（ログ、リクエスト ID、例外の捕捉、認証、CORS／Origin の検証、セキュリティヘッダー）
- **プラグイン機構**: セッション、認証、CSRF、レート制限、静的リソース（SPA のフォールバック付き）、ETag
- **入出力の変換**: framework に登録した JSON コーデック（lib/json）で、リクエストの受信とレスポンスの送信を型付きで行う。multipart、ファイルのダウンロード（ファイルからの送信）
- **エラー処理**: 例外の型から HTTP ステータスと統一エラー形式（`{ "error": { "code", "message" } }`）への対応表。内部の詳細はレスポンスに出さない
- **ライフサイクル**: 起動、ヘルスチェック、正常終了（新しい接続を止める → 処理中のものを待つ → DI のスコープを閉じる）
- **テスト支援**: ソケットを使わずにアプリへリクエストを流すクライアント
- **M6 で足したプラグイン**: `Sessions`（Cookie とセッション）、`CsrfToken`、`RequireSession`、`Forwarding`（信頼するプロキシの転送ヘッダー）、`SameOrigin`（Host と Origin の検査、HTTPS の要求）、`HttpsRedirect`。暗号の部品とセッションの保管は `lib/security` に置いた
- 作らないもの: サーバー側の HTML テンプレートエンジン（SPA なので不要）、HTTP/2、WebSocket、リアクティブストリーム

#### framework/data — データアクセス層

- lib/db の組み込み API の上に乗る、型付きのデータアクセス層
- テーブル定義 DSL（列の型、主キー、UNIQUE、索引、外部キーと親削除時の連動削除）。DSL の定義と、マイグレーションの DDL を適用した結果のスキーマが一致するかを起動時に検査する
- 型付きのクエリ DSL（`Entries.select { (date between from..to) and (body contains q) }.orderBy(date.desc).page(n, size)`）と行マッパー。DSL は **SQL の AST を直接組み立てる**（2.3 節）。文字列を連結しないため、インジェクションが構造上起きない
- 生の SQL も使える（`db.query("SELECT … WHERE entry_date = ?", date) { row -> … }`）。プレースホルダ以外で値を埋め込む API は用意しない
- トランザクション（`db.transaction { … }`）、楽観ロックの支援（影響行数 0 を競合として扱う）
- マイグレーションの実行（2.3 節の版番号付き DDL）
- 作らないもの: 遅延ロードや変更追跡を持つ本格的な ORM（Active Record 型 / Unit of Work 型）
- **M2b で決めた細部（実装済み）**:
  - テーブル定義は `object Entries : Table("entries") { val id = long("id").primaryKey(autoIncrement = true) … }`。列は既定で NOT NULL（`nullable()` で外す。安全側の既定値）。
  - DSL の値はすべてプレースホルダになる。lib/db に、AST から直接ステートメントを準備する `Connection.prepare(ParsedStatement)` を足した（SQL の文字列を経由しない）。
  - `DataStore.read { }` は 1 つのスナップショットで読む（件数とページが食い違わない）。`DataStore.transaction { }` は最初から書き込みロックを取る。どちらもブロックごとに接続を作るので、スレッドをまたいで使える。
  - 楽観ロックは `updateVersioned(table, version, expected, where) { … }`。版が一致した行だけを更新して版を 1 増やし、一致しなければ false を返す。
  - マイグレーションは `schema_migrations`（版・説明・SQL の CRC32・適用時刻）に記録する。1 つずつ、記録と同じトランザクションで適用する。適用済みの SQL が変わっていたら、また DB の版がプログラムより新しければ、起動を止める。
  - 起動時のスキーマ検査（`SchemaCheck`）は、`db_schema` の CREATE 文を構文解析して DSL と比べる。列（型・NOT NULL・主キー・AUTOINCREMENT・UNIQUE・DEFAULT・REFERENCES）と二次索引を比べる。列の順序と CHECK は比べない。1 列の表制約は列の制約と同じものとして扱う。

#### framework/ui — UI フレームワーク（Kotlin/JS）

- **コンポーネント**: Kotlin DSL で書く関数コンポーネント（`fun Ctx.EntryCard(entry: Entry) = div(cls("card")) { … }`）
- **描画方式**: M3 の最初に、シグナルによる細粒度更新（リストは key 付きで差分を取る）と仮想 DOM の両方を試作してから決める（5 章の 8）。どちらに決まっても、状態・ルーター・フォームなどの上の層の API は変えない
- **状態**: シグナル、算出値、副作用。コンポーネントの破棄に合わせた後片付け（タイマー、イベント、通信の中断）
- **ルーター**: History API、パスパラメータ、ネストしたルート、画面を離れる前の確認（自動保存が未完了のときに警告）、エラー画面
- **データ取得**: クエリとミューテーション、キャッシュ、明示的な無効化、重複したリクエストの統合。**ウィンドウにフォーカスしたときの自動再取得は既定で無効**にする（元プロジェクトの巻き戻りバグの原因になった挙動）
- **フォーム**: 入力値との双方向バインディング、`shared` の検証ルールをそのまま使う検証、送信中の状態管理
- **安全性**: テキストはすべて `textContent` で入れる。`innerHTML` に相当する API は用意しない。URL 属性は `http(s):` だけを許す。`style` 属性を文字列で設定する API は用意しない（CSP で止められるため）。スタイルはクラスの付け外しと、CSSOM（`style.setProperty`）を通す型付きの API だけにする
- **テスト支援**: コンポーネントを描画して操作するテスト用の部品
- 作らないもの: JSX 相当の構文、サーバーサイドレンダリング、CSS-in-JS（CSS は手書きのファイル）
- **M3 で決めた細部（実装済み）**:
  - 描画は細粒度更新（5 章の 8 に比較の結果）。コンポーネントは 1 回だけ実行される関数で、変わりうる値は関数で渡す（`text { … }`、`classIf`、`prop`、`attr`）。条件は `show` / `switch`、一覧は `each`（key 付き。最長増加部分列で最小の移動にする）。
  - 中核（状態・描画・ルーター・データ取得・フォーム）は common に置き、`Host` インターフェース越しに描く。ブラウザでは `DomHost`、テストではメモリ上の `MemoryHost`。テストは JVM と Node の両方で走る。
  - ブラウザとの境界（タイマー・HTTP・履歴・確認ダイアログ・時計）は `Platform` にまとめ、テスト用の偽物（`diary.framework.ui.test`。時間は手で進め、HTTP はテストが答える）を用意した。
  - 非同期の結果は自作の `Task`（コールバックとキャンセル）。コルーチン実行基盤は作らない（5 章の 9 のまま）。
  - データ取得のキャッシュは、表示に必要になったとき（または鮮度 30 秒を過ぎたとき）と、明示的に無効化したときだけ取得する。**ウィンドウのフォーカスやバックグラウンドでの再取得は作らない**（元の巻き戻りバグの原因）。
  - ルーターは、ページを離れる前の確認をリンク・戻るボタン・タブを閉じる操作のすべてで行う（`guardLeave`）。ページの組み立てで例外が起きたらエラー画面を出す。
  - 安全性: `DomHost` は `innerHTML` と `style` 属性と `on…` 属性を受け付けない。外部リンクは `http(s):` だけ（それ以外は文字のまま）で、`target="_blank" rel="noopener noreferrer"`。

### 2.6 ZIP インポートの拡張（画像の取り込み）

元プロジェクトの ZIP インポートはテキストだけを扱う。エクスポートと同じ構造（`images/yyyyMMdd/…`）の画像も取り込めるように拡張する。目的は 2 つあり、元プロジェクトからの移行と、このアプリ自身のバックアップからの復元。

#### 仕様

- **テキスト**: ディレクトリ階層は無視し、ファイル名 `yyyyMMdd.txt` だけを見る。不正な名前は静かに無視する。既存のエントリがある日はスキップする。ここまでは元と同じ。ただし **`images/` の下（先頭にフォルダが 1 段かぶさった場合も含む）にあるものはテキストとして扱わない**（元との差分。1.5 節）。
- **画像**: パスが `images/yyyyMMdd/<名前>` の形のものだけを画像として扱う。ZIP の中で先頭にフォルダが 1 段かぶさっている場合（`diary_export_…/images/…` など、ZIP の作り方によって生じる）も受け付ける。
  - パスの `yyyyMMdd` 部分は日付の特定だけに使い、ファイルの保存先パスの組み立てには使わない（保存名はこれまでどおり UUID）。`..` や絶対パス、ドライブ名などを含むエントリは無視する。
  - `<名前>` は `original_name` に入れる。制御文字は除き、長さには上限を設ける。
  - 中身はアップロード時と同じ検証を通す（マジックバイトでの形式判定、1 枚あたりのサイズ上限、EXIF の除去）。
  - 表示順は、**ZIP の中での出現順**とする。エクスポートは画像を表示順（`sort_order, id`）に書き出すので、往復しても順序が保たれる。
- **紐付け**: 画像は、**同じ ZIP の中のテキストで今回新しく作られたエントリにだけ**付ける。
  - テキストが既存のためスキップされた日の画像は取り込まない（既存のエントリに画像が混ざることを防ぐ）。
  - テキストがない日の画像も取り込まない。
- **原子性**: エントリ 1 件とその画像は、まとめて取り込むか、まとめて取り込まないかのどちらかにする。画像ファイルの書き込み → DB のトランザクションでコミット、の順で処理し、途中で失敗したら書いたファイルを消す。ZIP 全体を 1 つのトランザクションにはしない。
- **エラー時の挙動**: 元は `already_exists` 以外のエラー（テキストの展開の失敗、DB のエラーなど）が起きると、その場で処理を止めて 500 を返す。それより前の件はコミット済みのまま残る。**テキストについてはこの挙動に合わせる**（1.5 節）。画像の問題（形式が違う、大きすぎる、パスが不正など）は処理を止めず、追加したフィールドで報告する。
- **結果の報告**: 元のレスポンス（登録できた件数と、`skipped: [{date, reason}]`。`reason` は `already_exists` だけ）はそのままにする。そこに、取り込んだ画像の枚数と、取り込めなかった画像の ZIP 内のパスと理由（`entry_skipped`、`no_entry`、`unsupported_format`、`too_large`、`invalid_path`）を追加する。

#### エクスポートとの往復

- エクスポートでは、同じ日に同じ名前の画像があると ZIP のエントリ名が重複する。重複したときだけ、2 つ目以降の名前の拡張子の前に ` (2)` などを付けて一意にする（1.5 節）。
- 「往復でデータが一致する」とは、次のものが一致することと定義する: 日付、本文、画像のバイト列、画像の順序、画像の `original_name`（重複して名前を変えたものは除く）。
- 一致しないもの（復元されないもの）: `id`、`version`、`created_at` / `updated_at`、保存ファイル名の UUID。

#### サイズ上限と処理方式

画像込みの ZIP は、元の上限（32MB）では到底収まらない。そのため ZIP インポートの処理方式を変える。

- アップロードされた ZIP は、メモリではなく**一時ファイルにスプール**する。置き場所は **DB ファイル（`DIARY_DB_PATH`）と同じディレクトリの `tmp/`** とし、ディレクトリもファイルも所有者だけが読み書きできる権限で作る。処理の後、または起動時に必ず消す。`DIARY_IMAGE_DIR` の下には置かない（`/data/images/` で配信されるディレクトリなので、一時ファイルが外から見える恐れがある）。
- 一時ファイルに対してセントラルディレクトリを読み、エントリ単位で Inflate しながら処理する。
- 上限は設定で変えられるようにする。既定値は ZIP 全体 2GB、エントリ数 10 万件、画像 1 枚 20MB、テキスト 1 件 10MB、展開後の合計サイズ、圧縮率の上限（ZIP 爆弾対策）とする。
- 空きディスク容量は 2 か所で確かめ、足りなければその時点でエラーにする。
  - スプールの前: `tmp/` のあるファイルシステムに、`Content-Length` の分の空きがあるか（chunked は受け付けないので、長さは必ず先に分かる）。
  - 取り込みの前: `DIARY_IMAGE_DIR` のあるファイルシステムに、セントラルディレクトリから求めた画像の展開後の合計サイズの分の空きがあるか。
- 大きな ZIP では処理に時間がかかるので、HTTP のタイムアウトは、このエンドポイントだけ個別に設定する。進捗の通知（ジョブにして状態を問い合わせる方式）は、必要になってから足す。
  - **M5 の結論**: 個別の設定は要らなかった。lib/http のボディと書き込みのタイムアウトは「進んでいる限り延長」で、ボディを読み終えた後のハンドラーには時間の制限がないため（13 の (c)）。
- **M5 で決めた細部（実装済み）**: 画像の `original_name` は制御文字（C0・DEL・C1）を除き、255 コードポイントまでにする。`..`・`.`・`\`・`:`・先頭の `/` を含むパスは `invalid_path`。テキストと画像の大きさと空き容量は、取り込みを始める前にセントラルディレクトリで確かめる。同じ日付のテキストが ZIP に 2 つあれば、画像は最初に取り込んだほうに付き、2 つ目は `already_exists` になる。

## 3. 作らないもの（一覧）

- 暗号の基本部品（ハッシュ・HMAC・AES・乱数生成器）と TLS スタック → JDK を使う
- ACME クライアント（Let's Encrypt の自動化）→ リバースプロキシや外部ツールに任せる
- HTTP/2・HTTP/3・WebSocket・HTTP クライアント
- 画像のデコード、リサイズ、サムネイル生成
- リフレクションやアノテーションに頼る仕組み全般（DI、シリアライザ、ルーティング）、コード生成
- 遅延ロードや変更追跡を持つ本格的な ORM、サーバー側の HTML テンプレートエンジン、JSX 相当の構文、SSR
- 独自のカレンダー UI・日付ピッカー
- SQLite のファイル形式の読み込み（移行は ZIP で行う）
- 複数ユーザー、権限管理、OAuth/OIDC
- Shift-JIS などの UTF-8 以外の文字コード、多言語対応
- 元でもスコープ外のもの: Markdown、タグ、カレンダー表示
- フレームワークの機能のうち、アプリで使われないもの（汎用に設計はするが、機能はアプリの要求から足していく）。**DB（SQL の範囲）はこの例外**（2.3 節）

## 4. マイルストーン

| # | マイルストーン | 完了条件 |
|---|---|---|
| M0 | 土台 | **git リポジトリの初期化とリモートの作成（CI の前提なので最初に行う）**、Gradle のマルチモジュール（KMP）、native-image による "hello" バイナリ、CI（macOS arm64）、`F_FULLFSYNC` と FFM の動作確認、**依存と禁止 API のチェック**（0.1 節の強制手段すべて。JVM・JS・バイナリの3つ） |
| M1 | 中核ライブラリ ＋ サーバー側フレームワークの骨格 | text / time / json / log、HTTP サーバー、framework/di・config・web の最小構成（ルーティング、パイプライン、エラー対応表、静的リソース、テスト用クライアント）。バイナリから SPA の空ページが返る |
| M2a | DB の中核 | 永続的なソート済みマップ、ストレージ v1（WAL・リプレイ・ロック）、カタログ、実行器、意味解析、SQL の構文解析（**単一テーブルの範囲**。2.3 節）、組み込み API、SQL シェル、`EXPLAIN`。SQLite との差分テストが通る |
| M2b | framework/data ＋ 記事 API | テーブル定義と型付きクエリ（AST を組み立てる DSL）、マイグレーション。`/api/entries` の CRUD・一覧・検索・楽観ロック。compat-tests が Go 版と一致する |
| M3 | framework/ui ＋ フロントエンド v1 | 描画方式の試作と決定 → コンポーネント・ルーター・データ取得・フォーム。一覧・詳細・新規・編集・検索、自動保存（AUTOSAVE_CONFLICT_DESIGN の対策込み） |
| M4 | 画像 | multipart、形式判定、メタデータの除去（Orientation は残す）、保存・削除・配信、ドラッグ&ドロップでのアップロード |
| M5 | インポート／エクスポート | CRC32・Inflate・ZIP（ZIP64 を含む）の読み書き、一時ファイルへのスプール。txt 単体と ZIP 一括（画像の取り込み拡張を含む。エクスポート → インポートの往復で、2.6 節で定義した範囲のデータが一致する）。**元プロジェクトと機能が揃う（S0 込み）** |
| M6 | S1 認証と通信の暗号化 | framework/web の認証・セッション・CSRF・レート制限のプラグインとして実装。ログイン画面と API の保護。動作モード（`local` / `tls` / `proxy`）、PEM の読み込み、起動チェック。TLS かプロキシを使えば LAN 内で使える状態 |
| M7 | S2 公開に向けた強化 | ファジング、ASVS レビュー、監査ログ、バックアップ手順、~~署名と公証~~（見送り） → **公開リリース候補 v1.0** |
| M8 | ストレージ v2 | B+ 木のページ形式に差し替える。SQL のテスト群・障害注入テスト・compat-tests がすべて通る |
| M9〜 | 発展 | SQL の拡張（JOIN・GROUP BY・副問い合わせ・DISTINCT、その後 CTE・集合演算）、Deflate による圧縮、S3 |

規模の目安（かなり大まかに）: lib 一式（DB はストレージ v1 と SQL の処理系まで）で 2〜3 万行、framework 一式で 1〜1.5 万行、server と web で 0.6〜1 万行（フレームワークが吸収する分だけ減る）、ストレージ v2 で +0.8〜1.5 万行、それにテストが同じくらい。

## 5. 未決事項（判断が必要）

1. ~~JDK の使用境界~~ → **決定**: 暗号の基本部品（SecureRandom・MessageDigest・Mac・PBKDF2・AES-GCM）と TLS（JSSE）には JDK を使う。その上に乗るプロトコル（セッション、CSRF、TOTP、PEM の解析）は自作する。0.2 節のそれ以外の境界は、実装しながら必要に応じて見直す。
2. ~~DB で SQL まで作るか~~ → **決定**: SQL まで作る。アプリは最初から SQL の処理系を通して DB を使う（2.3 節）。
3. ~~API 互換をどこまで厳密に守るか~~ → **決定**: エラーメッセージの文言まで合わせる（1.5 節）。例外は `INTERNAL_ERROR` の message だけ（内部の詳細を出さないため）。
4. ~~配布する OS~~ → **決定**: macOS（arm64）のみ（1.3 節）。
5. ~~ZIP インポートで画像も取り込む拡張~~ → **決定**: 入れる（2.6 節）。
6. ~~公開時の動かし方~~ → **決定**: 単体での TLS とリバースプロキシの両方に対応する（2.4 節の「動作モード」）。
7. ~~フレームワークの範囲~~ → **決定**: 本体に入る Web・UI・DI・設定・データアクセスの 5 つを自作する。テストとビルドは本体に入らないため、既存のツール（kotlin.test、Gradle など）を使う。
8. ~~UI フレームワークの描画方式~~ → **決定**: M3 の最初に両方を試作してから決める。比べる観点は、実装の量、一覧と自動保存の画面での更新の速さ、配布物（JS）の大きさ、テストの書きやすさ。結果はこの文書に記録する。
   **結果（2026-12-06）: シグナルによる細粒度更新に決めた。** 同じ状態管理（シグナル）とホスト（DOM／テスト用のメモリ上の木）の上に両方を試作し、同じ画面で比べた。数値は Node での時間（JVM でも傾向は同じ）。
   | 測ったもの | 細粒度更新 | 仮想 DOM |
   |---|---|---|
   | 一覧 1,000 件の初回描画 | 3.0 ms（15,012 操作） | 4.8 ms（13,007 操作） |
   | 1 件の内容を変える | 0.38 ms（1 操作） | 2.45 ms（1 操作） |
   | 2 件を入れ替える | 0.24 ms（2 操作） | 2.52 ms（2 操作） |
   | 編集画面で 1,000 回キー入力 | 1.1 ms | 40.7 ms |
   | 配布物（同じデモ） | 45.8 KB | 48.5 KB |
   | 描画部分のコード | 161 行 | 114 行 |
   - 決め手は、自動保存の編集画面のキー入力。仮想 DOM は 1 文字ごとに画面全体を作り直して比べるが、細粒度更新は変わった文字数の表示 1 か所だけを書き換える。
   - 仮想 DOM の利点は、画面のコードを Kotlin の普通の `if` と `for` で書けること（細粒度更新では `show` と `each` を使う）。コードが短いのもそのため。
   - 比べる途中で、両方に共通する改善を入れた。並べ替えは最長増加部分列で最小の移動にする（入れ替え 2 件で 2 操作）。テスト用のホストは兄弟の操作を DOM と同じ O(1) にする（最初の計測ではここが不公平だった）。
   - 仮想 DOM の試作は削除した。細粒度更新の更新コスト（1 件の変更は 1 操作、入れ替えは 2 操作、1 キー入力は 1 操作）は `DomTest` で固定した。
9. ~~自前のコルーチン実行基盤~~ → **保留**: stdlib の `kotlin.coroutines` の上に作るか、作る場合にサーバーの並行処理を仮想スレッドから乗り換えるかは、後で決める。それまでサーバーは仮想スレッドで作る。
10. ~~レビューで見つかった 4 点~~ → **決定**: (a) `org.jetbrains:annotations` と `kotlin-dom-api-compat` は stdlib の一部として許可する（0.1 節）。(b) TLS を S1 に前倒しし、認証と同時に入れる。平文で LAN に公開する設定は作らない（2.4 節）。(c) 永続的なソート済みマップを common に自作し、ロックは expect/actual にする（2.3 節）。(d) M2a の SQL は単一テーブルの範囲に絞る。DB は「使われない機能は作らない」の例外とし、LIKE は SQLite と同じ意味にする（2.3 節）。
11. ~~計画の見直しで見つかった 5 点（2026-12-05）~~ → **決定**: (a) M0 の最初に git の初期化とリモートの作成を行う（4 章）。(b) SQL シェルはサーバーの起動中は使えない。意図した制約とする（2.3 節）。(c) chunked のリクエストへの 411 を、互換の表に意図した差分として載せる（1.5 節）。(d) ZIP インポートの一時ファイルは DB ファイルと同じディレクトリの `tmp/` に置き、空き容量はスプールの前と取り込みの前の 2 か所で確かめる（2.6 節）。(e) JS 側の検査は依存チェックまでとし、禁止 API の検査は JVM だけにする（0.1 節）。
12. ~~M0 で決めたビルドの細部（2026-12-05）~~ → **決定**: (a) Kotlin は 2.5.0（M0 の時点の最新の安定版）にする。(b) native-image は GraalVM Community 25 を使う。Gradle のツールチェーン（foojay）が `~/.gradle/jdks` に取得し、CI では `graalvm/setup-graalvm` で入れる。GraalVM の Gradle プラグインは使わず、`build-logic` の `NativeImage` タスクで `native-image` を直接呼ぶ。(c) フロントエンドの成果物は Kotlin/JS の Gradle プラグイン標準の webpack でまとめる（ビルドツールなので対象外）。`kotlin-js-store/yarn.lock` はリポジトリに含める。
13. ~~M1 で決めた実装の細部（2026-12-05）~~ → **決定**: (a) JSON の文字列の中の不正な UTF-8 と対になっていないサロゲートは、エラーにせず U+FFFD に置き換える（Go と同じ）。入れ子の深さの上限は Go と同じ 10000。(b) HTTP の行末は CRLF だけを認める（単独の LF は 400）。(c) タイムアウトは、見張り役のスレッドが期限を過ぎた接続を閉じる方式にする（読み込みと書き込みの両方に効く）。ボディと書き込みは「進んでいる限り延長」、ヘッダーは絶対時間。(d) リクエスト ID はログにだけ出し、応答には付けない（元の chi の `RequestID` も応答には付けない）。アクセスログにはクエリ文字列を出さない（検索語に日記の文が入りうるため）。(e) ヘルスチェックは `GET /healthz`。
14. ~~M2a で決めた実装の細部（2026-12-05）~~ → **決定**: (a) DB のファイルはスナップショット・WAL・一時ファイルの 3 つにし、ロックは WAL のファイルで取る（2.3 節）。(b) WAL の最初の不完全なレコードから後ろは捨てる（2.3 節）。(c) SQLite との意図した差分は 2.3 節の一覧のとおりとし、差分テストで固定する。(d) 差分テストの SQLite には `org.xerial:sqlite-jdbc` を使う（テストだけの依存。0.1 節の「対象外」）。(e) SQL シェルは `diary sql [--db パス]`。サーバーの起動中は「使用中」のエラーで終わる。
15. ~~M2b で決めた実装の細部（2026-12-05）~~ → **決定**: (a) Go 版のゴールデンデータは `compat-tests/record-go.sh` で記録し、リポジトリに含める（1.5 節）。(b) HTTP 層のエラー応答は、本文を Go の理由の文まで合わせ、`Content-Length` と `Date` は付けたままにする（1.5 節）。(c) API のルートでは HEAD に 405 を返す（chi と同じ）。(d) リクエスト行の生の非 ASCII は 400 のまま（意図した差分）。(e) JSON のリクエストボディは 1 MiB まで（意図した差分）。(f) マイグレーションは SQL のチェックサムで改変を検出し、起動時にスキーマを DSL と照合する（2.5 節）。
16. ~~M4 で決めた実装の細部（2026-12-07）~~ → **決定**: (a) 画像の処理は新しいモジュール `lib/image`（common）に置く。(b) JPEG は最初の EOI より後ろを捨てる（後ろに付いた画像のメタデータも消すため。HDR のゲインマップは失われる）。(c) 記事の削除は、行を消してからファイルを消す（1.5 節）。(d) 配信する画像には長いキャッシュを付ける（1.5 節）。(e) 画面での画像の削除は確認してから行う。
17. ~~M5 で決めた実装の細部（2026-12-07）~~ → **決定**: (a) エクスポートの ZIP は当面無圧縮にする（1.5 節）。(b) ZIP インポートの上限は設定（`DIARY_ZIP_MAX_BYTES`・`DIARY_ZIP_MAX_ENTRIES`）で変えられる。(c) ZIP インポートは、テキストの大きさと画像の分の空き容量を、取り込む前にまとめて確かめる。(d) ZIP インポートのエンドポイントに個別のタイムアウトは設けない（2.6 節）。(e) lib/http は、読まなかったボディがある接続を Go と同じ考え方で閉じる（1.5 節）。
18. ~~M6 で決めた実装の細部（2026-12-07）~~ → **決定**: (a) ログインは `tls` と `proxy` で必須、`local` では既定でなし（`DIARY_AUTH=on` で使える。2026-12-08 に、既定で要るとした当初の決定を利用者の指摘で改めた。2.4 節）。(b) `local` モードの Cookie は `Secure` も `__Host-` も付けない（2.4 節）。(c) Host の検査を全モードで行う（DNS リバインディング対策。`local` のログインなしでも効く）。(d) パスワードの最低の長さは 12 文字。(e) セッションはメモリ上に持ち、再起動で切れる。(f) ログイン試行の制限はアドレスごとと全体の 2 つ。(g) パスワードハッシュ・セッションの保管・失敗回数の制限は `lib/security`、Cookie・CSRF・Origin・転送ヘッダーは framework/web のプラグインに置く（2.1 節）。(h) `apple.security` をネイティブバイナリの許可リストに足す（0.1 節）。
19. ~~監査ログの出し先と範囲（2026-12-12）~~ → **決定**: (a) 出し先は標準出力で、通常のログに `"logger":"audit"` として混ぜる（別のファイルや DB のテーブルにはしない）。(b) 範囲は計画の「ログインと削除」より広げ、ログアウト・インポート・エクスポート・CSRF と別オリジンの拒否・起動と停止も記録する。(c) パスワードの変更は、起動時の記録の設定日時で分かるようにする。細部は 2.4 節の「M7 で決めた細部: 監査ログ」。
20. ~~ファジングの方式（2026-12-12）~~ → **決定**: (a) 依存を足さず、変異によるファザーを `lib/fuzz`（テストだけで使う）に自作する。カバレッジ誘導（Jazzer など）は、これで見つかりにくい所が出てきたら考える。(b) 普段のテストで短く、週に 1 回の GitHub Actions で長く回す。(c) 見つかった入力は再現テストとして残してから直す。細部は 2.4 節の「M7 で決めた細部: ファジング」。
21. ~~ASVS レビューで見つかった足りない所の扱い（2026-12-12）~~ → **決定**: (a) TOTP は S3 から前倒しし、`tls` と `proxy` で必須、登録は CLI の `diary totp`。(b) 弱いパスワードは、公開の一覧を同梱して拒否する。(c) 画面からのパスワードの変更と、セッションの一覧と切断を作る。(d) 画像はブラウザにだけ 10 分残す。(e) TLS の鍵は RSA 3072 以上・ECDSA P-256 以上。(f) HSTS の `includeSubDomains` は設定で選べるようにする（既定は付けない）。(g) ZIP のインポートとエクスポートは同時に 1 件。(h) ウイルス対策・ログの保護と転送・同じマシンの中の平文・秘密の管理の仕組みは、理由を記録して外れとする。(i) TOTP の HMAC-SHA1 は未決（互換のため今は SHA-1）。細部は 2.4 節の「M7 で決めた細部: ASVS レビュー」と `docs/ASVS.md`。
22. ~~データの保存場所（2026-12-14）~~ → **決定**: 起動したフォルダではなく `~/.private_diary_kt/` に置く（1.4 節）。OS の標準の場所（`~/Library/Application Support` など）ではなく、分かりやすさを優先した。名前は、ほかのアプリと重ならないようにリポジトリの名前にした（`~/.diary` は一般的すぎるため）。前の場所（`./diary.db`）にある日記は自動では移さない。
23. ~~署名と公証（2026-12-17）~~ → **決定**: 見送る。自分の Mac で作って使うだけなので要らない。ほかの Mac に配ると決めたら見直す（Apple Developer Program への登録が前提）。

## 6. 進捗と再開のためのメモ

作業の文脈が失われても再開できるように、計画以外の状態をここに記録する。

### 6.1 現在の状態（2026-12-17 時点）

- **計画**: この文書で確定（2026-12-05 に 5 章の 11〜18 を反映）。未決事項は 9（コルーチン実行基盤）だけで、後で決めればよい。
- **M0**: 完了（2026-12-05）。
  - リポジトリ: https://github.com/dhirabayashi/private_diary_kt （公開。`main` ブランチ）。公開の前に、個人情報・ローカルのパス・秘密情報が含まれていないことを確かめた。Gradle ラッパーの jar は IDE が同梱した 7.5 のものだったので、9.8.0 のものに作り直し、公式のチェックサムと一致することを確かめた。
  - Gradle のマルチモジュール（`build-logic` の規約プラグイン: `diary.kmp-library`・`diary.jvm-library`・`diary.js-app`・`diary.native-app`）、native-image のバイナリ、0.1 節と 0.2 節の検査、macOS arm64 の CI。
  - 「M0 で確認する」と書いた 4 項目はすべて確認済み（0.1 節、1.2 節、1.3 節に結果を書いた）。
- **M1**: 完了（2026-12-05。CI も成功）。CI の動作確認は、サーバーを起動して応答を確かめ、SIGTERM で止める形にした。
  - `lib/text`（UTF-8 の検証、パーセントエンコード、ASCII の補助）、`lib/time`（暦日、RFC 3339 を Go と同じ書式で、HTTP の日付）、`lib/json`（反復型のパーサ、Go と同じエスケープの書き出し、型付きコーデック）、`lib/log`（JSON Lines）。
  - `lib/http`: 厳格なリクエスト解析、keep-alive、`Expect: 100-continue`、未読のボディの読み捨て、タイムアウト（ヘッダー・ボディ・書き込み・無操作）、同時接続数の上限、正常終了。
  - `framework/di`（起動時に依存の欠けと循環を検出）、`framework/config`（全エラーをまとめて報告、秘密値は伏せる）、`framework/web`（ルーター、割り込み、例外とエラー応答の対応、セキュリティヘッダー、アクセスログ、静的リソースと SPA のフォールバック、テスト用クライアント、起動と正常終了）。
  - `server`: 設定（元と同じ環境変数と既定値＋`DIARY_BIND`）、DI での組み立て、フロントエンドのバンドルをバイナリに埋め込み。
  - ネイティブバイナリ（約 14MB）を起動して確かめた: `/` で SPA の空ページを返す、ETag で 304、`/api/` の下は 404、chunked には 411、`127.0.0.1` だけで待ち受ける、SIGTERM で正常終了する。
  - テスト: JSONTestSuite（受け付けるべき 95 件・拒否すべき 188 件。どちらでもよい 35 件の扱いはテストで固定）、HTTP のリクエストスマグリング対策と上限、実ソケットでのタイムアウトと正常終了など。common のテストは JVM と JS の両方で実行する。
- **M2a**: 完了（2026-12-05）。
  - `lib/collections`（永続的なソート済みマップ。AVL 木）、`lib/concurrent`（ロックと参照。JVM と JS）、`lib/zip`（CRC32 だけ）。
  - `lib/db`: 字句解析・構文解析（単一テーブルの範囲）・SQL の書き出し、カタログ、意味解析（静的な型検査）、ルールベースのプランナ（索引と rowid の範囲、並べ替えの省略、`EXPLAIN`）、実行器（制約の検査、外部キーと連動削除）、ストレージ v1（メモリ＋WAL＋スナップショット、ロック）、組み込み API（`Database.open` → `connect` → `prepare` → `bind` / `execute` / `query`）、`PRAGMA integrity_check` と `PRAGMA table_info`。決めた細部と検証の結果は 2.3 節の「M2a で決めた細部」に書いた。
  - `server`: 起動時に DB を開く（使用中・SQLite のファイル・壊れたファイルなら起動しない）。終了時に閉じる。SQL シェル `diary sql`。
  - ネイティブバイナリで確かめた: サーバーの起動中はシェルが「使用中」で終わる。止めた後はシェルで作成・挿入・`EXPLAIN`・整合性の検査ができる。SQLite のファイルを指定するとサーバーは起動しない。CI の動作確認にもこの確認を足した。
  - native-image の `--install-exit-handlers` は非推奨になり、既定で有効なので外した（SIGTERM での正常終了は変わらないことを確かめた）。
  - コミット後の見直しで 3 件を直した（2026-12-05）。(1) 同じプロセスで二重に開こうとすると、失敗した後始末で WAL のロックが外れていた（別プロセスからロックが取れることを再現して確認）。(2) DB を閉じる処理が書き込みと排他されておらず、成功と返したコミットが消えうる。(3) WAL を空にする途中の I/O エラーの後、目印のない WAL に追記して次に開けなくなる。どれも、修正を外すと失敗する再現テストを足した。
- **M2b**: 完了（2026-12-05）。
  - `framework/data`: テーブル定義、型付きのクエリ DSL（AST を直接組み立てる）、生の SQL（プレースホルダだけ）、`read` / `transaction`、楽観ロック、マイグレーション、起動時のスキーマ検査。決めた細部は 2.5 節に書いた。
  - `shared`: 日付の検査（Go の `time.Parse` と同じ）、プレビュー（Go の空白の定義とコードポイント単位）、API の DTO と JSON コーデック。
  - `server`: `/api/entries` の一覧・検索・作成・取得・更新（楽観ロック）・削除。リクエストの JSON は Go の `json.Decoder` と同じ規則で読み、エラーは Go 1.27 の文言で返す。一覧の `page` と `page_size` は Go の `strconv.Atoi` と同じ読み方（あふれた値の扱いまで）。
  - `compat-tests`: Go 版のゴールデンデータ（199 の応答）と比べて、意図した差分 2 件（chunked、リクエスト行の非 ASCII）を除いてすべて一致。差分は 1.5 節の表に書いた。
  - ネイティブバイナリで、作成・取得・検索・エラー応答・再起動後のデータを確かめた。CI の動作確認にも記事 API を足した。
- **M3**: 完了（2026-12-06）。
  - 描画方式を 2 つ試作して比べ、細粒度更新に決めた（5 章の 8 に数値）。
  - `framework/ui`: 状態（シグナル・算出値・副作用・後片付け）、描画、ルーター、データ取得（キャッシュ・無効化・重複の統合）、フォーム、ブラウザの実装、テスト支援。テストは JVM と Node の両方。
  - `web`: 一覧・検索・詳細・新規・編集の画面と、手書きの CSS（元の見た目に合わせた）。自動保存は AUTOSAVE_CONFLICT_DESIGN の対策をすべて入れた（保存の直列化と合流、版による楽観ロック、409 で自動保存を止めて「読み込み直す」「このまま保存する（確認あり）」、画面を離れたら送信中の保存を中止、自分で自動作成した記事では編集画面へ切り替えない）。加えて、未保存の変更があるときはページを離れる前に確認する（新規）。
  - 画面のテストは Node で、framework/ui の偽物の上で走る（元のテスト計画の自動保存の項目を含む 16 件）。
  - ネイティブバイナリを起動し、ヘッドレスの Chrome で一覧・詳細・編集・検索・存在しない日付の各画面が描かれ、API を呼ぶことを確かめた。実際のブラウザでの入力・自動保存・クリックの操作は、所有者が手で使って確かめている（2026-12-18 に確認。`local` モード、ログインなし）。
  - 元にあって M3 では出していないもの: インポート・エクスポートのナビゲーション、詳細画面の「ダウンロード」（M5）、画像のアップロードと削除（M4）。画像の表示はある。
- **M4**: 完了（2026-12-07）。
  - `lib/image`: マジックバイトでの形式判定と、構造をたどってのメタデータの除去（2.2 節の表のとおり）。決めた細部: JPEG は最初の EOI までで切る（後ろに付いた画像、たとえば iPhone の HDR のゲインマップは、それ自身のメタデータを持ちうるため捨てる。それを指す APP2 の MPF も捨てる）。GIF は XMP のアプリケーション拡張も捨てる。WebP の EXIF は Orientation も含めて捨てる（2.2 節のとおり）。構造が壊れたファイルは受け付けない。
  - `lib/http`: multipart/form-data の厳格な解析と、Go の `mime.ParseMediaType` と同じ media type の解析（RFC 2231 のファイル名を含む）。
  - `framework/web`: ファイルから 64 KiB ずつ送るレスポンス（`FileResponses`）。
  - `server`: 画像のアップロード・削除・配信。確認の順序とエラー文言は元と同じ（記事の有無 → multipart の解析 → `image` の欄 → 形式）。ファイルは一時ファイルに書いて fsync し、rename してディレクトリも fsync する。名前は `SecureRandom` の UUID。
  - `web`: 詳細画面の画像の削除（確認あり）と、ドラッグ&ドロップ／クリックでのアップロード（1 枚ずつ順に送る）。
  - 互換テスト: 画像の 32 手順を足した（合計 232）。意図した差分は 6 件（chunked、リクエスト行の非 ASCII、ディレクトリの一覧、拡張子と中身の不一致、20MB 超、メタデータの除去）。それ以外はすべて一致。
  - ネイティブバイナリで、GPS を埋め込んだ JPEG をアップロードし、保存されたファイルから位置情報が消え、Orientation が残り、画像として読めることを確かめた。ヘッドレスの Chrome で詳細画面に画像が出ることも確かめた。CI の動作確認にもアップロードと配信を足した。
- **M5**: 完了（2026-12-07）。**元プロジェクトと機能が揃った。**
  - `lib/zip`: Inflate（RFC 1951）、ZIP の読み取り（セントラルディレクトリ、ZIP64、STORED と DEFLATE、CRC と大きさの検査、エントリ数・展開後の合計・圧縮率の上限）、ZIP の書き込み（STORED、必要なときだけ ZIP64）。JDK の `java.util.zip` を基準にテストした（全レベル・全戦略の Deflate の出力を展開、7 万エントリの ZIP64、こちらの出力を `ZipFile` と `ZipInputStream` で読む、壊したデータで落ちない）。
  - `lib/http`: multipart をストリームで読む形にした（大きな ZIP をメモリに置かない。区切りがどこで分かれても同じ結果になることをテスト）。読まなかったボディがある接続を、応答を失わずに閉じる（上の 1.5 節）。
  - `framework/web`: 一時ファイルを送り終えたら消すレスポンス、Go と同じ `Content-Disposition`。
  - `server`: テキストのインポート（元と同じ）、ZIP のインポート（2.6 節の画像の取り込みを含む）、ZIP のエクスポート（一時ファイル経由、同じ名前の画像には ` (2)`）、記事 1 件のダウンロード。一時ファイルは DB と同じディレクトリの `tmp/`（所有者だけ、起動時に空にする）。
  - `web`: インポートとエクスポートの画面、ヘッダーのリンク、詳細画面の「ダウンロード」。
  - 互換テスト: 33 手順を足した（合計 265）。意図した差分は 8 件（M4 までの 6 件に、`images/` の下のテキスト、同じ名前の画像の ` (2)` を足した）。それ以外はすべて一致。
  - ネイティブバイナリで、インポート → エクスポート → 別のサーバーへの ZIP インポート → エクスポートの往復で中身が一致すること、一時ファイルが残らないことを確かめた。CI の動作確認にもインポートとエクスポートを足した。
  - S0（2.4 節）の項目は揃った: `127.0.0.1` で待ち受け、すべての入力に上限とタイムアウト、パスに利用者の入力を使わない、セキュリティヘッダー、判定した Content-Type での画像の配信（SVG は受け付けない）、ZIP 爆弾とパス巡回への対策、エラー応答に内部の詳細を含めない。
- **M6**: 完了（2026-12-07）。**TLS かプロキシを使えば LAN 内で使える状態になった。**
  - `lib/security`（新規）: PBKDF2 のパスワードハッシュ、セッションの保管（タイムアウト）、失敗回数の制限、乱数のトークンと定数時間の比較。
  - `lib/http`: TLS（JSSE。TLS 1.3 を既定、1.2 は設定で AEAD だけ）、PEM と PKCS#8 の解析、証明書の再読み込み、Unix ドメインソケットでの待ち受け。
  - `framework/web`: セッション、CSRF、ログイン必須、Host と Origin の検査、転送ヘッダー、HTTPS へのリダイレクトのプラグイン。テスト用クライアントに接続元のアドレスを指定できるようにした。
  - `server`: 動作モード（`local` / `tls` / `proxy`）と設定の検査、`/api/auth/`、`diary passwd`、ログインが要る設定ではパスワードなしで起動しない。`local` は既定でログインなし（2026-12-08 に変更）。
  - `web`: ログイン画面、セッションが切れたときのダイアログ（書きかけを失わない）、ログアウト、変更のリクエストに CSRF トークン。
  - 決めた細部と検証の結果は 2.4 節の「M6 で決めた細部」に書いた。README に動かし方と Caddy・nginx の設定例を書いた。
  - CI の動作確認を、`local` の既定（ログインなしで使える）、`DIARY_AUTH=on` でのログインありの流れ（パスワードなしで起動しない、トークンなしの変更は 403 など）と、`tls` モード（TLS 1.2 の拒否、HSTS、リダイレクト）に広げた。
  - ネイティブバイナリは約 27MB になった（M5 では約 14MB。TLS と暗号の実装が入ったため）。
  - **実際のブラウザでのログインは、まだ手で確かめていない**（所有者が使うのはログインなしの `local` モードだけ。Node のテストで画面の論理は確かめ、ヘッドレスの Chrome でログイン画面の描画は確かめた）。
- **M7**: 完了（2026-12-12 開始、2026-12-17 終了）。順番は、監査ログ → ファジング → ASVS レビュー → バックアップの手順。署名と公証は見送った。
  - 監査ログ: 完了（2026-12-12）。細部は 2.4 節の「M7 で決めた細部: 監査ログ」。
  - ファジング: 完了（2026-12-12）。14 の対象で、見つかった 7 件を直した。細部は 2.4 節の「M7 で決めた細部: ファジング」。
  - ASVS レビュー: 完了（2026-12-12）。L1 と L2 の 253 件を照らし、TOTP・弱いパスワードの拒否・設定の画面（パスワードの変更とセッション）・キャッシュ・TLS の鍵・ファイルの権限など 19 項目を扱った。細部は 2.4 節の「M7 で決めた細部: ASVS レビュー」と `docs/ASVS.md`。`SECURITY.md` も足した（GitHub の非公開の報告を、リポジトリの設定で有効にする必要がある）。
  - バックアップ: 完了（2026-12-15）。`diary backup` と `diary restore`。細部は 2.4 節の「M7 で決めた細部: バックアップ」。
  - 署名と公証: 見送り（2026-12-17）。理由は 5 章の 23。
- **次の作業**: 未定。計画に残っているのは M8（ストレージ v2）と M9 以降（発展）で、始めるかは決めていない。
- **M3 で分かった注意点**:
  - zsh では `path` という変数が `PATH` とつながっている。シェルのループ変数に使うとコマンドが見つからなくなる。
  - テスト用の `MemoryHost` のセレクタは、子孫の結合子（`.a b`）に対応していない（`tag`・`.class`・`#id`・`[attr=value]` だけ）。
- **M6 で分かった注意点**:
  - Kotlin の `pos += f()` は、`f()` が `pos` を変えても、呼ぶ前の `pos` に足す。DER の読み取りでこれを踏んだ（テストで見つけた）。
  - `MemoryHost` のセレクタは子孫の結合子に対応していない（M3 の注意点と同じ）。画面のテストでまた踏んだ。
  - CI の macOS の `openssl` は LibreSSL。CI の動作確認では、どちらでも動くコマンド（`ecparam`・`pkcs8 -topk8`・`req -x509 -new -key`）だけを使い、ホスト名の検証は省いた（`curl -k`）。証明書の検証は JVM のテストで行う。
- **M5 で分かった注意点**:
  - macOS の `unzip` は ZIP の UTF-8 フラグを見ないので、日本語の名前が化けて見える（中身は正しい。Archive Utility や Python では正しく読める）。
- **M0 で分かった注意点**:
  - Gradle のツールチェーン機能で取得した GraalVM では、`bin/native-image` などのシンボリックリンクが空のファイルになる。そのため `lib/svm/bin/native-image` を直接呼んでいる（`diary.native-app.gradle.kts`）。
  - この Mac では `/usr/libexec/java_home` が JDK を見つけられない。そのため Gradle はコンパイル用の JDK 25（Temurin）も `~/.gradle/jdks` に取得している。最初に vendor を指定しないで試したときの Mandrel の tar.gz（約 190MB）も、そこに残っている（消してよい）。
  - 違反を入れて検査が失敗することを確かめる自動テストはまだない。検査のロジックを変えるときは、手で確かめ直す。
- **M1 で分かった注意点**:
  - JS では Long の計算が遅い。全数を回すテスト（暦日の 1〜9999 年など）は、JS で数秒かかる。mocha の時間制限を 30 秒にしてある（`diary.kmp-library`）。
  - 0.2 節の文字コードの禁止は、パッケージ全体ではなくクラス単位（`Charset`・`CharsetDecoder`・`CharsetEncoder`・`StandardCharsets`）にした。JVM では stdlib の `CharacterCodingException` が `java.nio.charset` の例外クラスの別名なので、`decodeToString(throwOnInvalidSequence = true)` の例外を捕まえるだけで引っかかってしまうため。

### 6.2 元プロジェクト

- リポジトリ: https://github.com/dhirabayashi/private_diary_go
- この計画を作るときに読んだコミット: `e3eca2689877273f109b07c59361e1a701e5a85b`（2026-10-31）。1.5 節の互換の表とエラー一覧は、このコミットのコードから読み取った。ゴールデンデータもまずこのコミットで記録する。元が更新されたら、差分を見てから追従するかを決める。
- 作業用のクローンは一時ディレクトリに置いたので、消えている可能性がある。必要になったら上のコミットを取り直す。

### 6.3 決め方の履歴

- 5 章の決定は、利用者との対話で一つずつ決めた。外部のレビュー（5 章の 10）は、指摘をそのまま受け入れず、元のコードと照らして確かめてから反映した。正しくなかった指摘（「APP1 の XMP が漏れている」→ XMP は APP1 に含まれていて対象済み）は反映していない。
