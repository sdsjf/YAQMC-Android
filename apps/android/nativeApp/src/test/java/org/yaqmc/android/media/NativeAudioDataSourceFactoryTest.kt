package org.yaqmc.android.media

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(UnstableApi::class)
class NativeAudioDataSourceFactoryTest {
    private class FakeTransferListener : TransferListener {
        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit
        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    }

    private class FakeDataSource : DataSource {
        val attached = mutableListOf<TransferListener>()
        override fun addTransferListener(transferListener: TransferListener) {
            attached += transferListener
        }
        override fun open(dataSpec: DataSpec): Long = 0L
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
        override fun getUri(): Uri? = null
        override fun close() = Unit
    }

    @Test
    fun `listeners added before open attach on first open and reopen`() {
        val forwarder = TransferListenerForwarder()
        val listenerA = FakeTransferListener()
        val listenerB = FakeTransferListener()
        forwarder.add(listenerA)
        forwarder.add(listenerB)

        val firstDelegate = FakeDataSource()
        forwarder.attachAll(firstDelegate)
        assertEquals(listOf<TransferListener>(listenerA, listenerB), firstDelegate.attached)

        val secondDelegate = FakeDataSource()
        forwarder.attachAll(secondDelegate)
        assertEquals(listOf<TransferListener>(listenerA, listenerB), secondDelegate.attached)
    }

    @Test
    fun `listener added while active attaches immediately and persists without duplicates`() {
        val forwarder = TransferListenerForwarder()
        val listenerA = FakeTransferListener()
        val listenerB = FakeTransferListener()
        val firstDelegate = FakeDataSource()

        forwarder.add(listenerA, firstDelegate)
        forwarder.add(listenerA, firstDelegate)
        assertEquals(listOf<TransferListener>(listenerA), firstDelegate.attached)

        forwarder.add(listenerB, firstDelegate)
        forwarder.add(listenerB, firstDelegate)
        assertEquals(listOf<TransferListener>(listenerA, listenerB), firstDelegate.attached)

        val secondDelegate = FakeDataSource()
        forwarder.attachAll(secondDelegate)
        assertEquals(listOf<TransferListener>(listenerA, listenerB), secondDelegate.attached)
    }

    @Test
    fun `parseYaqmcStreamId accepts valid segment or host and rejects invalid inputs`() {
        assertEquals(42L, parseYaqmcStreamId("yaqmc-stream", "42", "stream"))
        assertEquals(42L, parseYaqmcStreamId("yaqmc-stream", null, "42"))
        assertEquals(42L, parseYaqmcStreamId("yaqmc-stream", "invalid", "42"))
        assertNull(parseYaqmcStreamId("yaqmc-stream", "invalid", "stream"))
        assertNull(parseYaqmcStreamId("yaqmc-stream", null, null))
        assertNull(parseYaqmcStreamId("https", "42", "42"))
        assertNull(parseYaqmcStreamId(null, "42", "42"))
    }
}
