package voice.core.data

import voice.core.documentfile.CachedDocumentFile
import voice.core.documentfile.walk

private val supportedAudioFormats =
  setOf(
    "3gp",
    "aac",
    "awb",
    "flac",
    "imy",
    "m4a",
    "m4b",
    "mid",
    "mka",
    "mkv",
    "mp3",
    "mp3package",
    "mp4",
    "mpga",
    "mxmf",
    "oga",
    "ogg",
    "ogx",
    "opus",
    "ota",
    "rtttl",
    "rtx",
    "wav",
    "webm",
    "xmf",
  )

public fun CachedDocumentFile.isAudioFile(): Boolean {
  if (!isFile) return false
  val name = name ?: return false
  return isAudioFileName(name)
}

/** Whether a file name carries audio the player can handle, no matter where it lives. */
public fun isAudioFileName(fileName: String): Boolean {
  val extension = fileName.substringAfterLast(".").lowercase()
  return extension in supportedAudioFormats
}

public fun CachedDocumentFile.audioFileCount(): Int {
  return if (isAudioFile()) {
    1
  } else {
    walk().count { it.isAudioFile() }
  }
}
