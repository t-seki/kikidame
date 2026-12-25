package dev.tseki.kikidame.data.source

import dev.tseki.kikidame.domain.SourceException
import dev.tseki.kikidame.domain.SourceEpisode
import dev.tseki.kikidame.domain.SourceItemId
import dev.tseki.kikidame.domain.SnapshotScope
import dev.tseki.kikidame.domain.SourceProgram
import dev.tseki.kikidame.domain.SourceSnapshot
import java.io.InputStream

/**
 * 取得元（CONTEXT.md）との境界（ADR 0007）。同期とダウンロードは、これだけを通して取得元に触る。
 * 取得元の種類（Jellyfin など）に依存しない。認証などの接続の情報は実装の側で持つ。
 * 口は 7 つ: 全走査（[fetchAll]）、1 番組の各回（[fetchProgramEpisodes]）、番組そのもの（[fetchProgram]）、1 番組の同期の入力（[fetchProgramSnapshot]）、
 * 番組の画像の中身（[fetchProgramImage]、ADR 0009）、各回の原本のストリーム（[openDownload]）、各回のファイルの大きさ（[fetchFileSize]、ADR 0011）。
 * 失敗はすべて [SourceException] に正規化する。接続していなければ [SourceException.Unauthorized]。認証の失敗（Jellyfin の 401/403、
 * SMB の認証の失敗）と、端末のフォルダの永続権限が無い・取り消された・選んだフォルダが無いと分かったときも [SourceException.Unauthorized]
 * （呼び出し側がログアウトへ導く）。届かない・読めないは [SourceException.Unreachable]（判断保留）。
 */
interface SourceGateway {
    /**
     * 取得元の全体を取得する（全走査）。番組に属さない各回は含めない。
     * 返す一覧は完全な一覧（[dev.tseki.kikidame.domain.SnapshotScope.Library]）。
     * 途中経過は [listener] に流す。共有フォルダ（`SharedFolderSource`）は、タグを読んだ番組をその番組を読み終えるたびに流す。
     * Jellyfin は一覧が一度に返るので番組ごとに分けず、[listener] を無視する。
     */
    suspend fun fetchAll(listener: ScanListener = ScanListener.None): SourceSnapshot

    /** 1 番組の各回だけを取得する。他の番組に属する各回は含めない。 */
    suspend fun fetchProgramEpisodes(programId: SourceItemId): List<SourceEpisode>

    /**
     * 番組そのものを取得する。取得元に無ければ null（消失）。
     * 1 番組の各回の取得は番組が無くても空の一覧を返しうるので、1 番組の同期はこれで存在を確かめてから行う。
     */
    suspend fun fetchProgram(programId: SourceItemId): SourceProgram?

    /**
     * 1 番組の同期の入力（番組と各回）をまとめて取る。番組が取得元に無ければ null（消失）。
     * ただし、番組が見つからないことを消失と言い切れない取得元は、null ではなく [SourceException.Failed] を投げてよい。
     * 呼び出し側は、その例外を同期の失敗として扱い、消失の印付け・削除・適用に進まない（次の同期で取り直す）。
     * Jellyfin のブックのライブラリは、既知の各回（[knownEpisodeIds]）を渡しているのにライブラリ全体の一覧に番組が無ければ、そう投げる
     * （走査の途中で一覧から外れただけのことがあるため。本当の消失はライブラリ全体の同期で扱う、ADR 0016）。
     * 既定は [fetchProgram] で存在を確かめてから [fetchProgramEpisodes] で各回を取る。
     * 取り方を変えたい取得元は上書きする。共有フォルダは、番組のフォルダを 1 回だけ一覧し、番組と各回を同じ一覧から作る。Jellyfin のブックのライブラリは、既知の各回の親フォルダの直下だけを取り、
     * その応答から各回を作る（取得は何回かに分かれる）。絞り込みを完全な一覧とみなせなければ、ライブラリ全体の取得に切り替える（ADR 0016）。
     * [knownEpisodeIds] は、手元が知っているその番組の各回の取得元 ID。取得元が取り方を絞るための入力で、呼び出しごとの引数としてだけ使う（状態に持たない）。
     * 新しい順（取り込み日時の降順）に並べて渡す。手元に各回が無ければ空。使わない取得元は無視してよい。
     */
    suspend fun fetchProgramSnapshot(programId: SourceItemId, knownEpisodeIds: Set<SourceItemId>): SourceSnapshot? {
        val program = fetchProgram(programId) ?: return null
        return SourceSnapshot(listOf(program), fetchProgramEpisodes(programId), SnapshotScope.Program(programId))
    }

    /**
     * 番組の画像（CONTEXT.md）の中身を取る（ADR 0009）。取得元に画像が無い、または画像として扱わない（大きすぎるなど）なら null。
     * null のとき呼び出し側は画像なしとして扱い、その版では取り直さない。
     * 取り直すかどうかは呼び出し側が [SourceProgram.image] の版で決め、変わったときだけこれを呼ぶ。
     * 既定は画像なし（null）。共有フォルダ（`folder.jpg`）と Jellyfin（Primary の画像）が上書きする。
     */
    suspend fun fetchProgramImage(programId: SourceItemId): ByteArray? = null

    /**
     * 各回の原本のストリームを開く。[rangeStart] > 0 なら続きを要求するが、取得元が応じずに
     * 全体を返すこともある（[DownloadStream.resumedFrom] で判別）。使い終わったら [DownloadStream.close]。
     */
    suspend fun openDownload(episodeId: SourceItemId, rangeStart: Long): DownloadStream

    /**
     * 各回の取得元のファイルの大きさ（バイト）を、中身を落とさずに取る（**差し替え**の判断、ADR 0011）。分からなければ null。
     * 一覧が大きさを返さない取得元（Jellyfin）で、版が変わった回と版を持たない回にだけ呼ぶ。既定の実装は持たない（振り分ける側が渡し忘れないように）。
     */
    suspend fun fetchFileSize(episodeId: SourceItemId): Long?
}

/**
 * 全走査の途中経過の受け手。走査はここで投げた例外を包まずにそのまま [SourceGateway.fetchAll] から投げる。
 */
interface ScanListener {
    /**
     * タグを読む回が [total] 本あり、そのうち [read] 本を読み終えた。走査の始めに `read = 0` で 1 回、
     * その後は 1 本読むごとに呼ぶ。タグを読む回が無い走査（[total] が 0）では呼ばない。
     */
    fun onTagProgress(read: Int, total: Int) {}

    /**
     * 1 番組の各回を読み終えた。[episodes] はその番組について完全（[dev.tseki.kikidame.domain.SnapshotScope.Program] として取り込める）。
     * タグを読んだ回がある番組だけを流す（タグを読まなかった番組は、前の同期から変わっていない回か、消えた回しか持たないので、
     * 全走査の終わりの取り込みに任せる）。
     */
    suspend fun onProgramScanned(program: SourceProgram, episodes: List<SourceEpisode>) {}

    companion object {
        /** 何もしない受け手。 */
        val None: ScanListener = object : ScanListener {}
    }
}

class DownloadStream(
    /** 続きから返ったならその開始位置。全体が返ったなら null。 */
    val resumedFrom: Long?,
    /** ファイル全体のサイズ。不明なら null。 */
    val totalBytes: Long?,
    val body: InputStream,
    private val onClose: () -> Unit = {},
) : AutoCloseable {
    override fun close() {
        body.close()
        onClose()
    }
}
