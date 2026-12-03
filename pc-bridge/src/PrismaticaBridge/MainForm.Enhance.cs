namespace PrismaticaBridge;

/// <summary>
/// The lyrics engine (docs/pc-bridge.md, "Lyrics enhancement on the PC"): its "Lyrics engine:" line under the wired
/// one with Set up while it isn't there, the setup's downloads with a bar, and the phone's job being worked on.
/// </summary>
internal sealed partial class MainForm
{
    private readonly WrapLabel _enhance = new();
    private readonly ProgressLine _enhanceBar = new() { Margin = new Padding(0, 4, 0, 2) };
    private readonly WrapLabel _enhanceJob = new();
    private readonly ProgressLine _enhanceJobBar = new() { Margin = new Padding(0, 4, 0, 2) };
    private readonly Button _enhanceSetUp = new RoundButton { Text = "Set up", AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink, Margin = new Padding(0, 2, 8, 2) };
    private readonly FlowLayoutPanel _enhanceTools = new() { AutoSize = true, WrapContents = true, Margin = new Padding(0) };
    private string _enhanceShown = "", _enhanceJobShown = "";

    /// <summary>The engine's lines, bars and button (added to the column by the constructor).</summary>
    private void BuildEnhance(ColumnPanel column)
    {
        column.Add(_enhance, gapLogical: 2);
        column.Add(_enhanceBar, gapLogical: 2);
        _enhanceTools.Controls.Add(_enhanceSetUp);
        column.Add(_enhanceTools, gapLogical: 2);
        column.Add(_enhanceJob, gapLogical: 2);
        column.Add(_enhanceJobBar, gapLogical: 2);
        foreach (Control c in new Control[] { _enhanceBar, _enhanceTools, _enhanceJob, _enhanceJobBar }) column.SetItemVisible(c, false);
        _enhanceSetUp.Click += (_, _) =>
        {
            _app.SetUpEnhance();
            ShowEnhance();
        };
        _tips.SetToolTip(_enhanceSetUp,
            "Downloads Python, AMD's PyTorch for ROCm and the two models into this app's folder (several GB), then tries them on the GPU");
        _app.EnhanceChanged += () => BeginInvokeSafe(ShowEnhance);
    }

    private void ShowEnhance()
    {
        var status = _app.EnhanceStatus;
        string text = status.Describe();
        string? action = status.Action;
        if (text != _enhanceShown) _enhance.Text = _enhanceShown = text;
        if (action is not null) _enhanceSetUp.Text = action;
        _column.SetItemVisible(_enhanceTools, action is not null);
        bool settingUp = status.State == Core.Protocol.EngineState.SettingUp;
        _column.SetItemVisible(_enhanceBar, settingUp);
        if (settingUp) _enhanceBar.Value = status.Progress;

        var job = _app.EnhanceJob;
        _column.SetItemVisible(_enhanceJob, job is not null);
        _column.SetItemVisible(_enhanceJobBar, job is not null);
        if (job is null) return;
        string line = job.Describe();
        if (line != _enhanceJobShown) _enhanceJob.Text = _enhanceJobShown = line;
        _enhanceJobBar.Value = job.Bar;
    }
}
