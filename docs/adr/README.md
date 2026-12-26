# ADR の一覧

設計の決定とその理由（1 決定 1 ファイル）。ADR を足したら、ここに 1 行で足す。

- [0001-local-surrogate-key.md](0001-local-surrogate-key.md) — 主キーは取得元 ID ではなく代理キー。未結合の行は、同期の削除判断の前に突合で結び直す
- [0002-download-without-media3-downloadmanager.md](0002-download-without-media3-downloadmanager.md) — DownloadManager を使わない
- [0003-sync-deletes-only-from-full-listing.md](0003-sync-deletes-only-from-full-listing.md) — 同期の削除の権限は完全な一覧（全走査、1 番組の同期ではその番組の一覧）だけ。共有フォルダの全走査は番組ごとに取り込む
- [0004-now-playing-from-in-process-state-not-media-controller.md](0004-now-playing-from-in-process-state-not-media-controller.md) — 聴いている回はプロセス内の状態から取る
- [0005-open-source-distributed-via-github-releases.md](0005-open-source-distributed-via-github-releases.md) — オープンソースとして公開し無償で配る（経路は ADR 0015）。IzzyOnDroid・F-Droid 本家には申請しない
- [0006-ui-text-resolved-only-in-compose.md](0006-ui-text-resolved-only-in-compose.md) — UI の文言は strings.xml、文字列に解決するのは Compose だけ（`UiText`）。既定は英語
- [0007-add-file-shares-as-sources.md](0007-add-file-shares-as-sources.md) — 共有フォルダ（NAS の共有フォルダ（SMB）・端末のフォルダ）を取得元に加える。取得元は同時に 1 つで、取得元には書き込まない（例外はブックのライブラリの再生の共有）
- [0008-no-autoplay-on-bluetooth-connect.md](0008-no-autoplay-on-bluetooth-connect.md) — Bluetooth の接続では自動で再生しない（ロック画面の再開のカードの ▶ で足りる）
- [0009-show-images-only-from-source-data.md](0009-show-images-only-from-source-data.md) — 画像はデータにあるときだけ出す。番組の画像は同期で取って手元に持ち、回の画像は再生のときに手元のファイルから読む
- [0010-share-playback-state-via-jellyfin-book-library.md](0010-share-playback-state-via-jellyfin-book-library.md) — ブックのライブラリでは、再生位置と再生済みを UserData を通してほかの端末や Jellyfin Web と分け合う（再生の共有）。ほかの取得元では手元だけで持ち、送らない
- [0011-replace-local-files-when-the-source-version-changes.md](0011-replace-local-files-when-the-source-version-changes.md) — 手元のファイルは、取得元のファイルの版が変わったら差し替える。Jellyfin では Etag を合図にして大きさで確かめる
- [0012-license-mpl-2.0.md](0012-license-mpl-2.0.md) — ライセンスは GPL-3.0 ではなく MPL-2.0
- [0013-shared-folder-three-level-layout.md](0013-shared-folder-three-level-layout.md) — 共有フォルダの中はちょうど 3 段で、番組と配信元はタグでなくフォルダの名前で決める
- [0014-also-distribute-free-on-google-play.md](0014-also-distribute-free-on-google-play.md) — Google Play で無料で配る。課金はしない
- [0015-distribute-only-on-google-play-with-google-managed-key.md](0015-distribute-only-on-google-play-with-google-managed-key.md) — 配布は Google Play だけにし、アプリ署名は Google が作る鍵に替える。タグを打つと CI が AAB を Play に上げる
- [0016-book-library-program-sync-reads-only-the-parent-folder.md](0016-book-library-program-sync-reads-only-the-parent-folder.md) — ブックのライブラリの 1 番組の同期は、既知の各回の親フォルダの直下だけを取ってタグで選び直す。既知の各回が載らなければライブラリ全体に切り替えて削除を判断する
- [0017-notifications-may-resolve-strings-where-they-are-built.md](0017-notifications-may-resolve-strings-where-they-are-built.md) — Android の通知を組み立てる箇所は、組み立てる 1 か所で `getString` してよい（そこまでは `UiText`）。ADR 0006 の例外を通知の全体に広げる
- [0018-read-shared-state-after-entering-an-episode-by-transition.md](0018-read-shared-state-after-entering-an-episode-by-transition.md) — 遷移で入った回（次へ・前へ・自動遷移・再生中の差し替え）は、鳴らしたまま取得元の値を読み、採ると決まったら移る（ADR 0010 の決定 5 の例外）
- [0019-read-shared-state-on-play-when-entering-an-episode-while-paused.md](0019-read-shared-state-on-play-when-entering-an-episode-while-paused.md) — 鳴らしていないときの遷移では取得元の値を読まず、続く ▶ の 1 回にまかせる（ADR 0018 の一部を改める）。▶ の読み込みを待っている間は鳴らしているとみなす
- [0020-keep-a-position-moved-while-reading-shared-state.md](0020-keep-a-position-moved-while-reading-shared-state.md) — 取得元の値を読み終える前に位置が動かされたら、動かした位置を優先し、取得元の位置へは移らない（ADR 0010・0018 の一部を改める）
- [0021-landing-page-on-own-domain.md](0021-landing-page-on-own-domain.md) — 紹介ページは `https://kikidame.tseki.net/`（Cloudflare Workers）に置き、ソースはこの repo の `site/`。書体だけ Google Fonts から読み込む
