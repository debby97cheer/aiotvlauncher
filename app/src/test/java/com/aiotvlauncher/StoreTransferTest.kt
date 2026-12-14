package com.aiotvlauncher

import com.aiotvlauncher.data.music.MusicLibrary
import com.aiotvlauncher.data.reader.LocalComicReaderSource
import com.aiotvlauncher.data.store.StoreTransferServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class StoreTransferTest {

    @Test
    fun `StoreTransferServer classifies apk, novel, comic, music, and other cleanly`() {
        assertEquals(StoreTransferServer.FileCategory.APK, StoreTransferServer.classifyByName("demo.APK"))
        assertEquals(StoreTransferServer.FileCategory.NOVEL, StoreTransferServer.classifyByName("诡秘之主.txt"))
        assertEquals(StoreTransferServer.FileCategory.NOVEL, StoreTransferServer.classifyByName("三体.epub"))
        assertEquals(StoreTransferServer.FileCategory.COMIC, StoreTransferServer.classifyByName("海贼王.cbz"))
        assertEquals(StoreTransferServer.FileCategory.COMIC, StoreTransferServer.classifyByName("画集.pdf"))
        assertEquals(StoreTransferServer.FileCategory.MUSIC, StoreTransferServer.classifyByName("晴天.flac"))
        assertEquals(StoreTransferServer.FileCategory.MUSIC, StoreTransferServer.classifyByName("晴天.lrc"))
        assertEquals(StoreTransferServer.FileCategory.OTHER, StoreTransferServer.classifyByName("backup.bin"))
    }

    @Test
    fun `StoreTransferServer sanitizes path traversal while preserving Chinese names`() {
        assertEquals("evil.apk", StoreTransferServer.sanitizeFileName("../../evil.apk"))
        assertEquals("周杰伦 - 晴天.flac", StoreTransferServer.sanitizeFileName("C:\\music\\周杰伦 - 晴天.flac"))
        assertEquals("", StoreTransferServer.sanitizeFileName(".."))
    }

    @Test
    fun `LocalComicReaderSource naturalCompare orders pages and chapters numerically`() {
        val pages = listOf("10.jpg", "2.jpg", "1.jpg", "20.jpg")
            .sortedWith { a, b -> LocalComicReaderSource.naturalCompare(a, b) }
        assertEquals(listOf("1.jpg", "2.jpg", "10.jpg", "20.jpg"), pages)

        val chaps = listOf("第10话", "第2话", "第1话")
            .sortedWith { a, b -> LocalComicReaderSource.naturalCompare(a, b) }
        assertEquals(listOf("第1话", "第2话", "第10话"), chaps)
    }

    @Test
    fun `LocalComicReaderSource inspectZipKind distinguishes comic vs novel archives`() {
        val comicZip = File.createTempFile("comic_test_", ".zip")
        val novelZip = File.createTempFile("novel_test_", ".zip")
        try {
            ZipOutputStream(FileOutputStream(comicZip)).use { zos ->
                zos.putNextEntry(ZipEntry("ch1/001.jpg"))
                zos.write(byteArrayOf(1, 2, 3))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("ch1/002.png"))
                zos.write(byteArrayOf(4, 5, 6))
                zos.closeEntry()
            }
            assertEquals(
                LocalComicReaderSource.ZipContentKind.COMIC,
                LocalComicReaderSource.inspectZipKind(comicZip),
            )

            ZipOutputStream(FileOutputStream(novelZip)).use { zos ->
                zos.putNextEntry(ZipEntry("book.txt"))
                zos.write("第一章 开始\n正文内容".toByteArray())
                zos.closeEntry()
            }
            assertEquals(
                LocalComicReaderSource.ZipContentKind.NOVEL,
                LocalComicReaderSource.inspectZipKind(novelZip),
            )
        } finally {
            comicZip.delete()
            novelZip.delete()
        }
    }

    @Test
    fun `MusicLibrary splits artist and title from filename cleanly`() {
        val (artist, title) = MusicLibrary.splitArtistTitle("周杰伦 - 晴天")
        assertEquals("周杰伦", artist)
        assertEquals("晴天", title)

        val (artist2, title2) = MusicLibrary.splitArtistTitle("青花瓷")
        assertTrue(artist2 == null)
        assertEquals("青花瓷", title2)
    }
}
