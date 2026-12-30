package com.ailamp.app

import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

internal object VpnServerCertificate {
    fun fingerprint(host: String, port: Int): String {
        // This connection only reads the certificate. SoftEther verifies the
        // approved fingerprint independently before sending any credentials.
        var observed: X509Certificate? = null
        val inspectCertificate = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw CertificateException("Client certificates are not expected")
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                observed = chain.firstOrNull()
                throw CertificateException("VPN certificate inspection only")
            }
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf(inspectCertificate), null)
        return Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), 8_000)
            val tls = context.socketFactory.createSocket(socket, host, port, true) as SSLSocket
            tls.use {
                it.soTimeout = 8_000
                it.enabledProtocols = arrayOf("TLSv1.2")
                try {
                    it.startHandshake()
                    error("TLS inspection unexpectedly completed a handshake")
                } catch (error: java.io.IOException) {
                    // Android TLS providers can report a rejected certificate
                    // as a general SSLException or IOException.
                    if (observed == null) throw error
                }
                MessageDigest.getInstance("SHA-256")
                    .digest(checkNotNull(observed).encoded)
                    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
            }
        }
    }

    fun display(fingerprint: String): String = fingerprint.chunked(2).joinToString(":").uppercase()
}
