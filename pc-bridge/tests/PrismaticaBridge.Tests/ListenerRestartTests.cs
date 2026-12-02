using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

public class ListenerRestartPolicyTests
{
    private const long Min = 60_000;

    [Fact]
    public void Resume_RenewsAfter3s_AndAgainAfter15s()
    {
        var p = new ListenerRestartPolicy(0);
        p.Resumed(1000);
        Assert.Null(p.Due(3999, connected: false));
        Assert.Equal("resumed from sleep", p.Due(4000, connected: false));
        Assert.Null(p.Due(4001, connected: false));
        Assert.Null(p.Due(15_999, connected: false));
        Assert.Equal("resumed from sleep, second check", p.Due(16_000, connected: false));
        Assert.Null(p.Due(20_000, connected: false));
        Assert.Equal(0, p.PendingCount);
    }

    [Fact]
    public void DeviceChanges_AreDebounced_IntoOneRenewal()
    {
        var p = new ListenerRestartPolicy(0);
        p.DevicesChanged(0);
        p.DevicesChanged(1000);
        p.DevicesChanged(2000);
        Assert.Equal(1, p.PendingCount);
        Assert.Null(p.Due(4999, connected: false)); // 3 s after the last event
        Assert.Equal("Bluetooth devices changed", p.Due(5000, connected: false));
        Assert.Null(p.Due(9000, connected: false));
    }

    [Fact]
    public void DeviceChanges_ThatNeverStop_RenewWithin10s()
    {
        var p = new ListenerRestartPolicy(0);
        string? due = null;
        long at = -1;
        for (long t = 0; t <= 20_000 && due is null; t += 500)
        {
            p.DevicesChanged(t);
            due = p.Due(t, connected: false);
            if (due is not null) at = t;
        }
        Assert.Equal(10_000, at);
        // A new burst after that starts its own window.
        p.DevicesChanged(30_000);
        Assert.Equal("Bluetooth devices changed", p.Due(33_000, connected: false));
    }

    [Fact]
    public void IdleWatchdog_Every10Minutes_WithoutAPhone()
    {
        var p = new ListenerRestartPolicy(0);
        p.Started(0);
        Assert.Null(p.Due(10 * Min - 1, connected: false));
        Assert.NotNull(p.Due(10 * Min, connected: false));
        p.Started(10 * Min); // the host set it up again
        Assert.Null(p.Due(15 * Min, connected: false));
        Assert.NotNull(p.Due(20 * Min, connected: false));
    }

    [Fact]
    public void NothingIsRenewed_WhileAPhoneIsConnected_AndWhatCameDueWaitsForTheEnd()
    {
        var p = new ListenerRestartPolicy(0);
        p.Started(0);
        p.Resumed(1000);
        p.DevicesChanged(2000);
        for (long t = 0; t <= 60 * Min; t += 1000) Assert.Null(p.Due(t, connected: true)); // an hour of streaming
        // Connection over: one renewal for everything that came due, then the idle clock starts over.
        Assert.NotNull(p.Due(60 * Min + 1000, connected: false));
        Assert.Equal(0, p.PendingCount);
        Assert.Null(p.Due(60 * Min + 2000, connected: false));
        Assert.Null(p.Due(70 * Min, connected: false));
        Assert.NotNull(p.Due(70 * Min + 1000, connected: false));
    }

    [Fact]
    public void IdleWatchdog_CountsFromTheEndOfAConnection()
    {
        var p = new ListenerRestartPolicy(0);
        p.Started(0);
        Assert.Null(p.Due(9 * Min, connected: true));
        Assert.Null(p.Due(30 * Min, connected: true));
        Assert.Null(p.Due(31 * Min, connected: false)); // just ended: not at once (the phone may be reconnecting)
        Assert.Null(p.Due(40 * Min, connected: false));
        Assert.NotNull(p.Due(41 * Min, connected: false));
    }

    [Fact]
    public void Failures_BackOff_AndAStableListenerStartsOver()
    {
        var p = new ListenerRestartPolicy(0, baseRetryMs: 5000);
        var delays = Enumerable.Range(0, 7).Select(i => p.RetryDelay(i * 1000)).ToArray();
        Assert.Equal(new[] { 5000, 10_000, 20_000, 40_000, 60_000, 60_000, 60_000 }, delays);

        // Up again but failing within a minute: the count goes on.
        p.Started(100_000);
        Assert.Equal(60_000, p.RetryDelay(130_000));
        // Up for a minute since the last failure: back to the first delay.
        p.Started(200_000);
        Assert.Equal(5000, p.RetryDelay(260_000));
        Assert.Equal(10_000, p.RetryDelay(261_000));
    }
}

public class ListenerHostTests : IDisposable
{
    private readonly ManualClock _clock = new();
    private readonly BridgeServer _server;
    private readonly ListLog _log = new();
    private readonly ConcurrentQueue<FakeListener> _created = new();
    private int _failCreates;
    private bool _failAccepts;
    private ListenerHost? _host;

    public ListenerHostTests()
    {
        _server = new BridgeServer(new BridgeServerOptions { TickIntervalMs = 0 }, new FakeAudio(), _clock);
    }

    public void Dispose()
    {
        _host?.Dispose();
        _server.Shutdown(TimeSpan.FromMilliseconds(200));
    }

    private ListenerHost StartHost(int retryMs = 5000)
    {
        _host = new ListenerHost("Bluetooth", () =>
        {
            if (Interlocked.Decrement(ref _failCreates) >= 0) throw new IOException("no radio");
            var l = new FakeListener(_created.Count + 1, _failAccepts);
            _created.Enqueue(l);
            return l;
        }, _server, _log, retryMs, _clock, pollMs: 0);
        _host.Start();
        return _host;
    }

    private static void Eventually(Func<bool> condition, string what)
    {
        var sw = System.Diagnostics.Stopwatch.StartNew();
        while (!condition())
        {
            if (sw.ElapsedMilliseconds > 5000) Assert.Fail("timed out waiting for " + what);
            Thread.Sleep(5);
        }
    }

    private void WaitListening(int count)
    {
        Eventually(() => _host!.ListenersCreated == count && _host.State == ListenerState.Listening, $"listener #{count}");
    }

    [Fact]
    public void Resume_RenewsTheListener_Twice()
    {
        var host = StartHost();
        WaitListening(1);
        host.NotifyResumed();
        _clock.NowMs = 2999;
        host.Poll();
        Thread.Sleep(50);
        Assert.Equal(1, host.ListenersCreated);
        _clock.NowMs = 3000;
        host.Poll();
        WaitListening(2);
        Assert.True(_created.First().Disposed); // the old socket closed, SDP record removed
        Assert.Contains(_log.Lines, l => l.Contains("listening again (resumed from sleep)"));
        _clock.NowMs = 15_000;
        host.Poll();
        WaitListening(3);
        Assert.Contains(_log.Lines, l => l.Contains("listening again (resumed from sleep, second check)"));
    }

    [Fact]
    public void DeviceChangeBurst_RenewsOnce()
    {
        var host = StartHost();
        WaitListening(1);
        for (int t = 0; t <= 2000; t += 100)
        {
            _clock.NowMs = t;
            host.NotifyDevicesChanged();
            host.Poll();
        }
        Thread.Sleep(50);
        Assert.Equal(1, host.ListenersCreated);
        _clock.NowMs = 5000;
        host.Poll();
        WaitListening(2);
        _clock.NowMs = 9000;
        host.Poll();
        Thread.Sleep(50);
        Assert.Equal(2, host.ListenersCreated);
    }

    [Fact]
    public void IdleWatchdog_RenewsWithoutAPhone_ButNotDuringAConnection()
    {
        var host = StartHost();
        WaitListening(1);
        _clock.NowMs = 10 * 60_000;
        host.Poll();
        WaitListening(2);

        // A phone connects (over the in-memory pipe, as the accepted socket would hand it over).
        var phone = new TestPhone(_server);
        phone.Hello();
        Assert.True(_server.IsConnected);
        for (int m = 11; m <= 60; m++)
        {
            _clock.NowMs = m * 60_000;
            host.Poll();
        }
        host.NotifyResumed();
        _clock.NowMs = 61 * 60_000;
        host.Poll();
        Thread.Sleep(50);
        Assert.Equal(2, host.ListenersCreated);
        phone.ExpectNothingQueued(); // the connection is untouched

        phone.Dispose();
        Eventually(() => !_server.IsConnected, "disconnect");
        host.Poll(); // the resume that came due meanwhile: now
        WaitListening(3);
    }

    [Fact]
    public void AcceptFailures_Restart_WithGrowingDelays()
    {
        _failAccepts = true;
        var policy = new ListenerRestartPolicy(0, baseRetryMs: 10);
        _host = new ListenerHost("Bluetooth", () =>
        {
            var l = new FakeListener(_created.Count + 1, _failAccepts);
            _created.Enqueue(l);
            return l;
        }, _server, _log, 10, _clock, pollMs: 0, policy: policy);
        _host.Start();
        Eventually(() => _host.ListenersCreated >= 4, "retries");
        Assert.True(policy.Failures >= 3);
        Assert.Contains(_log.Lines, l => l.Contains("accept failed: radio went away (setting it up again in"));
        Assert.All(_created.Take(3), l => Assert.True(l.Disposed));

        _failAccepts = false; // the radio is back: the next one stays up
        Eventually(() => _host.State == ListenerState.Listening && !_created.Last().FailAccept, "a working listener");
    }

    [Fact]
    public void CreateFailures_BackOff_AndAResumeTriesAtOnce()
    {
        _failCreates = 2;
        var host = StartHost(retryMs: 60_000); // a long wait: only a renewal request ends it early
        Eventually(() => host.State == ListenerState.Unavailable, "unavailable");
        Assert.Contains(_log.Lines, l => l.Contains("can't listen: no radio (trying again in 60 s)"));
        host.Restart("test"); // as a resume or device change would
        Eventually(() => Volatile.Read(ref _failCreates) == 0, "a second try at once, failing too");
        Thread.Sleep(50);
        Assert.Equal(0, host.ListenersCreated);
        Assert.Equal(ListenerState.Unavailable, host.State);
        host.Restart("test again");
        WaitListening(1);
        Assert.Contains(_log.Lines, l => l.Contains("listening again (test again)"));
    }

    [Fact]
    public void Stopped_Host_IsNotRenewed()
    {
        var host = StartHost();
        WaitListening(1);
        host.Stop();
        host.NotifyResumed();
        _clock.NowMs = 20_000;
        host.Poll();
        host.Restart("nothing to restart");
        Thread.Sleep(50);
        Assert.Equal(ListenerState.Stopped, host.State);
        Assert.Equal(1, host.ListenersCreated);
    }

    [Fact]
    public void StartWithAReason_IsLoggedAsListeningAgain()
    {
        _host = new ListenerHost("Bluetooth", () => new FakeListener(1, false), _server, _log, 5000, _clock, pollMs: 0);
        _host.Start("accepting connections turned on");
        WaitListening(1);
        Assert.Contains(_log.Lines, l => l.Contains("listening again (accepting connections turned on)"));
    }

    /// <summary>
    /// Renewing closes only the listening socket: a connection it accepted keeps working. Over real loopback TCP
    /// sockets (the same Winsock rule as RFCOMM: accept() returns an independent socket).
    /// </summary>
    [Fact]
    public void Renewal_DoesNotTouchAnAcceptedConnection_RealSockets()
    {
        _host = new ListenerHost("TCP", () => new TcpBridgeListener(IPAddress.Loopback, 0), _server, _log, 5000, _clock, pollMs: 0);
        _host.Start();
        Eventually(() => _host.State == ListenerState.Listening, "listening");
        int port = int.Parse(_host.Detail[(_host.Detail.LastIndexOf(':') + 1)..]);

        using var client = new TcpClient();
        client.Connect(IPAddress.Loopback, port);
        var net = client.GetStream();
        var reader = new MessageReader(net);
        net.Write(MessageCodec.Encode(new HelloMessage(1, 0, "Pixel", "9.9")));
        Assert.IsType<WelcomeMessage>(reader.Read());
        Assert.IsType<OutputMessage>(reader.Read());
        Eventually(() => _server.IsConnected, "connected");

        _host.Restart("test");
        Eventually(() => _host.ListenersCreated == 2 && _host.State == ListenerState.Listening, "renewed");
        int newPort = int.Parse(_host.Detail[(_host.Detail.LastIndexOf(':') + 1)..]);

        net.Write(MessageCodec.Encode(new PingMessage(42)));
        Assert.Equal(new PongMessage(42), reader.Read());
        Assert.True(_server.IsConnected);

        // And the new listener accepts (a second phone replaces the first, as usual).
        using var second = new TcpClient();
        second.Connect(IPAddress.Loopback, newPort);
        var net2 = second.GetStream();
        net2.Write(MessageCodec.Encode(new HelloMessage(1, 0, "Pixel 2", "9.9")));
        Assert.IsType<WelcomeMessage>(new MessageReader(net2).Read());
    }

    private sealed class FakeListener : IBridgeListener
    {
        private readonly ManualResetEventSlim _closed = new(false);

        public FakeListener(int n, bool failAccept)
        {
            Description = $"fake channel {n}";
            FailAccept = failAccept;
        }

        public string Description { get; }
        public bool FailAccept { get; }
        public bool Disposed => _closed.IsSet;

        public IBridgeTransport Accept()
        {
            if (FailAccept) throw new IOException("radio went away");
            _closed.Wait(); // like a blocked accept(): returns only by the socket being closed
            throw new ObjectDisposedException("listener");
        }

        public void Dispose() => _closed.Set();
    }

    private sealed class ListLog : IBridgeLog
    {
        private readonly ConcurrentQueue<string> _lines = new();
        public IReadOnlyCollection<string> Lines => _lines;
        public void Info(string message) => _lines.Enqueue("INFO " + message);
        public void Warn(string message) => _lines.Enqueue("WARN " + message);
        public void Error(string message, Exception? exception = null) => _lines.Enqueue("ERROR " + message);
    }
}
