package com.remotephone

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.security.auth.x500.X500Principal

/**
 * The phone's TLS identity: a keystore-held key with a self-signed certificate, made once and
 * kept until the app's data is cleared, unless the owner imported a certificate of their own.
 * Desktops pin its fingerprint the first time they connect.
 */
object Tls {
    private const val ALIAS = "remotephone-tls"

    private class Custom(val key: PrivateKey, val chain: Array<Certificate>)

    // Outside the backed-up folders, so the private key never leaves the phone
    private fun customFile(ctx: Context) = File(ctx.noBackupFilesDir, "tls-custom")

    // The key as PKCS#8, then the chain, leaf first, each block with its length in front. Not PKCS#12:
    // Android takes about two seconds to open one it wrote, and Settings reads this on the main thread
    private fun write(file: File, key: ByteArray, chain: Array<Certificate>) = DataOutputStream(file.outputStream()).use { out ->
        out.writeInt(key.size)
        out.write(key)
        out.writeInt(chain.size)
        chain.forEach { out.writeInt(it.encoded.size); out.write(it.encoded) }
    }

    private fun read(file: File): Custom = DataInputStream(file.inputStream().buffered()).use { input ->
        fun block() = ByteArray(input.readInt()).also { input.readFully(it) }
        val key = block()
        val x509 = CertificateFactory.getInstance("X.509")
        val chain = Array<Certificate>(input.readInt()) { x509.generateCertificate(block().inputStream()) }
        Custom(KeyFactory.getInstance(chain[0].publicKey.algorithm).generatePrivate(PKCS8EncodedKeySpec(key)), chain)
    }

    private fun custom(ctx: Context): Custom? =
        customFile(ctx).takeIf { it.exists() }?.let { runCatching { read(it) }.getOrNull() }

    private fun builtIn(): KeyStore {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(ALIAS)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                        // TLS hashes the handshake itself and hands the keystore a raw digest to sign,
                        // so DIGEST_NONE must be allowed or every handshake fails with "Incompatible digest"
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                            KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                        .setCertificateSubject(X500Principal("CN=RemotePhone"))
                        .setCertificateNotAfter(Date(System.currentTimeMillis() + 50L * 365 * 24 * 3600 * 1000))
                        .build()
                )
            }.generateKeyPair()
        }
        return ks
    }

    fun serverContext(ctx: Context): SSLContext {
        val custom = custom(ctx)
        // Held in memory only, because a KeyManagerFactory takes nothing but a KeyStore
        val store = if (custom == null) builtIn() else KeyStore.getInstance("PKCS12").apply {
            load(null)
            setKeyEntry(ALIAS, custom.key, null, custom.chain)
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, null) }
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    }

    /** SHA-256 of the certificate as uppercase hex; clients bind their authentication to it. */
    fun fingerprintHex(ctx: Context): String =
        MessageDigest.getInstance("SHA-256").digest((custom(ctx)?.chain?.get(0) ?: builtIn().getCertificate(ALIAS)).encoded)
            .joinToString("") { "%02X".format(it) }

    /** The imported certificate, or null while the built-in one is served. */
    fun customCertificate(ctx: Context): X509Certificate? = custom(ctx)?.chain?.get(0) as? X509Certificate

    /**
     * Serves the key and certificate chain of a PKCS#12 file from the next mirroring start on.
     * Throws when the password is wrong, the file holds no private key or the certificate is not valid today.
     */
    fun import(ctx: Context, p12: InputStream, password: CharArray) {
        val source = KeyStore.getInstance("PKCS12").apply { load(p12, password) }
        val alias = source.aliases().asSequence().firstOrNull { source.isKeyEntry(it) }
            ?: throw KeyStoreException("no private key")
        val chain = source.getCertificateChain(alias) ?: throw KeyStoreException("no certificate")
        (chain[0] as X509Certificate).checkValidity()
        // Written beside the target and renamed, so a failed write cannot leave half a file to serve
        val tmp = File(customFile(ctx).path + ".tmp")
        try {
            write(tmp, source.getKey(alias, password).encoded, chain)
            read(tmp)  // a key this phone cannot load back must fail here, not when mirroring starts
            if (!tmp.renameTo(customFile(ctx))) throw KeyStoreException("could not save")
        } finally {
            tmp.delete()  // gone already after a rename; a failed save must not leave the key behind
        }
    }

    fun removeCustom(ctx: Context) {
        customFile(ctx).delete()
    }
}
