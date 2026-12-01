using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;
using NAudio.Wave;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge.Audio;

/// <summary>
/// One bridge stream on the default device: an event-driven WASAPI shared-mode render stream, 32-bit float at the
/// stream's rate and channel layout, initialized with AUTOCONVERTPCM | SRC_DEFAULT_QUALITY so Windows converts only what
/// differs from the device. Uses NAudio's <see cref="AudioClient"/> directly (not WasapiOut) to control the flags, the
/// start/stop on pause, and the device clock. Runs on its own MTA thread; rebuilds itself on a new device or after a
/// device error, keeping the stream's buffer and counters (<see cref="StreamBuffer.BeginOutput"/>).
/// </summary>
public sealed class WasapiStreamOutput : IStreamOutput
{
    private const int AUDCLNT_STREAMFLAGS_EVENTCALLBACK = 0x00040000;
    private const int AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY = 0x08000000;
    private const int AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM = unchecked((int)0x80000000);
    private const long BufferDuration100ns = 100 * 10_000; // ~100 ms

    private readonly AudioEngine _engine;
    private readonly StreamBuffer _buffer;
    private readonly uint _channelMask;
    private readonly AutoResetEvent _wake = new(false);
    private readonly Thread _thread;
    private volatile bool _disposed;
    private volatile bool _rebuild;
    private bool _failedBefore;

    public WasapiStreamOutput(AudioEngine engine, StreamBuffer buffer, uint channelMask)
    {
        _engine = engine;
        _buffer = buffer;
        _channelMask = channelMask;
        _thread = new Thread(Run) { IsBackground = true, Name = $"Stream {buffer.StreamId} render", Priority = ThreadPriority.Highest };
        _thread.SetApartmentState(ApartmentState.MTA);
    }

    /// <summary>The device this output last ran on, and whether it is running, for diagnostics.</summary>
    public string? DeviceId { get; private set; }

    internal void Start() => _thread.Start();

    /// <summary>Move to the (new) default device at the next opportunity.</summary>
    internal void RequestRebuild()
    {
        _rebuild = true;
        _wake.Set();
    }

    private void Run()
    {
        IntPtr mmcss = IntPtr.Zero;
        try
        {
            int taskIndex = 0;
            mmcss = AvSetMmThreadCharacteristics("Pro Audio", ref taskIndex);
        }
        catch (Exception) { /* avrt unavailable: normal priority still works */ }

        try
        {
            while (!_disposed)
            {
                string? id = _engine.CurrentDeviceId;
                if (id is null)
                {
                    _wake.WaitOne(1000);
                    continue;
                }
                _rebuild = false;
                try
                {
                    RunOnDevice(id);
                    _failedBefore = false;
                }
                catch (Exception e)
                {
                    if (_disposed) break;
                    if (!_failedBefore)
                        _engine.Log.Warn($"stream {_buffer.StreamId}: output failed ({e.GetType().Name}: {e.Message}); retrying");
                    _failedBefore = true;
                    _engine.RequestRefresh();
                    _wake.WaitOne(1000);
                }
            }
        }
        finally
        {
            if (mmcss != IntPtr.Zero)
            {
                try { AvRevertMmThreadCharacteristics(mmcss); } catch (Exception) { /* exiting */ }
            }
        }
    }

    private void RunOnDevice(string deviceId)
    {
        using var enumerator = new MMDeviceEnumerator();
        using var device = enumerator.GetDevice(deviceId);
        using var client = device.AudioClient;
        int channels = _buffer.Channels;
        var format = new FloatExtensibleFormat(_buffer.SampleRate, channels, _channelMask);

        // NAudio's enum may not name AUTOCONVERTPCM / SRC_DEFAULT_QUALITY: pass the raw Win32 bits.
        int rawFlags = AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY;
        var flags = (AudioClientStreamFlags)unchecked((uint)rawFlags);
        client.Initialize(AudioClientShareMode.Shared, flags, BufferDuration100ns, 0, format, Guid.Empty);
        using var ready = new EventWaitHandle(false, EventResetMode.AutoReset);
        client.SetEventHandle(ready.SafeWaitHandle.DangerousGetHandle());
        int bufferFrames = client.BufferSize;
        var render = client.AudioRenderClient;
        var clock = client.AudioClockClient;
        ulong frequency = clock.Frequency;
        DeviceId = deviceId;
        _engine.OutputStarted();
        if (_failedBefore) _engine.Log.Info($"stream {_buffer.StreamId}: output running again on {device.FriendlyName}");

        int epoch = _buffer.BeginOutput();
        bool running = false;
        var waits = new WaitHandle[] { ready, _wake };
        try
        {
            while (!_disposed && !_rebuild)
            {
                bool shouldRun = _buffer.OutputShouldRun;
                if (shouldRun && !running)
                {
                    Fill(client, render, bufferFrames, epoch, channels);
                    client.Start();
                    running = true;
                }
                else if (!shouldRun && running)
                {
                    // Pause (or end): stop the device clock where it is; the queued audio stays for PLAY.
                    client.Stop();
                    running = false;
                }

                if (running)
                {
                    WaitHandle.WaitAny(waits, 200);
                    Fill(client, render, bufferFrames, epoch, channels);
                }
                else
                {
                    _wake.WaitOne(20);
                }
                UpdateClock(clock, frequency, epoch);
            }
        }
        finally
        {
            try
            {
                if (running) client.Stop();
                UpdateClock(clock, frequency, epoch);
            }
            catch (Exception) { /* device gone: the last clock reading stands */ }
        }
    }

    private unsafe void Fill(AudioClient client, AudioRenderClient render, int bufferFrames, int epoch, int channels)
    {
        int available = bufferFrames - client.CurrentPadding;
        if (available <= 0) return;
        IntPtr ptr = render.GetBuffer(available);
        _buffer.Render(epoch, new Span<float>((void*)ptr, available * channels));
        render.ReleaseBuffer(available, AudioClientBufferFlags.None);
    }

    private void UpdateClock(AudioClockClient clock, ulong frequency, int epoch)
    {
        if (frequency == 0) return;
        clock.GetPosition(out ulong position, out _);
        long frames = (long)((UInt128)position * (ulong)_buffer.SampleRate / frequency);
        _buffer.UpdateDeviceClock(epoch, frames);
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _wake.Set();
        if (_thread.IsAlive && Thread.CurrentThread != _thread) _thread.Join(TimeSpan.FromSeconds(3));
        _engine.Remove(this);
    }

    [DllImport("avrt.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr AvSetMmThreadCharacteristics(string taskName, ref int taskIndex);

    [DllImport("avrt.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool AvRevertMmThreadCharacteristics(IntPtr handle);
}
