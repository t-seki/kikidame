# 開発ガイド

## 前提

| 項目 | バージョン | 備考 |
| --- | --- | --- |
| JDK | **25** | AGP 9.4 の要件は 17+ だが、Robolectric 4.17 が SDK 37 のサンドボックスに Java 21 以上を要求する。そのうえで CI・release と揃えて 25 を使う |
| Android SDK | platform `android-37.0`、build-tools `36.0.0`、platform-tools | `sdkmanager "platforms;android-37.0" "build-tools;36.0.0" "platform-tools"` |
| Gradle | wrapper（バージョンは `gradle/wrapper/gradle-wrapper.properties`） | `./gradlew` が取得する |
| AGP | 9.4 | built-in Kotlin。`org.jetbrains.kotlin.android` は適用しない |

Linux（WSL2 を含む）で sudo を使わずに揃える例:

```bash
# JDK（Temurin）
mkdir -p ~/.local/jdk && cd ~/.local/jdk
curl -sSL -o jdk.tar.gz "https://api.adoptium.net/v3/binary/latest/25/ga/linux/x64/jdk/hotspot/normal/eclipse?project=jdk"
tar xzf jdk.tar.gz && ln -sfn jdk-25* current
export JAVA_HOME=~/.local/jdk/current

# Android cmdline-tools → SDK
mkdir -p ~/Android/Sdk/cmdline-tools && cd ~/Android/Sdk/cmdline-tools
curl -sSL -o ct.zip https://dl.google.com/android/repository/commandlinetools-linux-15859902_latest.zip
unzip -q ct.zip && mv cmdline-tools latest
yes | latest/bin/sdkmanager --licenses
latest/bin/sdkmanager "platforms;android-37.0" "build-tools;36.0.0" "platform-tools"
```

リポジトリ直下に `local.properties`（git 管理外）を置く:

```
sdk.dir=/home/<you>/Android/Sdk
```

`org.gradle.java.home` はコミットしない（CI と食い違う）。JDK は `JAVA_HOME` で渡す。

## ビルド・テスト

```bash
./gradlew lintKotlin      # ktlint。未使用 import と連続した空行だけを見る（規則は .editorconfig）。CI と同じ
./gradlew formatKotlin    # 上の 2 つの違反を自動で直す。直したら差分を目で見て、ほかの整形が混ざっていないことを確かめる
./gradlew test            # 全ユニットテスト（エミュレータ不要）。CI と同じ
./gradlew :app:lintDebug  # lint。CI と同じ。MissingTranslation（values/ と values-ja/ の片方だけの追加）はエラー。抑止は app/lint.xml に理由付きで
./gradlew :core:domain:animalsnifferMain  # core/domain（純 JVM、Android Lint の NewApi が効かない）が minSdk 31 に無い API を呼んでいないか。CI と同じ。違反は Android の API シグネチャ（android-api-level-31）に無い参照として出る
./gradlew :app:assembleDebug
```

| モジュール | テスト基盤 |
| --- | --- |
| `:core:domain` | JUnit 5（`useJUnitPlatform`） |
| `:core:data` | JUnit 4 + Robolectric、`Room.inMemoryDatabaseBuilder` |
| `:app` | JUnit 4 + Robolectric。Media3 は `SimpleBasePlayer` を継承したフェイク `Player` |

Robolectric と JUnit 5 は統一しない（Robolectric の公式ランナーは JUnit 4）。
Robolectric が SDK 37 で JDK 内部 API へアクセスするための `--add-opens` はルートの
`build.gradle.kts` で Android モジュールのテストタスクに付けている。

Room のスキーマは `core/data/schemas/` に書き出す（`room { schemaDirectory(...) }`）。
Entity を変えたらスキーマの版を上げ、書き出された JSON もコミットする。

設定の「オープンソースライセンス」に出す依存の一覧の元データは `app/src/main/res/raw/aboutlibraries.json`。
ビルド時には生成しない（オフラインのビルドでも同じ一覧になる）ので、依存を変えたら次で再生成してコミットする。

```bash
./gradlew :app:exportLibraryDefinitions
```

ライセンスの本文は `app/config/licenses/` に 1 件 1 ファイルの JSON で置いてある（Apache-2.0・BSD-3-Clause・MIT・GPL-3.0・LGPL-3.0・Bouncy Castle）。
プラグインは、置いていない本文を書き出しのたびにネットから取り、取れないと何も言わずに空にする。
依存を変えて一覧に新しい SPDX のライセンスが増えたら、同じ形の JSON を足す（`hash` は一覧の `licenses` のキーに合わせる。ファイル名もそれにそろえる）。

### docs の検査

CI の `test` job は、docs を次の 3 つで確かめる。どれも手元で repo 直下から流せる。`scripts/check-adr-index.sh` 以外の 2 つは、落ちる例と通る例を流すテスト（`scripts/test-check-issue-refs.sh`・`scripts/test-check-doc-script-refs.sh`）も CI で流す。

- `scripts/check-adr-index.sh`: `docs/adr/*.md` のファイル名（`README.md` を除く）が `docs/adr/README.md` に出ているかを確かめ、欠けていれば名前を出して落とす。一覧の文面が正しいかは確かめない
- `scripts/check-issue-refs.sh`: repo が追跡している Markdown の全部に、自 repo の issue・PR の番号（`#` と 1〜5 桁の数字）があると落とす。他の repo の参照（`owner/repo` の後ろの番号）と URL のアンカーは通す。コード（`.kt` など）は見ない（色の 16 進と当たるため）
- `scripts/check-doc-script-refs.sh`: `docs/**/*.md` と `README*.md` のインラインコードに書かれたシェルスクリプトのファイル名が、repo の中にもリンクの中にも無いと落とす（コードブロックの中は見ない）。見るのは空白で区切った語のうち末尾が拡張子 sh のもので、repo 直下、またはその Markdown のあるフォルダからの相対パスにファイルが無く、`[…](…)` の形のリンクの中にも無いものを落とす（`~/…`・`$HOME/…`・glob のようなパスの形でない語も、ファイルが無いとして落とす）。直し方は、repo の中のスクリプトは `scripts/check-adr-index.sh` のようにパス付きで書き、ほかの repo のものは `https://…` のリンクにする。リンク先の URL が実在するかは確かめない。バッククォートの範囲は前から順に拾うので、span の中にバッククォートがあるとずれることがある

## docs と ADR の決まり

ADR（`docs/adr/`）を足したら、`docs/adr/README.md` の ADR の一覧にも足す（検査は「ビルド・テスト」の「docs の検査」）。

ADR（`docs/adr/`）は、決めた後は書き換えず、決定を変えるときは新しい ADR で改める。ADR の本文が書き換わっていないことは字面で見分けられず、注記の形の行を落とす検査は、この運用で書く形（`status:`、「ADR NNNN で改めた」）を落としてしまうので、検査は置かない。
- 決めた ADR の本文は書き換えない（誤字とリンクの直しは除く）
- 決定を変えるときは、新しい ADR を作り、古い ADR の frontmatter に `status: superseded by ADR-NNNN` を書く。決定ごと取り消すときも、新しい ADR で取り消し、古い ADR に同じ `status:` を書く
- 一部だけ変えるときは、新しい ADR を作り、古い ADR の末尾に「一部を ADR-NNNN で改めた」の 1 行を足す。古い ADR に許すのは、この追記と上の `status:` だけ（誤字とリンクの直しは除く）
- 今ある ADR は、`status:` が無ければ accepted とみなす。さかのぼって `status:` を書き足さない。過去に書き換えた本文もそのままにする
- frontmatter は `date:` と `status:` だけにする（`status:` は置き換えられたときだけ書く）。`date:` は最初に決めた日のままにする。ほかの ADR から分けて新しく作った ADR の `date:` は、分けた元の ADR の日付にする（番号は足した順の通し番号で、日付の順とずれてよい）
- ADR に書くのは、決定・理由・退けた案・確かめた事実（根拠）だけ。どう作ったか（クラス・口・列・数値の細部）は `docs/architecture/` の該当するテーマのファイルに書き、ADR からは参照する
- 同じ決定は 1 本の ADR にだけ書く。ほかの ADR からは、その ADR を参照する

docs・ADR・README・`CONTEXT.md`・コードのコメントには、自 repo の issue・PR の番号（`#` と数字）を書かない。issue・PR への URL のリンクは書いてよいが、理由を issue の中にしか書かない形にはしない（理由は docs の本文に書く）。docs は今の挙動とその理由を書き、経緯は issue・PR・git に任せるため。Markdown は `scripts/check-issue-refs.sh` が CI で確かめる。

## テスト用 Jellyfin サーバ

対応範囲は Jellyfin **10.10 以上**。Jellyfin のバージョンごとの差（`MediaStream.IsOriginal` を返さない Jellyfin サーバがあり、SDK 1.9 はそれを必須と見なす、等。どのバージョンで返さないかは未確認）は
本物のサーバに当てないと分からないので、コンテナで立てて `SdkJellyfinGateway` の統合テストを回す。docker と ffmpeg と curl と python3 が要る。

```bash
scripts/jellyfin-testserver.sh up 1010   # Jellyfin 10.10.x → http://localhost:8097
scripts/jellyfin-testserver.sh up 1011   # Jellyfin 10.11.x → http://localhost:8099
scripts/jellyfin-testserver.sh up 12     # Jellyfin 12.x    → http://localhost:8098
scripts/jellyfin-testserver.sh down      # 全部止めて消す

KIKIDAME_JELLYFIN_URL=http://localhost:8097 ./gradlew :core:data:testDebugUnitTest \
  --tests dev.tseki.kikidame.data.jellyfin.SdkJellyfinGatewayIntegrationTest
```

- `up` は ffmpeg で無音の m4a を作った合成ライブラリ（番組 2 × 各回 3。同じ公開日の 2 本、タイトルが日付でない回、出演者の無い回を含む。番組 A のフォルダにだけ `folder.jpg` を置く）を
  `/media` にマウントし、初期セットアップと音楽ライブラリ `radio` の作成を REST で済ませ、スキャンが終わるまで待つ。
  置き場は `$KIKIDAME_JF_DIR`（既定 `${XDG_CACHE_HOME:-$HOME/.cache}/kikidame-jf`。統合テストも同じ既定を使う）。Jellyfin 10.11 は起動のときにデータの置き場に 2GiB の空きを求めるので、
  置き場の空きが 2GiB より少ないと `up` は Jellyfin を起動せずに止まる（`KIKIDAME_JF_DIR` で空きのある置き場に変える）。ユーザーは `kikidame` / `kikidame-test`
- ブックのライブラリ `radio-book` も作る。中身は音楽と同じ 6 本と `folder.jpg` に、各回が 1 本だけの番組 C（回の画像なし）と番組 D（回に画像を埋め込む）を足したもので、
  別のディレクトリ（`$KIKIDAME_JF_DIR/media-book` を `/media-book` にマウント）に置く。同じパスを 2 つのライブラリに入れると、
  アイテムが使い回されてブックのライブラリでも Audio のまま見えるため。配信元のフォルダ（ニッポン放送）にも `folder.jpg` を置き、
  各回が 1 本だけの番組（各回の親が配信元のフォルダになる）の画像にならないことを見る。`radio-book` の AudioBook の `ImageFetchers` には
  `Image Extractor` を入れ、番組 D の回に埋め込んだ画像を AudioBook の Primary として読ませる（入れないと番組 D の画像が出ない）
- `KIKIDAME_JF_LIBRARY=showcase` を付けて `media` / `up` すると、ストア向けスクリーンショット用の英語の架空ライブラリ
  （Example FM / Example Public Radio の 5 番組、45 回）になる。`KIKIDAME_JF_LIBRARY=showcase-ja` は、同じ構造で名前だけ日本語の
  架空ライブラリ（サンプルFM / サンプル公共ラジオ）になる。統合テストの期待値は日本語ライブラリ前提なので、
  どちらのときも統合テストを回さない。`media` で作った `$KIKIDAME_JF_DIR/media` は、
  Jellyfin に載せるほか、そのまま端末のフォルダの取得元にもできる
- 統合テストは `KIKIDAME_JELLYFIN_URL` が無ければ `Assume` でスキップするので、CI と普段の `./gradlew test` には出てこない。
  付いているときはキャッシュを使わず毎回走る（`core/data/build.gradle.kts`）
- `JellyfinGateway` の全メソッド（ログイン・ライブラリ一覧・番組と各回の取得・1 番組の同期の入力（番組が無ければ null）・ダウンロードと `Range`・
  認証切れ・到達不能）を 1 回ずつ呼ぶ。`fetchProgramImage` も呼び、番組 A は `ImageTags.Primary` と JPEG の中身、番組 B は画像なし（null）を見る。新しい Jellyfin が出たら `resolve()` にタグを足して同じテストを当てる
- ブックのライブラリ（`radio-book`）でも、一覧（AudioBook が `Album`・`AlbumArtist` のタグで 4 番組・8 本にまとまること）・1 番組の同期の入力（番組と各回。既知の各回を渡しているのに全件の一覧に番組が無ければ `SourceException.Failed`）・
  番組の画像（番組 A は番組のフォルダの画像、各回が 1 本だけの番組 D は回の画像で配信元のフォルダの画像と違うこと、番組 B と番組 C は画像なし。一覧と 1 番組の同期の `fetchProgramSnapshot` のどちらでも同じ）・ダウンロードと `Range` を呼ぶ
- ブックの各回の UserData（再生の共有）: `writePlayState` で位置（尺の中の 7 秒）・再生済み・`LastPlayedDate` を書き、書き込みの応答・`fetchPlayState`（時間の上限なしと上限つき）・
  一覧（`fetchLibrary` の各回の `shared`）のどれでも同じ値で読み戻せること、再生済みにする・未再生に戻すのも同じことを見る。音楽のライブラリの一覧は UserData を載せない（`shared` が null）ことも見る。
  書いた回は最後に位置 0・未再生に書き戻す
- 差し替え（ADR 0011）: 音楽とブックのどちらのライブラリでも、ダウンロードの確かめ（`assertDownloads`）の中で、一覧の各回のファイルの版（`Etag`）が空でないことと、
  `fetchFileSize`（`Range: bytes=0-0` の 206 の `Content-Range` の全長）が落とした本文の長さと同じことを見る。Jellyfin 10.10.7・10.11.11・12.0.0 で通した
- 認証は SDK が付ける `Authorization: MediaBrowser Client="Kikidame", Version="…", DeviceId="…", Device="…"` の 1 形式だけ
  （レガシーの `X-Emby-Authorization` は送らない）
- 実機（Android）からコンテナに繋ぐには、実機から届く HTTPS の URL が要る。アプリは `http://` の URL を受け付けない（`normalizeServerUrl` が `plain http is not supported` で弾く）ので、`adb reverse` で `http://localhost` につなぐ形は使えない。開発機のコンテナのポート（Jellyfin 12 なら `http://localhost:8098`）を、実機から届く HTTPS で公開する（リバースプロキシなど。手順は使う道具による）。アプリの接続画面では、その URL とユーザー `kikidame` / パスワード `kikidame-test` で入る。ただし「取得元を変える」は手元のデータを消すので、本番のサーバに繋いだ実機では試さない

統合テストを流した Jellyfin と結果（落ちたテストがあれば、結果の欄にテストの名前を書く）:

| Jellyfin | 結果 | 流した日付 |
| --- | --- | --- |
| Jellyfin 10.10.7 | 全部通った | 2026-12-25 |
| Jellyfin 10.11.11 | 全部通った | 2026-12-25 |
| Jellyfin 12.0.0 | 全部通った | 2026-12-25 |

### ストア用のスクリーンショットの撮り方

Google Play のスマートフォン用のスクリーンショットは、アスペクト比が 16:9 か 9:16 に限られる（Play Console のアップロード欄の説明による）。
実機（Pixel 7a、debug アプリ）で 1080×1920 に撮り、`fastlane/metadata/android/{en-US,ja-JP}/images/phoneScreenshots/1〜4.png` に置く。
場面は 1 が続きから、2 が各回の一覧、3 がプレーヤー、4 が同期の設定。
`$ADB` と、端末を指す `ANDROID_SERIAL` は [docs/device-testing.md](device-testing.md) の「接続」の節のとおりに用意する。

1. 見本のライブラリを `media` で作り（英語は `showcase`、日本語は `showcase-ja`。上の「テスト用 Jellyfin サーバ」）、`${KIKIDAME_JF_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/kikidame-jf}/media` を端末のフォルダに置く。
   置いた後、debug アプリの取得元をそのフォルダに切り替えて同期する（手で行う）

   ```bash
   ADB=~/Android/Sdk/platform-tools/adb
   KIKIDAME_JF_LIBRARY=showcase scripts/jellyfin-testserver.sh media   # 日本語は showcase-ja
   $ADB push "${KIKIDAME_JF_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/kikidame-jf}/media/." /sdcard/KikidameShowcaseEn/   # 日本語は /sdcard/KikidameShowcaseJa/
   ```

2. 画面を 9:16 にし、SystemUI のデモモードで状態表示の帯を整える（時計 12:00、電池 100、Wi-Fi 全本、モバイルの電波は非表示）。
   下の 7 行は、このスクリーンショットの撮影のとき Pixel 7a で同じ引数で流して確かめた（時計・電池・Wi-Fi・モバイルの電波がそのとおりの表示になった）。ほかの端末は未確認

   ```bash
   ADB=~/Android/Sdk/platform-tools/adb
   $ADB shell wm size 1080x1920
   $ADB shell settings put global sysui_demo_allowed 1
   $ADB shell am broadcast -a com.android.systemui.demo -e command enter
   $ADB shell am broadcast -a com.android.systemui.demo -e command clock -e hhmm 1200
   $ADB shell am broadcast -a com.android.systemui.demo -e command battery -e level 100 -e plugged false
   $ADB shell am broadcast -a com.android.systemui.demo -e command network -e wifi show -e level 4 -e fully true
   $ADB shell am broadcast -a com.android.systemui.demo -e command network -e mobile hide
   ```

3. debug アプリの言語を切り替える（英語なら `en-US`。手順 6 の戻し方の 4 行とともに、Pixel 7a で同じ引数で流した）

   ```bash
   $ADB shell cmd locale set-app-locales dev.tseki.kikidame.debug --locales ja-JP
   ```

4. 4 場面を撮る

   ```bash
   $ADB exec-out screencap -p > <出力先>/ja-1.png
   ```

5. 通知のアイコンは、デモモードの `notifications -e visible false` を送っても消えなかった（Pixel 7a で確かめた）。
   撮った画像の状態表示の帯の (150,10)〜(470,85) を、帯の背景色（(600,47) の画素）で塗って消す。
   VPN をつないでいると Wi-Fi の左に鍵のアイコンも出るので、(815,10)〜(875,85) も同じ色で塗る。
   これらの範囲は Pixel 7a で 1080×1920 のときの値で、ほかの端末で同じかは未確認。撮っている間に出た通知が写り込んだら、撮り直す
6. 撮り終えたら端末を戻す

   ```bash
   $ADB shell wm size reset
   $ADB shell am broadcast -a com.android.systemui.demo -e command exit
   $ADB shell settings put global sysui_demo_allowed 0
   $ADB shell cmd locale set-app-locales dev.tseki.kikidame.debug --locales ""
   ```

## 紹介ページ

紹介ページ（`https://kikidame.tseki.net/`。決定は ADR 0021）のソースは `site/`（`index.html`・`style.css`）に置く。画像は `fastlane/metadata/android/ja-JP/images/` のもの（画面 4 枚・アイコン・フィーチャー グラフィック）を組み立てのときに写すので、`site/` には置かない。

組み立てて検査し、手元で見る（`http://localhost:8000/`）:

```bash
scripts/build-site.sh
scripts/check-site.sh
python3 -m http.server 8000 --directory _site
```

検査のテストと、Worker（`site-worker/index.js`。http を https へ送り、それ以外は組み立てたファイルを返す）のテスト、デプロイの空回し:

```bash
scripts/test-check-site.sh
node --test site-worker/index.test.mjs
npx wrangler deploy --dry-run
```

- `scripts/check-site.sh` は、ページが指す画像・CSS・アイコンが無いとき、外のスクリプトやアクセス解析があるとき、Google Fonts のほかに外から読み込むものがあるときに落とす。細則はスクリプトの冒頭に書いてある。検査を変えたら `scripts/test-check-site.sh` に例を足す
- main へ push すると、Cloudflare の Workers Builds が `scripts/build-site.sh` で組み立て、`scripts/check-site.sh` の検査が通ったときだけデプロイする（設定は `wrangler.jsonc`）。本番以外のブランチの Preview は作らない
- 組み立てに要るファイルを `site/` の外に足したら、Workers Builds の build watch paths にも足す。漏れると、そのファイルだけを変えた push でデプロイが走らない
- 画面や機能を変えたら、紹介ページの文と画像も見て直す。文は [public-writing.md](public-writing.md) に従う
- `site/style.css` の `lp-common` の印から印までは、作者のほかの製品と共通の CSS の写し。ここだけを直さない。色は `Theme.kt` の暗い表示と同じ値なので、そちらを変えたら合わせる

## リリース

この節はメンテナ向け（署名鍵を持ち、リリースを出す人）。コントリビューターは読まなくてよい。

配布は Google Play だけ（ADR 0015。GitHub Releases・Obtainium での配布は v0.10.0 で終えた）。`v*` のタグを push すると `.github/workflows/release.yml` が
AAB をアップロード鍵で署名してビルドし、クローズド テストのトラックに上げる（changelog をリリースノートに、R8 の `mapping.txt` も一緒に）。GitHub Release は作らない。

`release.yml` の `release` job は、GitHub Actions の environment `play` で動く。repository secrets はどのブランチの workflow からも読めて、依存の更新のブランチなど、タグを打たずにブランチへ push した workflow から鍵を抜かれうるので、署名の secret は environment secrets に置き、`v*` のタグの job だけが読めるようにする。デプロイのルールが見るのは ref だけなので、タグを打てるトークンが漏れた場合（細工した workflow のコミットに `v*` のタグを付けて push できる）は防げない。environment の作り方は書き写さず、GitHub の [Managing environments for deployment](https://docs.github.com/en/actions/managing-workflow-runs-and-deployments/managing-deployments/managing-environments-for-deployment) に従う。設定する値は次のとおり（人が行う）。Required reviewers は付けない（タグを打つこと自体が人の操作で、承認のクリックを毎回増やす得が薄い。ADR 0015）。

- environment の名前: `play`
- デプロイのルール: `v*` のタグだけを許す
- environment secrets: `KEYSTORE_BASE64`・`KEYSTORE_PASSWORD`・`KEY_ALIAS`・`KEY_PASSWORD`（「署名鍵」の節）

CI が Play に上げるときの認証は、JSON 鍵を置かず、Workload Identity 連携で行う（ADR 0015）。作り方は書き写さず、[google-github-actions/auth の README](https://github.com/google-github-actions/auth) の Workload Identity Federation の節に従う。設定する値は次のとおり（人が行う。pool と provider は、同じ owner のほかのアプリの repo でも使い回せる）。プロジェクトの id・番号とサービス アカウントのメールは作者の手元の値なので、ここには書かず、`release.yml` の `google-github-actions/auth` の入力を見る。

- pool `github` と、その中の OIDC の provider `github-actions`（issuer は `https://token.actions.githubusercontent.com`）
- attribute mapping: `google.subject=assertion.sub`、`attribute.repository=assertion.repository`、`attribute.repository_owner_id=assertion.repository_owner_id`
- provider の条件: `assertion.repository_owner_id == '12137574'`（名前を取り直されても通らないよう、名前ではなく id で絞る）
- サービス アカウントに `roles/iam.workloadIdentityUser` を付ける相手（principal）は、subject `repo:t-seki@12137574/kikidame@1441370038:environment:play` だけ。environment `play` のデプロイのルールと合わさって、`v*` のタグの job だけが成り代われる。この repo の OIDC の subject は immutable subject（owner と repo の id が入る形）で、`repo:<owner>/<repo>:…` の形ではない。形は、`gh api repos/<owner>/<repo>/actions/oidc/customization/sub` が返す `sub_claim_prefix` に `:environment:<名前>` を足したもの（この repo は `use_immutable_subject: true`、`sub_claim_prefix` は `repo:t-seki@12137574/kikidame@1441370038`。2026-11-09 に確かめた）。id が入るので、同じ名前で取り直された別の owner・repo では subject が合わない（名前を変えたときの扱いは確かめていない）。`repo:t-seki/kikidame:environment:play` の形で principal を付けると、upload が `Permission 'iam.serviceAccounts.getAccessToken' denied` で落ちた（v0.10.2 のタグの run の attempt 1）
- 有効にする API: IAM Service Account Credentials API（`iamcredentials.googleapis.com`）と Security Token Service API（`sts.googleapis.com`）

サービス アカウントに Play Console で付ける権限は、このアプリのテスト トラックへのリリースに要るものだけに絞る。`release.yml` の `tracks` に書いたクローズド テストのトラックの API での名前は `alpha`（v0.10.1 の [run](https://github.com/t-seki/kikidame/actions/runs/42595099326) のログに `Validating tracks: 'alpha'` → `Successfully committed` と出た。2026-11-09）。

Workload Identity 連携での Play への upload は、v0.10.2 のタグの [run](https://github.com/t-seki/kikidame/actions/runs/42634993002) の attempt 2 で通った（principal を上の immutable subject の形に付け替えた後。attempt 1 は上のとおり落ちた）。通ったので、サービス アカウントの JSON 鍵（GCP 側）と repository secrets の `PLAY_SERVICE_ACCOUNT_JSON`・署名の 4 つの secret は消してよい（消すのは人が行う）。

Play アプリ署名の鍵を Google が作る鍵に替える作業（人が行う）は、最初のタグを打つ前に済ませる。Play Console の「Play アプリ署名」の画面の「鍵を変更」で「Google が鍵を生成する」を選ぶ。オープンテストか製品版にリリースを出した後は替えられない（ADR 0015）。替えた後、端末に入っているクローズド テストの版を Play の新しい版で上書きできるかは未確認（できなければアンインストールして入れ直す）。

### 署名鍵

- 鍵は 2 つある。**アプリ署名鍵**は、利用者の端末に入るアプリの署名で、Google が持つ（Play アプリ署名で Google が作る鍵。ADR 0015）。**アップロード鍵**は、CI が AAB に署名して Play に上げるときの鍵で、これが repo の外の keystore（alias `kikidame`）。アップロード鍵を失っても、Play Console の「アップロード鍵のリセット」で戻れる（[Play アプリ署名のヘルプ](https://support.google.com/googleplay/android-developer/answer/9842756?hl=en)の "If you lose your upload key or suspect that it was compromised, you are not locked out of your app."。2026-11-09 に原文を読んだ）。それでも、keystore ファイルとパスフレーズはパスワードマネージャとオフラインの 2 箇所に控える
- ビルドは環境変数から読む。無ければ署名無しでビルドする（CI の `test`、CI の `release-build`（署名なしで `assembleRelease`）、鍵を持たない人の `assembleRelease` を通すため）

  ```bash
  export KIKIDAME_KEYSTORE=<keystore のパス>
  export KIKIDAME_KEYSTORE_PASSWORD=…   # 鍵のパスワードが別なら KIKIDAME_KEY_PASSWORD も
  export KIKIDAME_KEY_ALIAS=kikidame
  ./gradlew :app:assembleRelease         # app/build/outputs/apk/release/app-release.apk（手元の確かめ用。配布には使わない）
  ./gradlew :app:bundleRelease           # app/build/outputs/bundle/release/app-release.aab（Play 用）
  ```

- 上の `export` は、repo の外の chmod 600 のファイルに書いて `source` すると毎回打たずに済む。値を表示するコマンド（`cat` / `grep`）は打たない
- GitHub Actions 用の Secrets（置き場は environment `play`。上の「リリース」の節）: `KEYSTORE_BASE64`（`base64 -w0 kikidame-upload.jks`）、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`
- 署名を確かめる: `apksigner verify --print-certs app-release.apk`（`build-tools/<バージョン>/apksigner`）で手元のビルドの証明書の SHA-256 を見る。これはアップロード鍵の証明書で、Play から入れた版の証明書（Play Console の「Play アプリ署名」の画面のアプリ署名鍵）とは別のはず（鍵を替えた後の値は未確認）

### Android の開発者認証

Android の開発者認証は、2027 年に施行される予定（時期は [FAQ](https://developer.android.com/developer-verification/guides/faq) による。施行後の挙動の細部は未確認）。この認証は Play Console の個人のアカウントで行っていて、Android Developer Console には登録していない（ADR 0014）。Play Console だけで足りる根拠は、Play Console のガイドの "For most Play developers, no new action is required for identity verification." と、FAQ の "developers with a Play Console account can use it as the single place to manage all their verification requirements, including for their apps distributed outside of Play." である（どちらも 2026-11-06 に原文を読んだ）。

- Play アプリ署名の鍵は、自動で登録の対象になる。[FAQ](https://developer.android.com/developer-verification/guides/faq)に "I use Play App Signing, are my apps claimed automatically? Yes. If you use Play App Signing, we have the necessary information to securely identify your ownership. Your eligible apps will be part of the automatic registration process." とある（2026-11-09 に原文を読んだ）
- 登録の状態は、Play Console の「アカウントの管理」→「Android デベロッパーの確認」→「パッケージ名」タブで見る。`dev.tseki.kikidame` が「登録済み」であること。2026-11-06 の時点では、Releases の APK の鍵（アプリ署名鍵を Google が作る鍵に替える前の鍵）が「確認済み」で、詳細には鍵が 4 つ並び、ほかの 3 つが何の鍵かは確かめていなかった。鍵を替えた後の状態は未確認（人が見る）
- 登録すると公開される情報は、[Google の説明](https://support.google.com/googleplay/android-developer/answer/13628312?hl=en)（ページに最終更新日は無い。2026-11-06 に読んだ）によると、法的な氏名・法的な住所の国・開発者のメールのアドレス（"Google will display your legal name, your country (as per your legal address), and developer email address on Google Play."）。Google Play で収益化すると住所の全部も出る（"If you decide to monetize on Google Play then Google will display your full address."）。地域によっては電話番号や住所の全部が出ることがあると書かれているが、日本がその地域に当たるかは確かめていない。このアカウントは個人で、収益化はしておらず、公開プロフィールのメールには個人のアドレスではなく専用のアドレスを使っている
- 署名鍵を失うと、パッケージ名を登録できなくなる（FAQ の "If you lose your signing key you won't be able to register your packages."）。アプリ署名鍵は Google が持つので、この条件は Google 側の管理に預けている。アップロード鍵は「署名鍵」の節のとおり 2 箇所に控える
- アカウント ID・メールのアドレス・keystore のパスのような作者の手元の値は、この docs に書かない

### バージョンを上げて出す

1. `app/build.gradle.kts` の `versionCode`（単調増加の整数。Play は同じ `versionCode` の AAB を受け付けず、`release.yml` が前のタグの `versionCode` と比べて、増えていなければ止まる）と `versionName`（`X.Y.Z`）を上げる PR をマージする
   - バージョンを上げる PR では、`fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` と `ja-JP` の同名のファイルを足す。書き方は既存のファイルに合わせ、前のリリースからマージされた利用者から見える変更を箇条書きにする。このファイルは、CI が Play のリリースノート（`whatsnew-en-US`・`whatsnew-ja-JP`）として上げる。ファイルが無いと `release.yml` が止まる
   - changelog は 1 ファイル 500 文字までにし、`wc -m` で数える
   - バージョンを上げる PR では、リリースしたバージョンに何が入っているかを述べた記述（例:「まだリリースしたバージョンには入っていない」「debug ビルドだけ」「not in the released builds」「debug build only」）を README（英日）と `docs/` で探し、出すバージョンに合わせて直す。当たった行は人が読み、出すバージョンと食い違う記述だけを直す（この項自身、直った後の文にも当たる）
     ```bash
     grep -rnE "リリースしたバージョン|リリース済み|released build|release build|debug ビルドだけ|debug ビルドのみ|debug build only|debug builds? only" README*.md docs
     ```
2. 注釈付きタグ（メッセージ付き）を作って push する。タグと `versionName` が食い違うと workflow が止まる
   - `tag.gpgsign true` の設定では、メッセージの無い軽量タグ（`git tag vX.Y.Z`）は `fatal: no tag message?` で失敗する。`-a -m` を付ければこの設定の有無によらず作れる
     ```bash
     git tag -a vX.Y.Z -m vX.Y.Z
     git push origin vX.Y.Z
     ```
3. workflow が通ったら、Play Console で、リリースがクローズド テストのトラックに上がり、審査に出たことを確かめる（画面の操作はここでは書かない）
4. 審査が通ったら、実機で Play から更新して、既存のデータが残ることを確かめる

release ビルドは R8 と resource shrinking を有効にしている（APK は debug より大きく縮む）。
ライブラリの consumer rules で足りていて `app/proguard-rules.pro` は最小限。縮小で壊れたら、Play Console に上げた `mapping.txt`（Play が受け取ったもの）でスタックトレースを戻せる。
`res/raw/aboutlibraries.json` はコードから参照しているので shrinker に消されない（消えたら設定のライセンス一覧が空になる）。

### Google Play の審査用の音声

Play の審査は、端末のフォルダを取得元にして受ける（ADR 0014）。審査する人の端末に音声ファイルがあるとは限らないので、小さな音声の zip を repo に置き、ログイン不要の raw の URL で渡す。

- 置き場: `review/kikidame-review-audio.zip`（約 11 KB）。URL は `https://raw.githubusercontent.com/t-seki/kikidame/main/review/kikidame-review-audio.zip`
- 中身: 展開すると `Radio/<配信元>/<番組>/<各回のファイル>` の形になる。配信元は架空の 1 つ、番組は 2 つ、各 2 回の数秒のビープ音（WAV）。展開して `Radio` を "Folder on this device" で選ぶと読める
- WAV にはタグが付かないので、題はファイル名、公開日は zip の中の更新日時（固定）になる
- Play Console の「ログインの詳細」の手順の欄（英語）は、この URL を指している。置き場や名前を変えたら、そこも直す
- 作り直し方（Python の標準ライブラリだけで動く。zip の中身は固定なので、同じスクリプトからは同じ zip ができる）:

  ```bash
  python3 scripts/make-review-audio.py
  ```

## 実機の確認

実機の手順（adb でのワイヤレスデバッグの接続、裏の同期をすぐ起こす、Android Auto（DHU）、共有フォルダ・端末のフォルダの準備、手元のファイルと DB の突き合わせなど）は [device-testing.md](device-testing.md)。
