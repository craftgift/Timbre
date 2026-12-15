package voice.core.data.folders

import android.net.Uri
import java.io.File

/** A writable SAF tree. Selecting one does not register it on the bookshelf. */
public interface LocalSaveService {
  public suspend fun select(uri: Uri): String
  public suspend fun check(uri: Uri)
  public suspend fun write(
    uri: Uri,
    file: File,
    mime: String,
  )
  public suspend fun release(uri: Uri)
}
