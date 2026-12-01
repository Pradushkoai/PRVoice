package voice.core.data.folders

import android.net.Uri

public interface PersistedUriPermissions {
  public fun persistedUris(): Set<Uri>

  /** The uris the system also granted write access to; the others can only be read. */
  public fun writableUris(): Set<Uri>
}
