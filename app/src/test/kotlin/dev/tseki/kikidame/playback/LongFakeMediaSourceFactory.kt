package dev.tseki.kikidame.playback

import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.FakeTimeline
import kotlin.time.Duration.Companion.minutes

/**
 * 尺 30 分・開始 0 の偽の音源を作る [FakeMediaSourceFactory]。鳴らすテストで使う。
 *
 * テストの ExoPlayer の時計は自動で進むので、鳴らしている間は、テストのスレッドが遅れた分だけ再生が先へ進む。
 * 既定の音源（尺 10 秒・開始 2 秒）だと、遅いマシンで回の終わりに届いて次の回へ自動で遷移し、テストがたまに落ちる。
 */
fun longFakeMediaSourceFactory() = FakeMediaSourceFactory(
    FakeTimeline.TimelineWindowDefinition.Builder()
        .setDurationUs(30.minutes.inWholeMicroseconds)
        .setDefaultPositionUs(0),
)
