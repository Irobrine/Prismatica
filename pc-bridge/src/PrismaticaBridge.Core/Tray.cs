using System.Text.Json;
using System.Text.Json.Serialization;

namespace PrismaticaBridge.Core;

/// <summary>What a click on the tray icon does (settings: one for a single click, one for a double click).</summary>
[JsonConverter(typeof(TrayActionJsonConverter))]
public enum TrayAction
{
    DoNothing,
    /// <summary>Show the window (and bring it forward): what a double click always did.</summary>
    ShowWindow,
    /// <summary>Show the window, or hide it when it's showing and in front.</summary>
    ShowHideWindow,
    PlayPause,
    Previous,
    Next,
    ShuffleLikedSongs,
    ShuffleDownloads,
    ShuffleLocalFiles,
    /// <summary>Shuffle the playlist in <see cref="TrayClickSettings.PlaylistId"/>.</summary>
    ShufflePlaylist,
    /// <summary>Disconnect when a phone is connected; otherwise reconnect.</summary>
    DisconnectReconnect,
}

/// <summary>
/// <see cref="TrayAction"/> in settings.json by name. A name it doesn't know (a newer or hand-edited file) reads as an
/// undefined value, which <see cref="TrayClickSettings.Sanitized"/> turns into the default, rather than making the whole
/// settings file unreadable (and losing the volume with it).
/// </summary>
public sealed class TrayActionJsonConverter : JsonConverter<TrayAction>
{
    public const TrayAction Unknown = (TrayAction)(-1);

    public override TrayAction Read(ref Utf8JsonReader reader, Type typeToConvert, JsonSerializerOptions options)
    {
        if (reader.TokenType == JsonTokenType.String && Enum.TryParse<TrayAction>(reader.GetString(), ignoreCase: true, out var a) && Enum.IsDefined(a))
            return a;
        if (reader.TokenType == JsonTokenType.Number && reader.TryGetInt32(out int n) && Enum.IsDefined((TrayAction)n)) return (TrayAction)n;
        reader.Skip();
        return Unknown;
    }

    public override void Write(Utf8JsonWriter writer, TrayAction value, JsonSerializerOptions options) =>
        writer.WriteStringValue(value.ToString());
}

/// <summary>
/// The tray icon's click settings, kept with the app's settings. The defaults are what the icon always did: a single
/// click nothing, a double click shows the window. The playlist for <see cref="TrayAction.ShufflePlaylist"/> is kept by
/// id and title, so it can be named while no phone is connected.
/// </summary>
public sealed class TrayClickSettings
{
    public TrayAction SingleClick { get; set; } = TrayAction.DoNothing;
    public TrayAction DoubleClick { get; set; } = TrayAction.ShowWindow;
    public string? PlaylistId { get; set; }
    public string? PlaylistTitle { get; set; }

    /// <summary>Settings as read from a file: unknown values (a newer or edited file) fall back to the defaults.</summary>
    public TrayClickSettings Sanitized()
    {
        var d = new TrayClickSettings();
        return new TrayClickSettings
        {
            SingleClick = Enum.IsDefined(SingleClick) ? SingleClick : d.SingleClick,
            DoubleClick = Enum.IsDefined(DoubleClick) ? DoubleClick : d.DoubleClick,
            PlaylistId = string.IsNullOrWhiteSpace(PlaylistId) ? null : PlaylistId,
            PlaylistTitle = string.IsNullOrWhiteSpace(PlaylistId) ? null : PlaylistTitle,
        };
    }

    /// <summary>A label for the action, as the settings show it.</summary>
    public static string Describe(TrayAction action) => action switch
    {
        TrayAction.DoNothing => "Do nothing",
        TrayAction.ShowWindow => "Show the window",
        TrayAction.ShowHideWindow => "Show/hide the window",
        TrayAction.PlayPause => "Play/pause",
        TrayAction.Previous => "Previous",
        TrayAction.Next => "Next",
        TrayAction.ShuffleLikedSongs => "Shuffle liked songs",
        TrayAction.ShuffleDownloads => "Shuffle downloads",
        TrayAction.ShuffleLocalFiles => "Shuffle local files",
        TrayAction.ShufflePlaylist => "Shuffle a playlist…",
        TrayAction.DisconnectReconnect => "Disconnect/reconnect",
        _ => action.ToString(),
    };
}

/// <summary>
/// Turns the tray icon's clicks into actions. Windows reports a double click as a click, then a double click (the second
/// button release raises no click). So when a double click does something, a single click waits the system's double
/// click time (<see cref="DoubleClickMs"/>) before it acts, and a double click within it cancels it; when a double click
/// does nothing, a single click acts at once. Pure and clock-free: the caller passes times and calls <see cref="Tick"/>
/// when <see cref="PendingDueMs"/> comes.
/// </summary>
public sealed class TrayClickDispatcher
{
    private long? _pendingDueMs;

    public TrayClickDispatcher(int doubleClickMs) => DoubleClickMs = Math.Max(1, doubleClickMs);

    public int DoubleClickMs { get; set; }
    public TrayAction SingleClick { get; set; } = TrayAction.DoNothing;
    public TrayAction DoubleClick { get; set; } = TrayAction.ShowWindow;

    /// <summary>An action to carry out now.</summary>
    public event Action<TrayAction>? Fire;

    /// <summary>When a single click waiting to see whether a double click follows acts; null when none waits.</summary>
    public long? PendingDueMs => _pendingDueMs;

    private long? _lastPressMs;

    /// <summary>
    /// The left button went down on the icon: the one entry the window uses. Two presses within the double click time
    /// are a double click, whatever Windows reports: its tray doesn't always send the double click before the second
    /// click (the click's own action then came too).
    /// </summary>
    public void Press(long nowMs)
    {
        if (_lastPressMs is { } last && nowMs - last <= DoubleClickMs)
        {
            _lastPressMs = null;
            DoubleClickAt(nowMs);
            return;
        }
        _lastPressMs = nowMs;
        Click(nowMs);
    }

    /// <summary>The icon was clicked (left button).</summary>
    public void Click(long nowMs)
    {
        if (SingleClick == TrayAction.DoNothing) return;
        if (DoubleClick == TrayAction.DoNothing)
        {
            Fire?.Invoke(SingleClick); // nothing to wait for
            return;
        }
        _pendingDueMs = nowMs + DoubleClickMs;
    }

    /// <summary>The icon was double-clicked: the click before it doesn't act on its own.</summary>
    public void DoubleClickAt(long nowMs)
    {
        _pendingDueMs = null;
        if (DoubleClick != TrayAction.DoNothing) Fire?.Invoke(DoubleClick);
    }

    /// <summary>Time passed: a waiting single click acts once its time has come.</summary>
    public void Tick(long nowMs)
    {
        if (_pendingDueMs is not { } due || nowMs < due) return;
        _pendingDueMs = null;
        Fire?.Invoke(SingleClick);
    }
}
