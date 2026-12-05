package com.prism.music

import com.prism.music.data.enhance.EnhanceKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Vectors for the PC's port of [EnhanceKeys.fingerprint] (pc-bridge `Core/Media/Fingerprint.cs`): files of several sizes
 * with deterministic content ([content]) and their fingerprints, in `pc-bridge/tests/fixtures/fingerprint/`. The sizes
 * cover an empty file, one shorter than a block, exactly one block (128 KB), one under 1 MiB, exactly 1 MiB (no middle
 * or last block yet) and one over it (head, middle and last block).
 *
 * Every run checks the files and `vectors.json` on disk against what the phone's code computes now; write them again
 * with `PRISM_WRITE_FINGERPRINT_VECTORS=1` (environment variable or `-DPRISM_WRITE_FINGERPRINT_VECTORS=1`).
 */
class FingerprintVectorsTest {

    @Test
    fun vectorsMatchThePhone() {
        val scratch = Files.createTempDirectory("prism-fingerprint").toFile()
        try {
            val expected = LinkedHashMap<String, String>()
            for (size in SIZES) {
                val f = File(scratch, name(size)).apply { writeBytes(content(size)) }
                expected[name(size)] = EnhanceKeys.fingerprint(f) ?: error("no fingerprint for ${f.name}")
            }
            val json = json(expected)

            val dir = fixtureDir()
            val write = System.getenv(WRITE_FLAG) == "1" || System.getProperty(WRITE_FLAG) == "1"
            if (write) {
                dir.mkdirs()
                for (size in SIZES) File(dir, name(size)).writeBytes(content(size))
                File(dir, VECTORS).writeText(json)
                println("FingerprintVectorsTest: wrote ${SIZES.size} files and $VECTORS to $dir")
                return
            }
            val problems = ArrayList<String>()
            for (size in SIZES) {
                val f = File(dir, name(size))
                when {
                    !f.exists() -> problems += "${f.name} is missing"
                    !f.readBytes().contentEquals(content(size)) -> problems += "${f.name} differs from the generator"
                    EnhanceKeys.fingerprint(f) != expected[f.name] -> problems += "${f.name}'s fingerprint differs"
                }
            }
            val onDisk = File(dir, VECTORS)
            if (!onDisk.exists()) problems += "$VECTORS is missing"
            else if (onDisk.readText().replace("\r\n", "\n") != json) problems += "$VECTORS differs from what EnhanceKeys.fingerprint gives now"
            if (problems.isNotEmpty()) {
                fail("Fingerprint vectors in $dir are stale (write them with $WRITE_FLAG=1):\n" + problems.joinToString("\n"))
            }
        } finally {
            scratch.deleteRecursively()
        }
    }

    @Test
    fun contentIsDeterministic() {
        assertEquals(content(300).toList(), content(300).toList())
    }

    private fun json(fingerprints: Map<String, String>): String = buildString {
        append("{\n")
        append("  \"generator\": \"byte i of a file of n bytes = ((i * 2654435761 + n * 40503) >>> 11) & 0xFF\",\n")
        append("  \"vectors\": [\n")
        SIZES.forEachIndexed { i, size ->
            append("    { \"file\": \"").append(name(size)).append("\", \"size\": ").append(size)
            append(", \"fingerprint\": \"").append(fingerprints.getValue(name(size))).append("\" }")
            append(if (i < SIZES.size - 1) ",\n" else "\n")
        }
        append("  ]\n}\n")
    }

    private fun fixtureDir(): File {
        var d: File? = File("").absoluteFile
        while (d != null) {
            if (File(d, "settings.gradle.kts").exists() && File(d, "pc-bridge").isDirectory) return File(d, "pc-bridge/tests/fixtures/fingerprint")
            d = d.parentFile
        }
        error("repository root not found from ${File("").absolutePath}")
    }

    companion object {
        private const val WRITE_FLAG = "PRISM_WRITE_FINGERPRINT_VECTORS"
        private const val VECTORS = "vectors.json"
        private val SIZES = intArrayOf(0, 100, 128 * 1024, 300 * 1024, 1024 * 1024, 2 * 1024 * 1024)

        private fun name(size: Int) = "size-$size.bin"

        /** The same generator the C# test can use: byte i = ((i × 2654435761 + n × 40503) >>> 11) & 0xFF. */
        fun content(size: Int): ByteArray =
            ByteArray(size) { i -> ((i.toLong() * 2654435761L + size.toLong() * 40503L) ushr 11).toByte() }
    }
}
