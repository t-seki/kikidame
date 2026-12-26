# Privacy Policy / プライバシー ポリシー

English first, 日本語は後半にあります（[日本語](#プライバシー-ポリシー日本語)）。

## Privacy Policy (English)

kikidame is an open-source, unofficial client for listening to program-style audio (recorded radio and similar) offline. The source code is at <https://github.com/t-seki/kikidame>. This policy describes what the app does with data, based on the app's code and its dependencies.

### Summary

- The developer does not collect, receive, or store any data about you. The app has no server of the developer's, no account system, no advertising, no analytics, and no crash reporting.
- The app talks only to the audio source you choose: your Jellyfin server, your NAS file share (SMB), or a folder on your device. With a device folder, it only reads files on the device.

### What the app stores on your device

- Your connection settings, which depend on the source:
  - Jellyfin: the server URL, user name, and an access token (the key that keeps you signed in)
  - SMB share: the host, share name, folder, and user name and password (or a guest setting)
  - Device folder: the folder you picked
- A local database of programs, episodes, and your playback positions, the downloaded audio files, and program images.
- App settings (for example, "Wi-Fi only" and "Theme").

The access token and the SMB password are stored encrypted. The encryption key is held in Android's key storage (the Android Keystore). Your Jellyfin password is not stored.

### What is removed from your device

- Signing out removes the access token and the SMB password. The server URL, user name, and SMB host, share, and folder stay on the device to prefill the next sign-in, and so do the downloaded files and the local database.
- "Change source" removes the connection settings, the local database, the downloaded audio files, and program images, and releases the access to the device folder. App settings ("Wi-Fi only", "Theme") stay.
- Uninstalling the app removes all of the app's data from the device.

### Android's automatic backup

With Android's automatic backup, the data the app stores on your device may be saved to your own Google account. The developer does not receive it.

### Network connections

- The app connects only to the Jellyfin server or SMB share you entered. It sends your credentials to that server or share to sign in, and requests the program list, audio files, and images.
- To your Jellyfin server, the app also sends its name and version and the device's model name and an identifier derived from the device, as part of signing in. This is the default behavior of the library used for the connection (the Jellyfin SDK).
- If your Jellyfin library is a book library, the app writes your playback position and played state back to that server (the "playback sharing" feature). It never writes to an SMB share or a device folder.
- The Jellyfin connection requires encrypted communication (`https://`). Whoever runs your server or NAS controls what happens to the data you send there.
- The app has no other network destinations: no analytics, advertising, or crash-reporting services are included.

### Permissions

- Local network, internet: to reach your server or NAS.
- Notifications, foreground service, wake lock: to play audio and to run sync and download in the background.
- Device folder: if you choose a folder on your device, the app keeps read access to that folder only. It never writes to it.

### Google Play

If you install the app through Google Play, Google may process data about the installation under its own terms. That is outside this app and this policy.

### Changes and contact

If this policy changes, the change is recorded in this file's history in the repository. For questions, open an issue at <https://github.com/t-seki/kikidame/issues>.

---

## プライバシー ポリシー（日本語）

kikidame は、録り溜めたラジオなど番組型の音声を、オフラインで聴くためのアプリです。オープンソースの非公式クライアントで、ソースコードは <https://github.com/t-seki/kikidame> にあります。このポリシーは、アプリがデータをどう扱うかを、アプリのコードと依存しているライブラリに基づいて書いたものです。

### 要点

- 作者は、あなたに関するデータを集めず、受け取らず、保存しません。作者のサーバー、アカウントの仕組み、広告、解析、クラッシュの報告は、アプリにありません。
- アプリがやり取りするのは、あなたが選んだ音声の取得元だけです。取得元は、あなたの Jellyfin サーバー、NAS の共有フォルダ（SMB）、端末のフォルダのどれかです。端末のフォルダを選んだときは、端末の中を読むだけです。

### 端末に保存するもの

- 接続の設定。中身は取得元で違います。
  - Jellyfin: サーバーの URL、ユーザー名、アクセストークン（ログインした状態を保つための鍵）
  - SMB の共有: ホスト、共有名、フォルダ、ユーザー名とパスワード（またはゲストの設定）
  - 端末のフォルダ: 選んだフォルダ
- 番組・回・再生位置の手元のデータベース、ダウンロードした音声ファイル、番組の画像。
- アプリの設定（「Wi-Fi のみ」「テーマ」など）。

アクセストークンと SMB のパスワードは、暗号化して保存します。暗号化の鍵は、Android の鍵の保管の仕組み（Android Keystore）に置きます。Jellyfin のパスワードは保存しません。

### 端末から削除されるもの

- ログアウトすると、アクセストークンと SMB のパスワードが削除されます。サーバーの URL とユーザー名、SMB のホスト・共有名・フォルダは、次のログインの入力を省くために残ります。ダウンロードした音声ファイルと手元のデータベースも残ります。
- 「取得元を変える」は、接続の設定・手元のデータベース・ダウンロードした音声ファイル・番組の画像を削除します。端末のフォルダへのアクセスも手放します。アプリの設定（「Wi-Fi のみ」「テーマ」）は残ります。
- アンインストールすると、端末からアプリのデータがすべて削除されます。

### Android の自動バックアップ

Android の自動バックアップにより、アプリが端末に保存したデータが、あなた自身の Google アカウントに保存されることがあります。作者はそれを受け取りません。

### 通信

- アプリは、あなたが入力した Jellyfin サーバーか SMB の共有にだけ接続します。ログインのために認証の情報をそこへ送り、番組の一覧・音声ファイル・画像を取得します。
- Jellyfin サーバーには、ログインのときに、アプリの名前とバージョン、端末の機種名、端末から作られる識別子も送ります。これは、通信に使っているライブラリ（Jellyfin SDK）の既定の動作です。
- Jellyfin のライブラリがブックのライブラリのときは、再生位置と再生済みの状態をそのサーバーへ書き戻します。これが「再生の共有」の機能です。SMB の共有や端末のフォルダには書き込みません。
- Jellyfin への接続には、暗号化された通信（`https://`）が必須です。サーバーや NAS に送ったデータの扱いは、それを運用する人が決めます。
- ほかの通信先はありません。解析・広告・クラッシュ報告のサービスは入っていません。

### 権限

- ローカルネットワーク・インターネット: サーバーや NAS に接続するため。
- 通知・フォアグラウンドサービス・スリープ防止: 音声の再生と、バックグラウンドの同期・ダウンロードのため。
- 端末のフォルダ: 端末のフォルダを選んだときは、そのフォルダだけの読み取りの許可を保持します。書き込みはしません。

### Google Play

Google Play からインストールしたときは、Google がインストールに関するデータを Google の規約で扱うことがあります。これはアプリの外のことで、このポリシーの対象ではありません。

### 変更と連絡先

このポリシーを変えたときは、変更がリポジトリのこのファイルの履歴に残ります。質問は、<https://github.com/t-seki/kikidame/issues> で issue を作成してください。
