using PrismaticaBridge.Core;

namespace PrismaticaBridge.Tests;

public class ShortcutsTests
{
    // WinForms Keys values (the test project doesn't reference WinForms): Space, Left, Up, Right, Down and modifiers.
    private const int Space = 0x20, Left = 0x25, Up = 0x26, Right = 0x27, Down = 0x28, Enter = 0x0D, A = 0x41;
    private const int Shift = 0x10000, Ctrl = 0x20000, Alt = 0x40000;

    [Theory]
    [InlineData(Space, ShortcutAction.PlayPause)]
    [InlineData(Left, ShortcutAction.SeekBack)]
    [InlineData(Right, ShortcutAction.SeekForward)]
    [InlineData(Up, ShortcutAction.VolumeUp)]
    [InlineData(Down, ShortcutAction.VolumeDown)]
    [InlineData(Ctrl | Left, ShortcutAction.Previous)]
    [InlineData(Ctrl | Right, ShortcutAction.Next)]
    public void Keys_MapToActions(int keyData, ShortcutAction action) => Assert.Equal(action, Shortcuts.Map(keyData));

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
