package de.myiptv.tv.ui

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import de.myiptv.tv.data.Nas
import jcifs.smb.SmbRandomAccessFile
import java.io.IOException

/**
 * Leitet „file:///~nas/…“-Adressen (Downloads auf dem NAS, siehe [Nas]) auf die SMB-Freigabe um, alles andere
 * geht unverändert an [upstream]. Spulen = Lesestelle versetzen; gelesen wird in großen Stücken
 * ([CHUNK]), weil jede SMB-Leseanfrage eine Netz-Rundreise kostet.
 */
@UnstableApi
class NasDataSource(private val upstream: DataSource, nasListener: TransferListener? = null) : DataSource {
    /** [nasListener] zählt nur das NAS-Lesen (Rate „Mbit/s“ im Player) – der Internet-Zugang hat seinen eigenen */
    private val smb = SmbSource().apply { nasListener?.let { addTransferListener(it) } }
    private var current: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
        smb.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val src = if (dataSpec.uri.scheme == "file" && Nas.isNasPath(dataSpec.uri.path)) smb else upstream
        current = src
        return src.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        current?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

    override fun getUri(): Uri? = current?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = current?.responseHeaders ?: emptyMap()

    override fun close() {
        val c = current
        current = null
        c?.close()
    }

    private class SmbSource : BaseDataSource(true) {
        private var file: SmbRandomAccessFile? = null
        private var smbFile: jcifs.smb.SmbFile? = null
        private var uri: Uri? = null
        private var remaining = 0L
        private val chunk = ByteArray(CHUNK)
        private var chunkLen = 0
        private var chunkPos = 0
        private var opened = false

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            transferInitializing(dataSpec)
            val name = dataSpec.uri.path!!.removePrefix(Nas.PREFIX)
            try {
                val sf = Nas.smbFile(name)
                smbFile = sf
                val raf = SmbRandomAccessFile(sf, "r")
                file = raf
                android.util.Log.i("MyIPTV-Nas", "Player öffnet ($name), offen: ${openCount.incrementAndGet()}")
                val size = raf.length()
                if (dataSpec.position > size) {
                    throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
                }
                raf.seek(dataSpec.position)
                remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else size - dataSpec.position
            } catch (e: DataSourceException) {
                throw e
            } catch (e: Exception) {
                throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            }
            chunkLen = 0
            chunkPos = 0
            opened = true
            transferStarted(dataSpec)
            return remaining
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) return C.RESULT_END_OF_INPUT
            if (chunkPos >= chunkLen) {
                val raf = file ?: return C.RESULT_END_OF_INPUT
                val want = minOf(CHUNK.toLong(), remaining).toInt()
                val n = try {
                    raf.read(chunk, 0, want)
                } catch (e: IOException) {
                    throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
                }
                if (n <= 0) return C.RESULT_END_OF_INPUT
                chunkLen = n
                chunkPos = 0
                bytesTransferred(n)
            }
            val n = minOf(length, chunkLen - chunkPos, remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            System.arraycopy(chunk, chunkPos, buffer, offset, n)
            chunkPos += n
            remaining -= n
            return n
        }

        override fun getUri(): Uri? = uri

        override fun close() {
            uri = null
            if (file != null) {
                try {
                    file?.close()
                    android.util.Log.i("MyIPTV-Nas", "Player schließt, offen: ${openCount.decrementAndGet()}")
                } catch (e: Exception) {
                    android.util.Log.w("MyIPTV-Nas", "Player schließt mit Fehler (offen: ${openCount.decrementAndGet()}): ${e.message}")
                }
            }
            file = null
            // auch die Datei-Referenz freigeben – sonst bleibt sie auf dem NAS offen und lässt sich nicht löschen
            try {
                smbFile?.close()
            } catch (_: Exception) {
            }
            smbFile = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    companion object {
        /** so viel wird je SMB-Anfrage gelesen */
        private const val CHUNK = 1024 * 1024

        /** zur Fehlersuche: wie viele NAS-Dateien der Player gerade offen hat */
        private val openCount = java.util.concurrent.atomic.AtomicInteger()
    }
}
