package com.parachord.shared.backup

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Pins the primitives to their published test vectors, which is what makes a
 * backup portable: Android uses JCE, iOS uses CommonCrypto, and the only way a
 * file written on one opens on the other is if both really are PBKDF2 /
 * AES-CTR / HMAC-SHA256 / zlib and not something merely similar.
 *
 * These run on the JVM and on iOS (`:shared:iosSimulatorArm64Test`); a break in
 * the Kotlin/Native interop shows up here rather than as an unreadable backup
 * on someone's phone.
 */
class BackupArchiveTest {

    private fun hex(text: String): ByteArray =
        text.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun ByteArray.toHex(): String = joinToString("") { byte ->
        val value = byte.toInt() and 0xFF
        "0123456789abcdef"[value shr 4].toString() + "0123456789abcdef"[value and 0x0F]
    }

    // ── Primitives ──────────────────────────────────────────────────

    @Test
    fun pbkdf2MatchesRfc7914Vector() {
        // RFC 7914 §11: P = "password", S = "salt", c = 1, dkLen = 32.
        val derived = BackupCrypto.pbkdf2Sha256(
            passphrase = "password",
            salt = "salt".encodeToByteArray(),
            iterations = 1,
            keyLength = 32,
        )
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            derived.toHex(),
        )
    }

    @Test
    fun pbkdf2WithManyRoundsAndANonAsciiPassphrase() {
        // RFC 6070's SHA-256 companion, c = 4096, P = "password", S = "salt",
        // dkLen = 32. This one pins the iteration loop, which c = 1 doesn't.
        assertEquals(
            "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
            BackupCrypto.pbkdf2Sha256("password", "salt".encodeToByteArray(), 4096, 32).toHex(),
        )
        // And a non-ASCII passphrase must be UTF-8 on both platforms: Android
        // hashes `PBEKeySpec(char[])`, iOS the UTF-8 `const char *`.
        assertEquals(
            "5229dd3b9f8e288755113f47a6089849ee139d3300587abe52c1b98df65bbad6",
            BackupCrypto.pbkdf2Sha256("pässwörd-Кино", "salt".encodeToByteArray(), 1, 32).toHex(),
        )
    }

    @Test
    fun hmacSha256MatchesRfc4231Vector() {
        // RFC 4231 case 1: key = 0x0b × 20, data = "Hi There".
        val mac = BackupCrypto.hmacSha256(
            key = ByteArray(20) { 0x0b },
            data = "Hi There".encodeToByteArray(),
        )
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            mac.toHex(),
        )
    }

    @Test
    fun aesCtrMatchesNistVector() {
        // NIST SP 800-38A F.5.5 (CTR-AES256.Encrypt), four blocks. More than one
        // block matters: a counter that incremented the wrong way (or a
        // different endianness — iOS's CTR mode has a big-endian option) would
        // agree on block 1 and diverge on block 2.
        val key = hex("603deb1015ca71be2b73aef0857d77811f352c073b6108d72d9810a30914dff4")
        val counter = hex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
        val plaintext = hex(
            "6bc1bee22e409f96e93d7e117393172a" +
                "ae2d8a571e03ac9c9eb76fac45af8e51" +
                "30c81c46a35ce411e5fbc1191a0a52ef" +
                "f69f2445df4f9b17ad2b417be66c3710",
        )
        assertEquals(
            "601ec313775789a5b7a7f504bbf3d228" +
                "f443e3ca4d62b59aca84e990cacaf5c5" +
                "2b0930daa23de94ce87017ba2d84988d" +
                "dfc9c58db67aada613c2dd08457941a6",
            BackupCrypto.aesCtr(key, counter, plaintext).toHex(),
        )
    }

    @Test
    fun zlibReadsAStreamWrittenByAndroid() {
        // Produced by java.util.zip.Deflater — the format Android writes. iOS
        // must read it, or an Android backup can't be restored on a phone.
        val vector = hex(
            "78daab562ac948cd4d8dcfcd4f4955b2aa562a51b2522a56d2512a03d2298945d94ab53a4a053989" +
                "954989c9d9f189494530354910352545a5a9b5b500092a162a",
        )
        val expected = "{\"theme_mode\":{\"t\":\"s\",\"v\":\"dark\"},\"playback_abr\":{\"t\":\"b\",\"v\":true}}"
        assertContentEquals(expected.encodeToByteArray(), BackupCrypto.inflate(vector, expected.length))
    }

    @Test
    fun zlibRoundTripAndWritesTheStandardHeader() {
        val text = "Parachord".repeat(500)
        val compressed = BackupCrypto.deflate(text.encodeToByteArray())
        // RFC 1950: a zlib stream starts with the compression method (8 =
        // deflate) and a window size, never with a bare deflate block.
        assertEquals(0x78, compressed[0].toInt() and 0xFF)
        assertContentEquals(text.encodeToByteArray(), BackupCrypto.inflate(compressed, text.length))
    }

    // ── The file ────────────────────────────────────────────────────

    @Test
    fun framesRoundTrip() {
        val writer = BackupArchiveWriter("a passphrase", iterations = 1_000)
        writer.frame(BackupFrames.MANIFEST, "{\"format\":\"parachord-backup\"}".encodeToByteArray())
        writer.frame(BackupFrames.table("tracks"), "rows".encodeToByteArray())
        val bytes = writer.toByteArray()

        val seen = mutableListOf<Pair<String, String>>()
        val frames = BackupArchiveReader(bytes, "a passphrase").readEach { name, plaintext ->
            seen.add(name to plaintext.decodeToString())
            true
        }
        assertEquals(2, frames)
        assertEquals(
            listOf(
                BackupFrames.MANIFEST to "{\"format\":\"parachord-backup\"}",
                BackupFrames.table("tracks") to "rows",
            ),
            seen,
        )
    }

    @Test
    fun fileStartsWithItsMagic() {
        val writer = BackupArchiveWriter("passphrase-1", iterations = 1_000)
        writer.frame(BackupFrames.MANIFEST, "{}".encodeToByteArray())
        val bytes = writer.toByteArray()
        assertContentEquals("PCBK".encodeToByteArray(), bytes.copyOfRange(0, 4))
        assertEquals(BackupFormat.VERSION, bytes[4])
    }

    @Test
    fun theFileIsCompressedAndEncrypted() {
        val plaintext = "x".repeat(20_000).encodeToByteArray()
        val writer = BackupArchiveWriter("passphrase-1", iterations = 1_000)
        writer.frame(BackupFrames.SETTINGS, plaintext)
        val bytes = writer.toByteArray()
        // A run of one repeated character compresses to almost nothing; the
        // file is nowhere near the plaintext's size.
        assertTrue(bytes.size < plaintext.size / 4, "file was ${bytes.size} bytes")
        // And the payload isn't readable in the clear.
        assertTrue(bytes.decodeToString().indexOf("xxxx") < 0)
    }

    @Test
    fun wrongPassphraseIsRefused() {
        val writer = BackupArchiveWriter("right-passphrase", iterations = 1_000)
        writer.frame(BackupFrames.MANIFEST, "{}".encodeToByteArray())
        val bytes = writer.toByteArray()
        assertFailsWith<BackupPassphraseException> {
            BackupArchiveReader(bytes, "wrong-passphrase").readEach { _, _ -> true }
        }
    }

    @Test
    fun tamperedCiphertextIsRefused() {
        val writer = BackupArchiveWriter("right-passphrase", iterations = 1_000)
        writer.frame(BackupFrames.MANIFEST, "{\"a\":1}".encodeToByteArray())
        val bytes = writer.toByteArray()
        // Flip a byte inside the frame's ciphertext (past the header).
        bytes[bytes.size - 20] = (bytes[bytes.size - 20].toInt() xor 0x01).toByte()
        assertFailsWith<BackupPassphraseException> {
            BackupArchiveReader(bytes, "right-passphrase").readEach { _, _ -> true }
        }
    }

    @Test
    fun aRenamedFrameIsRefused() {
        // The frame's name is authenticated with it, so a frame can't be
        // relabelled (say, a settings frame passed off as the manifest). The
        // length field stays as it was, so this is a renamed frame, not a
        // truncated one.
        val writer = BackupArchiveWriter("passphrase-1", iterations = 1_000)
        writer.frame(BackupFrames.MANIFEST, "{}".encodeToByteArray())
        val bytes = writer.toByteArray()
        // header, then the name's length (4 bytes), then the name itself.
        bytes[BackupFormat.HEADER_BYTES + 4] = 'X'.code.toByte()
        assertFailsWith<BackupPassphraseException> {
            BackupArchiveReader(bytes, "passphrase-1").readEach { _, _ -> true }
        }
    }

    @Test
    fun aTamperedPlaintextLengthIsRefused() {
        // The length fields are inside the tag, so a corrupted one is refused
        // rather than sizing an allocation.
        val writer = BackupArchiveWriter("passphrase-1", iterations = 1_000)
        writer.frame(BackupFrames.MANIFEST, "{}".encodeToByteArray())
        val bytes = writer.toByteArray()
        val nameLength = 4 + BackupFrames.MANIFEST.length
        val plaintextLengthAt = BackupFormat.HEADER_BYTES + nameLength
        bytes[plaintextLengthAt] = 0xFF.toByte()
        assertFailsWith<BackupPassphraseException> {
            BackupArchiveReader(bytes, "passphrase-1").readEach { _, _ -> true }
        }
    }

    @Test
    fun anAbsurdWorkFactorIsRefusedInsteadOfHanging() {
        val writer = BackupArchiveWriter("passphrase-1", iterations = 1_000)
        writer.frame(BackupFrames.MANIFEST, "{}".encodeToByteArray())
        val bytes = writer.toByteArray()
        // The work factor sits after the magic and version.
        val at = BackupFormat.MAGIC.length + 1
        val huge = intLe(BackupFormat.MAX_ITERATIONS + 1)
        for (i in huge.indices) bytes[at + i] = huge[i]
        val failure = assertFailsWith<BackupFileException> {
            BackupArchiveReader(bytes, "passphrase-1")
        }
        assertEquals(BackupFileException.Reason.UNSUPPORTED_WORK_FACTOR, failure.reason)
    }

    private fun intLe(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte(),
    )

    @Test
    fun somethingElseIsNotABackup() {
        assertFailsWith<BackupFileException> {
            BackupArchiveReader("just some text, not a backup at all".encodeToByteArray(), "x")
        }
    }

    @Test
    fun truncatedFileIsRefused() {
        val writer = BackupArchiveWriter("passphrase-1", iterations = 1_000)
        writer.frame(BackupFrames.MANIFEST, "{}".encodeToByteArray())
        writer.frame(BackupFrames.SETTINGS, "{\"a\":\"b\"}".encodeToByteArray())
        val bytes = writer.toByteArray()
        assertFailsWith<BackupPassphraseException> {
            BackupArchiveReader(bytes.copyOf(bytes.size - 10), "passphrase-1").readEach { _, _ -> true }
        }
    }

    @Test
    fun readingCanStopEarly() {
        val writer = BackupArchiveWriter("passphrase-1", iterations = 1_000)
        writer.frame(BackupFrames.MANIFEST, "one".encodeToByteArray())
        writer.frame(BackupFrames.SETTINGS, "two".encodeToByteArray())
        var seen = 0
        val frames = BackupArchiveReader(writer.toByteArray(), "passphrase-1").readEach { _, _ ->
            seen++
            false
        }
        assertEquals(1, frames)
        assertEquals(1, seen)
    }
}
