package storageEngine

import config.IndexConfig
import config.StorageConfig
import exception.StorageEngineException
import util.EngineErrorDetail
import util.ErrorCode
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Raw fixed-size-page file I/O — the bottom of the storage stack, wrapped by
 * [BufferPoolManager] for everything above it. Owns the single open [fileChannel] for the whole
 * database file; page id `n` always lives at byte offset `n * pageSize`.
 * */
class DiskManager(storageConfig: StorageConfig, indexConfig: IndexConfig) {
    private val fileChannel: FileChannel = RandomAccessFile(storageConfig.dbPath, "rw").channel

    private val pageSize = indexConfig.pageSize

    /**
     * Read page from disk with given [pageId] and load the data.
     * First page id should be 1. PageID of "0"'ll be used as system meta page.
     * @param pageId ID being read from disk.
     * @param pageData ByteBuffer to save the page data. It should be the same size as [pageSize].
     */
    fun readPage(pageId: Long, pageData: ByteBuffer) {
        require(pageData.capacity() == pageSize) {
            "Page data must be exactly $pageSize bytes, but got ${pageData.capacity()}"
        }
        pageData.clear()
        val offset = pageId * pageSize
        while (pageData.hasRemaining()) {
            val result = fileChannel.read(pageData, offset + pageData.position())
            if (result == -1) {
                throw StorageEngineException(
                    ErrorCode.INVALID_READ_OFFSET,
                    EngineErrorDetail(
                        pageId = pageId,
                        reason = "PageId not exist",
                    ),
                )
            }
        }
        pageData.rewind()
    }

    /**
     * Write the data to the page(pageId).
     * @param pageId Page id to write to.
     * @param pageData Data to write. It should be the same size as [pageSize].
     */
    fun writePage(pageId: Long, pageData: ByteBuffer) {
        require(pageData.capacity() == pageSize) {
            "Page data must be exactly $pageSize bytes, but got ${pageData.capacity()}"
        }
        pageData.rewind()
        val offset = pageId * pageSize
        while (pageData.hasRemaining()) {
            fileChannel.write(pageData, offset + pageData.position())
        }
    }

    /**
     * Return current last page ID
     * @return current last page id
     */
    fun getNumPages(): Long {
        val size = fileChannel.size()
        if (size % pageSize != 0L) {
            throw StorageEngineException(
                ErrorCode.FILE_CORRUPTED,
                EngineErrorDetail(
                    reason = "File size $size is not a multiple of pageSize $pageSize.",
                ),
            )
        }
        return fileChannel.size() / pageSize
    }

    /**
     * Forces any writes still sitting in the OS page cache out to the storage device (`fsync`,
     * including file metadata like length - the file grows as pages are allocated), then closes
     * the channel. Only covers a normal shutdown; no WAL, so it says nothing about crash safety
     * (see issue #47).
     * */
    fun close() {
        fileChannel.force(true)
        fileChannel.close()
    }
}
