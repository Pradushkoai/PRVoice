package voice.core.data.folders

import android.net.Uri
import kotlinx.coroutines.flow.Flow
import voice.core.documentfile.CachedDocumentFile

public interface AudiobookFolders {
  public fun all(): Flow<Map<FolderType, List<DocumentFileWithUri>>>

  public fun withoutAccess(): Flow<Map<FolderType, List<Uri>>>

  /**
   * The folders a download can be written into: only the ones the system granted write access to.
   * The lists keep the order the folders were added in, so the first one is the one to use.
   */
  public fun writable(): Flow<Map<FolderType, List<Uri>>>

  public fun add(
    uri: Uri,
    type: FolderType,
  )

  public fun remove(
    uri: Uri,
    folderType: FolderType,
  )

  public suspend fun hasAnyFolders(): Boolean
}

public data class DocumentFileWithUri(
  val documentFile: CachedDocumentFile,
  val uri: Uri,
)
