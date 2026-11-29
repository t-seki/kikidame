package dev.tseki.kikidame.testing

import dev.tseki.kikidame.AppForeground
import dev.tseki.kikidame.download.DownloadNotice

/** 通知を出さない偽物の上の [DownloadNotice]。消えたかを見ないテストに渡す。 */
fun fakeDownloadNotice(
    repository: FakeDownloadNoticeRepository = FakeDownloadNoticeRepository(),
    notifier: RecordingDownloadNotifier = RecordingDownloadNotifier(),
): DownloadNotice = DownloadNotice(repository, notifier, AppForeground())
