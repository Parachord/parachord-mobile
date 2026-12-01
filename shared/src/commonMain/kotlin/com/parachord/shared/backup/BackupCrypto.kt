package com.parachord.shared.backup

/**
 * The few platform primitives a backup needs. Everything that decides *what*
 * is written — the frame layout, the salt and nonce sizes, the passphrase
 * rules, what's in the file — lives in common code ([BackupFormat],
 * [BackupArchive]); only the primitives themselves are platform calls.
 *
 * - **Android** (`androidMain`): `javax.crypto` / `java.util.zip`.
 * - **iOS** (`iosMain`): CommonCrypto (`CCKeyDerivationPBKDF`,
 *   `CCCryptorCreateWithMode` in CTR mode, `CCHmac`, `CCRandomGenerateBytes`)
 *   and zlib (`platform.zlib`). CommonCrypto as bridged into Kotlin/Native has
 *   no GCM, which is why the construction is encrypt-then-MAC over AES-CTR —
 *   the same shape TLS 1.2 and SSH use.
 */
internal expect object BackupCrypto {
    /** A cryptographically secure random byte array. */
    fun randomBytes(count: Int): ByteArray

    /** PBKDF2-HMAC-SHA256. */
    fun pbkdf2Sha256(passphrase: String, salt: ByteArray, iterations: Int, keyLength: Int): ByteArray

    /** zlib deflate (RFC 1950), as `java.util.zip.Deflater` writes it. */
    fun deflate(data: ByteArray): ByteArray

    /**
     * zlib inflate (RFC 1950). [plainSize] is the length the file records for
     * this frame, which is also the check that the frame came apart correctly.
     * Throws on anything that isn't a zlib stream of that size.
     */
    fun inflate(data: ByteArray, plainSize: Int): ByteArray

    /** AES-CTR. `key` is 32 bytes, `nonce` is the 16-byte initial counter block. */
    fun aesCtr(key: ByteArray, nonce: ByteArray, data: ByteArray): ByteArray

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray
}

/**
 * HMAC comparison whose running time doesn't depend on where the two differ.
 * A frame's tag is attacker-supplied data; a byte-at-a-time early return would
 * let someone forge a tag offline.
 */
internal fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
    if (a.size != b.size) return false
    var diff = 0
    for (i in a.indices) {
        diff = diff or (a[i].toInt() xor b[i].toInt())
    }
    return diff == 0
}
