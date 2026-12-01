package voice.core.downloader

import kotlin.test.Test
import kotlin.test.assertEquals
import voice.core.data.folders.FolderType

class DownloadFolderLayoutTest {

  private val book =
    BookDownload(
      id = "id",
      sourceId = "rutor",
      sourceName = "Rutor",
      title = "Завет Петра 2",
      author = "Денис Старый",
      torrent = TorrentRef(magnetUri = "magnet:?xt=urn:btih:abc"),
      addedAtEpochMillis = 0,
    )

  @Test
  fun `a root folder keeps one folder per book right below it`() {
    // the scanner reads every child of a root folder as one book, so no author level here
    assertEquals(listOf("Завет Петра 2"), folderPathOf(FolderType.Root, book))
  }

  @Test
  fun `an author folder groups the books by author`() {
    assertEquals(listOf("Денис Старый", "Завет Петра 2"), folderPathOf(FolderType.Author, book))
  }

  @Test
  fun `a torrent without an author falls back to its source`() {
    val withoutAuthor = book.copy(author = null)

    assertEquals(listOf("Rutor", "Завет Петра 2"), folderPathOf(FolderType.Author, withoutAuthor))
    assertEquals(listOf("Завет Петра 2"), folderPathOf(FolderType.Root, withoutAuthor))
  }
}
