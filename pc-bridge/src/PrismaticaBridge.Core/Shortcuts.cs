namespace PrismaticaBridge.Core;

/// <summary>What a keyboard shortcut in Prismatica Bridge's window does.</summary>
public enum ShortcutAction
{
    None,
    PlayPause,
    SeekBack,
    SeekForward,
    VolumeUp,
    VolumeDown,
    Previous,
    Next,
}

/// <summary>
/// The window's keyboard shortcuts. Key data uses WinForms' <c>Keys</c> values (the virtual-key code in the low 16 bits,
/// modifiers as <c>Keys.Shift/Control/Alt</c>), so <c>(int)keyData</c> from <c>ProcessCmdKey</c> maps directly; kept
/// free of WinForms so it can be tested anywhere.
/// </summary>
public static class Shortcuts
{
    public const int Space = 0x20, Left = 0x25, Up = 0x26, Right = 0x27, Down = 0x28;
    public const int Shift = 0x10000, Control = 0x20000, Alt = 0x40000;

    /// <summary>Left/Right seek this far (COMMAND 9).</summary>
    public const int SeekStepMs = 5000;

    /// <summary>Up/Down change the volume slider this much per press (and per auto-repeat).</summary>
    public const int VolumeStepPercent = 1;

    /// <summary>One mouse-wheel notch over the volume slider.</summary>
    public const int WheelVolumeStepPercent = 2;

    /// <summary>The action for a key with its modifiers; <see cref="ShortcutAction.None"/> for anything else (Shift or Alt combinations included).</summary>
    public static ShortcutAction Map(int keyData) => keyData switch
    {
        Space => ShortcutAction.PlayPause,
        Left => ShortcutAction.SeekBack,
        Right => ShortcutAction.SeekForward,
        Up => ShortcutAction.VolumeUp,
        Down => ShortcutAction.VolumeDown,
        Control | Left => ShortcutAction.Previous,
        Control | Right => ShortcutAction.Next,
        _ => ShortcutAction.None,
    };

    /// <summary>How the shortcut is written in tooltips and the hint line.</summary>
    public static string Label(ShortcutAction action) => action switch
    {
        ShortcutAction.PlayPause => "Space",
        ShortcutAction.SeekBack => "←",
        ShortcutAction.SeekForward => "→",
        ShortcutAction.VolumeUp => "↑",
        ShortcutAction.VolumeDown => "↓",
        ShortcutAction.Previous => "Ctrl+←",
        ShortcutAction.Next => "Ctrl+→",
        _ => "",
    };

    /// <summary>The one-line hint under the window's controls.</summary>
    public static string Hint =>
        "Keys: Space play/pause · ←/→ 5 s · ↑/↓ volume · Ctrl+←/→ previous/next";
}
