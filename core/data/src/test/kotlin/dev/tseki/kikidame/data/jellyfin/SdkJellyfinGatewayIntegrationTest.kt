package dev.tseki.kikidame.data.jellyfin

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.domain.LibraryKind
import dev.tseki.kikidame.domain.PublishedAt
import dev.tseki.kikidame.domain.SelectedLibrary
import dev.tseki.kikidame.domain.SharedPlayState
import dev.tseki.kikidame.domain.SourceEpisode
import dev.tseki.kikidame.domain.SourceException
import dev.tseki.kikidame.domain.SnapshotScope
import dev.tseki.kikidame.domain.SourceItemId
import dev.tseki.kikidame.domain.SourceSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.atStartOfDayIn
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.jellyfin.sdk.api.client.extensions.imageApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.createJellyfin
import org.jellyfin.sdk.model.ClientInfo
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * 実サーバに対する [SdkJellyfinGateway] の統合テスト。`scripts/jellyfin-testserver.sh up 1010|12` で立てた
 * 合成ライブラリ（音楽の `radio` は番組 2 × 各回 3、ブックの `radio-book` はそれに各回が 1 本だけの番組 C（回の画像なし）と D（回の画像あり）を足したもの）を前提に、
 * [JellyfinGateway] の全メソッドを、音楽とブックのライブラリでそれぞれ 1 回ずつ呼ぶ。
 * ブックの各回の UserData の書き込みと読み戻し（再生の共有）も見る。
 *
 * 環境変数 `KIKIDAME_JELLYFIN_URL`（と `KIKIDAME_JELLYFIN_USER` / `KIKIDAME_JELLYFIN_PASSWORD`、既定は
 * スクリプトと同じ `kikidame` / `kikidame-test`）が無ければスキップするので、CI と普段の `./gradlew test` には影響しない:
 *
 *   KIKIDAME_JELLYFIN_URL=http://localhost:8097 ./gradlew :core:data:testDebugUnitTest \
 *     --tests dev.tseki.kikidame.data.jellyfin.SdkJellyfinGatewayIntegrationTest
 *
 * Robolectric なのは [SdkJellyfinGateway] が SDK の初期化に Android の `Context` を要るため。通信は本物。
 */
@RunWith(AndroidJUnit4::class)
class SdkJellyfinGatewayIntegrationTest {
    private val url = System.getenv("KIKIDAME_JELLYFIN_URL")?.trimEnd('/')
    private val user = System.getenv("KIKIDAME_JELLYFIN_USER") ?: "kikidame"
    private val password = System.getenv("KIKIDAME_JELLYFIN_PASSWORD") ?: "kikidame-test"
    private lateinit var gateway: SdkJellyfinGateway

    @Before
    fun setUp() {
        assumeTrue("KIKIDAME_JELLYFIN_URL が無いのでスキップ", url != null)
        val context = ApplicationProvider.getApplicationContext<Context>()
        // SDK は DeviceId を ANDROID_ID から、Device を端末名から作る。Robolectric では両方 null なので埋める
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "robolectric-integration-test")
        Settings.Global.putString(context.contentResolver, "device_name", "robolectric")
        gateway = SdkJellyfinGateway(context)
    }

    private suspend fun signIn(): ServerCredentials {
        val session = gateway.signIn(url!!, user, password)
        assertEquals(user, session.userName)
        assertTrue(session.accessToken.isNotBlank())
        assertTrue(session.userId.isNotBlank())
        return session.credentials()
    }

    private suspend fun radio(credentials: ServerCredentials): SelectedLibrary {
        val libraries = gateway.listLibraries(credentials)
        val radio = libraries.firstOrNull { it.name == "radio" }
        assertNotNull(radio, "ライブラリ radio が無い: $libraries")
        assertEquals(LibraryKind.MUSIC, radio.kind, "radio は音楽ライブラリのはず: $radio")
        assertEquals("music", radio.collectionType)
        return SelectedLibrary(radio.id, radio.name, LibraryKind.MUSIC)
    }

    private suspend fun radioBook(credentials: ServerCredentials): SelectedLibrary {
        val libraries = gateway.listLibraries(credentials)
        val book = libraries.firstOrNull { it.name == "radio-book" }
        assertNotNull(book, "ライブラリ radio-book が無い: $libraries")
        assertEquals(LibraryKind.BOOKS, book.kind, "radio-book はブックのライブラリのはず: $book")
        assertEquals("books", book.collectionType)
        return SelectedLibrary(book.id, book.name, LibraryKind.BOOKS)
    }

    @Test
    fun libraryHasTwoProgramsAndSixEpisodes() = runTest {
        val credentials = signIn()
        val snapshot = gateway.fetchLibrary(credentials, radio(credentials))

        assertEquals(setOf("テスト番組A", "テスト番組B"), snapshot.programs.map { it.name }.toSet())
        assertEquals("ニッポン放送", snapshot.programs.first { it.name == "テスト番組A" }.publisherName)
        assertEquals("TBSラジオ", snapshot.programs.first { it.name == "テスト番組B" }.publisherName)

        assertEquals(6, snapshot.episodes.size)
        val programIds = snapshot.programs.map { it.sourceId }.toSet()
        assertTrue(snapshot.episodes.all { it.programSourceId in programIds }, "番組に属さない各回が混ざっている")
        val byTitle = snapshot.episodes.associateBy { it.title }
        assertEquals(setOf("2026-09-14", "2026-09-14 (1)", "夏休みスペシャル", "2026-09-07", "2026-08-31", "2026-08-24"), byTitle.keys)

        // 公開日はタグ（PremiereDate）から。タイトルが日付でない回も、同じ日の 2 本目も
        fun day(y: Int, m: Int, d: Int) = LocalDate(y, m, d).atStartOfDayIn(PublishedAt.ZONE)
        assertEquals(day(2026, 8, 1), byTitle.getValue("夏休みスペシャル").publishedAt)
        assertEquals(day(2026, 9, 14), byTitle.getValue("2026-09-14").publishedAt)
        assertEquals(day(2026, 9, 14), byTitle.getValue("2026-09-14 (1)").publishedAt)
        assertEquals(day(2026, 8, 31), byTitle.getValue("2026-08-31").publishedAt)

        // 尺・取り込み日時・コンテナ（サイズは MediaSources を避けるので null のまま。ダウンロードで確定する）
        for (e in snapshot.episodes) {
            assertEquals(12.seconds, e.runtime, "尺: ${e.title}")
            assertNotNull(e.addedAt, "取り込み日時: ${e.title}")
            assertNull(e.sizeBytes, "サイズは一覧では持たない: ${e.title}")
            assertTrue("m4a" in e.container.split(','), "コンテナ: ${e.title} -> ${e.container}")
        }

        // 出演者（Artists）: 無い回は空、ある回はサーバの表記のまま
        assertEquals(emptyList(), byTitle.getValue("2026-08-31").performers)
        assertEquals(listOf("出演者丙"), byTitle.getValue("2026-09-07").performers)
        assertTrue(byTitle.getValue("2026-09-14").performers.any { "出演者甲" in it }, "出演者: ${byTitle.getValue("2026-09-14").performers}")
    }

    @Test
    fun programEpisodesAreScopedToThatProgram() = runTest {
        val credentials = signIn()
        val music = radio(credentials)
        val snapshot = gateway.fetchLibrary(credentials, music)
        val programA = snapshot.programs.first { it.name == "テスト番組A" }

        val fetched = assertNotNull(gateway.fetchProgramSnapshot(credentials, music, programA.sourceId, emptySet()))
        assertEquals(SnapshotScope.Program(programA.sourceId), fetched.scope)
        val episodes = fetched.episodes
        assertEquals(setOf("2026-09-14", "2026-09-14 (1)", "夏休みスペシャル"), episodes.map { it.title }.toSet())
        assertTrue(episodes.all { it.programSourceId == programA.sourceId })

        val program = fetched.programs.single()
        assertEquals("テスト番組A", program.name)
        assertEquals("ニッポン放送", program.publisherName)

        // 各回の ID を番組として引いても null
        assertNull(gateway.fetchProgramSnapshot(credentials, music, episodes.first().sourceId, emptySet()))
        // ブックのライブラリの番組 ID（UUID でない。ブックから音楽へ選び直した直後など）も、失敗にせず無い番組として扱う
        assertNull(gateway.fetchProgramSnapshot(credentials, music, SourceItemId("ニッポン放送/テスト番組A"), emptySet()))
        assertNull(gateway.fetchProgramImage(credentials, music, SourceItemId("ニッポン放送/テスト番組A")))
    }

    /** Given Jellyfin の音楽のライブラリに番組が無い、When 1 番組の同期の入力を取る、Then null（消失）が返る。 */
    @Test
    fun aProgramMissingFromTheMusicLibraryIsGone() = runTest {
        val credentials = signIn()
        val missing = SourceItemId(UUID.randomUUID().toString())

        assertNull(gateway.fetchProgramSnapshot(credentials, radio(credentials), missing, emptySet()))
    }

    /** 番組の画像: `folder.jpg` のある番組 A だけ Primary の ImageTag を持ち、中身が JPEG で取れる。番組 B は画像なし。 */
    @Test
    fun programImageComesFromThePrimaryImage() = runTest {
        val credentials = signIn()
        val music = radio(credentials)
        val snapshot = gateway.fetchLibrary(credentials, music)
        val programA = snapshot.programs.first { it.name == "テスト番組A" }
        val programB = snapshot.programs.first { it.name == "テスト番組B" }

        val tag = assertNotNull(programA.image, "ImageTag が一覧で返らない").version
        assertTrue(tag.isNotBlank())
        assertNull(programB.image)
        // 1 番組の取得でも同じ版
        assertEquals(tag, gateway.fetchProgramSnapshot(credentials, music, programA.sourceId, emptySet())?.programs?.single()?.image?.version)

        val bytes = assertNotNull(gateway.fetchProgramImage(credentials, music, programA.sourceId))
        assertTrue(bytes.isJpeg(), "JPEG の先頭ではない: ${bytes.size} bytes")
        assertNull(gateway.fetchProgramImage(credentials, music, programB.sourceId), "画像の無い番組は null")
        // 10.10.7 の画像の API は、無効なトークンでも返す（認証を求めない）ので、Unauthorized は確かめない
    }

    @Test
    fun downloadStreamsTheOriginalAndHonoursRange() = runTest {
        val credentials = signIn()
        val snapshot = gateway.fetchLibrary(credentials, radio(credentials))
        val episode = snapshot.episodes.first { it.title == "2026-09-07" }
        assertDownloads(credentials, episode)
    }

    private suspend fun assertDownloads(credentials: ServerCredentials, episode: SourceEpisode) {
        val whole = gateway.openDownload(credentials, episode.sourceId, rangeStart = 0)
        val total = whole.use { stream ->
            assertNull(stream.resumedFrom)
            val bytes = stream.body.readBytes()
            assertTrue(bytes.size > 1_000, "本文が短すぎる: ${bytes.size}")
            assertEquals(bytes.size.toLong(), stream.totalBytes, "Content-Length と本文の長さ")
            bytes.size.toLong()
        }

        // 差し替え（ADR 0011）: 一覧は Etag をファイルの版として返し、大きさは中身を落とさずに取れる
        assertTrue(!episode.version.isNullOrBlank(), "一覧に Etag が無い")
        assertEquals(total, gateway.fetchFileSize(credentials, episode.sourceId), "Range: bytes=0-0 の全長と本文の長さ")

        gateway.openDownload(credentials, episode.sourceId, rangeStart = 100).use { stream ->
            val rest = stream.body.readBytes()
            if (stream.resumedFrom != null) {
                // Range が効いた: 続きだけ返り、全体の長さは変わらない
                assertEquals(100L, stream.resumedFrom)
                assertEquals(total - 100, rest.size.toLong())
                assertEquals(total, stream.totalBytes)
            } else {
                // サーバが Range を無視して全体を返した
                assertEquals(total, rest.size.toLong())
            }
        }
    }

    /**
     * ブックのライブラリ（ADR 0010 の決定 2）: 各回は AudioBook で、番組は Album と AlbumArtist のタグでまとまる。
     * 番組の取得元 ID は `<AlbumArtist>/<Album>`。各回が 1 本だけの番組 C・D もまとまる。
     */
    @Test
    fun bookLibraryGroupsAudioBooksIntoProgramsByTheirTags() = runTest {
        val credentials = signIn()
        val snapshot = gateway.fetchLibrary(credentials, radioBook(credentials))

        assertEquals(
            setOf("ニッポン放送/テスト番組A", "TBSラジオ/テスト番組B", "ニッポン放送/テスト番組C", "ニッポン放送/テスト番組D"),
            snapshot.programs.map { it.sourceId.value }.toSet(),
        )
        val programs = snapshot.programs.associateBy { it.name }
        assertEquals("ニッポン放送", programs.getValue("テスト番組A").publisherName)
        assertEquals("TBSラジオ", programs.getValue("テスト番組B").publisherName)
        assertEquals("ニッポン放送", programs.getValue("テスト番組C").publisherName)
        assertEquals("ニッポン放送", programs.getValue("テスト番組D").publisherName)

        assertEquals(8, snapshot.episodes.size)
        val byTitle = snapshot.episodes.associateBy { it.title }
        assertEquals(
            setOf("2026-09-14", "2026-09-14 (1)", "夏休みスペシャル", "2026-09-07", "2026-08-31", "2026-08-24", "2026-09-01", "2026-08-25"),
            byTitle.keys,
        )
        assertEquals(SourceItemId("ニッポン放送/テスト番組A"), byTitle.getValue("夏休みスペシャル").programSourceId)
        assertEquals(SourceItemId("TBSラジオ/テスト番組B"), byTitle.getValue("2026-08-31").programSourceId)
        assertEquals(SourceItemId("ニッポン放送/テスト番組C"), byTitle.getValue("2026-09-01").programSourceId)
        assertEquals(SourceItemId("ニッポン放送/テスト番組D"), byTitle.getValue("2026-08-25").programSourceId)

        fun day(y: Int, m: Int, d: Int) = LocalDate(y, m, d).atStartOfDayIn(PublishedAt.ZONE)
        assertEquals(day(2026, 8, 1), byTitle.getValue("夏休みスペシャル").publishedAt)
        assertEquals(day(2026, 9, 14), byTitle.getValue("2026-09-14 (1)").publishedAt)
        assertEquals(day(2026, 9, 1), byTitle.getValue("2026-09-01").publishedAt)
        for (e in snapshot.episodes) {
            assertEquals(12.seconds, e.runtime, "尺: ${e.title}")
            assertNotNull(e.addedAt, "取り込み日時: ${e.title}")
            assertNull(e.sizeBytes, "サイズは一覧では持たない: ${e.title}")
            // AudioBook は Container を返さないので、Path の拡張子から
            assertEquals("m4a", e.container, "コンテナ: ${e.title}")
        }
        assertEquals(emptyList(), byTitle.getValue("2026-08-31").performers)
        assertEquals(listOf("出演者丁"), byTitle.getValue("2026-09-01").performers)
    }

    @Test
    fun bookProgramEpisodesAreScopedToThatProgram() = runTest {
        val credentials = signIn()
        val book = radioBook(credentials)
        val programA = SourceItemId("ニッポン放送/テスト番組A")
        val programC = SourceItemId("ニッポン放送/テスト番組C")

        val fetchedA = assertNotNull(gateway.fetchProgramSnapshot(credentials, book, programA, emptySet()))
        val fetchedC = assertNotNull(gateway.fetchProgramSnapshot(credentials, book, programC, emptySet()))
        val episodes = fetchedA.episodes
        assertEquals(setOf("2026-09-14", "2026-09-14 (1)", "夏休みスペシャル"), episodes.map { it.title }.toSet())
        assertTrue(episodes.all { it.programSourceId == programA })
        assertEquals(listOf("2026-09-01"), fetchedC.episodes.map { it.title })

        val program = fetchedA.programs.single()
        assertEquals("テスト番組A", program.name)
        assertEquals("ニッポン放送", program.publisherName)
        assertEquals("テスト番組C", fetchedC.programs.single().name)

        // 無い番組は null（消失）。音楽のライブラリの番組 ID（MusicAlbum の id）を引いても null
        assertNull(gateway.fetchProgramSnapshot(credentials, book, SourceItemId("ニッポン放送/無い番組"), emptySet()))
        val musicAlbum = gateway.fetchLibrary(credentials, radio(credentials)).programs.first { it.name == "テスト番組A" }.sourceId
        assertNull(gateway.fetchProgramSnapshot(credentials, book, musicAlbum, emptySet()))
    }

    /**
     * ブックのライブラリの番組の画像は、番組のフォルダ（Folder）の Primary。`folder.jpg` のある番組 A は画像を持ち、番組 B は画像なし。
     * 各回が 1 本だけの番組 C・D は、各回の親が配信元のフォルダ（`folder.jpg` を置いてある）になるが、それを番組の画像にしない。
     * 番組のフォルダの無い C・D は、その回の画像（AudioBook の Primary）を番組の画像にする。回に画像を埋め込んだ D だけが画像を持つ。
     */
    @Test
    fun bookProgramImageComesFromTheProgramFolder() = runTest {
        val credentials = signIn()
        val book = radioBook(credentials)
        val programs = gateway.fetchLibrary(credentials, book).programs.associateBy { it.name }

        val tag = assertNotNull(programs.getValue("テスト番組A").image, "番組のフォルダの ImageTag が返らない").version
        assertNull(programs.getValue("テスト番組B").image)
        assertNull(programs.getValue("テスト番組C").image, "回の画像の無い 1 本だけの番組は画像なし（配信元のフォルダの画像を番組の画像にしない）")
        val tagD = assertNotNull(programs.getValue("テスト番組D").image, "1 本だけの番組 D の回の画像の ImageTag が返らない").version
        assertEquals(tag, gateway.fetchProgramSnapshot(credentials, book, SourceItemId("ニッポン放送/テスト番組A"), emptySet())?.programs?.single()?.image?.version)
        assertEquals(tagD, gateway.fetchProgramSnapshot(credentials, book, programD, emptySet())?.programs?.single()?.image?.version)

        val bytes = assertNotNull(gateway.fetchProgramImage(credentials, book, SourceItemId("ニッポン放送/テスト番組A")))
        assertTrue(bytes.isJpeg(), "JPEG の先頭ではない: ${bytes.size} bytes")
        assertNull(gateway.fetchProgramImage(credentials, book, SourceItemId("TBSラジオ/テスト番組B")))
        assertNull(gateway.fetchProgramImage(credentials, book, SourceItemId("ニッポン放送/テスト番組C")))
        val bytesD = assertNotNull(gateway.fetchProgramImage(credentials, book, programD), "番組 D の画像（回の画像）の中身が取れない")
        assertNotPublisherFolderImage(credentials, bytesD)

        // 一覧を取っていない（番組の画像の取得先を覚えていない）ゲートウェイでも取れる
        val fresh = SdkJellyfinGateway(ApplicationProvider.getApplicationContext())
        assertContentEquals(bytes, fresh.fetchProgramImage(credentials, book, SourceItemId("ニッポン放送/テスト番組A")))
        assertContentEquals(bytesD, fresh.fetchProgramImage(credentials, book, programD))
    }

    /** 各回が 1 本だけで、その回に画像を埋め込んだ番組。 */
    private val programD = SourceItemId("ニッポン放送/テスト番組D")

    /**
     * [bytes] が、配信元のフォルダ（ニッポン放送）の Primary（`folder.jpg`、青の画像）と違うことを確かめる。
     * 配信元のフォルダの Primary は、サーバの画像の API で直に引く。
     */
    private suspend fun assertNotPublisherFolderImage(credentials: ServerCredentials, bytes: ByteArray) {
        val api = serverApi(credentials)
        val library = radioBook(credentials)
        val folders by api.libraryApi.getItems(
            GetItemsRequest(parentId = UUID.fromString(library.id.value), recursive = true, includeItemTypes = listOf(BaseItemKind.FOLDER)),
        )
        val publisher = assertNotNull(folders.items.firstOrNull { it.name == "ニッポン放送" }, "配信元のフォルダが無い")
        val request = Request.Builder()
            .url(api.imageApi.getItemImageUrl(publisher.id, ImageType.PRIMARY))
            .header(
                "Authorization",
                AuthorizationHeaderBuilder.buildHeader(
                    clientName = api.clientInfo.name,
                    clientVersion = api.clientInfo.version,
                    deviceId = api.deviceInfo.id,
                    deviceName = api.deviceInfo.name,
                    accessToken = credentials.accessToken,
                ),
            )
            .build()
        val publisherImage = withContext(Dispatchers.IO) {
            httpClient.newCall(request).execute().use { response ->
                assertEquals(200, response.code, "配信元のフォルダの画像が取れない（folder.jpg を置いてあるはず）")
                response.body.bytes()
            }
        }
        assertFalse(bytes.contentEquals(publisherImage), "配信元のフォルダの画像を番組の画像にしている")
    }

    /** ブックのライブラリの [programId] の既知の各回の取得元 ID（新しい順。手元の 1 番組の同期が渡すのと同じ並び）。 */
    private suspend fun knownEpisodes(credentials: ServerCredentials, book: SelectedLibrary, programId: SourceItemId): Set<SourceItemId> =
        gateway.fetchLibrary(credentials, book).episodes
            .filter { it.programSourceId == programId }
            .sortedByDescending { it.addedAt }
            .map { it.sourceId }
            .toCollection(LinkedHashSet())

    /**
     * [block] の中の 1 番組の同期が、絞り込み（既知の各回の親の直下、ADR 0016）を通り、ライブラリ全体を 1 度も取らないことを確かめる。
     * 安全網に当たってライブラリ全体に切り替えると、結果は全件の一覧と同じになり見分けが付かないので、[SdkJellyfinGateway.fullBookListings] で数える。
     * [block] の中では、ライブラリ全体を取るもの（[knownEpisodes]・`fetchLibrary` など）を呼ばない。
     */
    private suspend fun <T> narrowedOnly(target: SdkJellyfinGateway, what: String, block: suspend () -> T): T {
        val before = target.fullBookListings.get()
        val result = block()
        assertEquals(before, target.fullBookListings.get(), "ライブラリ全体を取った（絞り込みを通らなかった）: $what")
        return result
    }

    /** [block] の中の 1 番組の同期が、安全網でライブラリ全体の取得に切り替わったことを確かめる。 */
    private suspend fun <T> fellBackToFullListing(what: String, block: suspend () -> T): T {
        val before = gateway.fullBookListings.get()
        val result = block()
        assertTrue(gateway.fullBookListings.get() > before, "ライブラリ全体に切り替わらなかった: $what")
        return result
    }

    /** テストからサーバを直に操作する（走査の開始・スケジュールされたタスクの状態）ための API。 */
    private fun serverApi(credentials: ServerCredentials) = createJellyfin {
        context = ApplicationProvider.getApplicationContext()
        clientInfo = ClientInfo(name = "kikidame-integration-test", version = "1")
    }.createApi(baseUrl = url!!, accessToken = credentials.accessToken)

    private suspend fun pause() = withContext(Dispatchers.IO) { Thread.sleep(1_000) }

    /**
     * サーバのスケジュールされたタスク（ライブラリの走査と、その後に各回を保存し直すタスク）がどれも走っていないのを待つ。
     * 走っている間は各回の保存の日時（Etag の元）が変わりうるので、版を比べる前に待つ（ほかのテストが始めた走査の影響を除く）。
     */
    private suspend fun awaitServerIdle(credentials: ServerCredentials) {
        repeat(300) {
            if (!serverBusy(credentials)) return
            pause()
        }
        throw AssertionError("サーバのタスクが終わらない")
    }

    /** サーバのスケジュールされたタスクのどれかが走っている（State が Idle でない）か。 */
    private suspend fun serverBusy(credentials: ServerCredentials): Boolean {
        val api = serverApi(credentials)
        // SDK（1.9）に ScheduledTasks の口が無いので、`/ScheduledTasks` を OkHttp で直に引き、State が Idle でないタスクが無いのを見る
        val request = Request.Builder()
            .url("${url!!.trimEnd('/')}/ScheduledTasks")
            .header(
                "Authorization",
                AuthorizationHeaderBuilder.buildHeader(
                    clientName = api.clientInfo.name,
                    clientVersion = api.clientInfo.version,
                    deviceId = api.deviceInfo.id,
                    deviceName = api.deviceInfo.name,
                    accessToken = credentials.accessToken,
                ),
            )
            .build()
        val body = withContext(Dispatchers.IO) {
            httpClient.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "ScheduledTasks: ${response.code}" }
                response.body.string()
            }
        }
        return busyTask.containsMatchIn(body)
    }

    private val httpClient by lazy { OkHttpClient() }
    private val busyTask = Regex(""""State"\s*:\s*"(?!Idle")""")

    /**
     * [block] を、その前と後でライブラリ全体の一覧が変わらない区間で流し、その一覧（取得元 ID → 各回）と一緒に返す。
     * 区間の途中でサーバが各回を保存し直したら（版が変わったら）、待ってからやり直す。比べ方（各回の全体、版を含む）は変えない。
     */
    private suspend fun <T> withStableFullListing(
        credentials: ServerCredentials,
        book: SelectedLibrary,
        block: suspend () -> T,
    ): Pair<T, Map<SourceItemId, SourceEpisode>> {
        repeat(10) {
            awaitServerIdle(credentials)
            val before = gateway.fetchLibrary(credentials, book).episodes.associateBy { it.sourceId }
            val result = block()
            val after = gateway.fetchLibrary(credentials, book).episodes.associateBy { it.sourceId }
            if (before == after) return result to after
            pause()
        }
        throw AssertionError("ライブラリ全体の一覧が落ち着かない")
    }

    /**
     * Given Jellyfin のブックのライブラリで、既知の各回を渡しているのに全件の一覧に番組が無い、When 1 番組の同期の入力を取る、
     * Then `SourceException.Failed` になる（消失を返さない。何も消さない）。
     */
    @Test
    fun aBookProgramWithKnownEpisodesMissingFromTheFullListingFails() = runTest {
        val credentials = signIn()
        val missing = SourceItemId(UUID.randomUUID().toString())

        assertFailsWith<SourceException.Failed> {
            gateway.fetchProgramSnapshot(credentials, radioBook(credentials), SourceItemId("ニッポン放送/無い番組"), setOf(missing))
        }
    }

    /**
     * 1 番組の同期（ADR 0016）: 既知の各回の親の直下だけを取り、タグで番組に選び直す。各回が 1 本だけの番組 C は、親が配信元のフォルダ
     * （番組 A のフォルダと番組 C のフォルダが並ぶ）になるが、結果に番組 A の各回は混ざらない。
     */
    @Test
    fun bookProgramSnapshotTakesOnlyThatProgramUnderTheParentOfTheKnownEpisodes() = runTest(timeout = 10.minutes) {
        val credentials = signIn()
        val book = radioBook(credentials)
        val programA = SourceItemId("ニッポン放送/テスト番組A")
        val programB = SourceItemId("TBSラジオ/テスト番組B")
        val programC = SourceItemId("ニッポン放送/テスト番組C")

        val programs = listOf(programC, programA, programB)
        val (snapshots, full) = withStableFullListing(credentials, book) {
            val known = programs.associateWith { knownEpisodes(credentials, book, it) }
            programs.map { program ->
                narrowedOnly(gateway, program.value) {
                    assertNotNull(gateway.fetchProgramSnapshot(credentials, book, program, known.getValue(program)))
                }
            }
        }
        val (c, a, b) = snapshots
        assertEquals(listOf(programC), c.programs.map { it.sourceId })
        assertEquals("テスト番組C", c.programs.single().name)
        assertEquals("ニッポン放送", c.programs.single().publisherName)
        assertEquals(listOf("2026-09-01"), c.episodes.map { it.title })
        assertTrue(c.episodes.all { it.programSourceId == programC })
        assertEquals(SnapshotScope.Program(programC), c.scope)

        assertEquals(setOf("2026-09-14", "2026-09-14 (1)", "夏休みスペシャル"), a.episodes.map { it.title }.toSet())
        assertTrue(a.episodes.all { it.programSourceId == programA })
        assertEquals(setOf("2026-09-07", "2026-08-31", "2026-08-24"), b.episodes.map { it.title }.toSet())

        // 全件の一覧と同じ各回（タイトル・公開日・版・コンテナ・出演者）
        for (e in a.episodes + b.episodes + c.episodes) assertEquals(full.getValue(e.sourceId), e, "全件の一覧と同じ: ${e.title}")

        // 安全網: 既知の各回が無い・サーバに無いときは全件に切り替え、結果は同じ
        assertEquals(
            listOf("2026-09-01"),
            fellBackToFullListing("既知の各回が 0 本") { gateway.fetchProgramSnapshot(credentials, book, programC, emptySet()) }?.episodes?.map { it.title },
        )
        val missing = SourceItemId(UUID.randomUUID().toString())
        assertEquals(
            listOf("2026-09-01"),
            fellBackToFullListing("既知の各回がサーバに無い") { gateway.fetchProgramSnapshot(credentials, book, programC, setOf(missing)) }?.episodes?.map { it.title },
        )
        // 既知の各回が無ければ、今までどおり消失（null）
        assertNull(gateway.fetchProgramSnapshot(credentials, book, SourceItemId("ニッポン放送/無い番組"), emptySet()))
        // 番組 A の既知の各回を番組 C として渡しても（タグが替わった回）、番組 A の各回は混ざらない
        val knownA = knownEpisodes(credentials, book, programA)
        val cWithA = assertNotNull(
            fellBackToFullListing("既知の各回が絞り込みに載らない") { gateway.fetchProgramSnapshot(credentials, book, programC, knownA) },
        )
        assertEquals(listOf("2026-09-01"), cWithA.episodes.map { it.title })
    }

    /**
     * 1 番組の同期の画像（ADR 0016）: 全件の一覧と同じ規則・同じ版。番組のフォルダの名前が Album と同じ番組 A はそのフォルダの画像、
     * 各回が 1 本だけの番組 D はその回の画像。番組 B と、回の画像の無い 1 本だけの番組 C は画像なし（配信元のフォルダの画像は使わない）。
     */
    @Test
    fun bookProgramSnapshotKeepsTheProgramFolderImage() = runTest {
        val credentials = signIn()
        val book = radioBook(credentials)
        val programA = SourceItemId("ニッポン放送/テスト番組A")
        val programB = SourceItemId("TBSラジオ/テスト番組B")
        val programC = SourceItemId("ニッポン放送/テスト番組C")
        val listed = gateway.fetchLibrary(credentials, book).programs.associateBy { it.sourceId }
        val tag = assertNotNull(listed.getValue(programA).image).version
        val tagD = assertNotNull(listed.getValue(programD).image, "一覧で番組 D の回の画像の ImageTag が返らない").version

        val knownA = knownEpisodes(credentials, book, programA)
        val knownB = knownEpisodes(credentials, book, programB)
        val knownC = knownEpisodes(credentials, book, programC)
        val knownD = knownEpisodes(credentials, book, programD)
        narrowedOnly(gateway, "画像") {
            assertEquals(tag, gateway.fetchProgramSnapshot(credentials, book, programA, knownA)?.programs?.single()?.image?.version)
            assertNull(assertNotNull(gateway.fetchProgramSnapshot(credentials, book, programB, knownB)).programs.single().image)
            assertNull(assertNotNull(gateway.fetchProgramSnapshot(credentials, book, programC, knownC)).programs.single().image, "配信元のフォルダの画像を番組の画像にしない")
            assertEquals(tagD, assertNotNull(gateway.fetchProgramSnapshot(credentials, book, programD, knownD)).programs.single().image?.version, "1 本だけの番組 D は回の画像")
        }

        // 一覧を取っていないゲートウェイで、1 番組の同期の直後に画像の中身が取れる（画像の中身も、ライブラリ全体を取らずに）
        val fresh = SdkJellyfinGateway(ApplicationProvider.getApplicationContext())
        val bytes = narrowedOnly(fresh, "番組 A の画像の中身") {
            assertEquals(tag, fresh.fetchProgramSnapshot(credentials, book, programA, knownA)?.programs?.single()?.image?.version)
            assertNotNull(fresh.fetchProgramImage(credentials, book, programA))
        }
        assertTrue(bytes.isJpeg(), "JPEG の先頭ではない: ${bytes.size} bytes")
        // ほかの番組の 1 番組の同期の後も、番組 A の覚えは残る
        narrowedOnly(fresh, "番組 B・C の後の番組 A の画像の中身") {
            fresh.fetchProgramSnapshot(credentials, book, programB, knownB)
            fresh.fetchProgramSnapshot(credentials, book, programC, knownC)
            assertContentEquals(bytes, fresh.fetchProgramImage(credentials, book, programA))
        }
        assertNull(fresh.fetchProgramImage(credentials, book, programC))
        // 1 本だけの番組 D: 1 番組の同期の直後に、回の画像の中身が取れる（ライブラリ全体を取らずに）
        val bytesD = narrowedOnly(fresh, "番組 D の画像の中身") {
            assertEquals(tagD, fresh.fetchProgramSnapshot(credentials, book, programD, knownD)?.programs?.single()?.image?.version)
            assertNotNull(fresh.fetchProgramImage(credentials, book, programD), "番組 D の画像（回の画像）の中身が取れない")
        }
        assertNotPublisherFolderImage(credentials, bytesD)
    }

    /**
     * 各回が 1 本だけの番組 C に 2 本目を足し、走査させながら 1 番組の同期をする（親フォルダの付け替わりの途中）。どの時点でも、
     * 既知の 1 本目は結果に載る（誤って削除しない）。メディアのディレクトリ（`KIKIDAME_JF_DIR`、既定はスクリプトと同じ
     * `${XDG_CACHE_HOME:-$HOME/.cache}/kikidame-jf`）の `media-book` に書けなければスキップする。終わったら 2 本目を消して走査させ、元に戻す。
     */
    @Test
    fun bookProgramSnapshotKeepsTheKnownEpisodeWhileASecondEpisodeIsScanned() = runTest(timeout = 10.minutes) {
        val mediaDir = File(System.getenv("KIKIDAME_JF_DIR") ?: defaultJfDir(), "media-book")
        val original = File(mediaDir, "ニッポン放送/テスト番組C/2026-09-01.m4a")
        assumeTrue("ブックのメディアに書けないのでスキップ: $mediaDir", original.isFile && original.parentFile!!.canWrite())
        val credentials = signIn()
        val book = radioBook(credentials)
        val programC = SourceItemId("ニッポン放送/テスト番組C")
        val known = knownEpisodes(credentials, book, programC)
        val first = known.single()
        val second = File(original.parentFile, "2026-09-08.m4a")
        val api = serverApi(credentials)

        suspend fun cEpisodeCount() = gateway.fetchLibrary(credentials, book).episodes.count { it.programSourceId == programC }
        suspend fun waitUntil(what: String, check: suspend () -> Boolean) {
            repeat(120) {
                if (check()) return
                pause()
            }
            throw AssertionError("待ちきれなかった: $what")
        }

        awaitServerIdle(credentials)
        try {
            original.copyTo(second, overwrite = true)
            api.libraryApi.refreshLibrary()
            waitUntil("番組 C の 2 本目が載る") {
                // 走査の途中で全件の一覧からも番組が外れたときは、同期の失敗（例外。何も消さない）でよい。消失（null）は返さない
                val fetched = try {
                    gateway.fetchProgramSnapshot(credentials, book, programC, known)
                } catch (e: SourceException.Failed) {
                    return@waitUntil false
                }
                val snapshot = assertNotNull(fetched, "番組 C が消失した")
                assertTrue(snapshot.episodes.any { it.sourceId == first }, "既知の 1 本目が載らない: ${snapshot.episodes.map { it.title }}")
                assertTrue(snapshot.episodes.all { it.programSourceId == programC })
                snapshot.episodes.size == 2
            }
            // 走査の後、2 本とも知っている状態でも同じ
            awaitServerIdle(credentials)
            val both = knownEpisodes(credentials, book, programC)
            assertEquals(2, both.size)
            val settled = narrowedOnly(gateway, "走査の後の番組 C") { assertNotNull(gateway.fetchProgramSnapshot(credentials, book, programC, both)) }
            assertEquals(both, settled.episodes.map { it.sourceId }.toSet())
        } finally {
            second.delete()
            api.libraryApi.refreshLibrary()
            waitUntil("番組 C が 1 本に戻る") { cEpisodeCount() == 1 }
            // 後のテストに走査の影響を残さない
            awaitServerIdle(credentials)
        }
    }

    /** 走査の間に取った全件の一覧の数え（[observeFullListingsDuringScan]）。 */
    private data class ScanObservation(
        val listings: Int,
        /** 取れなかった（例外になった）取得の数。ライブラリ全体の同期では、同期の失敗（何も消さない）になる。 */
        val failedListings: Int,
        /** 待つ間に、サーバのタスク（走査など）が走っていると見た数（100 ms ごとに見る）。0 なら走査を見逃した見込みがある。 */
        val busyChecks: Int,
        /** 見ている各回の番組が、番組ごと一覧から消えた（ライブラリ全体の同期では判断保留の `Gone`）取得の数。 */
        val programGone: Int,
        /** 番組は載っているのに、見ている既存の各回が載らなかった取得の数。 */
        val episodeMissing: Int,
        /** [episodeMissing] の中身（何回目の取得の、どの番組のどの回か）。 */
        val missing: List<String>,
    )

    /**
     * [change]（ファイルを変えて走査を始める）の前から、[done] が満ちてサーバのタスクがどれも走っていない状態が 2 秒続くまで、
     * ライブラリ全体の一覧を、間を空けずに並べて（[LISTING_POLLERS] 本）取り続ける（走査は 1 秒足らずで終わることがあるので、
     * 走査を始める前から、途切れずに取る）。取るたびに、[watched]（走査の前から在り、走査の後も在るはずの各回）について、
     * 番組が `programs` に載っているのに各回が `episodes` に無いかを数える。番組ごと消えた取得は、各回の欠けとしては数えない
     * （[ScanObservation.programGone] に数える）。
     */
    private suspend fun observeFullListingsDuringScan(
        credentials: ServerCredentials,
        book: SelectedLibrary,
        watched: Collection<SourceEpisode>,
        change: suspend () -> Unit,
        done: (SourceSnapshot) -> Boolean,
    ): Pair<ScanObservation, SourceSnapshot> = coroutineScope {
        val lock = Any()
        var listings = 0
        var failedListings = 0
        var programGone = 0
        var episodeMissing = 0
        val missing = mutableListOf<String>()
        var latest: SourceSnapshot? = null
        fun record(snapshot: SourceSnapshot) = synchronized(lock) {
            listings++
            val programs = snapshot.programs.map { it.sourceId }.toSet()
            val episodes = snapshot.episodes.map { it.sourceId }.toSet()
            if (watched.any { it.programSourceId !in programs }) programGone++
            val lost = watched.filter { it.programSourceId in programs && it.sourceId !in episodes }
            if (lost.isNotEmpty()) {
                episodeMissing++
                missing += "#$listings: " + lost.joinToString { "${it.programSourceId.value}/${it.title}" }
            }
            latest = snapshot
        }
        val pollers = List(LISTING_POLLERS) {
            launch(Dispatchers.IO) {
                while (isActive) {
                    val snapshot = try {
                        gateway.fetchLibrary(credentials, book)
                    } catch (e: Exception) {
                        if (!isActive) break
                        synchronized(lock) { failedListings++ }
                        continue
                    }
                    record(snapshot)
                }
            }
        }
        var busyChecks = 0
        var settled = 0
        try {
            change()
            for (check in 1..1_200) {
                val busy = serverBusy(credentials)
                if (busy) busyChecks++
                val snapshot = synchronized(lock) { latest }
                settled = if (!busy && snapshot != null && done(snapshot)) settled + 1 else 0
                if (settled >= 20) break
                withContext(Dispatchers.IO) { Thread.sleep(100) }
            }
        } finally {
            pollers.forEach { it.cancelAndJoin() }
        }
        if (settled < 20) throw AssertionError("走査が終わらない")
        synchronized(lock) {
            ScanObservation(listings, failedListings, busyChecks, programGone, episodeMissing, missing.toList()) to latest!!
        }
    }

    /**
     * ライブラリ全体の同期で、走査の途中に、番組は一覧に載っているのに既存の各回の一部だけが一時的に消えることがあるかを確かめる。
     * 10.10.7 / 10.11.11 / 12.0.0 では、そうした瞬間は見ていない（番組ごと消えることも、この変え方では見ていない）。
     * 番組 B に各回を足し、既存の 1 本を別名に置き換え（ファイルを消して別名で置く）、別の 1 本の中身を書き直して走査させ、
     * 走査が終わるまで全件の一覧を取り続ける。元に戻す走査（足した回を消し、別名を元の名前に戻す）でも同じく取り続ける。これを 3 回繰り返す。
     * 見るのは、走査の前から在って走査の後も在るはずの各回（どの番組も。消した・別名にした回は除く）。
     * 結果（取得の数、番組ごと消えた取得の数、番組は載るのに既存の各回が欠けた取得の数）は標準出力に書く。
     * 欠けた取得は、ライブラリ全体の同期（`SyncPlanner`）なら、その各回を手元から除いてしまう。
     * メディアのディレクトリ（`KIKIDAME_JF_DIR`）の `media-book` に書けなければスキップする。終わったら元に戻して走査させる。
     */
    @Test
    fun fullListingKeepsExistingEpisodesOfAListedProgramWhileEpisodesAreAddedAndReplaced() = runTest(timeout = 20.minutes) {
        val mediaDir = File(System.getenv("KIKIDAME_JF_DIR") ?: defaultJfDir(), "media-book")
        val programDir = File(mediaDir, "TBSラジオ/テスト番組B")
        val renamedFrom = File(programDir, "2026-08-24.m4a")
        val rewritten = File(programDir, "2026-08-31.m4a")
        val addedFrom = File(programDir, "2026-09-07.m4a")
        assumeTrue(
            "ブックのメディアに書けないのでスキップ: $mediaDir",
            renamedFrom.isFile && rewritten.isFile && addedFrom.isFile && programDir.canWrite(),
        )
        val renamedTo = File(programDir, "2026-08-24 (replaced).m4a")
        val added = File(programDir, "2026-09-07 (added).m4a")
        val credentials = signIn()
        val book = radioBook(credentials)
        val programB = SourceItemId("TBSラジオ/テスト番組B")
        val api = serverApi(credentials)

        fun SourceSnapshot.idsOfB() = episodes.filter { it.programSourceId == programB }.map { it.sourceId }.toSet()
        fun restoreFiles() {
            added.delete()
            if (renamedTo.isFile && !renamedFrom.exists()) check(renamedTo.renameTo(renamedFrom)) { "元の名前に戻せない: $renamedTo" }
        }

        awaitServerIdle(credentials)
        val initial = gateway.fetchLibrary(credentials, book)
        val originalB = initial.idsOfB()
        assertEquals(3, originalB.size, "番組 B は 3 本のはず: ${initial.episodes.map { it.title }}")
        val observations = mutableListOf<Pair<String, ScanObservation>>()
        try {
            var before = initial
            repeat(3) { round ->
                // 足す・入れ替える（別名に置き換え、中身を書き直す）
                val removed = before.episodes.single { it.programSourceId == programB && it.title == "2026-08-24" }.sourceId
                val (changed, afterChange) = observeFullListingsDuringScan(
                    credentials,
                    book,
                    before.episodes.filter { it.sourceId != removed },
                    change = {
                        addedFrom.copyTo(added, overwrite = true)
                        check(renamedFrom.renameTo(renamedTo)) { "別名にできない: $renamedFrom" }
                        rewritten.writeBytes(rewritten.readBytes())
                        api.libraryApi.refreshLibrary()
                    },
                ) { snapshot -> snapshot.idsOfB().let { it.size == 4 && removed !in it } }
                observations += "round ${round + 1}: 足す・入れ替える" to changed
                val newIds = afterChange.idsOfB() - before.idsOfB()

                // 元に戻す（足した回を消し、別名を元の名前に戻す）
                val (restored, afterRestore) = observeFullListingsDuringScan(
                    credentials,
                    book,
                    afterChange.episodes.filter { it.sourceId !in newIds },
                    change = {
                        restoreFiles()
                        api.libraryApi.refreshLibrary()
                    },
                ) { snapshot -> snapshot.idsOfB().let { it.size == 3 && it.none { id -> id in newIds } } }
                observations += "round ${round + 1}: 元に戻す" to restored
                before = afterRestore
            }
        } finally {
            restoreFiles()
            if (gateway.fetchLibrary(credentials, book).idsOfB().size != 3 || serverBusy(credentials)) {
                api.libraryApi.refreshLibrary()
                for (attempt in 1..120) {
                    if (gateway.fetchLibrary(credentials, book).idsOfB().size == 3 && !serverBusy(credentials)) break
                    pause()
                }
            }
            // 後のテストに走査の影響を残さない
            awaitServerIdle(credentials)
            for ((label, o) in observations) {
                println(
                    "[走査の途中の全件の一覧] $url $label: 一覧の取得 ${o.listings} 回（取れなかった ${o.failedListings} 回、" +
                        "タスクが走っていると見た ${o.busyChecks} 回）、番組ごと消えた ${o.programGone} 回、" +
                        "番組は載るのに既存の各回が欠けた ${o.episodeMissing} 回 ${o.missing}",
                )
            }
        }
        val missing = observations.filter { it.second.episodeMissing > 0 }
        assertTrue(missing.isEmpty(), "番組は載るのに既存の各回が載らない瞬間があった: $missing")
    }

    @Test
    fun bookDownloadStreamsTheOriginalAndHonoursRange() = runTest {
        val credentials = signIn()
        val snapshot = gateway.fetchLibrary(credentials, radioBook(credentials))
        assertDownloads(credentials, snapshot.episodes.first { it.title == "2026-09-07" })
        assertDownloads(credentials, snapshot.episodes.first { it.title == "2026-09-01" })
    }

    /**
     * 再生の共有（ADR 0010 の決定 3）: ブックの各回の UserData に `POST /UserItems/{itemId}/UserData` で書いた位置・再生済み・
     * `LastPlayedDate` が、そのまま読み戻せる。5 分未満の位置（テストのファイルは 12 秒なので尺の中の 7 秒）も 0 に戻されずに残る。
     * 書いた後の値は、書き込みの応答・1 件の読み込み・一覧（同期で読む経路）のどれでも同じ（「最後に見たサーバの値」と比べるため）。
     */
    @Test
    fun bookUserDataKeepsWrittenPositionPlayedAndLastPlayedDate() = runTest {
        val credentials = signIn()
        val book = radioBook(credentials)
        val episode = gateway.fetchLibrary(credentials, book).episodes.first { it.title == "2026-08-24" }
        try {
            val at = Instant.parse("2026-10-27T01:02:03.456Z")
            val written = gateway.writePlayState(credentials, episode.sourceId, SharedPlayState(7.seconds, played = false, lastPlayedAt = at))
            assertEquals(SharedPlayState(7.seconds, played = false, lastPlayedAt = at), written, "書き込みの応答")
            assertEquals(written, gateway.fetchPlayState(credentials, episode.sourceId), "1 件の読み込み")
            assertEquals(written, gateway.fetchPlayState(credentials, episode.sourceId, timeout = 5.seconds), "時間の上限つきの読み込み")
            assertEquals(written, gateway.fetchLibrary(credentials, book).episodes.first { it.sourceId == episode.sourceId }.shared, "一覧")
            assertEquals(written, programSnapshotShared(credentials, book, episode), "1 番組の同期の一覧（親の直下）")

            // 再生済みにする（位置はそのまま送る）。未再生に戻すのも同じ書き方
            val later = Instant.parse("2026-10-27T02:00:00Z")
            val played = gateway.writePlayState(credentials, episode.sourceId, SharedPlayState(7.seconds, played = true, lastPlayedAt = later))
            assertEquals(SharedPlayState(7.seconds, played = true, lastPlayedAt = later), played)
            assertEquals(played, gateway.fetchPlayState(credentials, episode.sourceId))
            val unplayed = gateway.writePlayState(credentials, episode.sourceId, SharedPlayState(3.seconds, played = false, lastPlayedAt = later + 1.seconds))
            assertEquals(SharedPlayState(3.seconds, played = false, lastPlayedAt = later + 1.seconds), unplayed)
            assertEquals(unplayed, gateway.fetchLibrary(credentials, book).episodes.first { it.sourceId == episode.sourceId }.shared)
            assertEquals(unplayed, programSnapshotShared(credentials, book, episode))
        } finally {
            gateway.writePlayState(credentials, episode.sourceId, SharedPlayState(Duration.ZERO, played = false, lastPlayedAt = null))
        }
    }

    /** 1 番組の同期（既知の各回を渡す。親の直下だけを取る）で読んだ [episode] の UserData。その番組のほかの回も、全件の一覧と同じ UserData。 */
    private suspend fun programSnapshotShared(credentials: ServerCredentials, book: SelectedLibrary, episode: SourceEpisode): SharedPlayState? {
        val known = knownEpisodes(credentials, book, episode.programSourceId)
        val snapshot = narrowedOnly(gateway, "UserData") {
            assertNotNull(gateway.fetchProgramSnapshot(credentials, book, episode.programSourceId, known))
        }
        val full = gateway.fetchLibrary(credentials, book).episodes.associateBy { it.sourceId }
        for (e in snapshot.episodes) assertEquals(full.getValue(e.sourceId).shared, e.shared, "全件の一覧と同じ UserData: ${e.title}")
        return snapshot.episodes.first { it.sourceId == episode.sourceId }.shared
    }

    /** 再生の共有は音楽のライブラリではしない（ADR 0010 の決定 1）。一覧は UserData を読まない。 */
    @Test
    fun musicLibraryDoesNotCarryUserData() = runTest {
        val credentials = signIn()
        assertTrue(gateway.fetchLibrary(credentials, radio(credentials)).episodes.all { it.shared == null })
    }

    private fun ByteArray.isJpeg(): Boolean = size > 2 && this[0] == 0xFF.toByte() && this[1] == 0xD8.toByte()

    /** スクリプトと同じ既定の置き場: `${XDG_CACHE_HOME:-$HOME/.cache}/kikidame-jf`。 */
    private fun defaultJfDir(): String {
        val cache = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotEmpty() }
            ?: "${System.getenv("HOME")?.takeIf { it.isNotEmpty() } ?: System.getProperty("user.home")}/.cache"
        return "$cache/kikidame-jf"
    }

    @Test
    fun badCredentialsAreUnauthorized() = runTest {
        assertFailsWith<SourceException.Unauthorized> { gateway.signIn(url!!, user, "wrong-$password") }

        val credentials = signIn()
        val bogus = credentials.copy(accessToken = "0123456789abcdef0123456789abcdef")
        assertFailsWith<SourceException.Unauthorized> { gateway.listLibraries(bogus) }
        val episode = gateway.fetchLibrary(credentials, radio(credentials)).episodes.first()
        assertFailsWith<SourceException.Unauthorized> { gateway.openDownload(bogus, episode.sourceId, 0) }
    }

    @Test
    fun closedPortIsUnreachable() = runTest {
        assertFailsWith<SourceException.Unreachable> { gateway.signIn("http://127.0.0.1:1", user, password) }
    }

    private companion object {
        /** [observeFullListingsDuringScan] で、ライブラリ全体の一覧を並べて取る数。 */
        const val LISTING_POLLERS = 3
    }
}
