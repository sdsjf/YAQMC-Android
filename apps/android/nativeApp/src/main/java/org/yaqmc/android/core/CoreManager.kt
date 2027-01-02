package org.yaqmc.android.core

import android.content.Context
import androidx.annotation.Keep
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface CoreInitState {
    data object Idle : CoreInitState
    data object Initializing : CoreInitState
    data object Ready : CoreInitState
    data class Failed(val error: Throwable) : CoreInitState
}

/** Process-wide bridge to the Rust Core. JSON stays opaque to the Android host. */
@OptIn(UnstableApi::class)
object CoreManager {
    interface Callback {
        fun onCoreResponse(id: Long, json: String)
        fun onCoreEvent(sequence: Long, channel: String, json: String)
    }

    private val initialized = AtomicBoolean(false)
    private val ids = AtomicLong(0)
    private val callbacks = CopyOnWriteArrayList<Callback>()
    private val skipSnapshotCallbacks: MutableSet<Callback> =
        Collections.newSetFromMap(ConcurrentHashMap<Callback, Boolean>())
    private val readyCallbacks = CopyOnWriteArrayList<() -> Unit>()
    private val oneShotResponses = ConcurrentHashMap<Long, (String) -> Unit>()
    private val lifecycleLock = Any()
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _initState = MutableStateFlow<CoreInitState>(CoreInitState.Idle)
    val initState: StateFlow<CoreInitState> = _initState.asStateFlow()
    @Volatile private var handle = 0L
    @Volatile private var pendingLifecycleState: String? = null
    @Volatile private var offloadSleepListener: ((Boolean) -> Unit)? = null
    private lateinit var credentials: CredentialStore
    @Volatile private var _audioBackend: org.yaqmc.android.media.ExoAudioBackend? = null
    val audioBackend: org.yaqmc.android.media.ExoAudioBackend? get() = _audioBackend

    fun initialize(context: Context, buildJson: String, callback: Callback? = null) {
        callback?.let(::addCallback)
        if (initialized.get()) return
        synchronized(lifecycleLock) {
            if (initialized.get()) return
            _initState.value = CoreInitState.Initializing
            try {
                System.loadLibrary("yaqmc_core")
                credentials = CredentialStore(context.applicationContext)
                val backend = org.yaqmc.android.media.ExoAudioBackend(context.applicationContext)
                backend.setOffloadSleepListener(offloadSleepListener)
                pendingLifecycleState?.let { backend.setAppForeground(it == "foreground") }
                _audioBackend = backend
                val nativeHandle = nativeInitialize(
                    context.applicationContext,
                    context.filesDir.absolutePath,
                    context.cacheDir.absolutePath,
                    buildJson,
                    NativeCallbacks,
                )
                check(nativeHandle != 0L) { "Rust Core initialization returned a null handle" }
                handle = nativeHandle
                initialized.set(true)
                pendingLifecycleState?.let { nativeSetLifecycle(nativeHandle, it) }
                _initState.value = CoreInitState.Ready
            } catch (error: Throwable) {
                _audioBackend?.release()
                _audioBackend = null
                _initState.value = CoreInitState.Failed(error)
                throw error
            }
        }
        drainReadyCallbacks()
    }

    fun initializeAsync(context: Context, buildJson: String, onFinished: ((Throwable?) -> Unit)? = null) {
        if (initialized.get()) {
            onFinished?.invoke(null)
            return
        }
        synchronized(lifecycleLock) {
            if (initialized.get()) {
                onFinished?.invoke(null)
                return
            }
            if (_initState.value is CoreInitState.Initializing) return
            _initState.value = CoreInitState.Initializing
        }
        val appContext = context.applicationContext
        initScope.launch {
            val failure = try {
                initialize(appContext, buildJson)
                null
            } catch (error: Throwable) {
                error
            }
            onFinished?.invoke(failure)
        }
    }

    fun whenReady(action: () -> Unit): () -> Unit {
        if (isReady()) {
            action()
            return {}
        }
        readyCallbacks.add(action)
        if (isReady() && readyCallbacks.remove(action)) {
            action()
            return {}
        }
        return { readyCallbacks.remove(action) }
    }

    private fun drainReadyCallbacks() {
        val pending = readyCallbacks.toList()
        readyCallbacks.removeAll(pending.toSet())
        for (action in pending) {
            action()
        }
    }

    fun isReady(): Boolean = initialized.get() && handle != 0L

    fun addCallback(callback: Callback) {
        addCallback(callback, receivePlayerSnapshots = true)
    }

    fun addCallback(callback: Callback, receivePlayerSnapshots: Boolean) {
        if (receivePlayerSnapshots) {
            skipSnapshotCallbacks.remove(callback)
        } else {
            skipSnapshotCallbacks.add(callback)
        }
        callbacks.addIfAbsent(callback)
    }

    fun removeCallback(callback: Callback) {
        skipSnapshotCallbacks.remove(callback)
        callbacks.remove(callback)
    }

    fun setOffloadSleepListener(listener: ((Boolean) -> Unit)?) {
        offloadSleepListener = listener
        _audioBackend?.setOffloadSleepListener(listener)
    }

    fun invoke(
        method: String,
        paramsJson: String = "{}",
        origin: String = "main",
        listener: Callback? = null,
        onResponse: ((String) -> Unit)? = null,
    ): Long {
        listener?.let(::addCallback)
        require(method.length in 1..128) { "invalid Core method name" }
        require(origin == "main" || origin == "host") { "invalid Core origin" }
        val activeHandle = handle
        check(initialized.get() && activeHandle != 0L) { "Rust Core is unavailable" }
        val id = ids.incrementAndGet()
        onResponse?.let { oneShotResponses[id] = it }
        try {
            nativeInvoke(activeHandle, id, origin, method, paramsJson)
        } catch (error: Throwable) {
            oneShotResponses.remove(id)
            throw error
        }
        return id
    }

    /** Drop a cancelled host request's response closure; the Core operation may still finish. */
    fun forgetResponse(id: Long) {
        oneShotResponses.remove(id)
    }

    fun setLifecycle(state: String) {
        pendingLifecycleState = state
        _audioBackend?.setAppForeground(state == "foreground")
        val activeHandle = handle
        if (initialized.get() && activeHandle != 0L) {
            nativeSetLifecycle(activeHandle, state)
        }
    }

    fun reportAudioState(
        streamId: Long,
        positionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        isBuffering: Boolean,
        isEnded: Boolean,
        errorKind: String?,
        error: String?,
    ) {
        val activeHandle = handle
        if (initialized.get() && activeHandle != 0L) {
            nativeReportAudioState(
                activeHandle,
                streamId,
                positionMs,
                durationMs,
                isPlaying,
                isBuffering,
                isEnded,
                errorKind,
                error,
            )
        }
    }

    fun shutdown() {
        synchronized(lifecycleLock) {
            val activeHandle = handle
            handle = 0
            if (initialized.compareAndSet(true, false) && activeHandle != 0L) {
                nativeShutdown(activeHandle)
            }
            _audioBackend?.release()
            _audioBackend = null
            oneShotResponses.clear()
            readyCallbacks.clear()
            _initState.value = CoreInitState.Idle
        }
    }

    private fun emitResponse(id: Long, json: String) {
        oneShotResponses.remove(id)?.invoke(json)
        callbacks.forEach { it.onCoreResponse(id, json) }
    }

    private fun emitEvent(sequence: Long, channel: String, json: String) {
        if (channel == "player://snapshot") {
            CorePlayerSnapshotBus.dispatchRaw(json)
            for (callback in callbacks) {
                if (callback !in skipSnapshotCallbacks) {
                    callback.onCoreEvent(sequence, channel, json)
                }
            }
            return
        }
        callbacks.forEach { it.onCoreEvent(sequence, channel, json) }
    }

    @Keep
    private object NativeCallbacks {
        fun onCoreResponse(id: Long, json: String) = emitResponse(id, json)

        fun onCoreEvent(sequence: Long, channel: String, json: String) =
            emitEvent(sequence, channel, json)

        fun credentialLoad(account: String): String? = credentials.get(account)

        fun credentialSave(account: String, secret: String): Boolean =
            runCatching {
                credentials.put(account, secret)
                true
            }.getOrDefault(false)

        fun credentialDelete(account: String): Boolean =
            runCatching {
                credentials.remove(account)
                true
            }.getOrDefault(false)

        fun audioLoad(streamId: Long, localPath: String?, format: String): Boolean =
            _audioBackend?.load(streamId, localPath, format) ?: false

        fun audioLoadProtectedHls(
            streamId: Long,
            manifestUrl: String,
            licenseUrl: String,
            durationMs: Long,
        ): Boolean =
            _audioBackend?.loadProtectedHls(streamId, manifestUrl, licenseUrl, durationMs) ?: false

        fun audioPlay() {
            _audioBackend?.play()
        }

        fun audioPause() {
            _audioBackend?.pause()
        }

        fun audioStop() {
            _audioBackend?.stop()
        }

        fun audioSeek(positionMs: Long) {
            _audioBackend?.seek(positionMs)
        }

        fun audioSetVolume(volume: Float) {
            _audioBackend?.setVolume(volume)
        }
    }

    @JvmStatic
    private external fun nativeInitialize(
        context: Context,
        filesDir: String,
        cacheDir: String,
        buildJson: String,
        callback: Any,
    ): Long

    @JvmStatic
    private external fun nativeInvoke(
        handle: Long,
        id: Long,
        origin: String,
        method: String,
        paramsJson: String,
    )

    @JvmStatic
    private external fun nativeSetLifecycle(handle: Long, state: String)

    @JvmStatic
    private external fun nativeReportAudioState(
        handle: Long,
        streamId: Long,
        positionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        isBuffering: Boolean,
        isEnded: Boolean,
        errorKind: String?,
        error: String?,
    )

    @JvmStatic
    private external fun nativeStreamOpen(streamId: Long, position: Long): Long

    @JvmStatic
    private external fun nativeStreamRead(
        streamId: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int

    @JvmStatic
    private external fun nativeStreamClose(streamId: Long)

    fun streamOpen(streamId: Long, position: Long): Long = nativeStreamOpen(streamId, position)

    fun streamRead(streamId: Long, buffer: ByteArray, offset: Int, length: Int): Int =
        nativeStreamRead(streamId, buffer, offset, length)

    fun streamClose(streamId: Long) = nativeStreamClose(streamId)

    @JvmStatic
    private external fun nativeFlushPlayReport(handle: Long, timeoutMs: Long)

    fun flushPlayReportAsync(timeoutMs: Long = 2_500L, onComplete: () -> Unit = {}) {
        val activeHandle = handle
        if (!initialized.get() || activeHandle == 0L) {
            onComplete()
            return
        }
        val clampedMs = timeoutMs.coerceIn(500L, 10_000L)
        Thread({
            runCatching { nativeFlushPlayReport(activeHandle, clampedMs) }
            onComplete()
        }, "yaqmc-play-report-flush").apply {
            isDaemon = false
            start()
        }
    }

    @JvmStatic
    private external fun nativeShutdown(handle: Long)
}
