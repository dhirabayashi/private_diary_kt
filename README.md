# private_diary_kt

個人用の日記アプリ [private_diary_go](https://github.com/dhirabayashi/private_diary_go) を、Kotlin だけで作り直したものです。外部ライブラリは使わず、Kotlin の標準ライブラリと、プラットフォームの標準ライブラリ（JDK とブラウザ）だけで動きます。計画と進み具合は [docs/PLAN.md](docs/PLAN.md) にあります。

- 配布物は macOS（Apple Silicon）用のネイティブバイナリ 1 つです（GraalVM native-image）。
- API は元の Go 版と互換です（エラーメッセージの文言まで）。

## ビルド

```sh
./gradlew build                  # テストと検査
./gradlew :server:nativeCompile  # server/build/native/diary ができる
```

### ファジング

自作のパーサ（HTTP・JSON・multipart・PEM・Inflate・ZIP・画像・SQL・DB のファイル）と、サーバー全体に、壊した入力を流すテストがあります（`*FuzzTest`）。普段の `./gradlew build` では、決まった種で短く回します。長く回すときは、回数と種を指定します。

```sh
./gradlew :lib:zip:jvmTest --tests '*FuzzTest' -Pfuzz.iterations=300000 -Pfuzz.seed=7
```

失敗した入力は `build/fuzz-failures/<対象>/` に保存されます。それをモジュールの `src/jvmTest/fuzz/<対象>/`（JVM だけのモジュールでは `src/test/fuzz/<対象>/`）に置くと、毎回再生されます。GitHub Actions でも、週に 1 回（と手動で）長く回します（`.github/workflows/fuzz.yml`）。

## 使い方

### 起動する

```sh
diary                   # http://127.0.0.1:8080 で待ち受ける。ブラウザで開くだけで使える
```

既定（`local` モード）では、この Mac からしか接続できないので、ログインはありません。

日記と画像は `~/.private_diary_kt/` に保存します（`diary.db` と `images/`）。どのフォルダから起動しても同じ日記を使い、再起動しても消えません。`~/.private_diary_kt/` は最初の起動で、自分だけが入れる権限で作ります。場所を変えるときは `DIARY_DB_PATH` と `DIARY_IMAGE_DIR` で指定します（そのフォルダは先に作っておきます）。

### バックアップ

```sh
diary backup /Volumes/USB/diary                       # diary_backup_20261215_193000.zip のようなファイルができる
diary restore /Volumes/USB/diary/diary_backup_20261215_193000.zip
```

どちらもサーバーを止めた状態で行います。バックアップには、日記・画像・作成日時・ログインの設定のすべてが 1 つのファイルに入ります。作ったあとに読み直して、壊れていないことを確かめます。保存先のフォルダは先に作っておきます。

`diary restore` は、今の日記があるときは上書きせずに止まります。戻すときは、先に `~/.private_diary_kt/` を別の名前に変えてください。ファイルが壊れているときは、何も変えずに止まります。

そのままのバックアップは暗号化していないので、日記の本文が読めます（ログインを使っている場合は、パスワードのハッシュと確認コードの鍵も入っています）。人に見られない場所に置くか、合言葉で暗号化してください。

```sh
diary backup --encrypt /Volumes/USB/diary             # 合言葉を 2 回聞かれる（12 文字以上）。….zip.age ができる
diary restore /Volumes/USB/diary/diary_backup_20261215_193000.zip.age   # 合言葉を聞かれる
```

**合言葉を忘れると、中身は戻せません。** 日記とは別の場所に控えておいてください。ファイルは公開の形式 [age](https://age-encryption.org/) なので、diary がなくても `age -d -o backup.zip <ファイル>` で開けて、中の ZIP を普通に展開できます。

使っている日記そのもの（`~/.private_diary_kt/`）は、diary では暗号化しません。Mac の盗難や廃棄に備えるには、macOS の FileVault（システム設定の「プライバシーとセキュリティ」）をオンにしてください。

**新しいバージョンに上げるときは、先に今のバージョンで `diary backup` を実行してください。** DB のファイルの形式が変わったバージョン（2026 年 12 月）は、最初に開いたときに日記を新しい形式へ自動で移し、元のファイルを `diary.db.v1` として隣に残します。日記の中身を確かめたら、`diary.db.v1` は手で消してください（日記の本文が入っています）。前のバージョンに戻すときは、`diary.db` と `diary.db-wal` をよけて、`diary.db.v1` を `diary.db` に変えます（移した後に書いた分は入っていません）。古いバージョンで作ったバックアップも、そのまま戻せます。

ログインを使っている場合、パスワードの保存の方式も 2026 年 12 月に変わりました（Argon2id）。設定し直す必要はなく、次のログインで自動で切り替わります。その後で前のバージョンに戻すとログインできないので、前のバージョンの `diary passwd` で設定し直してください。

画面のエクスポートは、日記をテキストと画像で取り出すためのものです。作成日時などは入らないので、元どおりに戻すにはバックアップを使います。

### ログインを使う

`tls` と `proxy` のモードでは、ログインが必須です。`local` モードでも `DIARY_AUTH=on` で使えます。既定のパスワードはないので、最初に設定します（サーバーを止めた状態で行います）。

```sh
diary passwd            # 2 回聞かれる。12 文字以上
diary passwd --db /path/to/diary.db
```

12 文字以上で、よく使われるパスワード（漏えいしたパスワードの一覧にあるもの）と、`diary`・`nikki`・`日記` などのアプリの名前を含むものは使えません。

ログインした後は、画面の「設定」からパスワードを変えられます（今のパスワードが要ります。ほかの端末のログインはすべて切れます）。同じ画面で、ログイン中の端末を見て、ほかの端末をログアウトさせることもできます（パスワードを入れ直します）。`diary passwd` は、パスワードを忘れたときに使います。

#### 確認コード（TOTP）

`tls` と `proxy` のモードでは、パスワードに加えて、認証アプリ（Google Authenticator、1Password、iOS の「パスワード」など）の 6 桁の確認コードが要ります。登録するまでサーバーは起動しません。`local` モードでも、登録すればログインで求められます。

```sh
diary totp              # 鍵を QR コードと文字で表示する。アプリに登録して、表示されたコードを入力する
diary totp --off        # 外す（認証アプリをなくしたとき。もう一度 diary totp で登録し直す）
```

どちらもサーバーを止めた状態で行います。端末の時計がずれているとコードが合わないので、時計を合わせておいてください。

### 動作モード

| モード | 使う場面 | 必要な設定 |
|---|---|---|
| `local`（既定） | この Mac だけで使う | なし。ループバック（`127.0.0.1` / `::1`）でだけ待ち受ける |
| `tls` | LAN やインターネットに、このバイナリだけで公開する | `DIARY_TLS_CERT`・`DIARY_TLS_KEY`・`DIARY_HOSTS` |
| `proxy` | Caddy や nginx の後ろに置く | `DIARY_HOSTS` と、`DIARY_SOCKET` か `DIARY_TRUSTED_PROXIES` |

ループバック以外のアドレスで、TLS もプロキシもなしに待ち受ける設定はできません（パスワードが平文で流れるため）。`local` 以外のモードでは、ログインを切れません（パスワードを設定するまで起動しません）。

#### `tls` モード

```sh
DIARY_MODE=tls \
DIARY_BIND=0.0.0.0 DIARY_PORT=8443 \
DIARY_HOSTS=diary.example.com \
DIARY_TLS_CERT=/etc/letsencrypt/live/diary.example.com/fullchain.pem \
DIARY_TLS_KEY=/path/to/privkey-pkcs8.pem \
DIARY_HTTP_REDIRECT_PORT=8080 \
diary
```

- 証明書は PEM（サーバーの証明書が先頭のチェーン。certbot の `fullchain.pem` の形）です。
- 鍵は暗号化していない PKCS#8 の PEM（`BEGIN PRIVATE KEY`）で、RSA（3072 ビット以上）か ECDSA（P-256 以上）です。それより弱い鍵では起動しません（certbot の既定の ECDSA の鍵はそのまま使えます）。ほかの形式なら `openssl pkcs8 -topk8 -nocrypt -in <鍵> -out <新しい鍵>` で変換します。
- 鍵のファイルは実行ユーザーだけが読める権限（`chmod 600`）にします。そうでなければ起動しません。
- TLS 1.3 だけを受け付けます。TLS 1.2 も要るときは `DIARY_TLS12=true` にします（AEAD の暗号スイートだけ）。
- 証明書のファイルが更新されると、1 分以内に読み込み直します（再起動は要りません）。読み込めなかったときは古い証明書を使い続け、ログにエラーを出します。証明書の取得と更新は certbot などで行ってください。
- `DIARY_HTTP_REDIRECT_PORT` を設定すると、そのポートの HTTP での画面へのアクセス（GET と HEAD）を HTTPS へリダイレクトします。API（`/api/`）と画像（`/data/`）へのアクセスは、平文で送ってしまったことに気づけるように、リダイレクトせずに断ります。
- 同じドメインのサブドメインもすべて HTTPS で使っているなら、`DIARY_HSTS_SUBDOMAINS=true` で HSTS に `includeSubDomains` を付けることを勧めます。

#### `proxy` モード

プロキシからの `X-Forwarded-For`・`X-Forwarded-Proto`・`X-Forwarded-Host` は、信頼するプロキシからの接続のときだけ使います。プロキシが HTTPS を伝えてこないリクエストは断ります。`Forwarded` ヘッダーは使いません（Caddy も nginx も設定せず、外から送られた値を通すことがあるため）。

Caddy（Unix ドメインソケットで。Caddy は転送用のヘッダーを既定で付けます）:

```sh
DIARY_MODE=proxy DIARY_HOSTS=diary.example.com DIARY_SOCKET=/Users/me/diary/diary.sock diary
```

```
diary.example.com {
    reverse_proxy unix//Users/me/diary/diary.sock
}
```

nginx（TCP で）:

```sh
DIARY_MODE=proxy DIARY_HOSTS=diary.example.com DIARY_TRUSTED_PROXIES=127.0.0.1 diary
```

```nginx
server {
    listen 443 ssl;
    server_name diary.example.com;
    ssl_certificate     /etc/letsencrypt/live/diary.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/diary.example.com/privkey.pem;
    client_max_body_size 2g;  # ZIP のインポート（DIARY_ZIP_MAX_BYTES）に合わせる

    location / {
        proxy_pass http://127.0.0.1:8080;
        proxy_set_header Host              $host;
        proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header X-Forwarded-Host  $host;
    }
}
```

Unix ドメインソケットのファイルは実行ユーザーだけが使える権限で作ります。プロキシを別のユーザーで動かすときは、権限を広げてください。

### 設定

環境変数で指定します（CLI 引数でも指定できます。`DIARY_PORT` は `--port`、`DIARY_TLS_CERT` は `--tls-cert`、`DIARY_DB_PATH` は `--db` のように、`DIARY_` を除いた小文字の名前です）。

| 環境変数 | 既定値 | 内容 |
|---|---|---|
| `DIARY_PORT` | `8080` | 待ち受けるポート |
| `DIARY_BIND` | `127.0.0.1` | 待ち受けるアドレス（IP） |
| `DIARY_DB_PATH` | `~/.private_diary_kt/diary.db` | DB のファイル（元は `./diary.db`） |
| `DIARY_IMAGE_DIR` | `~/.private_diary_kt/images` | 画像を置くディレクトリ（元は `./data/images`） |
| `DIARY_MODE` | `local` | `local` / `tls` / `proxy` |
| `DIARY_AUTH` | `local` では `off`、ほかは `on` | `on` でログインを使う。`local` 以外では `off` にできない |
| `DIARY_HOSTS` | `local` ではループバックの名前 | 使うホスト名（カンマ区切り、ポートなし）。ほかの名前へのリクエストは断る |
| `DIARY_TLS_CERT` / `DIARY_TLS_KEY` | | `tls` モードの証明書と鍵 |
| `DIARY_TLS12` | `false` | TLS 1.2 も受け付ける |
| `DIARY_HSTS_SUBDOMAINS` | `false` | HSTS に `includeSubDomains` を付ける（`tls` と `proxy`） |
| `DIARY_HTTP_REDIRECT_PORT` | なし | HTTPS へリダイレクトする HTTP のポート |
| `DIARY_SOCKET` | なし | `proxy` モードで待ち受ける Unix ドメインソケット |
| `DIARY_TRUSTED_PROXIES` | なし | 信頼するプロキシのアドレス（IP か CIDR。カンマ区切り） |
| `DIARY_SESSION_IDLE_MINUTES` | `30` | 操作がないとログインが切れるまでの分 |
| `DIARY_SESSION_MAX_HOURS` | `12` | ログインしてから切れるまでの時間 |
| `DIARY_ZIP_MAX_BYTES` | 2GB | ZIP のインポートの上限（展開後の合計は、この設定によらず 8GB まで） |
| `DIARY_ZIP_MAX_ENTRIES` | `100000` | ZIP のエントリ数の上限 |

ログインに 5 回失敗すると、そのアドレスからは 15 分ログインできなくなります。全体で 15 分に 50 回失敗したときも同じです（サーバーを起動し直すと解けます）。確認コードの誤りも、パスワードの誤りと同じく数えます。

ZIP のインポートとエクスポートは、それぞれ同時に 1 件ずつです（処理中に次が来たら「処理しています」と断ります）。

DB のファイルと画像は、実行ユーザーだけが読める権限（ファイルは `0600`、ディレクトリは `0700`）で作ります。前のバージョンで作ったものは、次に開いたときに絞ります。

セキュリティの方針（暗号、データの扱い、ログ、依存の更新）と ASVS 5.0 による自己レビューは `docs/ASVS.md` にあります。

### 監査ログ

ログイン・削除・インポート・エクスポートなどの記録は、通常のログと一緒に標準出力へ出ます（1 行 1 件の JSON）。`"logger":"audit"` の行が監査ログです。

```sh
diary | tee -a diary.log                   # ファイルにも残す
jq -c 'select(.logger == "audit")' diary.log   # 監査ログだけを見る
```

記録するのは、時刻・接続元のアドレス・出来事・対象（日付、画像の ID、件数）だけです。日記の本文・パスワード・セッションの ID は記録しません。launchd で動かすときは、`StandardOutPath` を設定しないとログが残りません。

| 出来事（`msg`） | 内容 |
|---|---|
| `server.started` / `server.stopped` | 起動と停止。起動時にはモード、ログインの有無、パスワードと確認コードを設定した日時（`password_set_at`・`totp_set_at`）も出る |
| `auth.login` / `auth.login_failed` / `auth.login_locked` / `auth.login_busy` | ログインの成功・失敗・回数の制限による拒否・混雑による拒否 |
| `auth.logout` | ログアウト |
| `auth.password_changed` / `auth.sessions_ended` / `auth.reauthentication_failed` | 画面からのパスワードの変更（切れたほかのセッションの数）、セッションの切断、そのときのパスワードの誤り |
| `request.csrf_failed` / `request.cross_origin` | CSRF トークンの不一致、別のサイトからのリクエストの拒否（メソッドとパス） |
| `entry.deleted` / `image.deleted` | 記事（一緒に消えた画像の数）と画像の削除 |
| `import.text` / `import.zip` | インポート（テキストは上書きしたか、ZIP は件数） |
| `export.zip` / `export.entry` | エクスポート（範囲と件数）と、記事 1 件のダウンロード |

`diary passwd` と `diary totp` はサーバーを止めて実行するので、それ自体は記録されません。次の起動の `password_set_at` と `totp_set_at` が変わることで分かります。

### SQL シェル

```sh
diary sql [--db パス]   # サーバーを止めた状態で使う
```

たとえば、年ごとの件数と文字数は次のように調べられます（集計のほかに、結合・副問い合わせ・`WITH`（`RECURSIVE` も）・`UNION`・ウィンドウ関数などが使えます）。

```sql
SELECT SUBSTR(entry_date, 1, 4) AS year, COUNT(*), SUM(LENGTH(body)) FROM entries GROUP BY year ORDER BY year;
```

ある月（ここでは 2026 年 11 月）の、日記を書いていない日は次のように調べられます。

```sql
WITH RECURSIVE days (n, d) AS (
  SELECT 1, '2026-11-01'
  UNION ALL
  SELECT n + 1, '2026-11-' || SUBSTR('010203040506070809101112131415161718192021222324252627282930', 2 * n + 1, 2) FROM days WHERE n < 30
)
SELECT d FROM days WHERE d NOT IN (SELECT entry_date FROM entries) ORDER BY d;
```

月ごとの件数と、その累計は次のように調べられます。

```sql
SELECT SUBSTR(entry_date, 1, 7) AS month, COUNT(*), SUM(COUNT(*)) OVER (ORDER BY SUBSTR(entry_date, 1, 7)) AS total
FROM entries GROUP BY month ORDER BY month;
```
