package com.parachord.shared.backup

/** A growable byte buffer. `ByteArrayOutputStream` is JVM-only. */
internal class BytesBuilder(initialCapacity: Int = 16 * 1024) {
    private var buffer = ByteArray(initialCapacity)
    var size: Int = 0
        private set

    private fun ensure(extra: Int) {
        if (size + extra <= buffer.size) return
        var capacity = buffer.size
        while (capacity < size + extra) capacity *= 2
        buffer = buffer.copyOf(capacity)
    }

    fun write(bytes: ByteArray) {
        ensure(bytes.size)
        bytes.copyInto(buffer, size)
        size += bytes.size
    }

    fun writeByte(value: Int) {
        ensure(1)
        buffer[size++] = value.toByte()
    }

    /** 32-bit little-endian, matching every reader of this format. */
    fun writeInt(value: Int) {
        ensure(4)
        buffer[size++] = (value and 0xFF).toByte()
        buffer[size++] = ((value ushr 8) and 0xFF).toByte()
        buffer[size++] = ((value ushr 16) and 0xFF).toByte()
        buffer[size++] = ((value ushr 24) and 0xFF).toByte()
    }

    fun toByteArray(): ByteArray = buffer.copyOf(size)
}

/** Reads [BackupFormat]'s fixed-width integers out of a byte array. */
internal class BytesCursor(private val bytes: ByteArray) {
    var position: Int = 0
        private set

    val remaining: Int get() = bytes.size - position
    val atEnd: Boolean get() = position >= bytes.size

    fun readInt(): Int {
        require(remaining >= 4) { "truncated" }
        val value = (bytes[position].toInt() and 0xFF) or
            ((bytes[position + 1].toInt() and 0xFF) shl 8) or
            ((bytes[position + 2].toInt() and 0xFF) shl 16) or
            ((bytes[position + 3].toInt() and 0xFF) shl 24)
        position += 4
        return value
    }

    fun readBytes(count: Int): ByteArray {
        require(count >= 0 && remaining >= count) { "truncated" }
        val out = bytes.copyOfRange(position, position + count)
        position += count
        return out
    }

    fun readByte(): Int {
        require(remaining >= 1) { "truncated" }
        return bytes[position++].toInt() and 0xFF
    }
}

/**
 * The largest plaintext one frame may claim: a page of rows is a few MB at
 * most, and the whole point is that a corrupted length can't ask for more.
 */
private const val MAX_FRAME_PLAINTEXT_BYTES = 64 * 1024 * 1024

internal class BackupArchiveWriter(
    passphrase: String,
    iterations: Int = BackupFormat.DEFAULT_ITERATIONS,
) {
    private val salt = BackupCrypto.randomBytes(BackupFormat.SALT_BYTES)
    private val masterKey = BackupCrypto.pbkdf2Sha256(
        passphrase,
        salt,
        iterations,
        BackupFormat.KEY_BYTES,
    )
    private val cipherKey = masterKey.copyOfRange(0, BackupFormat.CIPHER_KEY_BYTES)
    private val macKey = masterKey.copyOfRange(
        BackupFormat.CIPHER_KEY_BYTES,
        BackupFormat.CIPHER_KEY_BYTES + BackupFormat.MAC_KEY_BYTES,
    )
    private val out = BytesBuilder()

    var frames: Int = 0
        private set

    init {
        out.write(BackupFormat.MAGIC.encodeToByteArray())
        out.writeByte(BackupFormat.VERSION.toInt())
        out.writeInt(iterations)
        out.write(salt)
    }

    /**
     * Compresses [plaintext], encrypts it under this file's key and appends it
     * under [name]. [name] is authenticated with the payload, so frames can't
     * be reordered, renamed or dropped without the file failing to read.
     */
    fun frame(name: String, plaintext: ByteArray) {
        val nameBytes = name.encodeToByteArray()
        val compressed = BackupCrypto.deflate(plaintext)
        val nonce = BackupCrypto.randomBytes(BackupFormat.NONCE_BYTES)
        val ciphertext = BackupCrypto.aesCtr(cipherKey, nonce, compressed)
        // The lengths are inside the tag as well as the name: a flipped bit in
        // the plaintext-length field would otherwise size an allocation before
        // anything could refuse it.
        val tag = BackupCrypto.hmacSha256(
            macKey,
            macInput(nameBytes, plaintext.size, nonce, ciphertext.size, ciphertext),
        )

        out.writeInt(nameBytes.size)
        out.write(nameBytes)
        out.writeInt(plaintext.size)
        out.write(nonce)
        out.writeInt(ciphertext.size)
        out.write(ciphertext)
        out.write(tag)
        frames++
    }

    private fun macInput(
        nameBytes: ByteArray,
        plaintextLength: Int,
        nonce: ByteArray,
        ciphertextLength: Int,
        ciphertext: ByteArray,
    ): ByteArray {
        val header = BytesBuilder(nameBytes.size + 8 + nonce.size + ciphertext.size)
        header.write(nameBytes)
        header.writeInt(plaintextLength)
        header.write(nonce)
        header.writeInt(ciphertextLength)
        header.write(ciphertext)
        return header.toByteArray()
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

/**
 * Reads a backup file frame by frame. The key is derived once, from the
 * header's salt and work factor, so a file written with a different work
 * factor still opens.
 */
internal class BackupArchiveReader(bytes: ByteArray, passphrase: String) {
    private val cipherKey: ByteArray
    private val macKey: ByteArray
    private val cursor = BytesCursor(bytes)

    init {
        try {
            val magic = cursor.readBytes(BackupFormat.MAGIC.length).decodeToString()
            if (magic != BackupFormat.MAGIC) {
                throw BackupFileException(BackupFileException.Reason.NOT_A_BACKUP)
            }
            val version = cursor.readByte()
            if (version > BackupFormat.VERSION.toInt()) {
                throw BackupFileException(BackupFileException.Reason.NEWER_FORMAT)
            }
            if (version < 1) throw BackupFileException(BackupFileException.Reason.NOT_A_BACKUP)
            val iterations = cursor.readInt()
            if (iterations < 1 || iterations > BackupFormat.MAX_ITERATIONS) {
                throw BackupFileException(BackupFileException.Reason.UNSUPPORTED_WORK_FACTOR)
            }
            val salt = cursor.readBytes(BackupFormat.SALT_BYTES)
            val masterKey = BackupCrypto.pbkdf2Sha256(
                passphrase,
                salt,
                iterations,
                BackupFormat.KEY_BYTES,
            )
            cipherKey = masterKey.copyOfRange(0, BackupFormat.CIPHER_KEY_BYTES)
            macKey = masterKey.copyOfRange(
                BackupFormat.CIPHER_KEY_BYTES,
                BackupFormat.CIPHER_KEY_BYTES + BackupFormat.MAC_KEY_BYTES,
            )
        } catch (e: BackupFileException) {
            throw e
        } catch (e: Exception) {
            throw BackupFileException(BackupFileException.Reason.NOT_A_BACKUP, e)
        }
    }

    private fun macInput(
        nameBytes: ByteArray,
        plaintextLength: Int,
        nonce: ByteArray,
        ciphertextLength: Int,
        ciphertext: ByteArray,
    ): ByteArray {
        val header = BytesBuilder(nameBytes.size + 8 + nonce.size + ciphertext.size)
        header.write(nameBytes)
        header.writeInt(plaintextLength)
        header.write(nonce)
        header.writeInt(ciphertextLength)
        header.write(ciphertext)
        return header.toByteArray()
    }

    /**
     * Walks every frame, handing [onFrame] the frame's name and plaintext.
     * Stop early by returning false. Returns the number of frames read.
     */
    fun readEach(onFrame: (name: String, plaintext: ByteArray) -> Boolean): Int {
        var frames = 0
        while (!cursor.atEnd) {
            val name: String
            val plaintext: ByteArray
            try {
                val nameBytes = cursor.readBytes(cursor.readInt())
                name = nameBytes.decodeToString()
                val plaintextLength = cursor.readInt()
                val nonce = cursor.readBytes(BackupFormat.NONCE_BYTES)
                val ciphertext = cursor.readBytes(cursor.readInt())
                val tag = cursor.readBytes(BackupFormat.MAC_BYTES)

                val expected = BackupCrypto.hmacSha256(
                    macKey,
                    macInput(nameBytes, plaintextLength, nonce, ciphertext.size, ciphertext),
                )
                if (!constantTimeEquals(expected, tag)) throw BackupPassphraseException()
                if (plaintextLength < 0 || plaintextLength > MAX_FRAME_PLAINTEXT_BYTES) {
                    throw BackupFileException(BackupFileException.Reason.BAD_FRAME)
                }

                val compressed = BackupCrypto.aesCtr(cipherKey, nonce, ciphertext)
                plaintext = BackupCrypto.inflate(compressed, plaintextLength)
                if (plaintext.size != plaintextLength) {
                    throw BackupFileException(BackupFileException.Reason.BAD_FRAME)
                }
            } catch (e: BackupPassphraseException) {
                throw e
            } catch (e: BackupFileException) {
                throw e
            } catch (e: Exception) {
                // A wrong passphrase and a damaged body look the same from
                // outside; anything past the header that won't come apart is
                // reported as the passphrase, which is what the person can fix.
                throw BackupPassphraseException()
            }
            frames++
            if (!onFrame(name, plaintext)) return frames
        }
        return frames
    }
}
