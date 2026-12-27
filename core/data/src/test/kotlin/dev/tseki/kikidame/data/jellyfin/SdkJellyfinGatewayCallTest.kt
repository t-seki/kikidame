package dev.tseki.kikidame.data.jellyfin

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.domain.SourceException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.exception.ApiClientException
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame

/**
 * サーバーを呼ぶ処理を動かすスレッドと、SDK の例外の正規化（[SdkJellyfinGateway.call]）。コルーチンの取り消しは失敗ではないので包まない。
 * SDK（OkHttp 越しの呼び出し）が取り消しを [CancellationException] のまま投げるかは確かめていない（未確認）。
 * ここでは、投げられたときに [SourceException.Failed] にならないことだけを見る。
 */
@RunWith(AndroidJUnit4::class)
class SdkJellyfinGatewayCallTest {
    private val gateway = SdkJellyfinGateway(ApplicationProvider.getApplicationContext<Context>())

    /** Given `SdkJellyfinGateway.call` をある 1 つのスレッドから呼ぶ、When 渡した処理が動く、Then 処理は呼び出し元とは別のスレッドで動く */
    @Test
    fun blockRunsOnAThreadOtherThanTheCallers() = runTest {
        val caller = Thread.currentThread()
        assertNotSame(caller, gateway.call { Thread.currentThread() })
    }

    /** Given `SdkJellyfinGateway.call` に渡した処理、When 処理が `CancellationException` を投げる、Then `SourceException` に包まれず、`CancellationException` のまま呼び出し元に届く */
    @Test
    fun cancellationPassesThroughInsteadOfBecomingFailed() = runTest {
        // スレッドをまたぐと、テストの環境ではコルーチンがスタックを補うために例外を写すので、インスタンスは比べない
        val thrown = assertFailsWith<CancellationException> { gateway.call<Unit> { throw CancellationException("cancelled") } }
        assertEquals("cancelled", thrown.message)
    }

    @Test
    fun otherFailuresStillBecomeSourceExceptions() = runTest {
        assertFailsWith<SourceException.Unreachable> { gateway.call<Unit> { throw IOException("no route") } }
        assertFailsWith<SourceException.Failed> { gateway.call<Unit> { throw IllegalStateException("boom") } }
        assertFailsWith<SourceException.Unreachable> { gateway.call<Unit> { throw ApiClientException("request failed", IOException("reset")) } }
    }
}
