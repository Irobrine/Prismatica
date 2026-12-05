using System.Runtime.Versioning;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;
using Windows.Media;
using Windows.Storage;
using Windows.Storage.Streams;

namespace PrismaticaBridge;

/// <summary>
/// Windows' media controls (SystemMediaTransportControls, for this window): the keyboard's media keys, and the media
/// flyout (volume overlay, quick settings) with the song, its cover, play state and timeline, and play/pause, next,
/// previous, shuffle and repeat. Enabled only while a phone is connected. Its buttons are raised on a Windows thread:
/// the window marshals them. Unavailable (older Windows, no WinRT): <see cref="TryCreate"/> logs and gives null.
/// </summary>
[SupportedOSPlatform("windows10.0.10240")]
internal sealed class MediaControls : IDisposable
{
    private const long TimelineEveryMs = 5000;

    private readonly SystemMediaTransportControls _smtc;
    private readonly IBridgeLog _log;
    private bool _enabled;
    private string? _songShown;
    private string? _coverShown;
    private IRandomAccessStream? _coverStream;
    private MediaPlaybackStatus? _status;
    private bool? _shuffle;
    private MediaPlaybackAutoRepeatMode? _repeat;
    private (bool Next, bool Previous)? _buttons;
    private long _timelineAtMs = long.MinValue / 2;
    private long _timelinePosition;
    private readonly System.Diagnostics.Stopwatch _sw = System.Diagnostics.Stopwatch.StartNew();

    private MediaControls(SystemMediaTransportControls smtc, IBridgeLog log)
    {
        _smtc = smtc;
        _log = log;
        _smtc.IsEnabled = false;
        _smtc.IsPlayEnabled = _smtc.IsPauseEnabled = _smtc.IsNextEnabled = _smtc.IsPreviousEnabled = true;
        _smtc.IsStopEnabled = false;
        _smtc.DisplayUpdater.Type = MediaPlaybackType.Music;
        _smtc.ButtonPressed += OnButton;
        _smtc.PlaybackPositionChangeRequested += (_, e) => SeekRequested?.Invoke((long)e.RequestedPlaybackPosition.TotalMilliseconds);
        _smtc.ShuffleEnabledChangeRequested += (_, e) => ShuffleRequested?.Invoke(e.RequestedShuffleEnabled);
        _smtc.AutoRepeatModeChangeRequested += (_, e) => RepeatRequested?.Invoke(e.RequestedAutoRepeatMode switch
        {
            MediaPlaybackAutoRepeatMode.List => RepeatMode.All,
            MediaPlaybackAutoRepeatMode.Track => RepeatMode.One,
            _ => RepeatMode.Off,
        });
    }

    /// <summary>A media key or flyout button: the command for the phone. On a Windows thread.</summary>
    public event Action<BridgeCommand>? Command;

    /// <summary>The flyout's timeline was dragged: the position (ms). On a Windows thread.</summary>
    public event Action<long>? SeekRequested;

    /// <summary>The flyout's shuffle: on or off. On a Windows thread.</summary>
    public event Action<bool>? ShuffleRequested;

    /// <summary>The flyout's repeat: the mode asked for. On a Windows thread.</summary>
    public event Action<RepeatMode>? RepeatRequested;

    public static MediaControls? TryCreate(IntPtr hwnd, IBridgeLog log)
    {
        try
        {
            if (!OperatingSystem.IsWindowsVersionAtLeast(10, 0, 10240)) return null;
            var smtc = SystemMediaTransportControlsInterop.GetForWindow(hwnd);
            log.Info("media controls: Windows' media keys and flyout are on");
            return new MediaControls(smtc, log);
        }
        catch (Exception e)
        {
            log.Warn($"media controls: not available ({e.GetType().Name}: {e.Message}); the window's buttons still work");
            return null;
        }
    }

    private void OnButton(SystemMediaTransportControls sender, SystemMediaTransportControlsButtonPressedEventArgs e)
    {
        BridgeCommand? command = e.Button switch
        {
            SystemMediaTransportControlsButton.Play => BridgeCommand.Play,
            SystemMediaTransportControlsButton.Pause => BridgeCommand.Pause,
            SystemMediaTransportControlsButton.Stop => BridgeCommand.Pause,
            SystemMediaTransportControlsButton.Next => BridgeCommand.Next,
            SystemMediaTransportControlsButton.Previous => BridgeCommand.Previous,
            _ => null,
        };
        if (command is { } c) Command?.Invoke(c);
    }

    /// <summary>
    /// With each status refresh (cheap when nothing changed): the song, its cover, play state, timeline and buttons;
    /// off (hidden from the flyout) while no phone is connected or nothing plays.
    /// </summary>
    public void Update(bool connected, NowPlayingMessage? np, long positionMs, CoverMessage? cover)
    {
        try
        {
            bool on = connected && np is { IsEmpty: false };
            if (on != _enabled)
            {
                _enabled = on;
                _smtc.IsEnabled = on;
                if (!on)
                {
                    _smtc.PlaybackStatus = MediaPlaybackStatus.Closed;
                    _smtc.DisplayUpdater.ClearAll();
                    _smtc.DisplayUpdater.Update();
                    _songShown = _coverShown = null;
                    _status = null;
                    _shuffle = null;
                    _repeat = null;
                    _buttons = null;
                    return;
                }
            }
            if (!on) return;
            var m = np!;

            string song = $"{m.SongId}\n{m.Title}\n{m.Artist}\n{m.Album}";
            string coverKey = cover is null ? "" : $"{cover.SongId}:{cover.Jpeg.Length}";
            if (song != _songShown || coverKey != _coverShown)
            {
                var d = _smtc.DisplayUpdater;
                d.Type = MediaPlaybackType.Music;
                d.MusicProperties.Title = m.Title;
                d.MusicProperties.Artist = m.Artist;
                d.MusicProperties.AlbumTitle = m.Album;
                if (coverKey != _coverShown)
                {
                    _coverStream?.Dispose();
                    _coverStream = null;
                    d.Thumbnail = cover is { HasCover: true } c ? Thumbnail(c) : null;
                }
                d.Update();
                if (song != _songShown) _timelineAtMs = long.MinValue / 2; // a new song: its timeline at once
                _songShown = song;
                _coverShown = coverKey;
            }

            var status = m.IsPlaying ? MediaPlaybackStatus.Playing : MediaPlaybackStatus.Paused;
            if (status != _status)
            {
                _status = status;
                _smtc.PlaybackStatus = status;
                _timelineAtMs = long.MinValue / 2;
            }
            if (_buttons != (m.HasNext, m.HasPrevious))
            {
                _buttons = (m.HasNext, m.HasPrevious);
                _smtc.IsNextEnabled = m.HasNext;
                _smtc.IsPreviousEnabled = m.HasPrevious;
            }
            if (_shuffle != m.Shuffle)
            {
                _shuffle = m.Shuffle;
                _smtc.ShuffleEnabled = m.Shuffle;
            }
            var repeat = m.Repeat switch
            {
                RepeatMode.All => MediaPlaybackAutoRepeatMode.List,
                RepeatMode.One => MediaPlaybackAutoRepeatMode.Track,
                _ => MediaPlaybackAutoRepeatMode.None,
            };
            if (_repeat != repeat)
            {
                _repeat = repeat;
                _smtc.AutoRepeatMode = repeat;
            }

            // The timeline: on a change, a jump (a seek), and every few seconds while playing (Windows moves it on itself).
            long now = _sw.ElapsedMilliseconds;
            long expected = _timelinePosition + (m.IsPlaying ? now - _timelineAtMs : 0);
            if (now - _timelineAtMs >= TimelineEveryMs || Math.Abs(positionMs - expected) > 1500)
            {
                _timelineAtMs = now;
                _timelinePosition = positionMs;
                var end = TimeSpan.FromMilliseconds(m.DurationMs);
                _smtc.UpdateTimelineProperties(new SystemMediaTransportControlsTimelineProperties
                {
                    StartTime = TimeSpan.Zero,
                    EndTime = end,
                    MinSeekTime = TimeSpan.Zero,
                    MaxSeekTime = end,
                    Position = TimeSpan.FromMilliseconds(Math.Clamp(positionMs, 0, Math.Max(0, (long)m.DurationMs))),
                });
            }
        }
        catch (Exception e)
        {
            // Never let the flyout break the window: note it once in a while.
            if (_sw.ElapsedMilliseconds - _lastErrorMs > 60_000)
            {
                _lastErrorMs = _sw.ElapsedMilliseconds;
                _log.Warn($"media controls: update failed ({e.GetType().Name}: {e.Message})");
            }
        }
    }

    /// <summary>
    /// The cover as the flyout's thumbnail. Windows reads it from a file rather than from a memory stream: with a
    /// stream the flyout kept showing the app's own icon on several builds, while a file's picture came through.
    /// One file per picture (the song and the JPEG's length), so a cached one is never shown for another song; the
    /// newer ones are pruned to a handful. Falls back to the stream if the file can't be written.
    /// </summary>
    private RandomAccessStreamReference Thumbnail(CoverMessage cover)
    {
        try
        {
            byte[] jpeg = cover.Jpeg.ToArray();
            string id = string.Concat(cover.SongId.Where(ch => char.IsLetterOrDigit(ch) || ch is '-' or '_'));
            string folder = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "PrismaticaBridge", "smtc");
            Directory.CreateDirectory(folder);
            string file = Path.Combine(folder, $"{id}-{jpeg.Length}.jpg");
            File.WriteAllBytes(file, jpeg);
            foreach (string old in Directory.EnumerateFiles(folder, "*.jpg"))
            {
                if (old == file) continue;
                try { File.Delete(old); } catch (IOException) { /* in use: next time */ }
            }
            // A StorageFile, not a bare URI: that is the form Windows 11's Quick Settings card reads a thumbnail in.
            var stored = Task.Run(() => StorageFile.GetFileFromPathAsync(file).AsTask()).GetAwaiter().GetResult();
            return RandomAccessStreamReference.CreateFromFile(stored);
        }
        catch (Exception e)
        {
            _log.Warn($"media controls: the cover couldn't be written for the flyout ({e.GetType().Name}: {e.Message}); using memory");
            _coverStream = new MemoryStream(cover.Jpeg.ToArray()).AsRandomAccessStream();
            return RandomAccessStreamReference.CreateFromStream(_coverStream);
        }
    }

    private long _lastErrorMs = long.MinValue / 2;

    public void Dispose()
    {
        try
        {
            _smtc.ButtonPressed -= OnButton;
            _smtc.IsEnabled = false;
            _smtc.DisplayUpdater.ClearAll();
        }
        catch (Exception) { /* closing */ }
        _coverStream?.Dispose();
    }
}
