package dev.nuvora.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TusUploadCoreTest {

    @Test fun planChunksEmptyForZeroOrNegative() {
        assertTrue(TusUploadCore.planChunks(0L).isEmpty())
        assertTrue(TusUploadCore.planChunks(-10L).isEmpty())
    }

    @Test fun planChunksExactOneMegabyte() {
        val chunks = TusUploadCore.planChunks(TusUploadCore.CHUNK_SIZE)
        assertEquals(1, chunks.size)
        assertEquals(TusUploadCore.Chunk(0L, TusUploadCore.CHUNK_SIZE), chunks[0])
    }

    @Test fun planChunksSplitTwoAndAHalfMegabytes() {
        val total = 2 * TusUploadCore.CHUNK_SIZE + 512L * 1024L
        val chunks = TusUploadCore.planChunks(total)
        assertEquals(3, chunks.size)
        assertEquals(TusUploadCore.Chunk(0L, TusUploadCore.CHUNK_SIZE), chunks[0])
        assertEquals(TusUploadCore.Chunk(TusUploadCore.CHUNK_SIZE, TusUploadCore.CHUNK_SIZE), chunks[1])
        assertEquals(TusUploadCore.Chunk(2 * TusUploadCore.CHUNK_SIZE, 512L * 1024L), chunks[2])
    }

    @Test fun planChunksSmallFileIsOneChunk() {
        val chunks = TusUploadCore.planChunks(100L)
        assertEquals(listOf(TusUploadCore.Chunk(0L, 100L)), chunks)
    }

    @Test fun nextChunkLength() {
        val total = 2 * TusUploadCore.CHUNK_SIZE + 100L
        assertEquals(TusUploadCore.CHUNK_SIZE, TusUploadCore.nextChunkLength(total, 0L))
        assertEquals(100L, TusUploadCore.nextChunkLength(total, 2 * TusUploadCore.CHUNK_SIZE))
        assertEquals(0L, TusUploadCore.nextChunkLength(total, total))
        assertEquals(0L, TusUploadCore.nextChunkLength(total, total + 1L))
    }

    @Test fun validateOffsetMatchesReturnsNull() {
        assertNull(TusUploadCore.validateOffset(1048576L, 1048576L))
        assertNull(TusUploadCore.validateOffset(0L, 0L))
    }

    @Test fun validateOffsetMismatchReturnsServerOffset() {
        assertEquals(1048576L, TusUploadCore.validateOffset(1048576L, 0L))
        assertEquals(0L, TusUploadCore.validateOffset(0L, 1048576L))
    }

    @Test fun offsetAfterChunkAndIsComplete() {
        assertEquals(1048576L, TusUploadCore.offsetAfterChunk(0L, TusUploadCore.CHUNK_SIZE))
        assertFalse(TusUploadCore.isComplete(2048L, 1024L))
        assertTrue(TusUploadCore.isComplete(2048L, 2048L))
        assertTrue(TusUploadCore.isComplete(2048L, 3000L))
    }
}
