using PrismaticaBridge.Core.Library;

namespace PrismaticaBridge;

/// <summary>
/// A small modal dialog around <see cref="ILibraryHost.MoveLibrary"/>: the file being copied and the bytes done so far,
/// with Cancel (honoured before the old tree is touched and while copying). It closes itself when the move ends.
/// </summary>
internal sealed class LibraryMoveDialog : Form
{
    private readonly ILibraryHost _lib;
    private readonly LibraryMovePlan _plan;
    private readonly ProgressBar _bar = new() { Minimum = 0, Maximum = 1000, Style = ProgressBarStyle.Continuous };
    private readonly Label _line = new() { AutoSize = false, AutoEllipsis = true, TextAlign = ContentAlignment.MiddleLeft };
    private readonly RoundButton _cancel = new() { Text = "Cancel", Size = new Size(96, 30) };
    private readonly CancellationTokenSource _cancelled = new();
    private LibraryMoveResult? _result;
    private bool _running = true;

    private LibraryMoveDialog(ILibraryHost lib, LibraryMovePlan plan)
    {
        _lib = lib;
        _plan = plan;
        Text = "Moving the library";
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MinimizeBox = MaximizeBox = false;
        ShowInTaskbar = false;
        StartPosition = FormStartPosition.CenterParent;
        AutoScaleMode = AutoScaleMode.Dpi;
        AutoScaleDimensions = new SizeF(96f, 96f);
        Font = SystemFonts.MessageBoxFont ?? Font;
        ClientSize = new Size(440, 126);
        _line.SetBounds(16, 16, 408, 36);
        _bar.SetBounds(16, 56, 408, 16);
        _cancel.Location = new Point(328, 82);
        _cancel.Click += (_, _) =>
        {
            _cancelled.Cancel();
            _cancel.Enabled = false;
            _line.Text = "Cancelling…";
        };
        Controls.AddRange(new Control[] { _line, _bar, _cancel });
        _line.Text = plan.ReuseExisting
            ? "Using the copy already there…"
            : $"Moving {plan.Files:N0} files ({SizeText((ulong)Math.Max(0, plan.Bytes))})…";
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        var palette = Theme.Current;
        Theme.Apply(this, palette);
        Theme.ApplyTitleBar(this, palette.Dark, palette);
    }

    protected override void OnShown(EventArgs e)
    {
        base.OnShown(e);
        var progress = new Progress<(long Done, long Total, string Step)>(ShowProgress);
        Task.Run(() =>
        {
            LibraryMoveResult result;
            try { result = _lib.MoveLibrary(_plan, progress, _cancelled.Token); }
            catch (Exception ex) { result = new LibraryMoveResult(LibraryMoveOutcome.Failed, _plan.Source, _plan.Target, ex.Message); }
            try { BeginInvoke(new Action(() => Finish(result))); }
            catch (InvalidOperationException) { /* the window went away */ }
        });
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        // Closing early would leave the background move running: ask it to cancel and wait for it to end.
        if (_running)
        {
            _cancelled.Cancel();
            _cancel.Enabled = false;
            _line.Text = "Cancelling…";
            e.Cancel = true;
            return;
        }
        base.OnFormClosing(e);
    }

    private void ShowProgress((long Done, long Total, string Step) progress)
    {
        if (!_running) return;
        if (progress.Total > 0)
        {
            _bar.Value = (int)Math.Clamp(progress.Done * 1000 / progress.Total, 0, 1000);
            _line.Text = $"{progress.Step} — {SizeText((ulong)Math.Max(0, progress.Done))} of {SizeText((ulong)progress.Total)}";
        }
        else
        {
            _line.Text = progress.Step;
        }
    }

    private void Finish(LibraryMoveResult result)
    {
        if (!_running) return;
        _running = false;
        _result = result;
        DialogResult = result.Succeeded ? DialogResult.OK : DialogResult.Cancel;
        Close();
    }

    /// <summary>Runs the move with its progress, returning what became of it (never null).</summary>
    public static LibraryMoveResult Run(IWin32Window owner, ILibraryHost lib, LibraryMovePlan plan)
    {
        using var dialog = new LibraryMoveDialog(lib, plan);
        dialog.ShowDialog(owner);
        return dialog._result ?? new LibraryMoveResult(LibraryMoveOutcome.Cancelled, plan.Source, plan.Target);
    }

    private static string SizeText(ulong bytes) => bytes >= 1_000_000_000
        ? $"{bytes / 1e9:0.0} GB"
        : $"{bytes / 1e6:0} MB";
}
