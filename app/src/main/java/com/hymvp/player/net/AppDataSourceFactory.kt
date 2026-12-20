package com.hymvp.player.net

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener

/**
 * Routes smb:// through [SmbDataSource], authenticated Jellyfin HTTP(S)
 * streams through a header-bearing [DefaultHttpDataSource], and everything
 * else (file, content, anonymous http/https, HLS/DASH segments) through
 * Media3's DefaultDataSource.
 */
@UnstableApi
class AppDataSourceFactory(
    context: Context,
    private val headerProvider: (Uri) -> Map<String, String> = { emptyMap() },
) : DataSource.Factory {
    private val defaultFactory = DefaultDataSource.Factory(context.applicationContext)

    override fun createDataSource(): DataSource = object : DataSource {
        private val smb = SmbDataSource()
        private var normal: DataSource? = null
        private var authedHttp: DataSource? = null
        private var authedUri: Uri? = null
        private var authedHeaders: Map<String, String>? = null
        private var transferListener: TransferListener? = null
        private var delegate: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            this.transferListener = transferListener
            smb.addTransferListener(transferListener)
            normal?.addTransferListener(transferListener)
            authedHttp?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val uri = dataSpec.uri
            val scheme = uri.scheme?.lowercase()
            val d: DataSource = when {
                scheme == "smb" -> smb
                (scheme == "http" || scheme == "https") && headerProvider(uri).isNotEmpty() -> {
                    val headers = headerProvider(uri)
                    val existing = authedHttp
                    if (existing != null && authedUri == uri && authedHeaders == headers) {
                        existing
                    } else {
                        try { authedHttp?.close() } catch (_: Throwable) {}
                        val created = DefaultHttpDataSource.Factory()
                            .setDefaultRequestProperties(headers)
                            .setConnectTimeoutMs(12_000)
                            .setReadTimeoutMs(25_000)
                            .setAllowCrossProtocolRedirects(false)
                            .createDataSource()
                        transferListener?.let { created.addTransferListener(it) }
                        authedHttp = created
                        authedUri = uri
                        authedHeaders = headers
                        created
                    }
                }
                else -> {
                    val n = normal ?: defaultFactory.createDataSource().also {
                        transferListener?.let { listener -> it.addTransferListener(listener) }
                        normal = it
                    }
                    n
                }
            }
            delegate = d
            return d.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            return delegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        }

        override fun getUri(): Uri? = delegate?.uri

        override fun close() {
            try {
                smb.close()
            } catch (_: Throwable) {
            }
            try {
                authedHttp?.close()
            } catch (_: Throwable) {
            }
            authedUri = null
            authedHeaders = null
            try {
                normal?.close()
            } catch (_: Throwable) {
            }
            delegate = null
        }
    }
}