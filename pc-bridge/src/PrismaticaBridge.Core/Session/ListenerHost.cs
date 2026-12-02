using System.Net;
using System.Net.Sockets;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Core.Session;

public enum ListenerState
{
    Stopped,
    Starting,
    Listening,
    /// <summary>Could not listen (no adapter, radio off, port in use); retrying.</summary>
    Unavailable,
}

/// <summary>
/// Runs an accept loop for a listener on its own thread, handing connections to a <see cref="BridgeServer"/>.
/// When the listener can't be created or accept() fails, it reports <see cref="ListenerState.Unavailable"/> and
/// retries with growing delays. It also renews a working listener (closes it and sets it up again) when
/// <see cref="ListenerRestartPolicy"/> says so: after a resume, after device changes, and every 10 minutes while no
/// phone is connected, since a Bluetooth listener can stop accepting without any error. Renewing closes only the
/// listening socket; connections already accepted have their own sockets and carry on.
/// </summary>
public sealed class ListenerHost : IDisposable
{
    private readonly string _name;
    private readonly Func<IBridgeListener> _factory;
    private readonly BridgeServer _server;
    private readonly IBridgeLog _log;
    private readonly IBridgeClock _clock;
    private readonly ListenerRestartPolicy _policy;
    private readonly object _lock = new();
    private readonly AutoResetEvent _wake = new(false);
    private readonly Timer? _pollTimer;
    private Thread? _thread;
    private IBridgeListener? _listener;
    private ManualResetEventSlim? _stop;
    /// <summary>Why the current listener is being replaced; null while nothing is asked (then a failure is a failure).</summary>
    private string? _restartReason;

    /// <param name="pollMs">How often the restart policy is checked; 0: never on its own (tests call <see cref="Poll"/>).</param>
    public ListenerHost(string name, Func<IBridgeListener> factory, BridgeServer server, IBridgeLog log, int retryMs = 5000,
        IBridgeClock? clock = null, int pollMs = 1000, ListenerRestartPolicy? policy = null)
    {
        _name = name;
        _factory = factory;
        _server = server;
        _log = log;
        _clock = clock ?? new SystemBridgeClock();
        _policy = policy ?? new ListenerRestartPolicy(_clock.NowMs, retryMs);
        if (pollMs > 0) _pollTimer = new Timer(_ => SafePoll(), null, pollMs, pollMs);
    }

    public ListenerState State { get; private set; } = ListenerState.Stopped;

    /// <summary>The listener's description while listening, the error while unavailable.</summary>
    public string Detail { get; private set; } = "";

    /// <summary>Listeners created so far (each start and renewal), for tests and diagnostics.</summary>
    public int ListenersCreated { get; private set; }

    public event Action? StateChanged;

    /// <param name="reason">Logged as "listening again (reason)", e.g. when the user turns accepting back on.</param>
    public void Start(string? reason = null)
    {
        lock (_lock)
        {
            if (_thread is not null) return;
            _stop = new ManualResetEventSlim(false);
            _restartReason = reason;
            var stop = _stop;
            _thread = new Thread(() => Run(stop)) { IsBackground = true, Name = $"{_name} accept" };
            SetState(ListenerState.Starting, "");
            _thread.Start();
        }
    }

    public void Stop()
    {
        Thread? thread;
        lock (_lock)
        {
            thread = _thread;
            if (thread is null) return;
            _thread = null;
            _stop!.Set();
            DisposeListener();
        }
        thread.Join(TimeSpan.FromSeconds(5));
        SetState(ListenerState.Stopped, "");
    }

    // ---- Renewal ----

    /// <summary>Windows resumed from sleep or hibernation: renew shortly, and once more a little later.</summary>
    public void NotifyResumed()
    {
        lock (_lock) _policy.Resumed(_clock.NowMs);
    }

    /// <summary>A device notification (radios coming and going): renew once the burst is over.</summary>
    public void NotifyDevicesChanged()
    {
        lock (_lock) _policy.DevicesChanged(_clock.NowMs);
    }

    /// <summary>Checks the policy and renews the listener if something is due. Called by the poll timer, or by tests.</summary>
    public void Poll()
    {
        string? reason;
        lock (_lock)
        {
            if (_thread is null) return; // stopped: nothing to renew
            reason = _policy.Due(_clock.NowMs, _server.IsConnected);
        }
        if (reason is not null) Restart(reason);
    }

    private void SafePoll()
    {
        try { Poll(); }
        catch (Exception e) { _log.Error($"{_name}: checking the listener failed", e); }
    }

    /// <summary>
    /// Closes the listening socket (deregistering its service) and sets it up again at once, or right away tries again
    /// if it is waiting after a failure. A connection already accepted is not touched.
    /// </summary>
    public void Restart(string reason)
    {
        lock (_lock)
        {
            if (_thread is null) return;
            _restartReason = reason;
            DisposeListener();
            _wake.Set();
        }
    }

    /// <summary>Waits <paramref name="ms"/>, or less if stopped or a restart is asked for.</summary>
    private void Wait(ManualResetEventSlim stop, int ms) => WaitHandle.WaitAny(new[] { stop.WaitHandle, _wake }, ms);

    private void DisposeListener()
    {
        var l = _listener;
        _listener = null;
        if (l is null) return;
        try { l.Dispose(); }
        catch (Exception e) { _log.Warn($"{_name}: closing the listener failed: {e.Message}"); }
    }

    private void Run(ManualResetEventSlim stop)
    {
        while (!stop.IsSet)
        {
            IBridgeListener listener;
            try
            {
                listener = _factory();
            }
            catch (Exception e)
            {
                int delay;
                lock (_lock) delay = _policy.RetryDelay(_clock.NowMs);
                // Log a lasting condition (radio off) once, not every retry.
                if (State != ListenerState.Unavailable || Detail != e.Message)
                    _log.Warn($"{_name}: can't listen: {e.Message} (trying again in {delay / 1000.0:0.#} s)");
                SetState(ListenerState.Unavailable, e.Message);
                Wait(stop, delay);
                continue;
            }
            string? reason;
            lock (_lock)
            {
                if (stop.IsSet) { try { listener.Dispose(); } catch { /* stopping */ } return; }
                _listener = listener;
                reason = _restartReason;
                _restartReason = null;
                _wake.Reset();
                _policy.Started(_clock.NowMs);
                ListenersCreated++;
            }
            _log.Info(reason is null
                ? $"{_name}: listening on {listener.Description}"
                : $"{_name}: listening again ({reason}) on {listener.Description}");
            SetState(ListenerState.Listening, listener.Description);
            try
            {
                while (!stop.IsSet)
                {
                    var transport = listener.Accept();
                    if (stop.IsSet) { transport.Dispose(); break; }
                    _server.Accept(transport);
                }
            }
            catch (Exception e)
            {
                if (stop.IsSet) break;
                bool renewing;
                lock (_lock)
                {
                    renewing = _restartReason is not null;
                    if (ReferenceEquals(_listener, listener)) DisposeListener();
                    else { try { listener.Dispose(); } catch { /* already closed by Restart */ } }
                }
                if (renewing) continue; // closed on purpose: set it up again at once

                int delay;
                lock (_lock) delay = _policy.RetryDelay(_clock.NowMs);
                _log.Warn($"{_name}: accept failed: {e.Message} (setting it up again in {delay / 1000.0:0.#} s)");
                SetState(ListenerState.Unavailable, e.Message);
                Wait(stop, delay);
            }
        }
    }

    private void SetState(ListenerState state, string detail)
    {
        State = state;
        Detail = detail;
        try { StateChanged?.Invoke(); }
        catch (Exception e) { _log.Error("StateChanged handler failed", e); }
    }

    public void Dispose()
    {
        _pollTimer?.Dispose();
        Stop();
    }
}

/// <summary>A connected socket as a transport (TCP here; the app's RFCOMM transport works the same way).</summary>
public sealed class SocketTransport : IBridgeTransport
{
    private readonly Socket _socket;
    private int _disposed;

    public SocketTransport(Socket socket, string remoteDescription)
    {
        _socket = socket;
        RemoteDescription = remoteDescription;
        Stream = new NetworkStream(socket, ownsSocket: false);
    }

    public Stream Stream { get; }
    public string RemoteDescription { get; }

    public void ShutdownOutput()
    {
        try { _socket.Shutdown(SocketShutdown.Send); }
        catch (Exception e) when (e is SocketException or ObjectDisposedException) { }
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref _disposed, 1) != 0) return;
        try { Stream.Dispose(); } catch { /* closing */ }
        try { _socket.Dispose(); } catch { /* closing */ }
    }
}

/// <summary>TCP listener (testing and, later, Wi-Fi): port 47820 by default.</summary>
public sealed class TcpBridgeListener : IBridgeListener
{
    private readonly Socket _socket;

    public TcpBridgeListener(IPAddress address, int port = ProtocolConstants.TcpPort)
    {
        _socket = new Socket(address.AddressFamily, SocketType.Stream, ProtocolType.Tcp);
        try
        {
            _socket.ExclusiveAddressUse = true;
            _socket.Bind(new IPEndPoint(address, port));
            _socket.Listen(4);
        }
        catch
        {
            _socket.Dispose();
            throw;
        }
        Description = $"TCP {_socket.LocalEndPoint}";
    }

    public string Description { get; }

    public IBridgeTransport Accept()
    {
        var s = _socket.Accept();
        s.NoDelay = true;
        return new SocketTransport(s, $"TCP {s.RemoteEndPoint}");
    }

    public void Dispose() => _socket.Dispose();
}
