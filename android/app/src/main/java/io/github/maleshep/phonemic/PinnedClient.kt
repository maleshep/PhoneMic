package io.github.maleshep.phonemic

import android.annotation.SuppressLint
import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * A client that trusts exactly one server: the one holding the private key whose
 * fingerprint was in the QR code. The TLS handshake proves the server has that key,
 * so the certificate's name and issuer don't matter.
 */
@SuppressLint("CustomX509TrustManager")
fun pinnedClient(fingerprint: String): OkHttpClient {
    val trust = object : X509TrustManager {
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val key = chain?.firstOrNull()?.publicKey?.encoded ?: throw CertificateException("No certificate")
            val actual = MessageDigest.getInstance("SHA-256").digest(key).joinToString("") { "%02x".format(it) }
            if (actual != fingerprint) throw CertificateException("This is not the paired PC")
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("Not used")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    return OkHttpClient.Builder()
        .sslSocketFactory(tls.socketFactory, trust)
        .hostnameVerifier { _, _ -> true } // identity is checked by the pin above
        .connectTimeout(5, TimeUnit.SECONDS)
        .pingInterval(10, TimeUnit.SECONDS)
        .build()
}
