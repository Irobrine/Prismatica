using PrismaticaBridge.Core;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge;

/// <summary>
/// The wired link (USB through adb): its "Wired:" line under the Bluetooth one (with Download and Google's terms when
/// adb is missing), and the "Use USB when plugged in" setting.
/// </summary>
internal sealed partial class MainForm
{
    private readonly WrapLabel _wired = new();
    private readonly Button _wiredDownload = new RoundButton { Text = "Download", AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink, Margin = new Padding(0, 2, 8, 2) };
    private readonly LinkLabel _wiredTerms = new() { Text = "Google's terms apply", AutoSize = true, Margin = new Padding(0, 8, 0, 2) };
    private readonly FlowLayoutPanel _wiredTools = new() { AutoSize = true, WrapContents = true, Margin = new Padding(0) };
    private readonly RoundCheckBox _useUsb = new() { Text = "Use USB when plugged in", AutoSize = true };
    private string _wiredShown = "";

    /// <summary>The wired line and its download row (added to the column by the constructor).</summary>
    private void BuildWired(ColumnPanel column)
    {
        _wiredTools.Controls.Add(_wiredDownload);
        _wiredTools.Controls.Add(_wiredTerms);
        column.Add(_wired, gapLogical: 2);
        column.Add(_wiredTools, gapLogical: 2);
        column.SetItemVisible(_wiredTools, false);
        _wiredDownload.Click += (_, _) =>
        {
            _app.DownloadPlatformTools();
            ShowWired();
        };
        _wiredTerms.LinkClicked += (_, _) => OpenUrl(PlatformTools.TermsUrl);
        _tips.SetToolTip(_wiredDownload, "Downloads Android's platform-tools (adb) from Google into this app's folder");
        _tips.SetToolTip(_useUsb, "With the phone plugged in (USB debugging on), the bridge runs over the cable: no Bluetooth needed");
        _useUsb.Checked = _app.Settings.UseUsbWhenPluggedIn;
        _useUsb.CheckedChanged += (_, _) =>
        {
            _app.SetUseUsb(_useUsb.Checked);
            ShowWired();
        };
        _app.WiredChanged += () => BeginInvokeSafe(ShowWired);
    }

    private static void OpenUrl(string url)
    {
        try { System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(url) { UseShellExecute = true }); }
        catch (Exception) { /* no browser */ }
    }

    /// <summary>The "Wired:" line from adb's state and the loopback listener's; Download while adb is missing.</summary>
    private void ShowWired()
    {
        var status = _app.Settings.UseUsbWhenPluggedIn ? _app.WiredStatus : new WiredStatus(WiredState.Off);
        string text = status.Describe();
        // The listener itself couldn't open (the port taken by something else): that's what matters then.
        if (status.State != WiredState.Off && _app.WiredHost is { State: ListenerState.Unavailable })
            text = $"Wired: can't listen on 127.0.0.1:{Adb.Port} (in use by another program?)";
        bool tools = status.State == WiredState.NeedsTools;
        if (text == _wiredShown && _wiredTools.Visible == tools) return;
        _wiredShown = text;
        _wired.Text = text;
        _wiredDownload.Enabled = tools;
        _column.SetItemVisible(_wiredTools, tools);
    }

    /// <summary>"Connected to Pixel 9 Pro over USB" (and while it may be switching links, saying so).</summary>
    private static string DescribeConnection(BridgeSnapshot snap)
    {
        if (!snap.Connected) return "Waiting for phone";
        string name = string.IsNullOrWhiteSpace(snap.PhoneName) ? "phone" : snap.PhoneName;
        if (snap.Switching) return $"Connected to {name} (reconnecting…)";
        string link = LinkKinds.Describe(snap.Link);
        return link.Length > 0 ? $"Connected to {name} {link}" : $"Connected to {name}";
    }

    /// <summary>For tools/ScreenshotForm: the wired line now.</summary>
    internal void RefreshWiredForTools() => ShowWired();
}
