using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge;

/// <summary>
/// The player's extras: the cover, Like and Not for me on the card, the song menus (lists, search, the queue, the
/// card), removing and clearing queued songs, the phone's notices, the lyrics header (offset, source, Sing) and
/// Windows' media controls.
/// </summary>
internal sealed partial class MainForm
{
    private readonly CoverView _cover = new() { IconFamily = Icons.Family };
    private readonly RoundButton _like = SongButton(Icons.Heart, "Like");
    private readonly RoundButton _notForMe = SongButton(Icons.Dislike, "Not for me");
    private readonly RoundButton _songMore = SongButton(Icons.More, "More");
    private readonly ContextMenuStrip _cardMenu = new();
    private SongMenu? _cardSongMenu;
    private readonly Optimistic<bool> _likeShown = new(), _notForMeShown = new();
    private MediaControls? _media;
    private int _noticeSeen = -1;
    private BridgeSnapshot? _playerSnap;

    private static RoundButton SongButton(string glyph, string words)
    {
        var b = new RoundButton { TabStop = true, UseMnemonic = false, AccessibleName = words, Margin = Padding.Empty };
        b.WithRole(ThemeRole.IconButton);
        b.Text = Icons.Family is not null ? glyph : words switch { "Like" => "♡", "Not for me" => "✕", _ => "⋯" };
        if (Icons.Family is not null) b.Font = new Font(Icons.Family, 11f);
        return b;
    }

    /// <summary>Wires the extras (from the constructor, after the library and the queue).</summary>
    private void InitPlayer()
    {
        _like.Click += (_, _) =>
        {
            if (_nowPlaying?.Message is not { IsEmpty: false } np) return;
            bool liked = !LikedNow;
            _likeShown.Set(liked, np, _sw.ElapsedMilliseconds);
            _app.SendCommand(BridgeCommand.Like, liked ? 1 : 0);
            ShowSongButtons();
        };
        _notForMe.Click += (_, _) =>
        {
            if (_nowPlaying?.Message is not { IsEmpty: false } np) return;
            bool marked = !NotForMeNow;
            _notForMeShown.Set(marked, np, _sw.ElapsedMilliseconds);
            _app.SendCommand(BridgeCommand.NotForMe, marked ? 1 : 0);
            ShowSongButtons();
        };

        // The card's song menu (right-click on it, or its ⋯).
        _cardSongMenu = new SongMenu(_cardMenu,
            () => _nowPlaying?.Message is { IsEmpty: false } ? new SongTarget(SongActionMessage.NowListId, 0, "") : null,
            separatorFirst: false);
        _card.ContextMenuStrip = _cardMenu;
        _songMore.Click += (_, _) => _cardMenu.Show(_songMore, new Point(0, _songMore.Height));

        foreach (var menu in SongMenus())
        {
            menu.ActionChosen += (t, action, argument) => _app.SongAction(t.ListId, t.Position, t.Key, action, argument);
            // Several songs picked together, and Sync lyrics (one song or many): one SONG_ACTIONS.
            menu.BatchChosen += (list, action, argument, songs) => _app.SongActions(list, action, argument, songs);
            menu.TargetsWanted += () => _app.RequestListRange(SongMenu.AddTargetsListId, 0, 99);
            menu.Targets = () => _playerSnap is { Connected: true } s ? SongMenu.TargetsOf(s.Lists) : null;
        }

        _queue.RemoveQueued += (index, uid) => _app.RemoveQueued(index, uid);
        _queue.RemoveManyQueued += songs => _app.SongActions(SongActionMessage.QueueListId, SongAction.RemoveFromQueue, "", songs);
        _queue.ClearRequested += () => _app.SendCommand(BridgeCommand.ClearQueue);

        var header = _library.LyricsTop;
        header.OffsetRequested += ms => _app.SendCommand(BridgeCommand.LyricsOffset, ms);
        header.SourcesWanted += () => _app.RequestLyricsSources(_nowPlaying?.Message.SongId ?? "");
        header.SourcePicked += id => _app.SetLyricsSource(_nowPlaying?.Message.SongId ?? "", id);
        header.SingRequested += on =>
        {
            _app.SendCommand(BridgeCommand.Sing, on ? 1 : 0);
            if (on) _library.Select("lyrics");
        };
        header.SingLevelRequested += level => _app.SendCommand(BridgeCommand.SingLevel, level);
        header.SingKeyRequested += key => _app.SendCommand(BridgeCommand.SingKey, key);
    }

    private IEnumerable<SongMenu> SongMenus()
    {
        yield return _library.Lists.SongMenu;
        yield return _library.Search.Results.SongMenu;
        yield return _queue.SongMenu;
        if (_cardSongMenu is not null) yield return _cardSongMenu;
    }

    private bool LikedNow => _likeShown.Resolve(_nowPlaying?.Message.Liked == true, _nowPlaying?.Message, _sw.ElapsedMilliseconds);
    private bool NotForMeNow => _notForMeShown.Resolve(_nowPlaying?.Message.NotForMe == true, _nowPlaying?.Message, _sw.ElapsedMilliseconds);

    /// <summary>Like (a heart, filled in the accent when liked), Not for me (the accent when marked), the song menu.</summary>
    private void ShowSongButtons()
    {
        var p = _palette;
        var np = _connected ? _nowPlaying?.Message : null;
        bool song = np is { IsEmpty: false };
        // An older phone: no like from the PC. The PC's own player: read-only (likes are the phone's).
        bool extras = song && np!.Extra is not null && !_localShown;
        bool liked = extras && LikedNow, marked = extras && NotForMeNow;
        _like.Enabled = _notForMe.Enabled = extras;
        _songMore.Enabled = song;
        string heart = Icons.Family is not null ? (liked ? Icons.HeartFill : Icons.Heart) : (liked ? "♥" : "♡");
        if (_like.Text != heart) _like.Text = heart;
        _like.ForeColor = liked ? p.Accent : p.Text;
        _notForMe.ForeColor = marked ? p.Accent : p.Text;
        _notForMe.BackColor = marked && _notForMe.Enabled ? p.AccentTint : p.Surface;
        _like.AccessibleName = liked ? "Liked (click to unlike)" : "Like";
        _notForMe.AccessibleName = marked ? "Not for me: marked (click to undo)" : "Not for me";
        _tips.SetToolTip(_like, liked ? "Liked" : "Like");
        _tips.SetToolTip(_notForMe, marked ? "Marked Not for me (click to undo)" : "Not for me: skip it, and less like it");
        _tips.SetToolTip(_songMore, "More for this song");
        _like.Invalidate();
        _notForMe.Invalidate();
    }

    /// <summary>With each status refresh: cover, song buttons, menus' playlists, notices and the media controls.</summary>
    private void ShowPlayerExtras(BridgeSnapshot snap)
    {
        _playerSnap = snap;
        var np = snap.Connected ? snap.NowPlaying : null;
        var cover = snap.Connected ? snap.Cover : null;
        if (cover is { } c && c.SongId == np?.Message.SongId) _cover.SetCover(c.SongId, c.Jpeg);
        else if (_cover.Image is not null) _cover.ClearCover();
        ShowSongButtons();
        foreach (var menu in SongMenus()) menu.RefreshTargets();

        // A notice: in the window for a few seconds; a tray balloon when the window isn't seen.
        if (snap.Notice is { } notice && notice.Serial != _noticeSeen)
        {
            if (_noticeArmed) ShowNotice(notice.Text);
            _noticeSeen = notice.Serial;
        }
        _noticeArmed = true;

        _media?.Update(snap.Connected, np?.Message, ShownPositionMs, cover);
    }

    // The first snapshot's notice (from before this window looked) isn't shown again.
    private bool _noticeArmed;

    private void ShowNotice(string text)
    {
        _library.Notice.ShowText(text);
        if (!Visible || WindowState == FormWindowState.Minimized)
        {
            try { if (_tray.Visible) _tray.ShowBalloonTip(Toast.ShowMs, "Prismatica", text, ToolTipIcon.None); }
            catch (Exception) { /* no balloons */ }
        }
    }

    /// <summary>For tools/ScreenshotForm: a notice as the phone would send it.</summary>
    internal void PreviewNotice(string text) => ShowNotice(text);

    /// <summary>For tools/ScreenshotForm: the card's song menu, and the cover's control.</summary>
    internal ContextMenuStrip CardMenuForTools => _cardMenu;

    /// <summary>Windows' media controls for this window, once it has its handle.</summary>
    private void InitMediaControls()
    {
        if (_media is not null || !_mediaWanted) return;
        if (!OperatingSystem.IsWindowsVersionAtLeast(10, 0, 10240)) return;
        _media = MediaControls.TryCreate(Handle, _app.Log);
        if (_media is null) return;
        _media.Command += c => BeginInvokeSafe(() => _app.SendCommand(c));
        _media.SeekRequested += ms => BeginInvokeSafe(() => SeekTo(ms));
        _media.ShuffleRequested += on => BeginInvokeSafe(() =>
        {
            if (_nowPlaying?.Message is { } np && np.Shuffle != on) _app.SendCommand(BridgeCommand.Shuffle);
        });
        _media.RepeatRequested += mode => BeginInvokeSafe(() =>
        {
            // Repeat cycles off → all → one: press it as many times as it takes.
            if (_nowPlaying?.Message is not { } np) return;
            int steps = ((int)mode - (int)np.Repeat + 3) % 3;
            for (int i = 0; i < steps; i++) _app.SendCommand(BridgeCommand.Repeat);
        });
    }

    /// <summary>Whether to use Windows' media controls (not for the screenshot tool's offscreen windows).</summary>
    private readonly bool _mediaWanted;

    private void DisposePlayer()
    {
        _media?.Dispose();
        _media = null;
        _cardMenu.Dispose();
    }
}
