package voice.core.downloader

import io.mockk.every
import io.mockk.mockk
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import voice.core.booksources.BookInfo
import voice.core.booksources.DownloadSpec
import voice.core.booksources.SearchResult
import voice.core.booksources.Track
import voice.core.common.DispatcherProvider
import voice.core.scanner.MediaScanTrigger

class BookDownloadManagerTest {

  private val store = BookDownloadStore(MemoryDataStore<List<BookDownload>>(emptyList()))

  /** The private directory of the last manager a test built, for payload assertions. */
  private lateinit var lastAppDir: java.io.File

  @AfterTest
  fun tearDown() {
    Dispatchers.resetMain()
  }

  /** The engine of the tests: records calls, can fail once and can wait until released. */
  private class RecordingEngine : DownloadEngine {
    val downloads = mutableListOf<BookDownload>()
    var failOnce: Exception? = null
    var gate: CompletableDeferred<Unit>? = null

    override suspend fun download(
      download: BookDownload,
      folder: BookFolderWriter,
      onFileFinished: suspend (completedFiles: Int) -> Unit,
      onFileProgress: (bytes: Long, totalBytes: Long) -> Unit,
    ) {
      downloads.add(download)
      gate?.await()
      failOnce?.let {
        failOnce = null
        throw it
      }
      for (index in download.completedFiles until download.files.size) {
        onFileFinished(index + 1)
      }
    }
  }

  private class TestFolderProvider : DownloadFolderProvider {
    val opened = mutableListOf<BookDownload>()
    var failWith: Exception? = null
    var onOpen: () -> Unit = {}
    val written = mutableListOf<String>()

    override suspend fun openFolder(download: BookDownload): BookDownloadFolder {
      opened.add(download)
      onOpen()
      failWith?.let { throw it }
      return BookDownloadFolder(
        uri = "folder://${download.id}",
        writer =
          FakeWriter { fileName ->
            written.add(fileName)
          },
      )
    }
  }

  private class FakeWriter(val onWrite: (String) -> Unit = {}) : BookFolderWriter {
    override fun stillExists(): Boolean = true

    override fun exists(fileName: String): Boolean = false

    override fun size(fileName: String): Long = 0

    override fun delete(fileName: String) {}

    override fun outputStream(fileName: String): java.io.OutputStream {
      onWrite(fileName)
      return java.io.ByteArrayOutputStream()
    }
  }

  /** Resolves one audio file and reports it fully downloaded. */
  private open class FakeTorrentEngine : TorrentEngine {
    val resolved = mutableListOf<TorrentRef>()

    override open suspend fun resolve(
      ref: TorrentRef,
      cacheDir: java.io.File,
    ): ResolvedTorrent =
      ResolvedTorrent(
          infoHash = "abc",
          magnetUri = ref.magnetUri ?: "",
          files =
            listOf(
              TorrentFile(index = 0, path = "Book/01.mp3", sizeBytes = 100),
              TorrentFile(index = 1, path = "Book/cover.jpg", sizeBytes = 10),
            ),
          metadataFile = java.io.File(cacheDir, "metadata.torrent"),
        )
        .also {
          resolved.add(ref)
          cacheDir.mkdirs()
          it.metadataFile.writeBytes(byteArrayOf(1))
        }

    override suspend fun download(
      torrent: ResolvedTorrent,
      saveDir: java.io.File,
      files: List<TorrentFile>,
      onStats: suspend (TorrentStats) -> Unit,
    ) {
      saveDir.mkdirs()
      files.forEach { file ->
        java.io.File(saveDir, file.path).apply {
          parentFile?.mkdirs()
          writeBytes(ByteArray(file.sizeBytes.toInt()))
        }
      }
      onStats(
        TorrentStats(
          doneBytes = files.sumOf { it.sizeBytes },
          totalBytes = files.sumOf { it.sizeBytes },
          downloadRateBytes = 0,
          seeds = 2,
          peers = 1,
        ),
      )
    }
  }

  private fun book(title: String): BookInfo =
    BookInfo(
      result =
        SearchResult(
          sourceId = "bazaknig",
          title = title,
          url = "https://example.com/$title",
        ),
      files =
        DownloadSpec.HttpFiles(
          tracks =
            listOf(
              Track(url = "https://example.com/$title/1.mp3", name = "01"),
              Track(url = "https://example.com/$title/2.mp3", name = "02"),
            ),
        ),
    )

  private fun torrentBook(title: String): BookInfo =
    BookInfo(
      result =
        SearchResult(
          sourceId = "rutor",
          title = title,
          url = "https://example.com/torrent/$title",
          torrent =
            voice.core.booksources.TorrentSummary(
              magnetUri = "magnet:?xt=urn:btih:abc",
              seeders = 4,
            ),
        ),
      files = DownloadSpec.Torrent(magnetUri = "magnet:?xt=urn:btih:abc"),
    )

  @Test
  fun `a download runs and finishes`() = runTest {
    val engine = RecordingEngine()
    val manager = manager(engine)

    manager.start()
    manager.enqueue(book("Гоголь"), sourceName = "Baza-knig")
    advanceUntilIdle()

    val downloads = manager.downloads.value
    assertEquals(1, downloads.size)
    assertEquals(DownloadState.DONE, downloads.single().download.state)
    assertEquals(2, downloads.single().download.completedFiles)
    assertTrue(store.data.first().single().folderUri != null)
  }

  @Test
  fun `downloads run one after another`() = runTest {
    val engine = RecordingEngine()
    val gate = CompletableDeferred<Unit>()
    engine.gate = gate
    val manager = manager(engine)

    manager.start()
    manager.enqueue(book("Гоголь"), sourceName = "Baza-knig")
    manager.enqueue(book("Пушкин"), sourceName = "Baza-knig")
    advanceUntilIdle()

    // the first download blocks on the gate, so the second never started
    assertEquals(listOf("Гоголь"), engine.downloads.map { it.title })
    assertEquals(DownloadState.QUEUED, manager.downloads.value[1].download.state)

    gate.complete(Unit)
    advanceUntilIdle()

    assertEquals(listOf("Гоголь", "Пушкин"), engine.downloads.map { it.title })
    assertTrue(manager.downloads.value.all { it.download.state == DownloadState.DONE })
  }

  @Test
  fun `a failing download is marked failed and the next one runs`() = runTest {
    val engine = RecordingEngine()
    engine.failOnce = RuntimeException("boom")
    val manager = manager(engine)

    manager.start()
    manager.enqueue(book("Гоголь"), sourceName = "Baza-knig")
    manager.enqueue(book("Пушкин"), sourceName = "Baza-knig")
    advanceUntilIdle()

    val states = manager.downloads.value.associate { it.download.title to it.download.state }
    assertEquals(DownloadState.FAILED, states["Гоголь"])
    assertEquals(DownloadState.DONE, states["Пушкин"])
    assertEquals(DownloadError.UNKNOWN, manager.downloads.value[0].download.error)
  }

  @Test
  fun `a download without a writable folder fails with no folder`() = runTest {
    val engine = RecordingEngine()
    val manager =
      manager(
        engine,
        folderProvider = TestFolderProvider().apply { failWith = NoWritableLibraryFolder() },
      )

    manager.start()
    manager.enqueue(book("Гоголь"), sourceName = "Baza-knig")
    advanceUntilIdle()

    val download = manager.downloads.value.single().download
    assertEquals(DownloadState.FAILED, download.state)
    assertEquals(DownloadError.NO_FOLDER, download.error)
  }

  @Test
  fun `a RUNNING download of a previous run is queued again on start`() = runTest {
    val engine = RecordingEngine()
    store.updateData {
      listOf(
        BookDownload(
          id = "bazaknig|https://example.com/Гоголь",
          sourceId = "bazaknig",
          sourceName = "Baza-knig",
          title = "Гоголь",
          files = listOf(DownloadFile(url = "https://example.com/1.mp3", name = "01")),
          state = DownloadState.RUNNING,
          completedFiles = 1,
          addedAtEpochMillis = 0,
        ),
      )
    }
    val manager = manager(engine)

    manager.start()
    advanceUntilIdle()

    // the engine resumed after the one file that already finished
    assertEquals(1, engine.downloads.single().completedFiles)
    assertEquals(DownloadState.DONE, manager.downloads.value.single().download.state)
  }

  @Test
  fun `pausing the running download continues with the next one`() = runTest {
    val engine = RecordingEngine()
    val gate = CompletableDeferred<Unit>()
    engine.gate = gate
    val manager = manager(engine)

    manager.start()
    manager.enqueue(book("Гоголь"), sourceName = "Baza-knig")
    manager.enqueue(book("Пушкин"), sourceName = "Baza-knig")
    advanceUntilIdle()
    assertEquals(DownloadState.RUNNING, manager.downloads.value[0].download.state)

    manager.pause(manager.downloads.value[0].download.id)
    advanceUntilIdle()

    // the paused book steps aside, the next one runs
    assertEquals(DownloadState.PAUSED, manager.downloads.value[0].download.state)
    assertEquals(listOf("Гоголь", "Пушкин"), engine.downloads.map { it.title })

    manager.resume(manager.downloads.value[0].download.id)
    gate.complete(Unit)
    advanceUntilIdle()
    assertTrue(manager.downloads.value.all { it.download.state == DownloadState.DONE })
  }

  @Test
  fun `enqueueing the same book twice keeps one download`() = runTest {
    val engine = RecordingEngine()
    val manager = manager(engine)

    manager.start()
    manager.enqueue(book("Гоголь"), sourceName = "Baza-knig")
    advanceUntilIdle()
    manager.enqueue(book("Гоголь"), sourceName = "Baza-knig")
    advanceUntilIdle()

    assertEquals(1, manager.downloads.value.size)
    // the finished download is not picked up again
    assertEquals(1, engine.downloads.size)
  }

  @Test
  fun `a torrent opens the library folder before it asks the swarm`() = runTest {
    val events = mutableListOf<String>()
    val folderProvider = TestFolderProvider().apply { onOpen = { events.add("folder") } }
    val torrentEngine =
      object : FakeTorrentEngine() {
        override suspend fun resolve(
          ref: TorrentRef,
          cacheDir: java.io.File,
        ): ResolvedTorrent = super.resolve(ref, cacheDir).also { events.add("resolve") }
      }
    val manager = manager(RecordingEngine(), folderProvider, torrentEngine)

    manager.start()
    manager.enqueue(torrentBook("Гоголь"), sourceName = "Rutor")
    advanceUntilIdle()

    // a missing folder fails straight away instead of after hundreds of megabytes
    assertEquals(listOf("folder", "resolve"), events)
  }

  @Test
  fun `a torrent without a writable folder fails before it downloads`() = runTest {
    val engine = RecordingEngine()
    val torrentEngine = FakeTorrentEngine()
    val folderProvider = TestFolderProvider().apply { failWith = NoWritableLibraryFolder() }
    val manager = manager(engine, folderProvider, torrentEngine)

    manager.start()
    manager.enqueue(torrentBook("Гоголь"), sourceName = "Rutor")
    advanceUntilIdle()

    val download = manager.downloads.value.single().download
    assertEquals(DownloadState.FAILED, download.state)
    assertEquals(DownloadError.NO_FOLDER, download.error)
    // the swarm was never asked, so nothing was fetched
    assertTrue(torrentEngine.resolved.isEmpty())
  }

  @Test
  fun `a failing torrent keeps the metadata it already fetched`() = runTest {
    val torrentEngine =
      object : FakeTorrentEngine() {
        override suspend fun download(
          torrent: ResolvedTorrent,
          saveDir: java.io.File,
          files: List<TorrentFile>,
          onStats: suspend (TorrentStats) -> Unit,
        ) {
          throw java.io.IOException("the connection dropped")
        }
      }
    val manager = manager(RecordingEngine(), TestFolderProvider(), torrentEngine)

    manager.start()
    manager.enqueue(torrentBook("Гоголь"), sourceName = "Rutor")
    advanceUntilIdle()

    val download = manager.downloads.value.single().download
    assertEquals(DownloadState.FAILED, download.state)
    assertEquals(DownloadError.NETWORK, download.error)
    // the failed entry still knows the files and the size, so the screen can show them
    assertEquals(listOf("Book/01.mp3"), download.torrentFiles)
    assertEquals(100L, download.totalBytes)
  }

  @Test
  fun `a folder that can not be written into is no network problem`() = runTest {
    val folderProvider = TestFolderProvider().apply { failWith = LibraryWriteFailed() }
    val manager = manager(RecordingEngine(), folderProvider)

    manager.start()
    manager.enqueue(book("Гоголь"), sourceName = "Baza-knig")
    advanceUntilIdle()

    val download = manager.downloads.value.single().download
    assertEquals(DownloadState.FAILED, download.state)
    assertEquals(DownloadError.WRITE, download.error)
  }

  @Test
  fun `deleting a download removes the payload of the torrent`() = runTest {
    val engine = RecordingEngine()
    val manager = manager(engine)
    manager.start()
    manager.enqueue(book("Гоголь"), sourceName = "Baza-knig")
    advanceUntilIdle()

    val id =
      BookDownloadManager.downloadIdOf(
        SearchResult(sourceId = "bazaknig", title = "Гоголь", url = "https://example.com/Гоголь"),
      )
    val payload =
      java.io.File(lastAppDir, "torrentDownloads/files/${kotlin.math.abs(id.hashCode())}")
    payload.mkdirs()
    assertTrue(payload.exists())

    manager.delete(id)
    advanceUntilIdle()

    assertTrue(manager.downloads.value.isEmpty())
    assertTrue(!payload.exists())
  }

  @Test
  fun `a torrent download resolves its files and lands in the library`() = runTest {
    val engine = RecordingEngine()
    val torrentEngine = FakeTorrentEngine()
    val folderProvider = TestFolderProvider()
    val manager = manager(engine, folderProvider, torrentEngine)

    manager.start()
    manager.enqueue(torrentBook("Гоголь"), sourceName = "Rutor")
    advanceUntilIdle()

    val download = manager.downloads.value.single().download
    assertEquals(DownloadState.DONE, download.state)
    // the cover jpg stayed out, only the audio counts
    assertEquals(listOf("Book/01.mp3"), download.torrentFiles)
    assertEquals(100L, download.totalBytes)
    // the file was copied into the library folder with a flattened name
    assertEquals(listOf("Book - 01.mp3"), folderProvider.written)
    assertEquals(1, download.completedFiles)
  }

  @Test
  fun `a torrent without audio fails with no metadata`() = runTest {
    val engine = RecordingEngine()
    val torrentEngine =
      object : FakeTorrentEngine() {
        override suspend fun resolve(
          ref: TorrentRef,
          cacheDir: java.io.File,
        ): ResolvedTorrent =
          super.resolve(ref, cacheDir).let {
            ResolvedTorrent("abc", "", emptyList(), it.metadataFile)
          }
      }
    val manager = manager(engine, torrentEngine = torrentEngine)

    manager.start()
    manager.enqueue(torrentBook("Гоголь"), sourceName = "Rutor")
    advanceUntilIdle()

    val download = manager.downloads.value.single().download
    assertEquals(DownloadState.FAILED, download.state)
    assertEquals(DownloadError.NO_METADATA, download.error)
  }

  private fun TestScope.manager(
    engine: RecordingEngine,
    folderProvider: TestFolderProvider = TestFolderProvider(),
    torrentEngine: TorrentEngine = FakeTorrentEngine(),
  ): BookDownloadManager {
    val dispatcher = StandardTestDispatcher(testScheduler)
    Dispatchers.setMain(dispatcher)
    val appDir = kotlin.io.path.createTempDirectory("managerTest").toFile()
    appDir.deleteOnExit()
    lastAppDir = appDir
    return BookDownloadManager(
      store = store,
      folderProvider = folderProvider,
      engine = engine,
      torrentEngine = torrentEngine,
      mediaScanTrigger = mockk<MediaScanTrigger>(relaxed = true),
      notifications = mockk<DownloadNotifications>(relaxed = true),
      audiobookFolders =
        mockk(relaxed = true) {
          every { writable() } returns flowOf(emptyMap())
        },
      context =
        mockk(relaxed = true) {
          every { filesDir } returns appDir
        },
      dispatcherProvider =
        DispatcherProvider(
          main = dispatcher,
          io = dispatcher,
          mainImmediate = dispatcher,
          default = dispatcher,
        ),
    )
  }
}
