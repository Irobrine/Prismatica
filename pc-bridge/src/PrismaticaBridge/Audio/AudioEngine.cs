using System.Collections.Concurrent;
using NAudio.CoreAudioApi;
using NAudio.CoreAudioApi.Interfaces;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge.Audio;

/// <summary>
/// The WASAPI side: follows the default render endpoint (multimedia role), creates one <see cref="WasapiStreamOutput"/>
/// per bridge stream, moves them all to a new default device, and owns the app's session volume. Device work runs on
/// its own MTA thread; endpoint notifications only post to it.
/// </summary>
public sealed class AudioEngine : IAudioOutputFactory, IDisposable
{
    private readonly IBridgeLog _log;
    private readonly BlockingCollection<Action> _work = new();
    private readonly Thread _thread;
    private readonly object _lock = new();
    private readonly List<WasapiStreamOutput> _outputs = new();
    private MMDeviceEnumerator? _enumerator;
    private NotificationClient? _notifications;
    private volatile string? _deviceId;
    private OutputDeviceInfo _info = new("(no output device)", 0, 0, 0);
    private float _volume;
    private bool _disposed;

    public AudioEngine(IBridgeLog log, float volume)
    {
        _log = log;
        _volume = Math.Clamp(volume, 0f, 1f);
        _thread = new Thread(WorkLoop) { IsBackground = true, Name = "Audio engine" };
        _thread.SetApartmentState(ApartmentState.MTA);
        _thread.Start();
        Post(Initialize);
        // Pick up changes made in the Volume Mixer.
        _volumeTimer = new System.Threading.Timer(_ => Post(ObserveVolume), null, 1000, 1000);
    }

    private readonly System.Threading.Timer _volumeTimer;

    /// <summary>Raised (on the engine thread) when the default output or its format changed.</summary>
    public event Action? OutputChanged;

    /// <summary>Raised (on the engine thread) when the session volume was changed outside the app (Volume Mixer).</summary>
    public event Action<float>? VolumeObserved;

    public OutputDeviceInfo CurrentOutput { get { lock (_lock) return _info; } }

    internal string? CurrentDeviceId => _deviceId;

    internal IBridgeLog Log => _log;

    public IStreamOutput CreateOutput(StreamBuffer buffer, uint channelMask)
    {
        var output = new WasapiStreamOutput(this, buffer, channelMask);
        lock (_lock) _outputs.Add(output);
        output.Start();
        return output;
    }

    internal void Remove(WasapiStreamOutput output)
    {
        lock (_lock) _outputs.Remove(output);
    }

    /// <summary>Sets the app's session volume (0..1) on the current device.</summary>
    public void SetVolume(float volume)
    {
        volume = Math.Clamp(volume, 0f, 1f);
        lock (_lock) _volume = volume;
        Post(ApplyVolume);
    }

    /// <summary>An output hit an error that may mean the device changed: re-read the default.</summary>
    internal void RequestRefresh() => Post(Refresh);

    /// <summary>An output initialized a stream on the device: the session now exists, apply the volume to it.</summary>
    internal void OutputStarted() => Post(ApplyVolume);

    private void Post(Action action)
    {
        try { _work.Add(action); }
        catch (InvalidOperationException) { /* disposed */ }
    }

    private void WorkLoop()
    {
        foreach (var action in _work.GetConsumingEnumerable())
        {
            try { action(); }
            catch (Exception e) { _log.Error("audio engine task failed", e); }
        }
    }

    private void Initialize()
    {
        _enumerator = new MMDeviceEnumerator();
        _notifications = new NotificationClient(this);
        try { _enumerator.RegisterEndpointNotificationCallback(_notifications); }
        catch (Exception e) { _log.Error("can't watch audio device changes", e); }
        Refresh();
    }

    private void Refresh()
    {
        if (_enumerator is null || _disposed) return;
        string? id = null;
        OutputDeviceInfo info = new("(no output device)", 0, 0, 0);
        try
        {
            if (_enumerator.HasDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia))
            {
                using var device = _enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                id = device.ID;
                var mix = device.AudioClient.MixFormat;
                info = new OutputDeviceInfo(device.FriendlyName, (uint)mix.SampleRate, (ushort)mix.Channels, (ushort)mix.BitsPerSample);
            }
        }
        catch (Exception e)
        {
            _log.Warn($"reading the default output device failed: {e.Message}");
        }

        bool deviceChanged, infoChanged;
        WasapiStreamOutput[] outputs;
        lock (_lock)
        {
            deviceChanged = id != _deviceId;
            infoChanged = info != _info;
            _deviceId = id;
            _info = info;
            outputs = _outputs.ToArray();
        }
        if (deviceChanged)
        {
            _log.Info($"default output: {info.Name} ({info.SampleRate} Hz, {info.Channels} ch, {info.BitsPerSample}-bit)");
            foreach (var o in outputs) o.RequestRebuild();
            ApplyVolume();
        }
        if (deviceChanged || infoChanged)
        {
            try { OutputChanged?.Invoke(); }
            catch (Exception e) { _log.Error("OutputChanged handler failed", e); }
        }
    }

    private SimpleAudioVolume? SessionVolume()
    {
        string? id = _deviceId;
        if (_enumerator is null || id is null) return null;
        using var device = _enumerator.GetDevice(id);
        return device.AudioSessionManager.SimpleAudioVolume;
    }

    private void ApplyVolume()
    {
        try
        {
            var v = SessionVolume();
            if (v is null) return;
            float target;
            lock (_lock) target = _volume;
            if (Math.Abs(v.Volume - target) > 0.0001f) v.Volume = target;
        }
        catch (Exception e)
        {
            _log.Warn($"setting the session volume failed: {e.Message}");
        }
    }

    private void ObserveVolume()
    {
        try
        {
            bool any;
            lock (_lock) any = _outputs.Count > 0;
            if (!any) return; // without a stream there is no session to read
            var v = SessionVolume();
            if (v is null) return;
            float actual = v.Volume;
            bool changed;
            lock (_lock)
            {
                changed = Math.Abs(actual - _volume) > 0.005f;
                if (changed) _volume = actual;
            }
            if (changed) VolumeObserved?.Invoke(actual);
        }
        catch (Exception e)
        {
            _log.Warn($"reading the session volume failed: {e.Message}");
        }
    }

    public void Dispose()
    {
        WasapiStreamOutput[] outputs;
        lock (_lock)
        {
            if (_disposed) return;
            _disposed = true;
            outputs = _outputs.ToArray();
        }
        _volumeTimer.Dispose();
        foreach (var o in outputs) o.Dispose();
        Post(() =>
        {
            try
            {
                if (_enumerator is not null && _notifications is not null)
                    _enumerator.UnregisterEndpointNotificationCallback(_notifications);
            }
            catch (Exception e) { _log.Warn($"unregistering device notifications failed: {e.Message}"); }
            _enumerator?.Dispose();
        });
        _work.CompleteAdding();
        _thread.Join(TimeSpan.FromSeconds(3));
    }

    /// <summary>Endpoint notifications arrive on a system thread and must return quickly: they only post.</summary>
    private sealed class NotificationClient : IMMNotificationClient
    {
        private readonly AudioEngine _engine;
        public NotificationClient(AudioEngine engine) => _engine = engine;

        public void OnDefaultDeviceChanged(DataFlow flow, Role role, string defaultDeviceId)
        {
            if (flow == DataFlow.Render && role == Role.Multimedia) _engine.Post(_engine.Refresh);
        }

        public void OnDeviceStateChanged(string deviceId, DeviceState newState)
        {
            if (deviceId == _engine._deviceId) _engine.Post(_engine.Refresh);
        }

        public void OnDeviceAdded(string pwstrDeviceId) { }

        public void OnDeviceRemoved(string deviceId)
        {
            if (deviceId == _engine._deviceId) _engine.Post(_engine.Refresh);
        }

        public void OnPropertyValueChanged(string pwstrDeviceId, PropertyKey key) { }
    }
}
