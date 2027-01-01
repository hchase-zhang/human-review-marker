package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.vfs.LocalFileSystem
import io.github.hchasezhang.humanreviewmarker.storage.LocalMarksStorageAdapter
import io.github.hchasezhang.humanreviewmarker.storage.MarksStorageAdapter
import java.nio.file.Path

/**
 * Local file system storage adapter that refreshes the IntelliJ VFS entry for
 * each atomically replaced marks file. The refresh runs on the background
 * thread that performs the transaction and does not wait for the UI thread.
 */
class IntelliJMarkStorageAdapter : MarksStorageAdapter by LocalMarksStorageAdapter() {
    override fun onFileReplaced(filePath: Path) {
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(filePath)
    }
}
