package com.parachord.shared.backup

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreCrypto.CCCryptorCreateWithMode
import platform.CoreCrypto.CCCryptorRelease
import platform.CoreCrypto.CCCryptorUpdate
import platform.CoreCrypto.CCHmac
import platform.CoreCrypto.CCKeyDerivationPBKDF
import platform.CoreCrypto.CCRandomGenerateBytes
import platform.CoreCrypto.CCCryptorRefVar
import platform.CoreCrypto.ccNoPadding
import platform.CoreCrypto.kCCAlgorithmAES
import platform.CoreCrypto.kCCHmacAlgSHA256
import platform.CoreCrypto.kCCEncrypt
import platform.CoreCrypto.kCCModeCTR
import platform.CoreCrypto.kCCModeOptionCTR_BE
import platform.CoreCrypto.kCCPBKDF2
import platform.CoreCrypto.kCCPRFHmacAlgSHA256
import platform.CoreCrypto.kCCSuccess
import platform.zlib.Z_OK
import platform.zlib.compress2
import platform.zlib.compressBound
import platform.zlib.uncompress2

/**
 * iOS primitives for [BackupFormat]: CommonCrypto + zlib.
 *
 * CommonCrypto as bridged into Kotlin/Native exposes AES in CTR mode but not
 * GCM, so the file's construction is encrypt-then-MAC (AES-256-CTR, then
 * HMAC-SHA256 over the frame name, nonce and ciphertext) — the same shape TLS
 * and SSH use. zlib's own `compress2`/`uncompress2` keep the payload
 * byte-compatible with Android's `Deflater`/`Inflater` (RFC 1950);
 * Foundation's `NSData` compression deliberately isn't used, since Apple's
 * "zlib" there is a bare DEFLATE stream.
 */
@OptIn(ExperimentalForeignApi::class)
internal actual object BackupCrypto {

    actual fun randomBytes(count: Int): ByteArray {
        val bytes = ByteArray(count)
        bytes.usePinned { pinned ->
            val status = CCRandomGenerateBytes(pinned.addressOf(0), count.toULong())
            check(status == kCCSuccess) { "CCRandomGenerateBytes failed ($status)" }
        }
        return bytes
    }

    actual fun pbkdf2Sha256(
        passphrase: String,
        salt: ByteArray,
        iterations: Int,
        keyLength: Int,
    ): ByteArray {
        val out = ByteArray(keyLength)
        val passwordBytes = passphrase.encodeToByteArray().size
        salt.usePinned { saltPinned ->
            out.usePinned { outPinned ->
                // `const char *password` bridges as a Kotlin String (UTF-8).
                val status = CCKeyDerivationPBKDF(
                    algorithm = kCCPBKDF2,
                    password = passphrase,
                    passwordLen = passwordBytes.toULong(),
                    salt = saltPinned.addressOf(0).reinterpret(),
                    saltLen = salt.size.toULong(),
                    prf = kCCPRFHmacAlgSHA256,
                    rounds = iterations.toUInt(),
                    derivedKey = outPinned.addressOf(0).reinterpret(),
                    derivedKeyLen = keyLength.toULong(),
                )
                check(status == kCCSuccess) { "PBKDF2 failed ($status)" }
            }
        }
        return out
    }

    actual fun deflate(data: ByteArray): ByteArray {
        val bound = compressBound(data.size.toULong()).toInt().coerceAtLeast(64)
        val out = ByteArray(bound)
        memScoped {
            val outLength = alloc<ULongVar>()
            outLength.value = bound.toULong()
            data.usePinned { dataPinned ->
                out.usePinned { outPinned ->
                    val status = compress2(
                        dest = outPinned.addressOf(0).reinterpret(),
                        destLen = outLength.ptr,
                        source = if (data.isEmpty()) null else dataPinned.addressOf(0).reinterpret(),
                        sourceLen = data.size.toULong(),
                        level = 9,
                    )
                    check(status == Z_OK) { "zlib compress2 failed ($status)" }
                }
            }
            return out.copyOf(outLength.value.toInt())
        }
    }

    actual fun inflate(data: ByteArray, plainSize: Int): ByteArray {
        if (plainSize == 0) return ByteArray(0)
        val out = ByteArray(plainSize)
        memScoped {
            val outLength = alloc<ULongVar>()
            outLength.value = plainSize.toULong()
            val sourceLength = alloc<ULongVar>()
            sourceLength.value = data.size.toULong()
            data.usePinned { dataPinned ->
                out.usePinned { outPinned ->
                    val status = uncompress2(
                        dest = outPinned.addressOf(0).reinterpret(),
                        destLen = outLength.ptr,
                        source = if (data.isEmpty()) null else dataPinned.addressOf(0).reinterpret(),
                        sourceLen = sourceLength.ptr,
                    )
                    check(status == Z_OK) { "zlib uncompress2 failed ($status)" }
                }
            }
            return out.copyOf(outLength.value.toInt())
        }
    }

    actual fun aesCtr(key: ByteArray, nonce: ByteArray, data: ByteArray): ByteArray {
        if (data.isEmpty()) return ByteArray(0)
        val out = ByteArray(data.size)
        memScoped {
            val cryptor = alloc<CCCryptorRefVar>()
            key.usePinned { keyPinned ->
                nonce.usePinned { noncePinned ->
                    val status = CCCryptorCreateWithMode(
                        op = kCCEncrypt,
                        mode = kCCModeCTR,
                        alg = kCCAlgorithmAES,
                        padding = ccNoPadding,
                        iv = noncePinned.addressOf(0),
                        key = keyPinned.addressOf(0),
                        keyLength = key.size.toULong(),
                        tweak = null,
                        tweakLength = 0uL,
                        numRounds = 0,
                        options = kCCModeOptionCTR_BE,
                        cryptorRef = cryptor.ptr,
                    )
                    check(status == kCCSuccess) { "CCCryptorCreateWithMode failed ($status)" }
                }
            }
            try {
                val moved = alloc<ULongVar>()
                data.usePinned { dataPinned ->
                    out.usePinned { outPinned ->
                        val status = CCCryptorUpdate(
                            cryptorRef = cryptor.value,
                            dataIn = dataPinned.addressOf(0),
                            dataInLength = data.size.toULong(),
                            dataOut = outPinned.addressOf(0),
                            dataOutAvailable = out.size.toULong(),
                            dataOutMoved = moved.ptr,
                        )
                        check(status == kCCSuccess) { "CCCryptorUpdate failed ($status)" }
                    }
                }
                check(moved.value.toInt() == data.size) { "CTR produced a different length" }
            } finally {
                CCCryptorRelease(cryptor.value)
            }
        }
        return out
    }

    actual fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val out = ByteArray(32)
        key.usePinned { keyPinned ->
            data.usePinned { dataPinned ->
                out.usePinned { outPinned ->
                    CCHmac(
                        algorithm = kCCHmacAlgSHA256,
                        key = keyPinned.addressOf(0),
                        keyLength = key.size.toULong(),
                        data = if (data.isEmpty()) null else dataPinned.addressOf(0),
                        dataLength = data.size.toULong(),
                        macOut = outPinned.addressOf(0),
                    )
                }
            }
        }
        return out
    }
}
