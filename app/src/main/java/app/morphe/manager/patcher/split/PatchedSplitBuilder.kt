/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to Morphe contributions.
 */

package app.morphe.manager.patcher.split

import java.io.File
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Rebuilds a config split so that its native libraries carry the patch.
 *
 * Patching merges every split into one universal APK, and the root mount redirects only that APK
 * over the installed `base.apk`. An app installed as splits loads its native libraries straight
 * from the config split that holds them (`split_config.<abi>.apk`), which the mount never touches,
 * so a patch that rewrites a `.so` has no effect at runtime. This takes the stock config split and
 * swaps in the patched libraries from the universal APK, giving a split the mount can redirect over
 * the stock one so the patched libraries load.
 *
 * The split is never installed, only read through the mount, so it is not signed: PackageManager
 * only ever scans the stock split, which the mount is lifted for.
 */
object PatchedSplitBuilder {
    /**
     * The page size uncompressed `.so` entries are aligned to, so they can be mapped straight from
     * the APK where `extractNativeLibs` is false. 16 KiB also satisfies the 4 KiB devices ask for,
     * so one alignment serves both.
     */
    private const val SO_ALIGNMENT = 16_384

    private const val LOCAL_HEADER_SIZE = 30

    private const val NATIVE_LIBRARY_PREFIX = "lib/"
    private const val NATIVE_LIBRARY_SUFFIX = ".so"

    private fun isNativeLibrary(name: String) =
        name.startsWith(NATIVE_LIBRARY_PREFIX) && name.endsWith(NATIVE_LIBRARY_SUFFIX)

    /**
     * Whether [patchedUniversal] carries a native library that differs from the one [stockSplit]
     * ships, which is the only reason to build a patched split for it.
     */
    fun hasPatchedNativeLibs(stockSplit: File, patchedUniversal: File): Boolean {
        ZipFile(stockSplit).use { stock ->
            ZipFile(patchedUniversal).use { universal ->
                return stock.entries().asSequence().any { entry ->
                    val patched = entry.takeIf { isNativeLibrary(it.name) }
                        ?.let { universal.getEntry(it.name) }
                        ?: return@any false
                    patched.size != entry.size || patched.crc != entry.crc
                }
            }
        }
    }

    /**
     * Writes [output]: a copy of [stockSplit] whose native libraries are replaced by the matching
     * ones from [patchedUniversal]. Native libraries are stored uncompressed and page-aligned, every
     * other entry is copied as it was.
     */
    fun build(stockSplit: File, patchedUniversal: File, output: File) {
        ZipFile(stockSplit).use { stock ->
            ZipFile(patchedUniversal).use { universal ->
                CountingOutputStream(output.outputStream().buffered()).use { counting ->
                    ZipOutputStream(counting).use { out ->
                        for (entry in stock.entries()) {
                            val patchedLibrary = entry.takeIf { isNativeLibrary(it.name) }
                                ?.let { universal.getEntry(it.name) }
                            val source = if (patchedLibrary != null) universal else stock
                            val sourceEntry = patchedLibrary ?: entry
                            val bytes = source.getInputStream(sourceEntry).use { it.readBytes() }
                            writeEntry(out, counting, entry.name, isNativeLibrary(entry.name), bytes)
                        }
                    }
                }
            }
        }
    }

    /**
     * Writes [bytes] under [name]. Native libraries are stored uncompressed so they can be mapped,
     * everything else keeps being deflated. A stored entry is preceded by padding in its extra field
     * so its data begins on an aligned offset, the way zipalign lays an APK out.
     */
    private fun writeEntry(
        out: ZipOutputStream,
        counting: CountingOutputStream,
        name: String,
        isNativeLibrary: Boolean,
        bytes: ByteArray
    ) {
        val entry = ZipEntry(name)
        if (isNativeLibrary) {
            entry.method = ZipEntry.STORED
            entry.size = bytes.size.toLong()
            entry.compressedSize = bytes.size.toLong()
            entry.crc = CRC32().apply { update(bytes) }.value

            val alignment = SO_ALIGNMENT
            val headerStart = counting.bytesWritten
            val nameLength = name.toByteArray(Charsets.UTF_8).size
            val dataStart = headerStart + LOCAL_HEADER_SIZE + nameLength
            val padding = ((alignment - (dataStart % alignment)) % alignment).toInt()
            if (padding > 0) entry.extra = ByteArray(padding)
        } else {
            entry.method = ZipEntry.DEFLATED
        }

        out.putNextEntry(entry)
        out.write(bytes)
        out.closeEntry()
    }

    /** Counts the bytes written so an entry's local header offset is known before it is written. */
    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var bytesWritten = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len
        }

        override fun flush() = delegate.flush()

        override fun close() = delegate.close()
    }
}
