using System.Text.Json;
using PrismaticaBridge.Core;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

public class TrayClickDispatcherTests
{
    private static (TrayClickDispatcher Dispatcher, List<TrayAction> Fired) Make(TrayAction single, TrayAction @double, int doubleClickMs = 500)
    {
        var d = new TrayClickDispatcher(doubleClickMs) { SingleClick = single, DoubleClick = @double };
        var fired = new List<TrayAction>();
        d.Fire += fired.Add;
        return (d, fired);
    }

    [Fact]
    public void Presses_TwoQuickOnes_AreOnlyTheDoubleClick()
    {
        var (d, fired) = Make(TrayAction.PlayPause, TrayAction.Next);
        d.Press(1000);
        d.Press(1300);          // within the double click time: whatever Windows says, it's a double click
        d.Tick(5000);           // the first press's wait is over: nothing more
        Assert.Equal(new[] { TrayAction.Next }, fired);
    }

    [Fact]
    public void Presses_ASingleOne_ActsAfterTheWait()
    {
        var (d, fired) = Make(TrayAction.PlayPause, TrayAction.Next);
        d.Press(1000);
        d.Tick(1400);
        Assert.Empty(fired);
        d.Tick(1500);
        Assert.Equal(new[] { TrayAction.PlayPause }, fired);
    }

    [Fact]
    public void Presses_SlowOnes_AreTwoClicks_AndAThirdQuickOneStartsAfresh()
    {
        var (d, fired) = Make(TrayAction.PlayPause, TrayAction.Next);
        d.Press(0); d.Tick(600);
        d.Press(2000); d.Tick(2600);
        Assert.Equal(new[] { TrayAction.PlayPause, TrayAction.PlayPause }, fired);
        fired.Clear();
        d.Press(5000); d.Press(5200); d.Press(5400); // a double click, then the start of another click
        d.Tick(6000);
        Assert.Equal(new[] { TrayAction.Next, TrayAction.PlayPause }, fired);
    }

    [Fact]
    public void Presses_DoubleDoingNothing_SingleActsAtOnce_AndTheSecondPressNotAgain()
    {
        var (d, fired) = Make(TrayAction.PlayPause, TrayAction.DoNothing);
        d.Press(0);
        Assert.Equal(new[] { TrayAction.PlayPause }, fired);
        d.Press(200);
        Assert.Single(fired);
    }

    [Fact]
    public void Defaults_AreWhatTheIconAlwaysDid()
    {
        var s = new TrayClickSettings();
        Assert.Equal(TrayAction.DoNothing, s.SingleClick);
        Assert.Equal(TrayAction.ShowWindow, s.DoubleClick);
        var (d, fired) = Make(s.SingleClick, s.DoubleClick);
        d.Click(0);
        Assert.Null(d.PendingDueMs); // a click does nothing, nothing waits
        d.DoubleClickAt(200);
        Assert.Equal(new[] { TrayAction.ShowWindow }, fired);
    }

    [Fact]
    public void DoubleClickDoingNothing_SingleClickActsAtOnce()
    {
        var (d, fired) = Make(TrayAction.PlayPause, TrayAction.DoNothing);
        d.Click(0);
        Assert.Equal(new[] { TrayAction.PlayPause }, fired);
        Assert.Null(d.PendingDueMs);
        d.DoubleClickAt(100); // nothing for a double click
        Assert.Single(fired);
    }

    [Fact]
    public void BothSet_SingleClickWaitsTheDoubleClickTime()
    {
        var (d, fired) = Make(TrayAction.PlayPause, TrayAction.ShowHideWindow, doubleClickMs: 500);
        d.Click(1000);
        Assert.Equal(1500, d.PendingDueMs);
        d.Tick(1499);
        Assert.Empty(fired);
        d.Tick(1500);
        Assert.Equal(new[] { TrayAction.PlayPause }, fired);
        Assert.Null(d.PendingDueMs);
        d.Tick(3000);
        Assert.Single(fired); // once
    }

    [Fact]
    public void BothSet_ADoubleClick_IsOnlyTheDoubleClickAction()
    {
        var (d, fired) = Make(TrayAction.Next, TrayAction.ShowWindow, doubleClickMs: 500);
        d.Click(1000);           // the double click's first click
        d.DoubleClickAt(1200);   // ...and its second
        d.Tick(2000);
        Assert.Equal(new[] { TrayAction.ShowWindow }, fired);
    }

    [Fact]
    public void SingleClickDoingNothing_DoubleClickStillActs()
    {
        var (d, fired) = Make(TrayAction.DoNothing, TrayAction.DisconnectReconnect);
        d.Click(0);
        Assert.Null(d.PendingDueMs);
        d.DoubleClickAt(100);
        Assert.Equal(new[] { TrayAction.DisconnectReconnect }, fired);
    }

    [Fact]
    public void TwoSeparateClicks_EachActs()
    {
        var (d, fired) = Make(TrayAction.Next, TrayAction.PlayPause, doubleClickMs: 400);
        d.Click(0);
        d.Tick(400);
        d.Click(2000);
        d.Tick(2400);
        Assert.Equal(new[] { TrayAction.Next, TrayAction.Next }, fired);
    }

    [Fact]
    public void SettingsChangedAtRunTime_ApplyToTheNextClick()
    {
        var (d, fired) = Make(TrayAction.DoNothing, TrayAction.DoNothing);
        d.Click(0);
        d.SingleClick = TrayAction.Previous;
        d.Click(100);
        Assert.Equal(new[] { TrayAction.Previous }, fired);
    }
}

public class TraySettingsPersistenceTests
{
    /// <summary>The shape of settings.json around the tray settings (AppSettings uses the default serializer).</summary>
    private sealed class SettingsFile
    {
        public int? VolumePercent { get; set; }
        public bool AcceptConnections { get; set; } = true;
        public TrayClickSettings Tray { get; set; } = new();
    }

    [Fact]
    public void RoundTrip_ByName_WithThePlaylist()
    {
        var s = new SettingsFile
        {
            VolumePercent = 37,
            Tray = new TrayClickSettings { SingleClick = TrayAction.ShufflePlaylist, DoubleClick = TrayAction.DisconnectReconnect, PlaylistId = "pl:6", PlaylistTitle = "Sunday & rain" },
        };
        string json = JsonSerializer.Serialize(s, new JsonSerializerOptions { WriteIndented = true });
        Assert.Contains("\"SingleClick\": \"ShufflePlaylist\"", json); // readable names in the file
        Assert.Contains("\"DoubleClick\": \"DisconnectReconnect\"", json);
        var back = JsonSerializer.Deserialize<SettingsFile>(json)!;
        var tray = back.Tray.Sanitized();
        Assert.Equal((TrayAction.ShufflePlaylist, TrayAction.DisconnectReconnect, "pl:6", "Sunday & rain"),
            (tray.SingleClick, tray.DoubleClick, tray.PlaylistId, tray.PlaylistTitle));
        Assert.Equal(37, back.VolumePercent);
    }

    [Fact]
    public void AnOlderFile_WithoutTraySettings_GetsTheDefaults()
    {
        var back = JsonSerializer.Deserialize<SettingsFile>("{\"VolumePercent\": 40, \"AcceptConnections\": false}")!;
        var tray = back.Tray.Sanitized();
        Assert.Equal((TrayAction.DoNothing, TrayAction.ShowWindow), (tray.SingleClick, tray.DoubleClick));
        Assert.False(back.AcceptConnections);
    }

    [Fact]
    public void UnknownNames_FallBackToTheDefaults_WithoutLosingTheRest()
    {
        const string json = "{\"VolumePercent\": 12, \"Tray\": {\"SingleClick\": \"LaunchRockets\", \"DoubleClick\": 999, \"PlaylistId\": \"  \"}}";
        var back = JsonSerializer.Deserialize<SettingsFile>(json)!;
        Assert.Equal(12, back.VolumePercent); // the file still reads
        var tray = back.Tray.Sanitized();
        Assert.Equal((TrayAction.DoNothing, TrayAction.ShowWindow, (string?)null), (tray.SingleClick, tray.DoubleClick, tray.PlaylistId));
    }

    [Fact]
    public void NamesAreCaseInsensitive_AndNumbersStillRead()
    {
        var back = JsonSerializer.Deserialize<SettingsFile>("{\"Tray\": {\"SingleClick\": \"playpause\", \"DoubleClick\": 5}}")!;
        Assert.Equal((TrayAction.PlayPause, TrayAction.Next), (back.Tray.SingleClick, back.Tray.DoubleClick));
    }

    [Fact]
    public void EveryAction_HasALabel()
    {
        var labels = Enum.GetValues<TrayAction>().Select(TrayClickSettings.Describe).ToList();
        Assert.All(labels, l => Assert.False(string.IsNullOrWhiteSpace(l)));
        Assert.Equal(labels.Count, labels.Distinct().Count()); // each one tells itself apart in the dropdown
    }
}

public class ShuffleListCommandTests : IDisposable
{
    private readonly ManualClock _clock = new();
    private readonly BridgeServer _server;

    public ShuffleListCommandTests()
    {
        _server = new BridgeServer(new BridgeServerOptions { TickIntervalMs = 0 }, new FakeAudio(), _clock);
    }

    public void Dispose() => _server.Shutdown(TimeSpan.FromMilliseconds(200));

    [Fact]
    public void Layout_How3_PositionZero_EmptyKey()
    {
        // u8 12, str list id, u32 position 0, str key "", u8 how 3.
        Assert.Equal(new byte[] { 0x09, 14, 0, 0, 0, 12, 4, 0, (byte)'p', (byte)'l', (byte)':', (byte)'6', 0, 0, 0, 0, 0, 0, 3 },
            MessageCodec.Encode(new CommandMessage(BridgeCommand.PlayFromList, 0, "", ListId: "pl:6", How: PlayHow.ShuffleList)));
        var back = Assert.IsType<CommandMessage>(MessageCodec.Decode(0x09, new byte[] { 12, 4, 0, (byte)'p', (byte)'l', (byte)':', (byte)'6', 0, 0, 0, 0, 0, 0, 3 }));
        Assert.Equal((PlayHow.ShuffleList, "pl:6", 0L, ""), (back.How, back.ListId, back.Argument, back.Uid));
    }

    [Fact]
    public void TheServer_SendsIt_WhenConnected()
    {
        Assert.False(_server.PlayFromList("songs", 0, "", PlayHow.ShuffleList));
        using var phone = new TestPhone(_server);
        phone.Hello();
        Assert.True(_server.PlayFromList("songs", 0, "", PlayHow.ShuffleList));
        Assert.Equal(new CommandMessage(BridgeCommand.PlayFromList, 0, "", ListId: "songs", How: PlayHow.ShuffleList), phone.Next());
    }
}
