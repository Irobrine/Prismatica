using PrismaticaBridge.Core;

namespace PrismaticaBridge.Tests;

public class ShortcutsTests
{
    // WinForms Keys values (the test project doesn't reference WinForms): Space, Left, Up, Right, Down and modifiers.
    private const int Backtick = 0xC0;
    private const int Tab = 0x09, Space = 0x20, Left = 0x25, Up = 0x26, Right = 0x27, Down = 0x28, Enter = 0x0D, A = 0x41;
    private const int Shift = 0x10000, Ctrl = 0x20000, Alt = 0x40000;

    [Theory]
    [InlineData(Space, ShortcutAction.PlayPause)]
    [InlineData(Left, ShortcutAction.SeekBack)]
    [InlineData(Right, ShortcutAction.SeekForward)]
    [InlineData(Up, ShortcutAction.VolumeUp)]
    [InlineData(Down, ShortcutAction.VolumeDown)]
    [InlineData(Ctrl | Left, ShortcutAction.Previous)]
    [InlineData(Ctrl | Right, ShortcutAction.Next)]
    [InlineData(Ctrl | Tab, ShortcutAction.NextTab)]
    [InlineData(Ctrl | Shift | Tab, ShortcutAction.PreviousTab)]
    [InlineData(Ctrl | Backtick, ShortcutAction.NextPill)]
    [InlineData(Ctrl | Shift | Backtick, ShortcutAction.PreviousPill)]
    public void Keys_MapToActions(int keyData, ShortcutAction action) => Assert.Equal(action, Shortcuts.Map(keyData));

    [Theory]
    [InlineData(Tab)]              // plain Tab moves the focus, as always
    [InlineData(Shift | Tab)]
    [InlineData(Alt | Tab)]        // the system's
    [InlineData(Ctrl | Alt | Tab)]
    public void TabWithoutCtrl_IsNotAShortcut(int keyData) => Assert.Equal(ShortcutAction.None, Shortcuts.Map(keyData));

    [Fact]
    public void OnlyTabSwitching_WorksWhileTyping()
    {
        Assert.True(Shortcuts.WorksWhileTyping(Shortcuts.Map(Ctrl | Tab)));
        Assert.True(Shortcuts.WorksWhileTyping(Shortcuts.Map(Ctrl | Shift | Tab)));
        Assert.True(Shortcuts.WorksWhileTyping(Shortcuts.Map(Ctrl | Backtick)));
        Assert.True(Shortcuts.WorksWhileTyping(Shortcuts.Map(Ctrl | Shift | Backtick)));
        Assert.Equal(ShortcutAction.None, Shortcuts.Map(Backtick)); // plain ` is typed
        foreach (var key in new[] { Space, Left, Right, Up, Down, Ctrl | Left, Ctrl | Right })
            Assert.False(Shortcuts.WorksWhileTyping(Shortcuts.Map(key)));
    }

    [Theory]
    [InlineData(Enter)]
    [InlineData(A)]
    [InlineData(Shift | Space)]
    [InlineData(Ctrl | Space)]
    [InlineData(Alt | Left)]       // Alt+Left is the system's "back"
    [InlineData(Shift | Right)]
    [InlineData(Ctrl | Up)]
    [InlineData(Ctrl | Shift | Right)]
    public void OtherKeys_DoNothing(int keyData) => Assert.Equal(ShortcutAction.None, Shortcuts.Map(keyData));

    [Fact]
    public void Steps_AndLabels()
    {
        Assert.Equal(5000, Shortcuts.SeekStepMs);
        Assert.Equal(1, Shortcuts.VolumeStepPercent);
        Assert.Equal(2, Shortcuts.WheelVolumeStepPercent);
        Assert.Equal("Ctrl+→", Shortcuts.Label(ShortcutAction.Next));
        Assert.Equal("Space", Shortcuts.Label(ShortcutAction.PlayPause));
        foreach (var a in Enum.GetValues<ShortcutAction>().Where(a => a != ShortcutAction.None))
            Assert.NotEmpty(Shortcuts.Label(a));
    }
}
