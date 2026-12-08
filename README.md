# private_diary_kt

個人用の日記アプリ [private_diary_go](https://github.com/dhirabayashi/private_diary_go) を、Kotlin だけで作り直したものです。外部ライブラリは使わず、Kotlin の標準ライブラリと、プラットフォームの標準ライブラリ（JDK とブラウザ）だけで動きます。計画と進み具合は [docs/PLAN.md](docs/PLAN.md) にあります。

- 配布物は macOS（Apple Silicon）用のネイティブバイナリ 1 つです（GraalVM native-image）。
- API は元の Go 版と互換です（エラーメッセージの文言まで）。

## ビルド

```sh
./gradlew build                  # テストと検査
./gradlew :server:nativeCompile  # server/build/native/diary ができる
```

## 使い方

### 起動する

```sh
diary                   # http://127.0.0.1:8080 で待ち受ける。ブラウザで開くだけで使える
```

既定（`local` モード）では、この Mac からしか接続できないので、ログインはありません。

### ログインを使う

`tls` と `proxy` のモードでは、ログインが必須です。`local` モードでも `DIARY_AUTH=on` で使えます。既定のパスワードはないので、最初に設定します（サーバーを止めた状態で行います）。

```sh
diary passwd            # 2 回聞かれる。12 文字以上
diary passwd --db /path/to/diary.db
```

変更した後でサーバーを起動し直すと、それまでのログインはすべて切れます。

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
- 鍵は暗号化していない PKCS#8 の PEM（`BEGIN PRIVATE KEY`）で、RSA か ECDSA です。ほかの形式なら `openssl pkcs8 -topk8 -nocrypt -in <鍵> -out <新しい鍵>` で変換します。
- 鍵のファイルは所有者だけが読める権限（`chmod 600`）にします。そうでなければ起動しません。
- TLS 1.3 だけを受け付けます。TLS 1.2 も要るときは `DIARY_TLS12=true` にします（AEAD の暗号スイートだけ）。
- 証明書のファイルが更新されると、1 分以内に読み込み直します（再起動は要りません）。読み込めなかったときは古い証明書を使い続け、ログにエラーを出します。証明書の取得と更新は certbot などで行ってください。
- `DIARY_HTTP_REDIRECT_PORT` を設定すると、そのポートの HTTP へのアクセスを HTTPS へリダイレクトします。

#### `proxy` モード

プロキシからの `X-Forwarded-For`・`X-Forwarded-Proto`・`X-Forwarded-Host`（または `Forwarded`）は、信頼するプロキシからの接続のときだけ使います。プロキシが HTTPS を伝えてこないリクエストは断ります。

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

Unix ドメインソケットのファイルは所有者だけが使える権限で作ります。プロキシを別のユーザーで動かすときは、権限を広げてください。

### 設定

環境変数で指定します（CLI 引数でも指定できます。`DIARY_PORT` は `--port`、`DIARY_TLS_CERT` は `--tls-cert`、`DIARY_DB_PATH` は `--db` のように、`DIARY_` を除いた小文字の名前です）。

| 環境変数 | 既定値 | 内容 |
|---|---|---|
| `DIARY_PORT` | `8080` | 待ち受けるポート |
| `DIARY_BIND` | `127.0.0.1` | 待ち受けるアドレス（IP） |
| `DIARY_DB_PATH` | `./diary.db` | DB のファイル |
| `DIARY_IMAGE_DIR` | `./data/images` | 画像を置くディレクトリ |
| `DIARY_MODE` | `local` | `local` / `tls` / `proxy` |
| `DIARY_AUTH` | `local` では `off`、ほかは `on` | `on` でログインを使う。`local` 以外では `off` にできない |
| `DIARY_HOSTS` | `local` ではループバックの名前 | 使うホスト名（カンマ区切り、ポートなし）。ほかの名前へのリクエストは断る |
| `DIARY_TLS_CERT` / `DIARY_TLS_KEY` | | `tls` モードの証明書と鍵 |
| `DIARY_TLS12` | `false` | TLS 1.2 も受け付ける |
| `DIARY_HTTP_REDIRECT_PORT` | なし | HTTPS へリダイレクトする HTTP のポート |
| `DIARY_SOCKET` | なし | `proxy` モードで待ち受ける Unix ドメインソケット |
| `DIARY_TRUSTED_PROXIES` | なし | 信頼するプロキシのアドレス（IP か CIDR。カンマ区切り） |
| `DIARY_SESSION_IDLE_MINUTES` | `30` | 操作がないとログインが切れるまでの分 |
| `DIARY_SESSION_MAX_HOURS` | `12` | ログインしてから切れるまでの時間 |
| `DIARY_ZIP_MAX_BYTES` | 2GB | ZIP のインポートの上限 |
| `DIARY_ZIP_MAX_ENTRIES` | `100000` | ZIP のエントリ数の上限 |

ログインに 5 回失敗すると、そのアドレスからは 15 分ログインできなくなります。全体で 15 分に 50 回失敗したときも同じです（サーバーを起動し直すと解けます）。

### SQL シェル

```sh
diary sql [--db パス]   # サーバーを止めた状態で使う
```
