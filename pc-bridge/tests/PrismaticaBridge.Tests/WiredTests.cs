using System.IO.Compression;
using System.Text.Json;
using PrismaticaBridge.Core;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

/// <summary>The phone moving its session between links (Bluetooth ↔ USB): the newer connection wins, nothing flashes.</summary>
public class LinkSwitchTests : IDisposable
{
    private readonly ManualClock _clock = new();
    private readonly FakeAudio _audio = new();
    private readonly ListLog _log = new();
    private readonly BridgeServer _server;

    public LinkSwitchTests()
    {
        _server = new BridgeServer(new BridgeServerOptions { TickIntervalMs = 0, SwitchGraceMs = 5000 }, _audio, _clock, _log);
    }

    public void Dispose() => _server.Shutdown(TimeSpan.FromMilliseconds(200));

    internal sealed class ListLog : IBridgeLog
    {
        public readonly List<string> Lines = new();
        public void Info(string message) { lock (Lines) Lines.Add("I " + message); }
        public void Warn(string message) { lock (Lines) Lines.Add("W " + message); }
        public void Error(string message, Exception? exception = null) { lock (Lines) Lines.Add("E " + message); }
        public void Debug(string message) { lock (Lines) Lines.Add("D " + message); }
        public string[] Snapshot() { lock (Lines) return Lines.ToArray(); }
    }

    private static void Sync(TestPhone phone, ulong token)
    {
        phone.Send(new PingMessage(token));
        while (phone.Next() is not PongMessage pong || pong.Token != token) { }
    }

    private static readonly NowPlayingMessage Song = new("Golden Echoes", "Lumen", "Album", NowPlayingFlags.Playing, RepeatMode.Off, 200_000, 1000, "song-1");

    /// <summary>A session with something in it: now playing, a queue, lists.</summary>
    private static void SetUpSession(TestPhone phone)
    {
        phone.Send(Song);
        phone.Send(new QueueMessage(3, 10, 4));
        phone.Send(new ListsMessage(1, new[] { new ListEntry("songs", ListKind.LibrarySongs, "Songs", 120) }));
        Sync(phone, 1);
    }

    [Fact]
    public void ByeOnTheOldLink_ThenHelloOnTheNew_KeepsTheSessionShown()
    {
        var bt = new TestPhone(_server, "Bluetooth A4:C3:F0:12:34:56");
        bt.Hello("Pixel 9 Pro");
        SetUpSession(bt);
        int changes = 0;
        var disconnectedSeen = false;
        _server.Changed += () =>
        {
            Interlocked.Increment(ref changes);
            if (!_server.GetSnapshot().Connected) disconnectedSeen = true;
        };

        // The phone moves to the wire: BYE 0 on Bluetooth, the Bluetooth link closes.
        bt.Send(new ByeMessage(ByeReason.Normal, "moving to USB"));
        bt.Dispose();
        SpinWait.SpinUntil(() => !_server.IsConnected, 5000);
        var between = _server.GetSnapshot();
        Assert.True(between.Connected);           // no "disconnected" in the window
        Assert.True(between.Switching);
        Assert.Equal("Pixel 9 Pro", between.PhoneName);
        Assert.Equal(LinkKind.Bluetooth, between.Link);
        Assert.Equal(10, between.Queue!.Count);   // still showing the queue and the lists
        Assert.Single(between.Lists!.Lists);

        _clock.NowMs += 1500;
        _server.Tick();
        using var usb = new TestPhone(_server, "TCP 127.0.0.1:50123");
        usb.Hello("Pixel 9 Pro");
        var after = _server.GetSnapshot();
        Assert.True(after.Connected);
        Assert.False(after.Switching);
        Assert.Equal(LinkKind.Usb, after.Link);
        Assert.Equal("Golden Echoes", after.NowPlaying!.Message.Title); // carried over until the phone sends it again
        Assert.Equal(10, after.Queue!.Count);
        Assert.Single(after.Lists!.Lists);
        Assert.False(disconnectedSeen);

        // The grace running out later changes nothing: the new session is the phone's.
        _clock.NowMs += 10_000;
        _server.Tick();
        Assert.True(_server.GetSnapshot().Connected);
        Assert.Contains(_log.Snapshot(), l => l.Contains("continuing #"));
    }

    [Fact]
    public void HelloOnTheNewLink_WhileTheOldIsUp_ReplacesIt_AndTheOldEndingStopsNothing()
    {
        using var usb = new TestPhone(_server, "TCP 127.0.0.1:50123");
        usb.Hello("Pixel 9 Pro");
        SetUpSession(usb);

        // The wire is pulled: the phone is back on Bluetooth before the PC noticed the USB link went.
        using var bt = new TestPhone(_server, "Bluetooth A4:C3:F0:12:34:56");
        bt.Hello("Pixel 9 Pro");
        Assert.IsType<ByeMessage>(usb.Next()); // the old one is told it was replaced (BYE 2)
        bt.Send(new StreamOpenMessage(7, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f));
        Sync(bt, 2);
        Assert.Single(_server.GetSnapshot().Streams);

        // The old link ending now must not touch the new session or its stream.
        usb.Dispose();
        Thread.Sleep(100);
        _server.Tick();
        var snap = _server.GetSnapshot();
        Assert.True(snap.Connected);
        Assert.False(snap.Switching);
        Assert.Equal(LinkKind.Bluetooth, snap.Link);
        Assert.Single(snap.Streams);
        Assert.Equal(7u, snap.Streams[0].StreamId);
        Assert.Equal(10, snap.Queue!.Count);
        Assert.Single(_audio.Outputs, o => !o.Disposed);
    }

    [Fact]
    public void ThePhoneNotComingBack_IsDisconnectedAfterTheGrace()
    {
        var bt = new TestPhone(_server, "Bluetooth A4:C3:F0:12:34:56");
        bt.Hello("Pixel 9 Pro");
        SetUpSession(bt);
        bt.Dispose();
        SpinWait.SpinUntil(() => !_server.IsConnected, 5000);
        Assert.True(_server.GetSnapshot().Switching);
        _clock.NowMs += 4999;
        _server.Tick();
        Assert.True(_server.GetSnapshot().Connected);
        _clock.NowMs += 2;
        _server.Tick();
        var snap = _server.GetSnapshot();
        Assert.False(snap.Connected);
        Assert.Null(snap.Queue);

        // Back later: a fresh session (nothing carried over).
        using var again = new TestPhone(_server, "Bluetooth A4:C3:F0:12:34:56");
        again.Hello("Pixel 9 Pro");
        Assert.Null(_server.GetSnapshot().Queue);
    }

    [Fact]
    public void AnotherPhone_DoesNotTakeTheSession()
    {
        var a = new TestPhone(_server, "Bluetooth A4:C3:F0:12:34:56");
        a.Hello("Pixel 9 Pro");
        SetUpSession(a);
        a.Dispose();
        SpinWait.SpinUntil(() => !_server.IsConnected, 5000);
        using var b = new TestPhone(_server, "TCP 127.0.0.1:50999");
        b.Hello("Galaxy S24");
        var snap = _server.GetSnapshot();
        Assert.Equal("Galaxy S24", snap.PhoneName);
        Assert.Null(snap.Queue);
        Assert.Null(snap.NowPlaying);
    }

    [Fact]
    public void DisconnectOnThePc_HasNoGrace()
    {
        using var bt = new TestPhone(_server, "Bluetooth A4:C3:F0:12:34:56");
        bt.Hello("Pixel 9 Pro");
        SetUpSession(bt);
        _server.Disconnect(ByeReason.DisconnectedByUser, "disconnected on the PC");
        Assert.False(_server.GetSnapshot().Connected);
        Assert.IsType<ByeMessage>(bt.Next());
        bt.ExpectEnd();
        SpinWait.SpinUntil(() => _log.Snapshot().Any(l => l.Contains("ended")), 3000);
        Assert.False(_server.GetSnapshot().Connected);
    }

    [Fact]
    public void AConnectionClosedBeforeHello_IsQuiet()
    {
        var probe = new TestPhone(_server, "TCP 127.0.0.1:50200");
        probe.Dispose(); // the phone checking the wired link answers
        SpinWait.SpinUntil(() => _log.Snapshot().Any(l => l.Contains("before HELLO")), 3000);
        var lines = _log.Snapshot();
        Assert.Contains(lines, l => l.StartsWith("D ") && l.Contains("closed before HELLO"));
        Assert.DoesNotContain(lines, l => l.StartsWith("I ") || l.StartsWith("W "));
        Assert.False(_server.GetSnapshot().Connected);
    }
}

public class LinkKindTests
{
    [Theory]
    [InlineData("Bluetooth A4:C3:F0:12:34:56", LinkKind.Bluetooth)]
    [InlineData("Bluetooth", LinkKind.Bluetooth)]
    [InlineData("TCP 127.0.0.1:50123", LinkKind.Usb)]
    [InlineData("TCP [::1]:50123", LinkKind.Usb)]
    [InlineData("TCP 127.0.0.1", LinkKind.Usb)]
    [InlineData("TCP 192.168.1.20:50123", LinkKind.Network)]
    [InlineData(null, LinkKind.None)]
    public void FromTheRemote(string? remote, LinkKind kind) => Assert.Equal(kind, LinkKinds.Of(remote));

    [Fact]
    public void Described() =>
        Assert.Equal(("over USB", "over Bluetooth"), (LinkKinds.Describe(LinkKind.Usb), LinkKinds.Describe(LinkKind.Bluetooth)));
}

public class AdbParsingTests
{
    [Fact]
    public void DevicesList_WithDetails_DaemonLines_AndStates()
    {
        const string output =
            "* daemon not running; starting now at tcp:5037\r\n" +
            "* daemon started successfully\r\n" +
            "List of devices attached\r\n" +
            "R5CT1234567            device usb:1-1 product:komodo model:Pixel_9_Pro device:komodo transport_id:3\r\n" +
            "0123456789ABCDEF       unauthorized usb:1-2 transport_id:4\r\n" +
            "emulator-5554          offline transport_id:1\r\n" +
            "ZY22ABCDEF             no permissions (missing udev rules?); see [http://developer.android.com/tools/device.html] usb:1-3 transport_id:5\r\n" +
            "\r\n";
        var d = Adb.ParseDevices(output);
        Assert.Equal(4, d.Count);
        Assert.Equal(("R5CT1234567", "device", "Pixel 9 Pro", "3"), (d[0].Serial, d[0].State, d[0].Name, d[0].TransportId));
        Assert.True(d[0].Ready);
        Assert.True(d[1].Unauthorized);
        Assert.Equal("0123456789ABCDEF", d[1].Name); // no model: the serial
        Assert.Equal("offline", d[2].State);
        Assert.Equal("no permissions", d[3].State);
        Assert.False(d[3].Ready);
    }

    [Fact]
    public void DevicesList_Empty() => Assert.Empty(Adb.ParseDevices("List of devices attached\n\n"));

    [Fact]
    public void AttachKey_ChangesWithTheTransport() =>
        Assert.NotEqual(new AdbDevice("X", "device", TransportId: "3").AttachKey, new AdbDevice("X", "device", TransportId: "9").AttachKey);

    [Theory]
    [InlineData("UsbFfs tcp:47820 tcp:47820\n", true)]
    [InlineData("(reverse) tcp:47820 tcp:47820\r\n", true)]
    [InlineData("UsbFfs tcp:8081 tcp:8081\nUsbFfs tcp:47820 tcp:47820\n", true)]
    [InlineData("UsbFfs tcp:8081 tcp:8081\n", false)]
    [InlineData("UsbFfs tcp:47820 tcp:47821\n", false)]
    [InlineData("", false)]
    public void ReverseList(string output, bool has) => Assert.Equal(has, Adb.HasReverse(output, "tcp:47820", "tcp:47820"));
}

public class FindAdbTests
{
    [Fact]
    public void Order_IsPath_ThenTheSdk_ThenTheDownloaded()
    {
        var c = Adb.Candidates(@"C:\Tools;  ;""C:\Quoted Dir"";C:\Other", @"C:\Users\me\AppData\Local");
        Assert.Equal(new[]
        {
            @"C:\Tools\adb.exe",
            @"C:\Quoted Dir\adb.exe",
            @"C:\Other\adb.exe",
            @"C:\Users\me\AppData\Local\Android\Sdk\platform-tools\adb.exe",
            @"C:\Users\me\AppData\Local\PrismaticaBridge\platform-tools\adb.exe",
        }, c);
    }

    [Fact]
    public void TheFirstThatExists_Wins()
    {
        var c = Adb.Candidates(@"C:\Tools", @"C:\L");
        Assert.Equal(@"C:\L\Android\Sdk\platform-tools\adb.exe", Adb.Find(c, p => p.Contains("Sdk") || p.Contains("PrismaticaBridge")));
        Assert.Equal(@"C:\Tools\adb.exe", Adb.Find(c, _ => true));
        Assert.Null(Adb.Find(c, _ => false));
        Assert.Equal(@"C:\L\PrismaticaBridge\platform-tools\adb.exe", Adb.Find(Adb.Candidates(null, @"C:\L"), p => p.Contains("PrismaticaBridge")));
    }
}

/// <summary>The adb side with a fake adb: what it runs, when, and what the window is told.</summary>
public class AdbBridgeTests
{
    private sealed class FakeAdb : IAdbRunner
    {
        public readonly List<string> Calls = new();
        public string Devices = "List of devices attached\n";
        public string ReverseList = "";
        public bool StartFails;
        public bool ReverseFails;

        public Task<AdbResult> RunAsync(string adb, IReadOnlyList<string> args, TimeSpan timeout, CancellationToken token)
        {
            string line = string.Join(' ', args);
            lock (Calls) Calls.Add(line);
            Assert.True(timeout > TimeSpan.Zero && timeout <= TimeSpan.FromSeconds(10)); // every call has a timeout
            Assert.DoesNotContain("kill-server", line);                                 // never: others share it
            AdbResult r = line switch
            {
                "start-server" => StartFails ? new AdbResult(-1, "", Error: "not found") : new AdbResult(0, ""),
                "devices -l" => new AdbResult(0, Devices),
                _ when line.EndsWith("reverse --list") => new AdbResult(0, ReverseList),
                _ when line.Contains("reverse --remove") => new AdbResult(0, ""),
                _ when line.Contains(" reverse ") => ReverseFails ? new AdbResult(1, "error: closed") : new AdbResult(0, "47820"),
                _ => new AdbResult(1, "unknown"),
            };
            return Task.FromResult(r);
        }

        public int Count(string what) { lock (Calls) return Calls.Count(c => c == what); }
    }

    private const string Pixel = "R5CT1234567  device usb:1-1 product:komodo model:Pixel_9_Pro device:komodo transport_id:3\n";

    private static (AdbBridge Bridge, FakeAdb Adb) Make(string? adbPath = @"C:\adb.exe")
    {
        var fake = new FakeAdb();
        return (new AdbBridge(fake, () => adbPath, NullBridgeLog.Instance), fake);
    }

    [Fact]
    public async Task NoAdb_NeedsTheTools_AndRunsNothing()
    {
        var (b, adb) = Make(adbPath: null);
        await b.PollAsync(CancellationToken.None);
        Assert.Equal(WiredState.NeedsTools, b.Status.State);
        Assert.Empty(adb.Calls);
        Assert.Equal("Wired: needs Google's Android platform-tools", b.Status.Describe());
    }

    [Fact]
    public async Task AReadyPhone_IsReversedOncePerAttach()
    {
        var (b, adb) = Make();
        adb.Devices += Pixel;
        await b.PollAsync(CancellationToken.None);
        await b.PollAsync(CancellationToken.None);
        Assert.Equal(1, adb.Count("start-server"));
        Assert.Equal(1, adb.Count("-s R5CT1234567 reverse tcp:47820 tcp:47820"));
        Assert.Equal(new WiredStatus(WiredState.Ready, "Pixel 9 Pro"), b.Status);
        Assert.Equal("Wired: ready (Pixel 9 Pro)", b.Status.Describe());

        // Unplugged and plugged back in: a new transport id, reversed again.
        adb.Devices = "List of devices attached\n";
        await b.PollAsync(CancellationToken.None);
        Assert.Equal(WiredState.NoPhone, b.Status.State);
        Assert.Empty(b.Reversed);
        adb.Devices = "List of devices attached\n" + Pixel.Replace("transport_id:3", "transport_id:4");
        await b.PollAsync(CancellationToken.None);
        Assert.Equal(2, adb.Count("-s R5CT1234567 reverse tcp:47820 tcp:47820"));
    }

    [Fact]
    public async Task AReverseThatWentAway_IsSetAgain()
    {
        var (b, adb) = Make();
        adb.Devices += Pixel;
        adb.ReverseList = "UsbFfs tcp:47820 tcp:47820\n";
        for (int i = 0; i < AdbBridge.VerifyEveryPolls; i++) await b.PollAsync(CancellationToken.None);
        Assert.Equal(1, adb.Count("-s R5CT1234567 reverse --list"));
        Assert.Equal(1, adb.Count("-s R5CT1234567 reverse tcp:47820 tcp:47820")); // still there: not again
        adb.ReverseList = ""; // e.g. adb's server restarted by another tool
        for (int i = 0; i < AdbBridge.VerifyEveryPolls; i++) await b.PollAsync(CancellationToken.None);
        Assert.Equal(2, adb.Count("-s R5CT1234567 reverse tcp:47820 tcp:47820"));
    }

    [Fact]
    public async Task Unauthorized_AsksToAllowDebugging()
    {
        var (b, adb) = Make();
        adb.Devices += "0123456789ABCDEF  unauthorized usb:1-2 transport_id:4\n";
        await b.PollAsync(CancellationToken.None);
        Assert.Equal(WiredState.Unauthorized, b.Status.State);
        Assert.Equal("Wired: allow USB debugging on the phone (check its screen)", b.Status.Describe());
        Assert.Equal(0, adb.Count("-s 0123456789ABCDEF reverse tcp:47820 tcp:47820"));
    }

    [Fact]
    public async Task AdbFailing_IsAState_AndStartsAgainNextTime()
    {
        var (b, adb) = Make();
        adb.StartFails = true;
        await b.PollAsync(CancellationToken.None);
        Assert.Equal(WiredState.Failed, b.Status.State);
        adb.StartFails = false;
        adb.Devices += Pixel;
        await b.PollAsync(CancellationToken.None);
        Assert.Equal(WiredState.Ready, b.Status.State);
        Assert.Equal(2, adb.Count("start-server"));
    }

    [Fact]
    public async Task AReverseRefused_IsShown_AndTriedAgain()
    {
        var (b, adb) = Make();
        adb.Devices += Pixel;
        adb.ReverseFails = true;
        await b.PollAsync(CancellationToken.None);
        Assert.Equal(WiredState.Failed, b.Status.State);
        adb.ReverseFails = false;
        await b.PollAsync(CancellationToken.None);
        Assert.Equal(WiredState.Ready, b.Status.State);
    }

    [Fact]
    public async Task TurnedOff_RemovesOnlyTheReversesItSet()
    {
        var (b, adb) = Make();
        adb.Devices += Pixel + "0123456789ABCDEF  unauthorized usb:1-2 transport_id:4\n";
        await b.PollAsync(CancellationToken.None);
        await b.StopAsync();
        Assert.Equal(1, adb.Count("-s R5CT1234567 reverse --remove tcp:47820"));
        Assert.DoesNotContain(adb.Calls, c => c.Contains("0123456789ABCDEF") && c.Contains("remove"));
        Assert.Equal(new WiredStatus(WiredState.Off), b.Status);
        Assert.Equal("Wired: off", b.Status.Describe());
        Assert.Empty(b.Reversed);
    }
}

public class PlatformToolsInstallTests : IDisposable
{
    private readonly string _dir = Path.Combine(Path.GetTempPath(), "pb-tools-test-" + Guid.NewGuid().ToString("N"));

    public PlatformToolsInstallTests() => Directory.CreateDirectory(_dir);

    public void Dispose()
    {
        try { Directory.Delete(_dir, recursive: true); } catch (Exception) { }
    }

    private string Zip(params (string Name, string Text)[] files)
    {
        string zip = Path.Combine(_dir, Guid.NewGuid().ToString("N") + ".zip");
        using var archive = ZipFile.Open(zip, ZipArchiveMode.Create);
        foreach (var (name, text) in files)
        {
            using var w = new StreamWriter(archive.CreateEntry(name).Open());
            w.Write(text);
        }
        return zip;
    }

    [Fact]
    public void Unpacks_IntoTheAppsFolder_WhereFindLooks()
    {
        string local = Path.Combine(_dir, "local");
        PlatformTools.Install(Zip(("platform-tools/adb.exe", "new"), ("platform-tools/AdbWinApi.dll", "dll")), local, Path.Combine(_dir, "w1"));
        string adb = Adb.DownloadedAdb(local);
        Assert.Equal("new", File.ReadAllText(adb));
        Assert.True(File.Exists(Path.Combine(Path.GetDirectoryName(adb)!, "AdbWinApi.dll")));
        Assert.Equal(adb, Adb.Find(Adb.Candidates("", local), File.Exists));
    }

    [Fact]
    public void AZipWithoutAdb_ChangesNothing()
    {
        string local = Path.Combine(_dir, "local");
        PlatformTools.Install(Zip(("platform-tools/adb.exe", "old")), local, Path.Combine(_dir, "w1"));
        Assert.Throws<InvalidDataException>(() => PlatformTools.Install(Zip(("something/else.txt", "x")), local, Path.Combine(_dir, "w2")));
        Assert.Equal("old", File.ReadAllText(Adb.DownloadedAdb(local)));
    }
}

public class WiredSettingTests
{
    /// <summary>The shape of settings.json around the setting (AppSettings: the default serializer, the default from Core).</summary>
    private sealed class SettingsFile
    {
        public bool AcceptConnections { get; set; } = true;
        public bool UseUsbWhenPluggedIn { get; set; } = WiredDefaults.UseUsb;
    }

    [Fact]
    public void OnByDefault_AndInAnOlderFile()
    {
        Assert.True(new SettingsFile().UseUsbWhenPluggedIn);
        Assert.True(JsonSerializer.Deserialize<SettingsFile>("{\"AcceptConnections\": false}")!.UseUsbWhenPluggedIn);
    }

    [Fact]
    public void Off_IsKept()
    {
        var back = JsonSerializer.Deserialize<SettingsFile>(JsonSerializer.Serialize(new SettingsFile { UseUsbWhenPluggedIn = false }))!;
        Assert.False(back.UseUsbWhenPluggedIn);
    }

    [Fact]
    public void Off_ShowsOff_Whatever_Adb_Says() =>
        Assert.Equal("Wired: off", new WiredStatus(WiredState.Off).Describe());
}
