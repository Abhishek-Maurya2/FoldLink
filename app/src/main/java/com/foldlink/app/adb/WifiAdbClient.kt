package com.foldlink.app.adb

import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.AdbStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.concurrent.TimeUnit

/**
 * Wi-Fi ADB transport backed by libadb-android.
 * Supports Android 11–17 Wireless Debugging (TLSv1.3 + SPAKE2 6-digit pairing)
 * as well as classic TCP/IP ADB (e.g. port 5555).
 */
class WifiAdbClient private constructor(
    private val manager: FoldLinkWifiManager,
    override val endpointLabel: String,
    override val transportType: AdbTransportType
) : AdbClient {

    private class FoldLinkWifiManager(
        private val keyManager: AdbKeyManager
    ) : AbsAdbConnectionManager() {
        init {
            setApi(Build.VERSION.SDK_INT.coerceAtLeast(30))
            setTimeout(12, TimeUnit.SECONDS)
        }

        override fun getPrivateKey(): PrivateKey = keyManager.getPrivateKey()
        override fun getCertificate(): Certificate = keyManager.getCertificate()
        override fun getDeviceName(): String = keyManager.deviceName
    }

    private class StreamChannel(private val stream: AdbStream) : AdbChannel {
        override val inputStream: InputStream = stream.openInputStream()
        override val outputStream: OutputStream = stream.openOutputStream()
        override val isClosed: Boolean
            get() = stream.isClosed

        override fun close() {
            try {
                stream.close()
            } catch (_: Exception) {
            }
        }
    }

    override val isConnected: Boolean
        get() = manager.isConnected

    @Throws(IOException::class)
    override fun openStream(service: String): AdbChannel {
        return try {
            val stream = manager.openStream(service)
            StreamChannel(stream)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Interrupted opening ADB stream $service", e)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Failed to open ADB stream $service: ${e.message}", e)
        }
    }

    override fun close() {
        try {
            manager.disconnect()
        } catch (_: Exception) {
        }
        try {
            manager.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        @Throws(Exception::class)
        fun pair(
            keyManager: AdbKeyManager,
            host: String,
            port: Int,
            pairingCode: String
        ): Boolean {
            keyManager.ensureLoaded()
            val manager = FoldLinkWifiManager(keyManager)
            return try {
                manager.pair(host.trim(), port, pairingCode.trim())
            } finally {
                try {
                    manager.close()
                } catch (_: Exception) {
                }
            }
        }

        @Throws(IOException::class, AdbPairingRequiredException::class)
        fun connect(
            keyManager: AdbKeyManager,
            host: String,
            port: Int,
            onManagerCreated: ((AutoCloseable) -> Unit)? = null
        ): WifiAdbClient {
            keyManager.ensureLoaded()
            val cleanHost = host.trim()
            val manager = FoldLinkWifiManager(keyManager)
            onManagerCreated?.invoke(AutoCloseable {
                try {
                    manager.disconnect()
                } catch (_: Exception) {
                }
                try {
                    manager.close()
                } catch (_: Exception) {
                }
            })
            try {
                val ok = manager.connect(cleanHost, port)
                if (!ok) {
                    manager.close()
                    throw IOException("No se pudo establecer conexión ADB con $cleanHost:$port")
                }
                val transport = if (port == 5555) AdbTransportType.WIFI_TCP else AdbTransportType.WIFI_TLS
                return WifiAdbClient(manager, "$cleanHost:$port", transport)
            } catch (e: AdbPairingRequiredException) {
                try {
                    manager.close()
                } catch (_: Exception) {
                }
                throw e
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                try {
                    manager.close()
                } catch (_: Exception) {
                }
                throw IOException("Conexión interrumpida", e)
            } catch (e: Exception) {
                try {
                    manager.close()
                } catch (_: Exception) {
                }
                if (e is IOException) throw e
                throw IOException("Error conectando por Wi-Fi a $cleanHost:$port: ${e.message}", e)
            }
        }
    }
}
