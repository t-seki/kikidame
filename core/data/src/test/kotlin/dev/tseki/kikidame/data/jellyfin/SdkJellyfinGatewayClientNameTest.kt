package dev.tseki.kikidame.data.jellyfin

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.domain.SourceException
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/** Jellyfin に名乗る `Client` の値。アプリの表示名（小文字の「kikidame」）とは別で、`Kikidame` のまま。 */
@RunWith(AndroidJUnit4::class)
class SdkJellyfinGatewayClientNameTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val gateway = SdkJellyfinGateway(context)

    /** Given Jellyfin につなぐ、When 認証のヘッダーを送る、Then `Client` は今までどおり `Kikidame` である。 */
    @Test
    fun authorizationHeaderKeepsCapitalizedClientName() {
        // SDK は `DeviceId` を `ANDROID_ID` から作る。Robolectric には値が無いので入れる
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10_000
            val authorization = CompletableFuture<String>()
            thread {
                runCatching {
                    server.accept().use { socket ->
                        val headers = socket.getInputStream().bufferedReader().lineSequence()
                            .takeWhile { it.isNotEmpty() }
                            .toList()
                        authorization.complete(headers.first { it.startsWith("Authorization:", ignoreCase = true) })
                        socket.getOutputStream().write(
                            "HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(),
                        )
                    }
                }.onFailure(authorization::completeExceptionally)
            }

            runBlocking {
                assertFailsWith<SourceException> {
                    gateway.signIn("http://127.0.0.1:${server.localPort}", "user", "password")
                }
            }

            assertContains(authorization.get(), "Client=\"Kikidame\"")
        }
    }
}
