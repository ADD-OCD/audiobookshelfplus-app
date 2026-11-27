package app.absplus.android.device

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.absplus.android.data.*
import app.absplus.android.managers.DbManager
import app.absplus.android.managers.LocalItemLocks
import app.absplus.android.models.DownloadItem
import app.absplus.android.models.DownloadItemPart
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.paperdb.Paper
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A scan (or re-download) of an item that already has local listening progress never replaces it with an older
 * server snapshot. The rule is the one the progress sync with the server uses (ApiHandler.syncLocalMediaProgressForUser):
 * local wins unless the server is newer, and a newer server record is taken only if it is at least as far along or finished.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FolderScannerProgressTest {
  private lateinit var ctx: Context
  private lateinit var root: File
  private val mapper = jacksonObjectMapper()
  private val db get() = DbManager()

  @Before fun setup() {
    ctx = ApplicationProvider.getApplicationContext()
    Paper.init(ctx)
    listOf("localLibraryItems", "localMediaProgress").forEach { Paper.book(it).destroy() }
    root = File(ctx.filesDir, "downloads/progress-${UUID.randomUUID()}").apply { mkdirs() }
  }

  private fun track() = AudioTrack(1, 0.0, 60.0, "track.mp3", "", "audio/mpeg",
          FileMetadata("track.mp3", "mp3", "/server/track.mp3", "track.mp3", 15), false, null, 1)

  private fun server(episode: String? = null, currentTime: Double = 12.0, lastUpdate: Long = 10L, finished: Boolean = false) =
          MediaProgress("remote", if (episode == null) "book-1" else "show", episode, 60.0, currentTime / 60.0, currentTime, finished, null, null, lastUpdate, 1L, null)

  private fun download(podcast: Boolean = false, server: MediaProgress? = server(if (podcast) "ep" else null), user: String = "user"): DownloadItem {
    val media: MediaType = if (podcast) Podcast(PodcastMetadata("Show", null, null, mutableListOf(), false), null, mutableListOf(), mutableListOf(), false, 0)
    else Book(BookMetadata("Book", null, mutableListOf(), mutableListOf(), mutableListOf(), null, null, null, null, null, null, null, false, "Author", null, null, null, null), null, emptyList(), emptyList(), emptyList(), mutableListOf(track()), null, 15L, 60.0, 1)
    val id = if (podcast) "show" else "book-1"
    val ep = if (podcast) PodcastEpisode("ep", 1, null, null, "Episode", null, null, null, 1L, null, track(), null, 60.0, 15L, null, null) else null
    val folder = AppStorage.folderFor(StorageTarget.Internal, if (podcast) "podcast" else "book")
    val download = DownloadItem(id, id, ep?.id, server, "server", "https://fixture.invalid", user,
            if (podcast) "podcast" else "book", root.path, folder, "Fixture", "", media, mutableListOf())
    val destination = File(root, "track.mp3").apply { writeText("synthetic media") }
    download.downloadItemParts.add(DownloadItemPart.make(id, "track.mp3", 15, File(root, "stage.part"), destination,
            "", "/api/items/$id/file/1/download", folder, null, track(), ep))
    return download
  }

  private fun scan(d: DownloadItem): FolderScanner.DownloadItemScanResult {
    var result: FolderScanner.DownloadItemScanResult? = null
    FolderScanner(ctx).scanDownloadItem(d) { result = it }
    return requireNotNull(result)
  }

  /** Listening on this device: [currentTime] at [lastUpdate], for the book or (with [episode]) the podcast episode. */
  private fun local(localId: String, episode: String? = null, currentTime: Double = 54.0, lastUpdate: Long = 1000L, finished: Boolean = false,
                    user: String = "user") = LocalMediaProgress(
          if (episode == null) localId else "$localId-$episode", localId, episode, 60.0, currentTime / 60.0, currentTime, finished, null, null,
          lastUpdate, 1L, if (finished) lastUpdate else null, "server", "https://fixture.invalid", user,
          if (episode == null) "book-1" else "show", if (episode == null) null else "ep")

  private fun bytes(progress: LocalMediaProgress?) = mapper.writeValueAsString(progress)

  // --- the rule ---

  @Test fun serverProgressReplacesLocalOnlyWhenNewerAndNotBehindOrFinished() {
    val l = local("local_book-1", currentTime = 30.0, lastUpdate = 1000L)
    assertFalse("older server", serverProgressReplacesLocal(l, server(currentTime = 50.0, lastUpdate = 999L)))
    assertFalse("same time", serverProgressReplacesLocal(l, server(currentTime = 50.0, lastUpdate = 1000L)))
    assertTrue("newer and further", serverProgressReplacesLocal(l, server(currentTime = 31.0, lastUpdate = 1001L)))
    assertTrue("newer and equal position", serverProgressReplacesLocal(l, server(currentTime = 30.0, lastUpdate = 1001L)))
    assertFalse("newer but behind: the sync pushes the local listening up", serverProgressReplacesLocal(l, server(currentTime = 5.0, lastUpdate = 1001L)))
    assertTrue("newer and finished", serverProgressReplacesLocal(l, server(currentTime = 5.0, lastUpdate = 1001L, finished = true)))
  }

  // --- first scan and normal behavior ---

  @Test fun aFirstScanWithNoLocalProgressSeedsItFromTheServer() {
    val result = scan(download())
    val seeded = result.localMediaProgress!!
    assertEquals("local_book-1", seeded.id)
    assertEquals(12.0, seeded.currentTime, 0.0)
    assertEquals(10L, seeded.lastUpdate)
    assertEquals("book-1", seeded.libraryItemId)
    assertEquals("server", seeded.serverConnectionConfigId)
    assertEquals(bytes(seeded), bytes(db.getLocalMediaProgress("local_book-1")))
  }

  @Test fun anItemWithoutServerProgressStaysWithoutProgress() {
    val result = scan(download(server = null))
    assertNull(result.localMediaProgress)
    assertNull(db.getLocalMediaProgress("local_book-1"))
  }

  // --- the protection ---

  @Test fun newerLocalListeningIsKeptByEveryRescanAndRedownload() {
    scan(download()) // the item exists, seeded from the server
    val local = local("local_book-1", currentTime = 54.0, lastUpdate = 1000L)
    db.saveLocalMediaProgress(local)
    val before = bytes(local)
    repeat(3) {
      val result = scan(download())
      assertEquals("local_book-1", result.localLibraryItem.id)
      assertEquals("book-1", result.localLibraryItem.libraryItemId)
      assertEquals(before, bytes(db.getLocalMediaProgress(local.id)))
      assertEquals("the UI is told the progress that is really kept", before, bytes(result.localMediaProgress))
    }
  }

  @Test fun aFinishedLocalRecordIsNotClearedByAnOlderUnfinishedServerSnapshot() {
    scan(download())
    val local = local("local_book-1", currentTime = 60.0, lastUpdate = 2000L, finished = true)
    db.saveLocalMediaProgress(local)
    scan(download())
    val kept = db.getLocalMediaProgress(local.id)!!
    assertTrue(kept.isFinished)
    assertEquals(60.0, kept.currentTime, 0.0)
    assertEquals(2000L, kept.lastUpdate)
    assertEquals(2000L, kept.finishedAt)
  }

  @Test fun anIntentionalRewindOrResetIsNewerListeningNotAPositionToBeOverwritten() {
    scan(download())
    val rewound = local("local_book-1", currentTime = 3.0, lastUpdate = 2000L)
    db.saveLocalMediaProgress(rewound)
    scan(download())
    assertEquals(3.0, db.getLocalMediaProgress(rewound.id)!!.currentTime, 0.0)
    val reset = local("local_book-1", currentTime = 0.0, lastUpdate = 3000L)
    db.saveLocalMediaProgress(reset)
    scan(download())
    val kept = db.getLocalMediaProgress(reset.id)!!
    assertEquals(0.0, kept.currentTime, 0.0)
    assertEquals(3000L, kept.lastUpdate)
  }

  @Test fun aNewerServerRecordThatIsFurtherAlongFollowsTheSyncPolicyAndIsTaken() {
    scan(download())
    db.saveLocalMediaProgress(local("local_book-1", currentTime = 20.0, lastUpdate = 500L))
    val result = scan(download(server = server(currentTime = 40.0, lastUpdate = 9000L)))
    assertEquals(40.0, result.localMediaProgress!!.currentTime, 0.0)
    assertEquals(9000L, db.getLocalMediaProgress("local_book-1")!!.lastUpdate)
  }

  @Test fun aNewerServerRecordThatIsBehindDoesNotPullTheLocalListeningBack() {
    scan(download())
    val local = local("local_book-1", currentTime = 50.0, lastUpdate = 500L)
    db.saveLocalMediaProgress(local)
    val before = bytes(local)
    scan(download(server = server(currentTime = 8.0, lastUpdate = 9000L)))
    assertEquals(before, bytes(db.getLocalMediaProgress(local.id)))
  }

  @Test fun aNewerFinishedServerRecordIsTakenEvenWhenItsPositionIsBehind() {
    scan(download())
    db.saveLocalMediaProgress(local("local_book-1", currentTime = 50.0, lastUpdate = 500L))
    val result = scan(download(server = server(currentTime = 8.0, lastUpdate = 9000L, finished = true)))
    assertTrue(result.localMediaProgress!!.isFinished)
    assertTrue(db.getLocalMediaProgress("local_book-1")!!.isFinished)
  }

  @Test fun progressOfAnotherAccountIsNotTreatedAsThisUsersListening() {
    scan(download())
    db.saveLocalMediaProgress(local("local_book-1", currentTime = 54.0, lastUpdate = 1000L, user = "someone-else"))
    val result = scan(download())
    assertEquals("the previous behavior stands for another owner", 12.0, result.localMediaProgress!!.currentTime, 0.0)
    assertEquals("user", db.getLocalMediaProgress("local_book-1")!!.serverUserId)
  }

  @Test fun anEpisodeKeepsItsOwnProgressAndIdentityWithoutDuplicates() {
    val first = scan(download(podcast = true))
    val episodeId = (first.localLibraryItem.media as Podcast).episodes!!.single().id
    val progressId = "${first.localLibraryItem.id}-$episodeId"
    assertEquals(progressId, first.localMediaProgress!!.id)
    val local = local(first.localLibraryItem.id, episode = episodeId, currentTime = 44.0, lastUpdate = 1000L)
    db.saveLocalMediaProgress(local)
    val before = bytes(local)
    repeat(2) {
      val result = scan(download(podcast = true))
      assertEquals(listOf(episodeId), (result.localLibraryItem.media as Podcast).episodes!!.map { it.id })
      assertEquals(progressId, result.localMediaProgress!!.id)
      assertEquals(episodeId, result.localMediaProgress!!.localEpisodeId)
      assertEquals("ep", result.localMediaProgress!!.episodeId)
      assertEquals(before, bytes(db.getLocalMediaProgress(progressId)))
    }
    assertEquals("one progress record, not a second one", 1, db.getAllLocalMediaProgress().size)
  }

  // --- concurrency ---

  @Test fun aPlaybackWriteThatLandsWhileTheScanWaitsForTheItemIsNotReplacedByTheServerSnapshot() {
    val d = download()
    repeat(10) {
      Paper.book("localMediaProgress").destroy()
      val ready = CountDownLatch(2)
      val finished = CountDownLatch(2)
      val error = AtomicReference<Throwable?>()
      val written = local("local_book-1", currentTime = 2.0, lastUpdate = 3000L)
      LocalItemLocks.withItem(written.localLibraryItemId) {
        Thread { ready.countDown(); try { scan(d) } catch (e: Throwable) { error.set(e) } finally { finished.countDown() } }.start()
        // The player saves without the item lock (it must not wait on a delete)
        Thread { ready.countDown(); try { db.saveLocalMediaProgress(written) } catch (e: Throwable) { error.set(e) } finally { finished.countDown() } }.start()
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        Thread.sleep(50)
      }
      assertTrue(finished.await(10, TimeUnit.SECONDS))
      error.get()?.let { throw AssertionError(it) }
      val kept = db.getLocalMediaProgress("local_book-1")!!
      assertEquals(2.0, kept.currentTime, 0.0)
      assertEquals(3000L, kept.lastUpdate)
    }
  }
}
