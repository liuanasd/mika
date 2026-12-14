package com.wangzan101.mika.core.hotupdate

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Pure-Kotlin RFC 8032 Ed25519 signing and verification using [BigInteger] and SHA-512.
 *
 * Works identically across JDK 17 and Android API 29-36 (no reliance on AndroidKeyStore
 * or Conscrypt Ed25519 JCA providers, which are unavailable on many Android builds).
 */
object Ed25519Pure {
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))
    private val D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val I: BigInteger = BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
    private val TWO = BigInteger.valueOf(2)
    private val THREE = BigInteger.valueOf(3)
    private val FOUR = BigInteger.valueOf(4)
    private val FIVE = BigInteger.valueOf(5)
    private val EIGHT = BigInteger.valueOf(8)
    private val EXP_SQRT = P.add(THREE).shiftRight(3)

    // Base point B = (Bx, By) in extended twisted Edwards coordinates (X, Y, Z, T)
    private val B: ExtPoint = run {
        val by = FOUR.multiply(FIVE.modInverse(P)).mod(P)
        val bx = recoverX(by, false)!!
        ExtPoint(bx, by, BigInteger.ONE, bx.multiply(by).mod(P))
    }

    private data class ExtPoint(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    data class KeyPairBytes(val seed: ByteArray, val publicKey: ByteArray)

    fun generateKeyPair(): KeyPairBytes {
        val seed = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return KeyPairBytes(seed, publicKeyFromSeed(seed))
    }

    fun publicKeyFromSeed(seed: ByteArray): ByteArray {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
        val h = sha512(seed)
        val a = clampScalar(h.copyOfRange(0, 32))
        return encodePoint(scalarMult(B, a))
    }

    fun sign(message: ByteArray, seed: ByteArray): ByteArray {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
        val h = sha512(seed)
        val a = clampScalar(h.copyOfRange(0, 32))
        val prefix = h.copyOfRange(32, 64)
        val pub = encodePoint(scalarMult(B, a))

        val r = fromLittleEndian(sha512(prefix + message)).mod(L)
        val rEnc = encodePoint(scalarMult(B, r))
        val k = fromLittleEndian(sha512(rEnc + pub + message)).mod(L)
        val s = r.add(k.multiply(a)).mod(L)
        return rEnc + toLittleEndian32(s)
    }

    /** A release pin must be canonical, non-identity and in the prime-order subgroup. */
    fun isValidPublicKey(key: ByteArray): Boolean {
        val point = decodePoint(key) ?: return false
        val identity = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
        return !pointsEqual(point, identity) && pointsEqual(scalarMult(point, L), identity)
    }

    fun verify(message: ByteArray, signature: ByteArray, publicKey: ByteArray): Boolean {
        if (signature.size != 64 || !isValidPublicKey(publicKey)) return false
        val aPoint = decodePoint(publicKey) ?: return false
        val rEnc = signature.copyOfRange(0, 32)
        val rPoint = decodePoint(rEnc) ?: return false
        val s = fromLittleEndian(signature.copyOfRange(32, 64))
        if (s.signum() < 0 || s >= L) return false

        val k = fromLittleEndian(sha512(rEnc + publicKey + message)).mod(L)
        val lhs = scalarMult(B, s)
        val rhs = add(rPoint, scalarMult(aPoint, k))
        return pointsEqual(lhs, rhs)
    }

    fun decodeRawPublicKey(b64: String): ByteArray {
        val raw = Base64.getDecoder().decode(b64.trim())
        // Support both raw 32-byte keys and 44-byte X.509 SPKI-wrapped Ed25519 public keys.
        return when (raw.size) {
            32 -> raw
            44 -> {
                val header = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)
                require(raw.copyOfRange(0, header.size).contentEquals(header)) { "Not Ed25519 SPKI" }
                raw.copyOfRange(header.size, raw.size)
            }
            else -> throw IllegalArgumentException("Invalid Ed25519 public key length: ${raw.size}")
        }
    }

    private fun sha512(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(data)

    private fun clampScalar(bytes: ByteArray): BigInteger {
        val b = bytes.copyOf()
        b[0] = (b[0].toInt() and 248).toByte()
        b[31] = ((b[31].toInt() and 63) or 64).toByte()
        return fromLittleEndian(b)
    }

    private fun fromLittleEndian(bytes: ByteArray): BigInteger {
        val be = ByteArray(bytes.size)
        for (i in bytes.indices) be[bytes.size - 1 - i] = bytes[i]
        return BigInteger(1, be)
    }

    private fun toLittleEndian32(v: BigInteger): ByteArray {
        val be = v.toByteArray()
        val out = ByteArray(32)
        var dst = 0
        var src = be.size - 1
        while (src >= 0 && dst < 32) {
            out[dst++] = be[src--]
        }
        return out
    }

    private fun recoverX(y: BigInteger, sign: Boolean): BigInteger? {
        if (y >= P) return null
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        val x2 = u.multiply(v.modInverse(P)).mod(P)
        if (x2 == BigInteger.ZERO) return if (sign) null else BigInteger.ZERO
        var x = x2.modPow(EXP_SQRT, P)
        if (x.multiply(x).subtract(x2).mod(P) != BigInteger.ZERO) {
            x = x.multiply(I).mod(P)
        }
        if (x.multiply(x).subtract(x2).mod(P) != BigInteger.ZERO) return null
        if (x.testBit(0) != sign) x = P.subtract(x)
        return x
    }

    private fun encodePoint(pt: ExtPoint): ByteArray {
        val zInv = pt.z.modInverse(P)
        val x = pt.x.multiply(zInv).mod(P)
        val y = pt.y.multiply(zInv).mod(P)
        val out = toLittleEndian32(y)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    private fun decodePoint(enc: ByteArray): ExtPoint? {
        if (enc.size != 32) return null
        val copy = enc.copyOf()
        val sign = (copy[31].toInt() and 0x80) != 0
        copy[31] = (copy[31].toInt() and 0x7F).toByte()
        val y = fromLittleEndian(copy)
        val x = recoverX(y, sign) ?: return null
        return ExtPoint(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    private fun add(p1: ExtPoint, p2: ExtPoint): ExtPoint {
        val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
        val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
        val c = TWO.multiply(p1.t).multiply(p2.t).multiply(D).mod(P)
        val d = TWO.multiply(p1.z).multiply(p2.z).mod(P)
        val e = b.subtract(a).mod(P)
        val f = d.subtract(c).mod(P)
        val g = d.add(c).mod(P)
        val h = b.add(a).mod(P)
        return ExtPoint(
            e.multiply(f).mod(P),
            g.multiply(h).mod(P),
            f.multiply(g).mod(P),
            e.multiply(h).mod(P),
        )
    }

    private fun scalarMult(pt: ExtPoint, scalar: BigInteger): ExtPoint {
        var result = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
        var addend = pt
        var k = scalar
        while (k.signum() > 0) {
            if (k.testBit(0)) result = add(result, addend)
            addend = add(addend, addend)
            k = k.shiftRight(1)
        }
        return result
    }

    private fun pointsEqual(p1: ExtPoint, p2: ExtPoint): Boolean {
        val xEq = p1.x.multiply(p2.z).subtract(p2.x.multiply(p1.z)).mod(P) == BigInteger.ZERO
        val yEq = p1.y.multiply(p2.z).subtract(p2.y.multiply(p1.z)).mod(P) == BigInteger.ZERO
        return xEq && yEq
    }
}
