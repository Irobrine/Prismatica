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
/// When the listener can't be created or fails, it reports <see cref="ListenerState.Unavailable"/> and retries.
/// </summary>
public sealed class ListenerHost : IDisposable
{
    private readonly string _name;
    private readonly Func<IBridgeListener> _factory;
    private readonly BridgeServer _server;
    private readonly IBridgeLog _log;
    private readonly int _retryMs;
    private readonly object _lock = new();
    private Thread? _thread;
    private IBridgeListener? _listener;
    private ManualResetEventSlim? _stop;

    public ListenerHost(string name, Func<IBridgeListener> factory, BridgeServer server, IBridgeLog log, int retryMs = 5000)
    {
        _name = name;
        _factory = factory;
        _server = server;
        _log = log;
        _retryMs = retryMs;
    }

    public ListenerState State { get; private set; } = ListenerState.Stopped;

    /// <summary>The listener's description while listening, the error while unavailable.</summary>
    public string Detail { get; private set; } = "";

    public event Action? StateChanged;

    public void Start()
    {
        lock (_lock)
        {
            if (_thread is not null) return;
            _stop = new ManualResetEventSlim(false);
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
                // Log a lasting condition (radio off) once, not every retry.
                if (State != ListenerState.Unavailable || Detail != e.Message) _log.Warn($"{_name}: can't listen: {e.Message}");
                SetState(ListenerState.Unavailable, e.Message);
                stop.Wait(_retryMs);
                continue;
            }
            lock (_lock)
            {
                if (stop.IsSet) { try { listener.Dispose(); } catch { /* stopping */ } return; }
                _listener = listener;
            }
            _log.Info($"{_name}: listening on {listener.Description}");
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
                _log.Warn($"{_name}: accept failed: {e.Message}");
                SetState(ListenerState.Unavailable, e.Message);
                lock (_lock) DisposeListener();
                stop.Wait(_retryMs);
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

    public void Dispose() => Stop();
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
