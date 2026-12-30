/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.patcher.split

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The patched split is read straight from the APK through the mount, so its native libraries must
 * come from the patched build and stay mappable, while nothing from the universal APK leaks in.
 */
class PatchedSplitBuilderTest {
    private val workspace = java.nio.file.Files.createTempDirectory("patched-split-test").toFile()

    @AfterTest
    fun cleanUp() {
        workspace.deleteRecursively()
    }

    @Test
    fun `builds a config split carrying the patched native library, page aligned and nothing else from the universal`() {
        val originalStore = ByteArray(3_000) { it.toByte() }
        val patchedStore = ByteArray(70_000) { (it * 7).toByte() }
        val unchangedLibrary = ByteArray(5_000) { (it * 3).toByte() }

        val stockSplit = writeZip(
            "stock-split.apk",
            ZipContent("AndroidManifest.xml", ZipEntry.DEFLATED, byteArrayOf(1, 2, 3)),
            ZipContent("lib/arm64-v8a/libunchanged.so", ZipEntry.STORED, unchangedLibrary),
            ZipContent("lib/arm64-v8a/libassembly-store.so", ZipEntry.STORED, originalStore)
        )
        val universal = writeZip(
            "universal.apk",
            ZipContent("AndroidManifest.xml", ZipEntry.DEFLATED, byteArrayOf(1, 2, 3)),
            ZipContent("classes.dex", ZipEntry.DEFLATED, ByteArray(9_000) { 42 }),
            ZipContent("resources.arsc", ZipEntry.STORED, ByteArray(4_000) { 7 }),
            ZipContent("lib/arm64-v8a/libunchanged.so", ZipEntry.STORED, unchangedLibrary),
            ZipContent("lib/arm64-v8a/libassembly-store.so", ZipEntry.STORED, patchedStore)
        )

        assertTrue(PatchedSplitBuilder.hasPatchedNativeLibs(stockSplit, universal))

        val output = File(workspace, "patched-split.apk")
        PatchedSplitBuilder.build(stockSplit, universal, output)

        ZipFile(output).use { result ->
            val names = result.entries().asSequence().map { it.name }.toSet()
            assertEquals(
                setOf(
                    "AndroidManifest.xml",
                    "lib/arm64-v8a/libunchanged.so",
                    "lib/arm64-v8a/libassembly-store.so"
                ),
                names,
                "only the stock split's entries are kept, never the universal's dex or resources"
            )
            assertContentEquals(patchedStore, result, "lib/arm64-v8a/libassembly-store.so")
            assertContentEquals(unchangedLibrary, result, "lib/arm64-v8a/libunchanged.so")
        }

        val dataOffsets = localDataOffsets(output)
        listOf("lib/arm64-v8a/libassembly-store.so", "lib/arm64-v8a/libunchanged.so").forEach { name ->
            assertEquals(
                0L,
                dataOffsets.getValue(name) % 16_384,
                "$name must start on a 16 KiB boundary so it can be memory mapped"
            )
        }
    }

    @Test
    fun `reports no patched libraries when the universal ships the same native library`() {
        val library = ByteArray(5_000) { it.toByte() }
        val stockSplit = writeZip(
            "stock-split.apk",
            ZipContent("lib/arm64-v8a/libsame.so", ZipEntry.STORED, library)
        )
        val universal = writeZip(
            "universal.apk",
            ZipContent("classes.dex", ZipEntry.DEFLATED, ByteArray(100)),
            ZipContent("lib/arm64-v8a/libsame.so", ZipEntry.STORED, library)
        )

        assertFalse(PatchedSplitBuilder.hasPatchedNativeLibs(stockSplit, universal))
    }

    private data class ZipContent(val name: String, val method: Int, val bytes: ByteArray)

    private fun writeZip(name: String, vararg entries: ZipContent): File {
        val file = File(workspace, name)
        ZipOutputStream(file.outputStream()).use { out ->
            for (content in entries) {
                val entry = ZipEntry(content.name)
                entry.method = content.method
                if (content.method == ZipEntry.STORED) {
                    entry.size = content.bytes.size.toLong()
                    entry.crc = java.util.zip.CRC32().apply { update(content.bytes) }.value
                }
                out.putNextEntry(entry)
                out.write(content.bytes)
                out.closeEntry()
            }
        }
        return file
    }

    private fun assertContentEquals(expected: ByteArray, zip: ZipFile, name: String) {
        val actual = zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
        assertTrue(expected.contentEquals(actual), "$name content differs")
    }

    /**
     * Maps every entry to the file offset its data starts at, read through the central directory and
     * the local headers, so alignment is checked against the APK on disk rather than the builder.
     */
    private fun localDataOffsets(file: File): Map<String, Long> {
        val data = file.readBytes()
        fun u16(offset: Int) = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
        fun u32(offset: Int) =
            (u16(offset).toLong()) or (u16(offset + 2).toLong() shl 16)

        val endOfCentralDirectory = (data.size - 22 downTo 0).first { u32(it) == 0x06054b50L }
        var entry = u32(endOfCentralDirectory + 16).toInt()
        val count = u16(endOfCentralDirectory + 10)

        val offsets = mutableMapOf<String, Long>()
        repeat(count) {
            val nameLength = u16(entry + 28)
            val name = String(data, entry + 46, nameLength, Charsets.UTF_8)
            val localHeader = u32(entry + 42).toInt()
            val localNameLength = u16(localHeader + 26)
            val localExtraLength = u16(localHeader + 28)
            offsets[name] = (localHeader + 30 + localNameLength + localExtraLength).toLong()
            entry += 46 + nameLength + u16(entry + 30) + u16(entry + 32)
        }
        return offsets
    }
}
