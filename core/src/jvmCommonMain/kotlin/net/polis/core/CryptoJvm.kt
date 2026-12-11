package net.polis.core

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA1Digest
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.generators.SCrypt
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAKeyPairGenerator
import org.bouncycastle.pqc.crypto.mldsa.MLDSAParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAPublicKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSASigner
import org.bouncycastle.crypto.params.ParametersWithRandom
import java.security.SecureRandom

actual fun nowMillis(): Long = System.currentTimeMillis()

actual fun deflateBytes(data: ByteArray): ByteArray {
    val d = java.util.zip.Deflater(java.util.zip.Deflater.BEST_COMPRESSION, true)
    try {
        d.setInput(data); d.finish()
        val out = java.io.ByteArrayOutputStream(data.size / 2 + 64)
        val buf = ByteArray(8192)
        while (!d.finished()) { val n = d.deflate(buf); out.write(buf, 0, n) }
        return out.toByteArray()
    } finally { d.end() }
}

actual fun inflateBytes(data: ByteArray, max: Int): ByteArray? {
    val inf = java.util.zip.Inflater(true)
    try {
        // Sin cabecera (nowrap), el Inflater necesita un byte de relleno al final.
        inf.setInput(data + byteArrayOf(0))
        val out = java.io.ByteArrayOutputStream(minOf(max, data.size * 3 + 64))
        val buf = ByteArray(8192)
        while (!inf.finished()) {
            val n = inf.inflate(buf)
            if (n == 0 && (inf.needsInput() || inf.needsDictionary())) return null
            out.write(buf, 0, n)
            if (out.size() > max) return null
        }
        return out.toByteArray()
    } catch (e: Exception) {
        return null
    } finally { inf.end() }
}

actual object Crypto {
    private val rng = SecureRandom()

    actual fun randomBytes(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    actual fun sha256(data: ByteArray): ByteArray {
        val d = SHA256Digest()
        d.update(data, 0, data.size)
        return ByteArray(32).also { d.doFinal(it, 0) }
    }

    actual fun sha1(data: ByteArray): ByteArray {
        val d = SHA1Digest()
        d.update(data, 0, data.size)
        return ByteArray(20).also { d.doFinal(it, 0) }
    }

    actual fun ed25519PublicOf(privateKey: ByteArray): ByteArray = Ed25519PrivateKeyParameters(privateKey, 0).generatePublicKey().encoded

    actual fun ed25519KeyPair(): KeyPair {
        val priv = Ed25519PrivateKeyParameters(rng)
        return KeyPair(priv.encoded, priv.generatePublicKey().encoded)
    }

    actual fun ed25519Sign(privateKey: ByteArray, message: ByteArray): ByteArray {
        val s = Ed25519Signer()
        s.init(true, Ed25519PrivateKeyParameters(privateKey, 0))
        s.update(message, 0, message.size)
        return s.generateSignature()
    }

    actual fun ed25519Verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean = try {
        if (publicKey.size != 32 || signature.size != 64) false else {
            val s = Ed25519Signer()
            s.init(false, Ed25519PublicKeyParameters(publicKey, 0))
            s.update(message, 0, message.size)
            s.verifySignature(signature)
        }
    } catch (_: Exception) {
        false
    }

    actual fun x25519KeyPair(): KeyPair {
        val priv = X25519PrivateKeyParameters(rng)
        return KeyPair(priv.encoded, priv.generatePublicKey().encoded)
    }

    actual fun x25519(privateKey: ByteArray, publicKey: ByteArray): ByteArray {
        val a = X25519Agreement()
        a.init(X25519PrivateKeyParameters(privateKey, 0))
        return ByteArray(32).also { a.calculateAgreement(X25519PublicKeyParameters(publicKey, 0), it, 0) }
    }

    actual fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val g = HKDFBytesGenerator(SHA256Digest())
        g.init(HKDFParameters(ikm, salt, info))
        return ByteArray(length).also { g.generateBytes(it, 0, length) }
    }

    actual fun aeadEncrypt(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val c = ChaCha20Poly1305()
        c.init(true, AEADParameters(KeyParameter(key), 128, nonce, aad))
        val out = ByteArray(c.getOutputSize(plaintext.size))
        var len = c.processBytes(plaintext, 0, plaintext.size, out, 0)
        len += c.doFinal(out, len)
        return if (len == out.size) out else out.copyOf(len)
    }

    actual fun aeadDecrypt(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray? = try {
        val c = ChaCha20Poly1305()
        c.init(false, AEADParameters(KeyParameter(key), 128, nonce, aad))
        val out = ByteArray(c.getOutputSize(ciphertext.size))
        var len = c.processBytes(ciphertext, 0, ciphertext.size, out, 0)
        len += c.doFinal(out, len)
        if (len == out.size) out else out.copyOf(len)
    } catch (_: InvalidCipherTextException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IllegalStateException) {
        null
    }

    actual fun scrypt(password: ByteArray, salt: ByteArray, n: Int, r: Int, p: Int, length: Int): ByteArray =
        SCrypt.generate(password, salt, n, r, p, length)

    private val kemParams = MLKEMParameters.ml_kem_768

    actual fun mlkemKeyPair(): KeyPair {
        val gen = MLKEMKeyPairGenerator()
        gen.init(MLKEMKeyGenerationParameters(rng, kemParams))
        val kp = gen.generateKeyPair()
        return KeyPair((kp.private as MLKEMPrivateKeyParameters).encoded, (kp.public as MLKEMPublicKeyParameters).encoded)
    }

    actual fun mlkemEncapsulate(publicKey: ByteArray): KemResult {
        val enc = MLKEMGenerator(rng).generateEncapsulated(MLKEMPublicKeyParameters(kemParams, publicKey))
        return KemResult(enc.encapsulation, enc.secret)
    }

    actual fun mlkemDecapsulate(privateKey: ByteArray, ciphertext: ByteArray): ByteArray? = try {
        MLKEMExtractor(MLKEMPrivateKeyParameters(kemParams, privateKey)).extractSecret(ciphertext)
    } catch (_: Exception) {
        null
    }

    private val dsaParams = MLDSAParameters.ml_dsa_44

    actual fun mldsaKeyPair(): KeyPair {
        val gen = MLDSAKeyPairGenerator()
        gen.init(MLDSAKeyGenerationParameters(rng, dsaParams))
        val kp = gen.generateKeyPair()
        return KeyPair((kp.private as MLDSAPrivateKeyParameters).encoded, (kp.public as MLDSAPublicKeyParameters).encoded)
    }

    actual fun mldsaSign(privateKey: ByteArray, message: ByteArray): ByteArray {
        val s = MLDSASigner()
        s.init(true, ParametersWithRandom(MLDSAPrivateKeyParameters(dsaParams, privateKey), rng))
        s.update(message, 0, message.size)
        return s.generateSignature()
    }

    actual fun mldsaVerify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean = try {
        val s = MLDSASigner()
        s.init(false, MLDSAPublicKeyParameters(dsaParams, publicKey))
        s.update(message, 0, message.size)
        s.verifySignature(signature)
    } catch (_: Exception) {
        false
    }
}
