using PrismaticaBridge.Core;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

public class BluetoothAddressTests
{
    [Theory]
    [InlineData("A4:C3:F0:12:34:56", 0xA4C3F0123456UL)]
    [InlineData(" a4:c3:f0:12:34:56 ", 0xA4C3F0123456UL)]
    public void Parses(string text, ulong expected)
    {
        Assert.True(BluetoothAddress.TryParse(text, out ulong a));
        Assert.Equal(expected, a);
        Assert.Equal("A4:C3:F0:12:34:56", BluetoothAddress.Format(a));
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("A4:C3:F0:12:34")]
    [InlineData("A4:C3:F0:12:34:5G")]
    [InlineData("A4C3:F0:12:34:56:78")]
    [InlineData("00:00:00:00:00:00")]
    public void Rejects(string? text) => Assert.False(BluetoothAddress.TryParse(text, out _));

    [Fact]
    public void FromRemote_OnlyBluetooth()
    {
        Assert.Equal("A4:C3:F0:12:34:56", BluetoothAddress.FromRemote("Bluetooth a4:c3:f0:12:34:56"));
        Assert.Null(BluetoothAddress.FromRemote("Bluetooth")); // the address wasn't known
        Assert.Null(BluetoothAddress.FromRemote("TCP 127.0.0.1:50123"));
        Assert.Null(BluetoothAddress.FromRemote(null));
    }
}

public class PhoneReconnectorTests
{
    private const string Phone = "A4:C3:F0:12:34:56";

    private sealed class Log : IBridgeLog
    {
        public readonly List<string> Lines = new();
        public void Info(string message) { lock (Lines) Lines.Add("I " + message); }
        public void Warn(string message) { lock (Lines) Lines.Add("W " + message); }
        public void Error(string message, Exception? exception = null) { lock (Lines) Lines.Add("E " + message); }
    }

    [Fact]
    public void CanReconnect_OnlyWhenNotConnected_APhoneKnown_AndNotAskingAlready()
    {
        Assert.True(PhoneReconnector.CanReconnect(false, Phone, ReconnectStatus.Idle));
        Assert.True(PhoneReconnector.CanReconnect(false, Phone, ReconnectStatus.Failed)); // try again
        Assert.True(PhoneReconnector.CanReconnect(false, Phone, ReconnectStatus.Waiting));
        Assert.False(PhoneReconnector.CanReconnect(true, Phone, ReconnectStatus.Idle));
        Assert.False(PhoneReconnector.CanReconnect(false, null, ReconnectStatus.Idle)); // never connected over Bluetooth
        Assert.False(PhoneReconnector.CanReconnect(false, "nonsense", ReconnectStatus.Idle));
        Assert.False(PhoneReconnector.CanReconnect(false, Phone, ReconnectStatus.Asking));
    }

    [Fact]
    public async Task Answered_AskingThenWaiting_ThenIdleWhenThePhoneConnects()
    {
        var log = new Log();
        ulong rang = 0;
        var gate = new TaskCompletionSource();
        var r = new PhoneReconnector(async (a, _) => { rang = a; await gate.Task; }, log);
        var statuses = new List<ReconnectStatus>();
        r.Changed += () => { lock (statuses) statuses.Add(r.Status); };

        var ring = r.RingAsync(Phone);
        Assert.Equal(ReconnectStatus.Asking, r.Status);
        Assert.Equal(PhoneReconnector.AskingText, r.StatusText);
        Assert.False(await r.RingAsync(Phone)); // one at a time
        gate.SetResult();
        Assert.True(await ring);
        Assert.Equal(0xA4C3F0123456UL, rang);
        Assert.Equal(ReconnectStatus.Waiting, r.Status);
        r.OnConnected();
        Assert.Equal(ReconnectStatus.Idle, r.Status);
        Assert.Null(r.StatusText);
        Assert.Equal(new[] { ReconnectStatus.Asking, ReconnectStatus.Waiting, ReconnectStatus.Idle }, statuses);
        Assert.Contains(log.Lines, l => l.StartsWith("I reconnect: the phone answered"));
    }

    [Fact]
    public async Task NotReached_Failed_WithTheMessage()
    {
        var log = new Log();
        var r = new PhoneReconnector((_, _) => throw new IOException("host is down"), log);
        Assert.False(await r.RingAsync(Phone));
        Assert.Equal(ReconnectStatus.Failed, r.Status);
        Assert.Equal("The phone didn't answer: is Prismatica's PC bridge on and Bluetooth on?", r.StatusText);
        Assert.Contains(log.Lines, l => l == "W reconnect: no answer: host is down");
    }

    [Fact]
    public async Task TimesOut_AndCancelsTheRing()
    {
        var cancelled = new TaskCompletionSource();
        var r = new PhoneReconnector(async (_, token) =>
        {
            token.Register(() => cancelled.TrySetResult());
            await Task.Delay(Timeout.Infinite, token);
        }, new Log(), timeoutMs: 100);
        Assert.False(await r.RingAsync(Phone));
        Assert.Equal(ReconnectStatus.Failed, r.Status);
        Assert.Same(cancelled.Task, await Task.WhenAny(cancelled.Task, Task.Delay(5000)));
    }

    [Fact]
    public async Task ThePhoneConnectingDuringTheRing_LeavesItIdle()
    {
        var gate = new TaskCompletionSource();
        var r = new PhoneReconnector(async (_, _) => await gate.Task, new Log());
        var ring = r.RingAsync(Phone);
        r.OnConnected(); // e.g. the phone came back on its own
        gate.SetResult();
        await ring;
        Assert.Equal(ReconnectStatus.Idle, r.Status);
    }

    [Fact]
    public async Task NoAddress_NothingRung()
    {
        bool rang = false;
        var r = new PhoneReconnector((_, _) => { rang = true; return Task.CompletedTask; }, new Log());
        Assert.False(await r.RingAsync("TCP"));
        Assert.False(rang);
        Assert.Equal(ReconnectStatus.Idle, r.Status);
    }

    [Fact]
    public void TheDoorbell_IsTheServiceTheDocNames() =>
        Assert.Equal(new Guid("b8f1d1a4-5e3c-4c0e-9a3b-7d2f6c41e9a8"), ProtocolConstants.DoorbellUuid);
}

public class PhoneConnectedEventTests : IDisposable
{
    private readonly BridgeServer _server = new(new BridgeServerOptions { TickIntervalMs = 0 }, new FakeAudio(), new ManualClock());

    public void Dispose() => _server.Shutdown(TimeSpan.FromMilliseconds(200));

    [Fact]
    public void Hello_RaisesIt_WithTheNameAndWhereFrom()
    {
        var seen = new List<(string, string)>();
        _server.PhoneConnected += (name, remote) => { lock (seen) seen.Add((name, remote)); };
        using var phone = new TestPhone(_server);
        phone.Hello("Pixel 9 Pro");
        SpinWait.SpinUntil(() => { lock (seen) return seen.Count > 0; }, 5000);
        Assert.Equal(("Pixel 9 Pro", "phone"), Assert.Single(seen));
    }
}
