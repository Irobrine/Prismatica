package desktop.os

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import desktop.player.AudioOutput
import java.math.BigInteger

/**
 * Windows Core Audio (WASAPI) shared-mode 32-bit IEEE float stereo [AudioOutput], called directly through COM vtables
 * with JNA (no native DLL). Uses `AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY` so
 * Windows converts only what differs from the endpoint's mix format.
 *
 * Any COM or device error throws a regular exception from [open] or [write] so callers (such as
 * [desktop.player.PreferredAudioOutput]) can cleanly fall back to [desktop.player.JavaSoundOutput] or reopen on a new
 * default device.
 */
class WasapiOutput(
    override val rate: Int = 48000,
    private val bufferMs: Int = 120,
) : AudioOutput {

    private val comLock = Any()
    private val gate = Object()

    @Volatile private var audioClient: Pointer? = null
    @Volatile private var renderClient: Pointer? = null
    @Volatile private var audioClock: Pointer? = null
    @Volatile private var bufferFrames: Int = 0
    @Volatile private var clockFrequency: Long = 0L
    @Volatile private var paused: Boolean = false
    @Volatile private var started: Boolean = false
    @Volatile private var flushes: Long = 0L
    @Volatile private var openFlag: Boolean = false

    private var playedBefore: Long = 0L
    private var comInitThreadId: Long = -1L
    private var comNeedsUninit: Boolean = false

    override var deviceName: String = "WASAPI"
        private set

    override val isOpen: Boolean
        get() = openFlag && audioClient != null && renderClient != null

    override fun open() {
        check(isWindows()) { "WASAPI is only available on Windows" }
        synchronized(comLock) {
            closeLocked()
            val initHr = Ole32.INSTANCE.CoInitializeEx(null, Ole32.COINIT_MULTITHREADED).toInt()
            if (initHr == 0 || initHr == 1) {
                comNeedsUninit = true
                comInitThreadId = Thread.currentThread().id
            } else if (initHr != RPC_E_CHANGED_MODE) {
                throw IllegalStateException("CoInitializeEx failed: 0x%08X".format(initHr))
            }

            var enumerator: Pointer? = null
            var device: Pointer? = null
            var client: Pointer? = null
            var render: Pointer? = null
            var clock: Pointer? = null
            try {
                val enumRef = PointerByReference()
                checkHr(
                    Ole32.INSTANCE.CoCreateInstance(
                        CLSID_MMDEVICE_ENUMERATOR,
                        null,
                        CLSCTX_ALL,
                        IID_IMMDEVICE_ENUMERATOR,
                        enumRef,
                    ).toInt(),
                    "CoCreateInstance(IMMDeviceEnumerator)",
                )
                enumerator = enumRef.value ?: throw IllegalStateException("IMMDeviceEnumerator is null")

                val devRef = PointerByReference()
                // IMMDeviceEnumerator::GetDefaultAudioEndpoint(eRender=0, eMultimedia=1)
                checkHr(vcall(enumerator, 4, E_RENDER, E_MULTIMEDIA, devRef), "GetDefaultAudioEndpoint")
                device = devRef.value ?: throw IllegalStateException("Default render device is null")

                val friendlyName = readFriendlyName(device) ?: "WASAPI default"

                val clientRef = PointerByReference()
                // IMMDevice::Activate(IID_IAudioClient, CLSCTX_ALL, NULL, &client)
                checkHr(vcall(device, 3, iidMemory(IID_IAUDIO_CLIENT), CLSCTX_ALL, Pointer.NULL, clientRef), "IMMDevice::Activate(IAudioClient)")
                client = clientRef.value ?: throw IllegalStateException("IAudioClient is null")

                val hnsDuration = bufferMs.coerceIn(20, 1000).toLong() * 10_000L
                val flags = AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM or AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY
                val extensible = buildFloatExtensibleFormat(rate)
                var hr = vcall(client, 3, AUDCLNT_SHAREMODE_SHARED, flags, hnsDuration, 0L, extensible, Pointer.NULL)
                if (hr == AUDCLNT_E_UNSUPPORTED_FORMAT) {
                    val plain = buildPlainFloatFormat(rate)
                    hr = vcall(client, 3, AUDCLNT_SHAREMODE_SHARED, flags, hnsDuration, 0L, plain, Pointer.NULL)
                }
                checkHr(hr, "IAudioClient::Initialize")

                val bufRef = IntByReference()
                // IAudioClient::GetBufferSize
                checkHr(vcall(client, 4, bufRef), "IAudioClient::GetBufferSize")
                val frames = bufRef.value
                if (frames <= 0) throw IllegalStateException("Invalid WASAPI buffer size: $frames")

                val renderRef = PointerByReference()
                // IAudioClient::GetService(IID_IAudioRenderClient)
                checkHr(vcall(client, 14, iidMemory(IID_IAUDIO_RENDER_CLIENT), renderRef), "GetService(IAudioRenderClient)")
                render = renderRef.value ?: throw IllegalStateException("IAudioRenderClient is null")

                val clockRef = PointerByReference()
                // IAudioClient::GetService(IID_IAudioClock)
                if (vcall(client, 14, iidMemory(IID_IAUDIO_CLOCK), clockRef) >= 0) {
                    clock = clockRef.value
                }
                val freq = if (clock != null) {
                    val freqRef = LongByReference()
                    if (vcall(clock, 3, freqRef) >= 0) freqRef.value else 0L
                } else 0L

                if (!paused) {
                    // IAudioClient::Start
                    checkHr(vcall(client, 10), "IAudioClient::Start")
                    started = true
                } else {
                    started = false
                }

                audioClient = client
                renderClient = render
                audioClock = clock
                bufferFrames = frames
                clockFrequency = freq
                deviceName = friendlyName
                openFlag = true

                // Ownership transferred to fields.
                client = null
                render = null
                clock = null
            } catch (t: Throwable) {
                release(clock)
                release(render)
                release(client)
                closeLocked()
                throw t
            } finally {
                release(device)
                release(enumerator)
            }
        }
    }

    override fun write(data: FloatArray, frames: Int) {
        if (frames <= 0) return
        val gen = flushes
        var offsetFrames = 0
        while (offsetFrames < frames) {
            if (!openFlag) throw IllegalStateException("WASAPI output is not open")
            if (flushes != gen) return
            if (paused) {
                synchronized(gate) {
                    if (flushes != gen) return
                    if (!openFlag) throw IllegalStateException("WASAPI output was closed")
                    if (paused) gate.wait(50)
                }
                continue
            }

            var wrote = 0
            synchronized(comLock) {
                val client = audioClient ?: throw IllegalStateException("WASAPI output is not open")
                val render = renderClient ?: throw IllegalStateException("WASAPI output is not open")
                if (flushes != gen) return
                if (paused) return@synchronized

                val padRef = IntByReference()
                val padHr = vcall(client, 6, padRef)
                if (padHr < 0) {
                    closeLocked()
                    throw IllegalStateException("IAudioClient::GetCurrentPadding failed: 0x%08X".format(padHr))
                }
                val available = bufferFrames - padRef.value
                if (available > 0) {
                    val chunk = minOf(available, frames - offsetFrames)
                    val ptrRef = PointerByReference()
                    val getHr = vcall(render, 3, chunk, ptrRef)
                    if (getHr < 0) {
                        closeLocked()
                        throw IllegalStateException("IAudioRenderClient::GetBuffer failed: 0x%08X".format(getHr))
                    }
                    val dest = ptrRef.value ?: run {
                        closeLocked()
                        throw IllegalStateException("IAudioRenderClient::GetBuffer returned null")
                    }
                    dest.write(0L, data, offsetFrames * CHANNELS, chunk * CHANNELS)
                    val relHr = vcall(render, 4, chunk, 0)
                    if (relHr < 0) {
                        closeLocked()
                        throw IllegalStateException("IAudioRenderClient::ReleaseBuffer failed: 0x%08X".format(relHr))
                    }
                    wrote = chunk
                }
            }

            if (wrote > 0) {
                offsetFrames += wrote
            } else {
                if (!openFlag) throw IllegalStateException("WASAPI output was closed")
                if (flushes != gen) return
                synchronized(gate) {
                    if (flushes == gen && openFlag) gate.wait(2)
                }
            }
        }
    }

    override fun framesPlayed(): Long = synchronized(comLock) {
        playedBefore + currentClockFramesLocked()
    }

    override fun queuedFrames(): Int = synchronized(comLock) {
        val client = audioClient ?: return 0
        val padRef = IntByReference()
        if (vcall(client, 6, padRef) >= 0) padRef.value.coerceAtLeast(0) else 0
    }

    override fun flush() {
        synchronized(gate) {
            flushes++
            gate.notifyAll()
        }
        synchronized(comLock) {
            val client = audioClient ?: return
            playedBefore += currentClockFramesLocked()
            if (started) {
                runCatching { vcall(client, 11) } // Stop
                started = false
            }
            runCatching { vcall(client, 12) } // Reset (clears buffer and resets clock to 0)
            if (!paused) {
                if (runCatching { vcall(client, 10) }.getOrDefault(-1) >= 0) {
                    started = true
                }
            }
        }
        synchronized(gate) { gate.notifyAll() }
    }

    override fun pause() {
        paused = true
        synchronized(comLock) {
            val client = audioClient
            if (client != null && started) {
                runCatching { vcall(client, 11) } // Stop
                started = false
            }
        }
        synchronized(gate) { gate.notifyAll() }
    }

    override fun resume() {
        paused = false
        synchronized(comLock) {
            val client = audioClient
            if (client != null && !started) {
                if (runCatching { vcall(client, 10) }.getOrDefault(-1) >= 0) {
                    started = true
                }
            }
        }
        synchronized(gate) { gate.notifyAll() }
    }

    override fun close() {
        synchronized(comLock) {
            closeLocked()
        }
        synchronized(gate) { gate.notifyAll() }
    }

    private fun closeLocked() {
        openFlag = false
        val client = audioClient
        if (client != null) {
            playedBefore += currentClockFramesLocked()
            if (started) {
                runCatching { vcall(client, 11) } // Stop
                started = false
            }
        }
        release(audioClock); audioClock = null
        release(renderClient); renderClient = null
        release(audioClient); audioClient = null
        bufferFrames = 0
        clockFrequency = 0L
        if (comNeedsUninit && Thread.currentThread().id == comInitThreadId) {
            runCatching { Ole32.INSTANCE.CoUninitialize() }
            comNeedsUninit = false
            comInitThreadId = -1L
        }
    }

    private fun currentClockFramesLocked(): Long {
        val clock = audioClock ?: return 0L
        val freq = clockFrequency
        if (freq == 0L) return 0L
        val posRef = LongByReference()
        if (vcall(clock, 4, posRef, Pointer.NULL) < 0) return 0L
        return positionToFrames(posRef.value, freq, rate)
    }

    companion object {
        private const val CHANNELS = 2
        private const val E_RENDER = 0
        private const val E_MULTIMEDIA = 1
        private const val CLSCTX_ALL = 0x17
        private const val AUDCLNT_SHAREMODE_SHARED = 0
        private const val AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY = 0x08000000
        private const val AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM = 0x80000000.toInt()
        private const val AUDCLNT_E_UNSUPPORTED_FORMAT = 0x88890008.toInt()
        private const val RPC_E_CHANGED_MODE = 0x80010106.toInt()
        private const val WAVE_FORMAT_IEEE_FLOAT: Short = 3
        private const val WAVE_FORMAT_EXTENSIBLE: Short = 0xFFFE.toShort()
        private const val SPEAKER_STEREO = 0x3
        private const val PID_FRIENDLY_NAME = 14
        private const val VT_LPWSTR = 31

        private val UINT64_MASK = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)

        private val CLSID_MMDEVICE_ENUMERATOR = Guid.GUID.fromString("{BCDE0395-E52F-467C-8E3D-C4579291692E}")
        private val IID_IMMDEVICE_ENUMERATOR = Guid.GUID.fromString("{A95664D2-9614-4F35-A746-DE8DB63617E6}")
        private val IID_IAUDIO_CLIENT = Guid.GUID.fromString("{1CB9AD4C-DBFA-4C32-B178-C2F568A703B2}")
        private val IID_IAUDIO_RENDER_CLIENT = Guid.GUID.fromString("{F294ACFC-3146-4483-A7BF-ADDCA7C260E2}")
        private val IID_IAUDIO_CLOCK = Guid.GUID.fromString("{CD63314F-3FBA-4A1B-812C-EF96358728E7}")
        private val KSDATAFORMAT_SUBTYPE_IEEE_FLOAT = Guid.GUID.fromString("{00000003-0000-0010-8000-00AA00389B71}")
        private val PKEY_FRIENDLY_NAME = Guid.GUID.fromString("{A45C254E-DF1C-4EFD-8020-67D146A850E0}")

        fun isWindows(): Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")

        internal fun positionToFrames(pos: Long, freq: Long, sampleRate: Int): Long {
            if (freq == 0L || pos == 0L) return 0L
            val q = java.lang.Long.divideUnsigned(pos, freq)
            val r = java.lang.Long.remainderUnsigned(pos, freq)
            val frac = if (r >= 0L && r <= Long.MAX_VALUE / sampleRate) {
                java.lang.Long.divideUnsigned(r * sampleRate, freq)
            } else {
                BigInteger.valueOf(r).and(UINT64_MASK)
                    .multiply(BigInteger.valueOf(sampleRate.toLong()))
                    .divide(BigInteger.valueOf(freq).and(UINT64_MASK))
                    .toLong()
            }
            return q * sampleRate + frac
        }

        private fun iidMemory(guid: Guid.GUID): Memory {
            guid.write()
            return Memory(16).apply { write(0, guid.pointer.getByteArray(0, 16), 0, 16) }
        }

        /** 40-byte WAVEFORMATEXTENSIBLE for 32-bit IEEE float stereo at [sampleRate] Hz. */
        private fun buildFloatExtensibleFormat(sampleRate: Int): Memory {
            val blockAlign = (CHANNELS * 4).toShort()
            val avgBytes = sampleRate * CHANNELS * 4
            val mem = Memory(40).apply { clear() }
            mem.setShort(0, WAVE_FORMAT_EXTENSIBLE)
            mem.setShort(2, CHANNELS.toShort())
            mem.setInt(4, sampleRate)
            mem.setInt(8, avgBytes)
            mem.setShort(12, blockAlign)
            mem.setShort(14, 32)
            mem.setShort(16, 22) // cbSize
            mem.setShort(18, 32) // wValidBitsPerSample
            mem.setInt(20, SPEAKER_STEREO) // dwChannelMask
            KSDATAFORMAT_SUBTYPE_IEEE_FLOAT.write()
            mem.write(24, KSDATAFORMAT_SUBTYPE_IEEE_FLOAT.pointer.getByteArray(0, 16), 0, 16)
            return mem
        }

        /** 18-byte WAVEFORMATEX fallback for 32-bit IEEE float stereo. */
        private fun buildPlainFloatFormat(sampleRate: Int): Memory {
            val blockAlign = (CHANNELS * 4).toShort()
            val avgBytes = sampleRate * CHANNELS * 4
            val mem = Memory(18).apply { clear() }
            mem.setShort(0, WAVE_FORMAT_IEEE_FLOAT)
            mem.setShort(2, CHANNELS.toShort())
            mem.setInt(4, sampleRate)
            mem.setInt(8, avgBytes)
            mem.setShort(12, blockAlign)
            mem.setShort(14, 32)
            mem.setShort(16, 0)
            return mem
        }

        private fun readFriendlyName(device: Pointer): String? = runCatching {
            val storeRef = PointerByReference()
            // IMMDevice::OpenPropertyStore(STGM_READ = 0)
            if (vcall(device, 4, 0, storeRef) < 0) return null
            val store = storeRef.value ?: return null
            try {
                val key = Memory(20)
                PKEY_FRIENDLY_NAME.write()
                key.write(0, PKEY_FRIENDLY_NAME.pointer.getByteArray(0, 16), 0, 16)
                key.setInt(16, PID_FRIENDLY_NAME)
                val value = Memory(24).apply { clear() }
                if (vcall(store, 5, key, value) < 0) return null
                try {
                    if (value.getShort(0).toInt() == VT_LPWSTR) value.getPointer(8)?.getWideString(0)?.takeIf { it.isNotBlank() } else null
                } finally {
                    runCatching { com.sun.jna.NativeLibrary.getInstance("ole32").getFunction("PropVariantClear").invokeInt(arrayOf(value)) }
                }
            } finally {
                release(store)
            }
        }.getOrNull()

        private fun vcall(obj: Pointer, index: Int, vararg args: Any?): Int {
            val vtable = obj.getPointer(0)
            val fn = Function.getFunction(vtable.getPointer(index.toLong() * Native.POINTER_SIZE), Function.ALT_CONVENTION)
            return fn.invokeInt(arrayOf<Any?>(obj, *args))
        }

        private fun release(obj: Pointer?) {
            if (obj != null) runCatching { vcall(obj, 2) }
        }

        private fun checkHr(hr: Int, what: String) {
            if (hr < 0) throw IllegalStateException("$what failed: 0x%08X".format(hr))
        }
    }
}
