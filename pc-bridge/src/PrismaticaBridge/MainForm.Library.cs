using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge;

/// <summary>
/// What the window needs of the PC's library (docs/pc-library-sync.md) beyond <see cref="IBridgeHost"/>: the player
/// shown (the phone's or the PC's own), the sync's progress and buttons, the library's folder and cap, and lyrics timed
/// on this PC. A host without it (tools/ScreenshotForm's) gets the window as it was: the phone's player only.
/// </summary>
internal interface ILibraryHost
{
    /// <summary>The player shown: the phone's snapshot while it's connected, else the PC's own (Connected, named "On this PC").</summary>
    BridgeSnapshot PlayerSnapshot();

    /// <summary>The window shows and drives the PC's own player.</summary>
    bool LocalActive { get; }

    bool HasLibrary { get; }

    /// <summary>The sync, the library or the player shown changed (any thread).</summary>
    event Action? LibraryChanged;

    LibrarySyncSnapshot SyncSnapshot { get; }
    bool CanControlSync { get; }
    bool ControlSync(LibControl control);
    LibraryUsage? LibraryUsageNow();
    LibraryState LibraryStateNow { get; }

    /// <summary>The start-up re-check of files stored before the decoders could place them (0 when it isn't running).</summary>
    LibraryRecheckSnapshot Recheck { get; }
    string LibraryFolder { get; }

    /// <summary>What moving the library to <paramref name="folder"/> would take, or why it can't (nothing is touched).</summary>
    LibraryMovePlan PlanLibraryMove(string folder);

    /// <summary>Moves the whole library; on success (or a failure after it was stopped) the bridge restarts.</summary>
    LibraryMoveResult MoveLibrary(LibraryMovePlan plan,
        IProgress<(long Done, long Total, string Step)> progress, CancellationToken cancel);

    /// <summary>The bridge should restart once the window closes (set by a move).</summary>
    bool RestartRequested { get; }

    string SongTitle(string songId);
    string? SetLibraryCap(ulong bytes);
    OfflineAlignerSnapshot? AlignerSnapshot { get; }
    bool AlignerPaused { get; }
    void PauseAligner(bool pause);

    /// <summary>How many songs need timing here now (the "Time lyrics…" button's count). With
    /// <paramref name="onlyWithoutWordTiming"/> those already word by word are left out.</summary>
    int AlignerCanTime(bool onlyWithoutWordTiming);

    /// <summary>Queues every song that needs timing here (no phone needed), or only those not word by word yet.</summary>
    void TimeAllLyrics(bool onlyWithoutWordTiming);

    /// <summary>Queues the songs a song menu opened for on the PC's own player (their ids come from the local library).</summary>
    void TimeLyricsOnPc(string listId, IReadOnlyList<SongRef> songs);

    /// <summary>Drops the timing queue and stops the song in flight (timing already done stays).</summary>
    void CancelAligner();

    /// <summary>The delivery to the phone's figures (timed lyrics taken, the stem going).</summary>
    LibraryDeliverySnapshot Delivery { get; }

    /// <summary>What the connected phone still has to fetch; null when there's no phone.</summary>
    LibraryDeliveryPending? DeliveryPending { get; }

    /// <summary>Stops sending timed lyrics and the stem (the piece in flight finishes).</summary>
    bool PauseDelivery();

    /// <summary>Starts the delivery again, the stem from where it stopped.</summary>
    bool ResumeDelivery();

    /// <summary>
    /// Asks the phone to fetch what's waiting now (timed lyrics and vocals), and returns the line the listener is told;
    /// null when nothing could be asked.
    /// </summary>
    string? SendToPhone();
}

/// <summary>
/// The library on this PC: which player the window shows ("On this PC" or "From &lt;phone&gt;", under the card), the
/// library's line (songs, size of the cap, folder) with Folder… and Size limit…, the phone's sync (its state, songs and
/// bytes, the song and step, the file coming in, a bar, Start / Pause / Resume / Cancel), and lyrics timed on this PC
/// (with Pause / Resume). In the look of the lyrics engine's lines (MainForm.Enhance.cs).
/// </summary>
internal sealed partial class MainForm
{
    private ILibraryHost? Lib => _app as ILibraryHost;

    private readonly WrapLabel _playerSource = new WrapLabel().WithRole(ThemeRole.Muted);
    private readonly SingleLineLabel _libraryLine = new();
    private readonly FlowLayoutPanel _libraryTools = new() { AutoSize = true, WrapContents = false, Margin = new Padding(0) };
    private readonly Button _libraryFolder = LibraryButton("Folder");
    private readonly Button _libraryCap = LibraryButton("Size limit");
    private readonly Button _libraryTime = LibraryButton("Sync lyrics");
    private readonly Button _librarySend = LibraryButton("Send to the phone");
    private readonly Button _libraryDeliveryPause = LibraryButton("Pause");
    private readonly SingleLineLabel _deliveryLine = new() { Margin = new Padding(0, 1, 0, 0) };
    private readonly ProgressLine _deliveryBar = new() { Margin = new Padding(0, 4, 0, 2) };
    private readonly SingleLineLabel _vocalsLine = new() { Margin = new Padding(0, 1, 0, 0) };
    private readonly ProgressLine _vocalsBar = new() { Margin = new Padding(0, 4, 0, 2) };
    private readonly SingleLineLabel _syncLine = new();
    private readonly SingleLineLabel _syncSong = new() { Margin = new Padding(0, 1, 0, 0) };
    private readonly SingleLineLabel _syncReceiving = new() { Margin = new Padding(0, 1, 0, 0) };
    private readonly ProgressLine _syncBar = new() { Margin = new Padding(0, 4, 0, 2) };
    private readonly FlowLayoutPanel _syncTools = new() { AutoSize = true, WrapContents = false, Margin = new Padding(0) };
    private readonly Button _syncStart = LibraryButton("Sync now");
    private readonly Button _syncPause = LibraryButton("Pause");
    private readonly Button _syncCancel = LibraryButton("Cancel");
    private readonly SingleLineLabel _alignLine = new();
    private readonly SingleLineLabel _alignProblem = new() { Margin = new Padding(0, 1, 0, 0) };
    private readonly ProgressLine _alignBar = new() { Margin = new Padding(0, 4, 0, 2) };
    private readonly FlowLayoutPanel _alignTools = new() { AutoSize = true, WrapContents = false, Margin = new Padding(0) };
    private readonly Button _alignPause = LibraryButton("Pause");
    private readonly Button _alignCancel = LibraryButton("Cancel");
    private bool _localShown;
    private LibSyncState? _syncState;
    private long _usageAtMs = long.MinValue / 2;
    private LibraryUsage? _usage;

    /// <summary>
    /// A one-line label (AutoEllipsis): text that doesn't fit ends in an ellipsis and never wraps, so a long song or
    /// step can't grow its line or push the buttons beside it.
    /// </summary>
    private sealed class SingleLineLabel : Label
    {
        public SingleLineLabel()
        {
            AutoSize = false;
            AutoEllipsis = true;
            UseMnemonic = false;
            TextAlign = ContentAlignment.MiddleLeft;
        }

        public override Size GetPreferredSize(Size proposedSize)
        {
            int width = proposedSize.Width is > 0 and < int.MaxValue ? proposedSize.Width : 320;
            return new Size(width, TextRenderer.MeasureText("Ag", Font).Height);
        }
    }

    private static Button LibraryButton(string text) =>
        new RoundButton { Text = text, AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink, Margin = new Padding(0, 2, 8, 2) };

    /// <summary>"On this PC" / "From the phone", under the card (from the constructor, right after it).</summary>
    private void BuildPlayerSource(ColumnPanel column)
    {
        column.Add(_playerSource, gapLogical: 4);
        column.SetItemVisible(_playerSource, false);
    }

    /// <summary>The library's lines and buttons (from the constructor, after the lyrics engine's).</summary>
    private void BuildLibrary(ColumnPanel column)
    {
        // Each section: its one-line status, then its buttons, then only what grows (bars, song, problem) — so a
        // bar or a song name coming and going never moves a button. The delivery's own lines come last, under
        // everything, for the same reason.
        column.Add(_libraryLine, gapLogical: 6);
        _libraryTools.Controls.Add(_libraryFolder);
        _libraryTools.Controls.Add(_libraryCap);
        _libraryTools.Controls.Add(_libraryTime);
        _libraryTools.Controls.Add(_librarySend);
        _libraryTools.Controls.Add(_libraryDeliveryPause);
        column.Add(_libraryTools, gapLogical: 2);
        column.Add(_syncLine, gapLogical: 2);
        _syncTools.Controls.Add(_syncStart);
        _syncTools.Controls.Add(_syncPause);
        _syncTools.Controls.Add(_syncCancel);
        column.Add(_syncTools, gapLogical: 2);
        column.Add(_syncBar, gapLogical: 2);
        column.Add(_syncSong, gapLogical: 0);
        column.Add(_syncReceiving, gapLogical: 0);
        column.Add(_alignLine, gapLogical: 2);
        _alignTools.Controls.Add(_alignPause);
        _alignTools.Controls.Add(_alignCancel);
        column.Add(_alignTools, gapLogical: 2);
        column.Add(_alignBar, gapLogical: 2);
        column.Add(_alignProblem, gapLogical: 0);
        column.Add(_deliveryLine, gapLogical: 2);
        column.Add(_deliveryBar, gapLogical: 0);
        column.Add(_vocalsLine, gapLogical: 2);
        column.Add(_vocalsBar, gapLogical: 0);
        foreach (Control c in new Control[]
                 {
                     _libraryLine, _libraryTools, _deliveryLine, _deliveryBar, _vocalsLine, _vocalsBar, _syncLine, _syncSong, _syncReceiving,
                     _syncBar, _syncTools, _alignLine, _alignProblem, _alignBar, _alignTools,
                 })
            column.SetItemVisible(c, false);
        if (Lib is not { } lib) return;

        _syncStart.Click += (_, _) => { lib.ControlSync(LibControl.Start); ShowLibrary(); };
        _syncPause.Click += (_, _) => { lib.ControlSync(_syncState == LibSyncState.Paused ? LibControl.Resume : LibControl.Pause); ShowLibrary(); };
        _syncCancel.Click += (_, _) => { lib.ControlSync(LibControl.Cancel); ShowLibrary(); };
        _tips.SetToolTip(_syncStart, "Copies the phone's library to this PC: details, covers and lyrics of every song, and the audio of songs on the phone (over USB)");
        _tips.SetToolTip(_syncPause, "Pause: the song being sent finishes, then the sync waits; Resume carries on from there");
        _tips.SetToolTip(_syncCancel, "Stops this sync (songs already copied stay)");
        _libraryFolder.Click += (_, _) => PickLibraryFolder(lib);
        _libraryCap.Click += (_, _) => AskLibraryCap(lib);
        _libraryTime.Click += (_, _) => TimeAllLyrics(lib);
        _librarySend.Click += (_, _) => SendToPhone(lib);
        _libraryDeliveryPause.Click += (_, _) =>
        {
            if (lib.Delivery.Paused) lib.ResumeDelivery();
            else lib.PauseDelivery();
            ShowLibrary();
        };
        _tips.SetToolTip(_libraryFolder, "Where the library is kept: picking another folder moves the whole library there and starts Prismatica Bridge again");
        _tips.SetToolTip(_libraryCap, "The most space the library may take on this PC");
        _tips.SetToolTip(_libraryTime, "Syncs the lyrics of the library's songs on this PC, word by word; no phone needed");
        _tips.SetToolTip(_librarySend, "Asks the connected phone to fetch the timed lyrics and the vocals waiting for it now");
        _tips.SetToolTip(_libraryDeliveryPause, "Stops sending timed lyrics and vocals to the phone; the piece being sent finishes, and Continue goes on from there");
        _alignPause.Click += (_, _) => { lib.PauseAligner(!lib.AlignerPaused); ShowLibrary(); };
        _tips.SetToolTip(_alignPause, "Timing the library's lyrics word by word while the phone is away; Pause stops it until Resume");
        _alignCancel.Click += (_, _) => { lib.CancelAligner(); ShowLibrary(); };
        _tips.SetToolTip(_alignCancel, "Drops the songs queued for timing and stops the one being timed (timing already done stays)");
        foreach (var menu in SongMenus()) menu.TimeLyricsRequested += targets => TimeLyricsOnPc(lib, targets);
        lib.LibraryChanged += () => BeginInvokeSafe(ShowLibrary);
    }

    /// <summary>The song menu's "Time lyrics on the PC": each song picked, queued on this PC's aligner.</summary>
    private void TimeLyricsOnPc(ILibraryHost lib, IReadOnlyList<SongTarget> targets)
    {
        if (targets.Count == 0) return;
        lib.TimeLyricsOnPc(targets[0].ListId,
            targets.Select(t => new SongRef((uint)Math.Max(0, t.Position), t.Key)).ToList());
        ShowLibrary();
    }

    /// <summary>
    /// "Sync lyrics": asks which songs — all that need it, or only those without word-by-word lyrics yet (the same
    /// choice the phone's "Sync lyrics" has) — then queues them (no phone connection needed).
    /// </summary>
    private void TimeAllLyrics(ILibraryHost lib)
    {
        int all = lib.AlignerCanTime(false), unsynced = lib.AlignerCanTime(true);
        if (all == 0)
        {
            MessageBox.Show(this, "No songs need timing on this PC: the library has none whose lyrics can be timed here yet.",
                Text, MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        var any = new TaskDialogButton($"All songs that need it ({all:N0})");
        var notByWord = new TaskDialogButton($"Only songs without word-by-word lyrics ({unsynced:N0})");
        notByWord.Enabled = unsynced > 0;
        var page = new TaskDialogPage
        {
            Caption = Text,
            Heading = "Sync lyrics on this PC",
            Text = "Word by word, here, with no phone needed. Timing already done stays.",
            Icon = TaskDialogIcon.Information,
            Buttons = { any, notByWord, TaskDialogButton.Cancel },
            AllowCancel = true,
        };
        var chosen = TaskDialog.ShowDialog(this, page);
        bool onlyUnsynced = chosen == notByWord;
        if (chosen != any && !onlyUnsynced) return;
        lib.TimeAllLyrics(onlyUnsynced);
        ShowLibrary();
    }

    /// <summary>The player shown: the PC's own while no phone is connected (with a library), else the phone's.</summary>
    private BridgeSnapshot PlayerSnapshot(BridgeSnapshot phone) => Lib is { HasLibrary: true } lib ? lib.PlayerSnapshot() : phone;

    /// <summary>With each status refresh: which player shows, and the menus for it (read-only on this PC).</summary>
    private void ShowPlayerSource(BridgeSnapshot phone)
    {
        bool local = Lib is { HasLibrary: true, LocalActive: true };
        string text = Lib is not { HasLibrary: true } ? ""
            : local ? "On this PC"
            : phone.Connected ? $"From {Fallback(phone.PhoneName, "the phone")}" : "";
        if (_playerSource.Text != text) _playerSource.Text = text;
        _column.SetItemVisible(_playerSource, text.Length > 0);
        if (local == _localShown) return;
        _localShown = local;
        // Likes, playlists, radios and the phone's lyrics engine are the phone's: hidden on this PC's player.
        foreach (var menu in SongMenus()) menu.PhoneItems = !local;
        ShowSongButtons(); // Like and Not for me: off on this PC
    }

    private void ShowLibrary()
    {
        if (Lib is not { } lib) return;
        if (!lib.HasLibrary)
        {
            _libraryLine.Text = "Library on this PC: not available (see bridge.log)";
            _column.SetItemVisible(_libraryLine, true);
            return;
        }
        long now = _sw.ElapsedMilliseconds;
        if (now - _usageAtMs >= 1000)
        {
            _usage = lib.LibraryUsageNow();
            _usageAtMs = now;
        }
        string line = "Library on this PC: ";
        if (_usage is { } u)
        {
            line += u.SongsHeld == 1 ? "1 song" : $"{u.SongsHeld:N0} songs";
            line += $", {Bytes(u.BytesUsed)} of {(u.Cap == ulong.MaxValue ? "no limit" : Bytes(u.Cap))}";
            if (lib.LibraryStateNow == LibraryState.DiskFull) line += " — full: raise the size limit or free some space";
            if (lib.Recheck is { Running: true, Total: > 0 } rc)
                line += $" — re-checking {rc.Checked:N0}/{rc.Total:N0} files ({rc.Repaired:N0} now play)";
        }
        line += $" ({lib.LibraryFolder})";
        if (_libraryLine.Text != line) _libraryLine.Text = line;
        _tips.SetToolTip(_libraryLine, line);
        _column.SetItemVisible(_libraryLine, true);
        _column.SetItemVisible(_libraryTools, true);

        ShowDelivery(lib);
        ShowSync(lib);
        ShowAligner(lib);
    }

    /// <summary>
    /// "Send to the phone" and "Pause"/"Continue", with the two lines of the delivery: timed lyrics taken of the batch,
    /// and the vocals going now (its percentage and size). A line and its bar keep their place whether or not they say
    /// anything, so the buttons under them never move.
    /// </summary>
    private void ShowDelivery(ILibraryHost lib)
    {
        var sync = lib.SyncSnapshot;
        var d = lib.Delivery;
        bool show = sync.PhoneConnected;
        // Kept in place, disabled when they don't apply (a button that comes and goes moves the others).
        _librarySend.Enabled = show && lib.DeliveryPending is { Any: true };
        _libraryDeliveryPause.Enabled = show && d.Active;
        _libraryDeliveryPause.Text = d.Paused ? "Continue" : "Pause";
        if (!show)
        {
            ShowLine(_deliveryLine, "");
            ShowLine(_vocalsLine, "");
            _deliveryBar.Value = null;
            _vocalsBar.Value = null;
            return;
        }
        string timed = d.HasTimed
            ? $"Timed lyrics to the phone: {d.TimedDone:N0} of {d.TimedTotal:N0} {(d.TimedTotal == 1 ? "song" : "songs")}"
            : "";
        string vocals = d.StemActive
            ? $"Vocals to the phone: {lib.SongTitle(d.StemSongId)} — {d.StemBar:0%} of {Bytes(d.StemTotal)}"
            : "";
        if (d.Paused)
        {
            if (timed.Length > 0) timed += " (paused)";
            if (vocals.Length > 0) vocals += " (paused)";
        }
        ShowLine(_deliveryLine, timed);
        ShowLine(_vocalsLine, vocals);
        // A bar shows only while it has a value: at the bottom of the block, an empty track would just be noise.
        _deliveryBar.Value = d.TimedBar;
        _vocalsBar.Value = d.StemBar;
        _column.SetItemVisible(_deliveryBar, d.TimedBar is not null);
        _column.SetItemVisible(_vocalsBar, d.StemBar is not null);
    }

    /// <summary>"Send to the phone": asks, then says what the phone was asked for.</summary>
    private void SendToPhone(ILibraryHost lib)
    {
        if (lib.SendToPhone() is { } message)
            MessageBox.Show(this, message, Text, MessageBoxButtons.OK, MessageBoxIcon.Information);
        ShowLibrary();
    }

    private void ShowSync(ILibraryHost lib)
    {
        var sync = lib.SyncSnapshot;
        var status = sync.Status;
        _syncState = status?.State;
        string text;
        string song = "", receiving = "";
        double? bar = null;
        bool active = false, paused = false;
        if (!sync.PhoneConnected)
            text = "Library sync: connect the phone (the songs' audio comes over the USB cable)";
        else if (status is null)
            text = $"Library sync: {Fallback(sync.PhoneName, "the phone")} is connected{(sync.Wired ? "" : " (audio needs the USB cable)")}";
        else
        {
            active = status.State is LibSyncState.Listing or LibSyncState.Comparing or LibSyncState.Sending
                or LibSyncState.WaitingForCable or LibSyncState.WaitingForWifi;
            paused = status.State == LibSyncState.Paused;
            text = "Library sync: " + DescribeSync(status);
            if (status.State is LibSyncState.Sending or LibSyncState.Paused && status.SongsToDo > 0)
            {
                text += $" — {status.SongsDone:N0} of {status.SongsToDo:N0} songs";
                if (status.BytesToDo > 0) text += $", {Bytes(status.BytesDone)} of {Bytes(status.BytesToDo)}";
                if (status.Failed > 0) text += $" ({status.Failed:N0} failed)";
                bar = status.BytesToDo > 0 ? (double)status.BytesDone / status.BytesToDo : (double)status.SongsDone / status.SongsToDo;
            }
            else if (active) bar = null; // under way, how far unknown
            if (status.State == LibSyncState.Sending && sync.BytesPerSecond > 0)
                text += $" — {Rate(sync.BytesPerSecond)}";
            if (status.Song.Length > 0 && (active || paused))
                song = status.Song + (status.Step.Length > 0 ? ": " + status.Step : "");
            if (sync.Receiving is { } r && r.Size > 0)
                receiving = $"Receiving {lib.SongTitle(r.SongId)}: {Math.Min(1.0, (double)r.Received / r.Size):0%} of {Bytes(r.Size)}";
        }
        if (_syncLine.Text != text) _syncLine.Text = text;
        _tips.SetToolTip(_syncLine, text);
        _column.SetItemVisible(_syncLine, true);
        ShowLine(_syncSong, song);
        ShowLine(_syncReceiving, receiving);
        bool showBar = active || paused;
        // Under the buttons: the bar shows only while it has a value.
        _column.SetItemVisible(_syncBar, showBar && bar is not null);
        _syncBar.Value = bar;

        // All three buttons keep their places (a button that comes and goes moves the others under the pointer);
        // the ones that don't apply right now are disabled instead.
        bool can = lib.CanControlSync;
        _syncStart.Text = status?.State == LibSyncState.Done ? "Sync again" : "Sync now";
        _syncPause.Text = paused ? "Resume" : "Pause";
        _syncStart.Enabled = can && !active && !paused;
        _syncPause.Enabled = can && (active || paused);
        _syncCancel.Enabled = can && (active || paused);
        _column.SetItemVisible(_syncTools, sync.PhoneConnected);
    }

    /// <summary>
    /// A single-line detail (the song and step, the file coming in): one line, elided, with the whole in its tooltip.
    /// Its line is always kept, empty or not, so the buttons under it never move when it comes and goes.
    /// </summary>
    private void ShowLine(SingleLineLabel label, string text)
    {
        if (label.Text != text) label.Text = text;
        _tips.SetToolTip(label, text.Length > 0 ? text : null);
        // Lines come and go below the buttons, so an empty one can simply go: no blank gap between sections.
        _column.SetItemVisible(label, text.Length > 0);
    }

    /// <summary>A transfer speed as the sync line says it: "1.4 MB/s".</summary>
    private static string Rate(double bytesPerSecond) =>
        bytesPerSecond >= 1_000_000 ? $"{bytesPerSecond / 1e6:0.0} MB/s" : $"{bytesPerSecond / 1e3:0} KB/s";

    private static string DescribeSync(LibStatusMessage s) => s.State switch
    {
        LibSyncState.Idle => "idle",
        LibSyncState.Listing => "listing the phone's library",
        LibSyncState.Comparing => "comparing with this PC",
        LibSyncState.Sending => "copying",
        LibSyncState.Paused => "paused",
        LibSyncState.WaitingForCable => "waiting for the USB cable",
        LibSyncState.WaitingForWifi => "waiting for Wi-Fi",
        LibSyncState.Done => s.Failed > 0 ? $"done ({s.Failed:N0} couldn't be copied)" : "done",
        LibSyncState.Failed => s.Step.Length > 0 ? $"failed: {s.Step}" : "failed",
        _ => s.State.ToString(),
    };

    private void ShowAligner(ILibraryHost lib)
    {
        var aligner = lib.AlignerSnapshot;
        bool shown = aligner is not null && (aligner.State != OfflineAlignerState.Idle || aligner.Waiting > 0 || aligner.CanTime > 0);
        _column.SetItemVisible(_alignLine, shown);
        _column.SetItemVisible(_alignTools, shown);
        // The bar sits under the buttons: it shows only while there is a value.
        _column.SetItemVisible(_alignBar, shown && aligner!.Bar is not null);
        if (!shown) return;
        string text = aligner!.Describe();
        if (_alignLine.Text != text) _alignLine.Text = text;
        _tips.SetToolTip(_alignLine, text);
        ShowLine(_alignProblem, aligner.LastProblem.Length > 0 ? "Last problem: " + aligner.LastProblem : "");
        _alignBar.Value = aligner.Bar;
        // Kept in place, disabled when they don't apply, so nothing moves under the pointer.
        _alignPause.Text = lib.AlignerPaused ? "Resume" : "Pause";
        _alignPause.Enabled = aligner.State != OfflineAlignerState.Idle || aligner.Waiting > 0;
        // Cancel drops the queue and stops the song in flight.
        _alignCancel.Enabled = aligner.Waiting > 0;
    }

    private static string Bytes(ulong bytes) => bytes >= 1_000_000_000 ? $"{bytes / 1e9:0.0} GB" : $"{bytes / 1e6:0} MB";

    /// <summary>
    /// "Folder…": picks where the library should live, then moves the whole library there (asking first) and restarts
    /// the bridge. A folder that can't take it is refused with the reason and nothing changes.
    /// </summary>
    private void PickLibraryFolder(ILibraryHost lib)
    {
        if (!lib.HasLibrary)
        {
            MessageBox.Show(this, "There's no library on this PC to move.", Text, MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        using var dialog = new FolderBrowserDialog
        {
            Description = "Where to keep the library",
            UseDescriptionForTitle = true,
            SelectedPath = lib.LibraryFolder,
            ShowNewFolderButton = true,
        };
        if (dialog.ShowDialog(this) != DialogResult.OK || string.IsNullOrWhiteSpace(dialog.SelectedPath)) return;
        LibraryMovePlan plan = lib.PlanLibraryMove(dialog.SelectedPath);
        if (plan.Error is { } why)
        {
            MessageBox.Show(this, why, Text, MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        string question = plan.ReuseExisting
            ? $"A complete copy of this library is already in {plan.Target}.\n\nUse it and remove the old copy in {plan.Source}? Prismatica Bridge will restart."
            : $"Move the library ({Bytes((ulong)Math.Max(0, plan.Bytes))}) to {plan.Target}?\n\nThe bridge will restart when it's done.";
        if (MessageBox.Show(this, question, Text, MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes) return;

        LibraryMoveResult result = LibraryMoveDialog.Run(this, lib, plan);
        switch (result.Outcome)
        {
            case LibraryMoveOutcome.Moved:
            case LibraryMoveOutcome.ReusedExisting:
                MessageBox.Show(this, $"The library is now in {result.Target}. Prismatica Bridge will restart now.",
                    Text, MessageBoxButtons.OK, MessageBoxIcon.Information);
                _usageAtMs = long.MinValue / 2;
                ExitApp();
                return;
            case LibraryMoveOutcome.Cancelled:
                if (lib.RestartRequested)
                {
                    MessageBox.Show(this, "Nothing was moved: the old library is where it was. Prismatica Bridge will restart now.",
                        Text, MessageBoxButtons.OK, MessageBoxIcon.Information);
                    _usageAtMs = long.MinValue / 2;
                    ExitApp();
                }
                else
                {
                    MessageBox.Show(this, "Nothing was moved: the old library is where it was.", Text, MessageBoxButtons.OK, MessageBoxIcon.Information);
                }
                break;
            default:
                MessageBox.Show(this, $"The library wasn't moved: {result.Error}", Text, MessageBoxButtons.OK, MessageBoxIcon.Warning);
                if (lib.RestartRequested)
                {
                    _usageAtMs = long.MinValue / 2;
                    ExitApp();
                }
                break;
        }
        ShowLibrary();
    }

    private void AskLibraryCap(ILibraryHost lib)
    {
        string? text = TextPrompt.Ask(this, "Library size limit", "The most the library may take, in GB", "Set");
        if (text is null) return;
        if (!double.TryParse(text.Trim().Replace(',', '.'), System.Globalization.NumberStyles.Float, System.Globalization.CultureInfo.InvariantCulture, out double gb) ||
            !double.IsFinite(gb) || gb <= 0)
        {
            MessageBox.Show(this, "A number of GB, such as 50.", Text, MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        if (lib.SetLibraryCap((ulong)Math.Min(gb * 1e9, ulong.MaxValue / 2.0)) is { } why)
            MessageBox.Show(this, why, Text, MessageBoxButtons.OK, MessageBoxIcon.Information);
        _usageAtMs = long.MinValue / 2;
        ShowLibrary();
    }
}
