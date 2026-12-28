package com.mytv.player

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.multidex.MultiDex
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.TlsVersion
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class ShellApp : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        MultiDex.install(this)
    }

    override fun onCreate() {
        super.onCreate()
        I18n.init(this)
    }
}

/**
 * Android 4.4.2 (API 19) TLS 1.2 兼容与证书辅助工具：
 * - Android 5.0+ 对公网 TMDB 维持系统默认校验；对 WebDAV 允许自签名 HTTPS
 * - Android 4.4.x 强制在每个 SSLSocket 上启用 TLSv1.2，并绕过已过期的系统内置根证书库
 */
object Tls12Compat {

    fun configureOkHttp(builder: OkHttpClient.Builder, trustAllCerts: Boolean): OkHttpClient.Builder {
        val isPreLollipop = Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP
        val needCustomTrust = trustAllCerts || isPreLollipop

        if (needCustomTrust) {
            try {
                val trustAll = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }
                val sc = SSLContext.getInstance(if (isPreLollipop) "TLSv1.2" else "TLS")
                sc.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
                val factory: SSLSocketFactory = if (isPreLollipop) {
                    Tls12SocketFactory(sc.socketFactory)
                } else {
                    sc.socketFactory
                }
                builder.sslSocketFactory(factory, trustAll)
                builder.hostnameVerifier { _, _ -> true }
            } catch (_: Exception) {
            }
        }

        if (isPreLollipop) {
            val cs = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                .tlsVersions(TlsVersion.TLS_1_2, TlsVersion.TLS_1_1, TlsVersion.TLS_1_0)
                .build()
            builder.connectionSpecs(listOf(cs, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
        }
        return builder
    }

    private class Tls12SocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        private val protocols = arrayOf("TLSv1.2", "TLSv1.1", "TLSv1")

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            patch(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            patch(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            patch(delegate.createSocket(address, port, localAddress, localPort))

        private fun patch(socket: Socket): Socket {
            if (socket is SSLSocket) {
                try {
                    val supported = socket.supportedProtocols.toSet()
                    val enabled = protocols.filter { it in supported }.toTypedArray()
                    if (enabled.isNotEmpty()) {
                        socket.enabledProtocols = enabled
                    }
                } catch (_: Exception) {
                }
            }
            return socket
        }
    }
}
