using System.Drawing.Drawing2D;
using System.Drawing.Text;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge;

/// <summary>The icon font (Segoe Fluent Icons on Windows 11, Segoe MDL2 Assets on 10), or null: words instead.</summary>
internal static class Icons
{
    public static readonly string? Family = Find();

    public const string More = "";
    public const string Remove = "";
    public const string Heart = "";
    public const string HeartFill = "";
    public const string Dislike = "";
    public const string DislikeFill = "";
    public const string Microphone = "";
    public const string ChevronDown = "";
    public const string Reset = "";

    private static string? Find()
    {
        try
        {
            using var fonts = new InstalledFontCollection();
            var names = fonts.Families.Select(f => f.Name).ToHashSet(StringComparer.OrdinalIgnoreCase);
            return new[] { "Segoe Fluent Icons", "Segoe MDL2 Assets" }.FirstOrDefault(names.Contains);
        }
        catch (Exception)
        {
            return null;
        }
    }
}

/// <summary>
/// Small round buttons drawn at the right of a hovered row (⋯ for the song menu, ✕ to remove), over its duration:
/// placed by <see cref="Layout"/>, drawn by <see cref="Draw"/>, hit by <see cref="HitTest"/>.
/// </summary>
internal static class RowChips
{
    public static Rectangle[] Layout(Rectangle row, int count, int dpi)
    {
        int Px(float v) => (int)Math.Round(v * dpi / 96f);
        int size = Math.Min(row.Height - Px(4), Px(26)), gap = Px(2);
        var rects = new Rectangle[count];
        int x = row.Right - Px(8) - size;
        for (int i = count - 1; i >= 0; i--)
        {
            rects[i] = new Rectangle(x, row.Y + (row.Height - size) / 2, size, size);
            x -= size + gap;
        }
        return rects;
    }

    /// <summary>
    /// Clears the row's right part (its duration) and draws the chips; <paramref name="hot"/> is the one under the
    /// mouse (a rounded hover fill).
    /// </summary>
    public static void Draw(Graphics g, Rectangle row, Rectangle[] chips, string[] glyphs, string[] words, int hot, Palette p, Color back, int dpi)
    {
        if (chips.Length == 0) return;
        int Px(float v) => (int)Math.Round(v * dpi / 96f);
        int left = chips[0].Left - Px(10);
        using (var clear = new SolidBrush(back)) g.FillRectangle(clear, left, row.Y, row.Right - left, row.Height);
        string? family = Icons.Family;
        using var font = family is not null ? new Font(family, 9.5f * dpi / 96f, GraphicsUnit.Point) : null;
        for (int i = 0; i < chips.Length; i++)
        {
            var r = chips[i];
            Color fill = i == hot ? Theme.Blend(p.Text, back, 0.12) : back;
            if (i == hot)
            {
                g.SmoothingMode = SmoothingMode.AntiAlias;
                Rounded.Fill(g, new RectangleF(r.X + 0.5f, r.Y + 0.5f, r.Width - 1, r.Height - 1), Px(6), fill);
                g.SmoothingMode = SmoothingMode.None;
            }
            string text = font is not null ? glyphs[i] : words[i];
            var f = font ?? SystemFonts.MessageBoxFont ?? Control.DefaultFont;
            TextRenderer.DrawText(g, text, f, r, i == hot ? p.Text : p.Muted, fill,
                TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.NoPrefix | TextFormatFlags.NoPadding);
        }
    }

    public static int HitTest(Rectangle[] chips, Point pt)
    {
        for (int i = 0; i < chips.Length; i++) if (chips[i].Contains(pt)) return i;
        return -1;
    }
}

/// <summary>The song a menu acts on: SONG_ACTION's list id (a list's, "queue" or "now"), position and key.</summary>
internal sealed record SongTarget(string ListId, int Position, string Key);

/// <summary>Add to playlist's choices (the list add:targets): what's loaded of it, and whether more is coming.</summary>
internal sealed record AddTargets(IReadOnlyList<(string Id, string Title)> Playlists, bool Loading);

/// <summary>
/// Prismatica's song menu, added to a context menu: Start radio, Go to artist, Go to album, More from this artist,
/// More from this album, Playlists with this song, Add to playlist ▸ (the phone's add:targets, asked for when the menu
/// opens, "Loading…" until they come; New playlist… asks a name). Shown when <see cref="Target"/> gives a song;
/// otherwise hidden (a page row keeps its own menu). The window wires <see cref="ActionChosen"/>,
/// <see cref="TargetsWanted"/> and <see cref="Targets"/>.
/// </summary>
internal sealed class SongMenu
{
    private readonly ContextMenuStrip _menu;
    private readonly List<ToolStripItem> _items = new();
    /// <summary>The items for one song only (a radio, an artist's page…): hidden when several are picked.</summary>
    private readonly List<ToolStripItem> _single = new();
    private readonly ToolStripMenuItem _addTo;
    private readonly ToolStripMenuItem _sync;
    private readonly ToolStripMenuItem _timeOnPc;
    /// <summary>What only the phone can do (a radio, its playlists, its lyrics engine): hidden on the PC's own player.</summary>
    private readonly List<ToolStripItem> _phone = new();
    /// <summary>What only the PC's own player can do (time lyrics here): hidden with the phone's player.</summary>
    private readonly List<ToolStripItem> _localOnly = new();
    private SongTarget? _opened;
    private IReadOnlyList<SongTarget> _openedMany = Array.Empty<SongTarget>();
    private string _shownTargets = "";

    /// <param name="menu">The context menu to add to (its items stay first).</param>
    /// <param name="target">The song the menu is for when it opens, or null (not a song: the items hide).</param>
    /// <param name="separatorFirst">A separator before the song items (after the menu's own).</param>
    /// <param name="many">The songs picked together when there are several (null: one at a time).</param>
    public SongMenu(ContextMenuStrip menu, Func<SongTarget?> target, bool separatorFirst = true, Func<IReadOnlyList<SongTarget>>? many = null)
    {
        _menu = menu;
        Target = target;
        Many = many;
        if (separatorFirst) _items.Add(new ToolStripSeparator());
        void Item(string text, SongAction action, bool phone = false)
        {
            var item = new ToolStripMenuItem(text, null, (_, _) => Choose(action, ""));
            _items.Add(item);
            _single.Add(item);
            if (phone) _phone.Add(item);
        }
        Item("Start radio", SongAction.StartRadio, phone: true);
        Item("Go to artist", SongAction.GoToArtist);
        Item("Go to album", SongAction.GoToAlbum);
        Item("More from this artist", SongAction.MoreFromArtist);
        Item("More from this album", SongAction.MoreFromAlbum);
        Item("Playlists with this song", SongAction.PlaylistsWithSong, phone: true);
        _addTo = new ToolStripMenuItem("Add to playlist");
        _addTo.DropDownItems.Add(new ToolStripMenuItem("Loading…") { Enabled = false });
        _addTo.DropDownOpening += (_, _) => FillTargets(force: true);
        _items.Add(_addTo);
        // Word timings for the song(s), done by the phone's lyrics engine (the PC's, over USB).
        _sync = new ToolStripMenuItem("Sync lyrics");
        _sync.DropDownItems.Add(new ToolStripMenuItem("All songs", null, (_, _) => Batch(SongAction.SyncLyrics, SongActionsMessage.SyncAll)));
        _sync.DropDownItems.Add(new ToolStripMenuItem("Only songs without word-by-word lyrics", null, (_, _) => Batch(SongAction.SyncLyrics, SongActionsMessage.SyncUnsynced)));
        _sync.DropDownOpening += (_, _) =>
        {
            foreach (ToolStripItem item in _sync.DropDownItems) item.ForeColor = _menu.ForeColor;
            _sync.DropDown.Renderer = _menu.Renderer;
            _sync.DropDown.BackColor = _menu.BackColor;
        };
        _items.Add(_sync);
        _phone.Add(_addTo);
        _phone.Add(_sync);
        // The PC's own aligner: queued here, no phone needed (the PC's player only).
        _timeOnPc = new ToolStripMenuItem("Time lyrics on the PC", null, (_, _) => TimeOnPc());
        _items.Add(_timeOnPc);
        _localOnly.Add(_timeOnPc);
        menu.Items.AddRange(_items.ToArray());
        menu.Opening += (_, e) =>
        {
            _opened = Target();
            _openedMany = Many?.Invoke() is { Count: > 1 } many ? many : _opened is { } one ? new[] { one } : Array.Empty<SongTarget>();
            bool song = _openedMany.Count > 0;
            foreach (var item in _items) item.Visible = song;
            if (!song) return;
            // Several songs: what applies to them together (the window's own items say how many).
            foreach (var item in _single) item.Visible = _openedMany.Count == 1;
            if (!PhoneItems) foreach (var item in _phone) item.Visible = false;
            foreach (var item in _localOnly) item.Visible = !PhoneItems;
            _sync.Text = _openedMany.Count > 1 ? $"Sync lyrics ({_openedMany.Count} songs)" : "Sync lyrics";
            _timeOnPc.Text = _openedMany.Count > 1 ? $"Time lyrics on the PC ({_openedMany.Count} songs)" : "Time lyrics on the PC";
            TargetsWanted?.Invoke();
            FillTargets(force: true);
        };
    }

    public Func<SongTarget?> Target { get; }

    /// <summary>
    /// Whether the phone's own items show (Start radio, Playlists with this song, Add to playlist, Sync lyrics): false on
    /// the PC's own player, which is read-only and has no radio.
    /// </summary>
    public bool PhoneItems { get; set; } = true;

    /// <summary>The songs picked together (more than one), or null when the menu is for one song at a time.</summary>
    public Func<IReadOnlyList<SongTarget>>? Many { get; }

    /// <summary>How many songs the open menu is for.</summary>
    public int Count => _openedMany.Count;

    /// <summary>
    /// An action for the songs the menu opened for, together (SONG_ACTIONS): the list they're in, the action, its
    /// argument, and each song's position and key.
    /// </summary>
    public event Action<string, SongAction, string, IReadOnlyList<SongRef>>? BatchChosen;

    /// <summary>The action for every song the menu opened for, as one SONG_ACTIONS (also one song's Sync lyrics).</summary>
    public void Batch(SongAction action, string argument)
    {
        if (_openedMany.Count == 0) return;
        BatchChosen?.Invoke(_openedMany[0].ListId, action, argument,
            _openedMany.Select(t => new SongRef((uint)Math.Max(0, t.Position), t.Key)).ToList());
    }

    /// <summary>An action picked: the song, the action, its argument (a playlist id, a new playlist's name).</summary>
    public event Action<SongTarget, SongAction, string>? ActionChosen;

    /// <summary>The song menu's "Time lyrics on the PC": the songs it opened for, to queue on this PC's aligner.</summary>
    public event Action<IReadOnlyList<SongTarget>>? TimeLyricsRequested;

    /// <summary>The song menu's "Time lyrics on the PC": queues the songs it opened for on this PC's aligner.</summary>
    private void TimeOnPc()
    {
        if (_openedMany.Count == 0) return;
        TimeLyricsRequested?.Invoke(_openedMany);
    }

    /// <summary>The menu opened: load add:targets.</summary>
    public event Action? TargetsWanted;

    /// <summary>Add to playlist's choices now (null: not connected).</summary>
    public Func<AddTargets?>? Targets { get; set; }

    /// <summary>For tools/ScreenshotForm: the Add to playlist item (its submenu shown open).</summary>
    internal ToolStripMenuItem AddToItem => _addTo;

    /// <summary>For tools/ScreenshotForm: the submenu filled as it is when it opens.</summary>
    internal void FillForTools() => FillTargets(force: true);

    private void Choose(SongAction action, string argument)
    {
        if (_openedMany.Count > 1) Batch(action, argument);
        else if (_opened is { } t) ActionChosen?.Invoke(t, action, argument);
    }

    /// <summary>The playlists may have come while the menu is open: its submenu follows.</summary>
    public void RefreshTargets()
    {
        if (_menu.Visible) FillTargets(force: false);
    }

    private void FillTargets(bool force)
    {
        var targets = Targets?.Invoke() ?? new AddTargets(Array.Empty<(string, string)>(), Loading: true);
        string signature = targets.Loading + "|" + string.Join("\n", targets.Playlists.Select(t => t.Id + "\t" + t.Title));
        if (!force && signature == _shownTargets) return;
        _shownTargets = signature;
        var drop = _addTo.DropDown;
        drop.SuspendLayout();
        try
        {
            foreach (ToolStripItem old in _addTo.DropDownItems.Cast<ToolStripItem>().ToArray()) old.Dispose();
            _addTo.DropDownItems.Clear();
            foreach (var (id, title) in targets.Playlists)
            {
                string pid = id;
                _addTo.DropDownItems.Add(new ToolStripMenuItem(title.Replace("&", "&&"), null, (_, _) => Choose(SongAction.AddToPlaylist, pid)));
            }
            if (targets.Loading) _addTo.DropDownItems.Add(new ToolStripMenuItem("Loading…") { Enabled = false });
            if (_addTo.DropDownItems.Count > 0) _addTo.DropDownItems.Add(new ToolStripSeparator());
            _addTo.DropDownItems.Add(new ToolStripMenuItem("New playlist…", null, (_, _) => NewPlaylist()));
            // The submenu takes the menu's look.
            drop.Renderer = _menu.Renderer;
            drop.BackColor = _menu.BackColor;
            drop.ForeColor = _menu.ForeColor;
            foreach (ToolStripItem item in _addTo.DropDownItems) item.ForeColor = _menu.ForeColor;
        }
        finally
        {
            drop.ResumeLayout();
        }
    }

    private void NewPlaylist()
    {
        if (_openedMany.Count == 0) return;
        var owner = _menu.SourceControl?.FindForm();
        string? name = TextPrompt.Ask(owner, "New playlist", "Name", "Create");
        if (string.IsNullOrWhiteSpace(name)) return;
        if (_openedMany.Count > 1) Batch(SongAction.AddToNewPlaylist, name.Trim());
        else if (_opened is { } t) ActionChosen?.Invoke(t, SongAction.AddToNewPlaylist, name.Trim());
    }

    /// <summary>Add to playlist's choices from the lists: what's loaded of add:targets and whether more is coming.</summary>
    public static AddTargets? TargetsOf(CatalogSnapshot? catalog)
    {
        if (catalog is null) return null;
        var entry = catalog.Lists.FirstOrDefault(l => l.Kind == ListKind.AddTargets);
        string id = entry.Id ?? AddTargetsListId;
        var data = catalog.DataOf(id);
        if (data is not { Known: true }) return new AddTargets(Array.Empty<(string, string)>(), Loading: true);
        var rows = Enumerable.Range(0, data.Count).Select(i => data.ItemAt(i)).ToList();
        var loaded = rows.Where(r => r is not null).Select(r => (r!.Value.Key, r.Value.Title)).ToList();
        return new AddTargets(loaded, Loading: loaded.Count < data.Count);
    }

    public const string AddTargetsListId = "add:targets";
}

/// <summary>A small themed dialog asking for one line of text (a new playlist's name).</summary>
internal sealed class TextPrompt : Form
{
    private readonly TextBox _box = new() { BorderStyle = BorderStyle.FixedSingle };

    private TextPrompt(string title, string label, string ok)
    {
        Text = title;
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MinimizeBox = MaximizeBox = false;
        ShowInTaskbar = false;
        StartPosition = FormStartPosition.CenterParent;
        AutoScaleMode = AutoScaleMode.Dpi;
        AutoScaleDimensions = new SizeF(96f, 96f);
        Font = SystemFonts.MessageBoxFont ?? Font;
        ClientSize = new Size(340, 120);
        var caption = new Label { Text = label, AutoSize = true, Location = new Point(16, 16) };
        _box.SetBounds(16, 40, 308, 24);
        var okButton = new RoundButton { Text = ok, DialogResult = DialogResult.OK, Size = new Size(96, 30), Location = new Point(124, 78) };
        var cancel = new RoundButton { Text = "Cancel", DialogResult = DialogResult.Cancel, Size = new Size(96, 30), Location = new Point(228, 78) };
        okButton.Enabled = false;
        _box.TextChanged += (_, _) => okButton.Enabled = _box.Text.Trim().Length > 0;
        Controls.AddRange(new Control[] { caption, _box, okButton, cancel });
        AcceptButton = okButton;
        CancelButton = cancel;
        okButton.WithRole(ThemeRole.Default);
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        var p = Theme.Current;
        Theme.Apply(this, p);
        Theme.ApplyTitleBar(this, p.Dark, p);
    }

    /// <summary>The text typed, or null when cancelled.</summary>
    public static string? Ask(IWin32Window? owner, string title, string label, string ok)
    {
        using var prompt = new TextPrompt(title, label, ok);
        return prompt.ShowDialog(owner) == DialogResult.OK ? prompt._box.Text : null;
    }
}
