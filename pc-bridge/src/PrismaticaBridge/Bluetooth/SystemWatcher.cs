using System.Runtime.InteropServices;
using Microsoft.Win32;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Bluetooth;

/// <summary>
/// Tells the Bluetooth <see cref="ListenerHost"/> when its listener may have stopped working: Windows resumed from
/// sleep or hibernation (<see cref="SystemEvents.PowerModeChanged"/>), or devices changed (WM_DEVICECHANGE: devnodes
/// changed, which includes a radio being turned off or on, and a Bluetooth radio interface arriving or leaving).
/// The host decides when to renew (debounced, never while a phone is connected).
/// Must be created on the UI thread: its hidden top-level window gets the broadcasts through the message loop.
/// </summary>
internal sealed class SystemWatcher : NativeWindow, IDisposable
{
    private const int WmDeviceChange = 0x0219;
    private const int DbtDevNodesChanged = 0x0007;
    private const int DbtDeviceArrival = 0x8000;
    private const int DbtDeviceRemoveComplete = 0x8004;
    private const int DbtDevTypDeviceInterface = 5;
    private const int DeviceNotifyWindowHandle = 0;

    /// <summary>GUID_BTHPORT_DEVICE_INTERFACE: a Bluetooth radio (bthdef.h).</summary>
    private static readonly Guid BthPortInterface = new("0850302A-B344-4FDA-9BE9-90576B8D46F0");

    private readonly ListenerHost _host;
    private readonly Core.Session.IBridgeLog _log;
    private IntPtr _notification;
    private bool _disposed;

    public SystemWatcher(ListenerHost host, Core.Session.IBridgeLog log)
    {
        _host = host;
        _log = log;
        // A top-level window (not message-only: those don't get broadcasts), never shown.
        CreateHandle(new CreateParams { Caption = "Prismatica Bridge system watcher" });
        RegisterRadioNotifications();
        SystemEvents.PowerModeChanged += OnPowerModeChanged;
    }

    private void RegisterRadioNotifications()
    {
        var filter = new DEV_BROADCAST_DEVICEINTERFACE
        {
            dbcc_size = Marshal.SizeOf<DEV_BROADCAST_DEVICEINTERFACE>(),
            dbcc_devicetype = DbtDevTypDeviceInterface,
            dbcc_classguid = BthPortInterface,
        };
        IntPtr buffer = Marshal.AllocHGlobal(filter.dbcc_size);
        try
        {
            Marshal.StructureToPtr(filter, buffer, false);
            _notification = RegisterDeviceNotificationW(Handle, buffer, DeviceNotifyWindowHandle);
            if (_notification == IntPtr.Zero)
                _log.Warn($"Bluetooth: can't watch for radios coming and going (error {Marshal.GetLastPInvokeError()}); devnode changes still count");
        }
        finally
        {
            Marshal.FreeHGlobal(buffer);
        }
    }

    private void OnPowerModeChanged(object? sender, PowerModeChangedEventArgs e)
    {
        if (e.Mode != PowerModes.Resume) return;
        _log.Info("Windows resumed: the Bluetooth listener will be renewed");
        _host.NotifyResumed();
    }

    protected override void WndProc(ref Message m)
    {
        if (m.Msg == WmDeviceChange)
        {
            int ev = (int)(long)m.WParam;
            if (ev is DbtDevNodesChanged or DbtDeviceArrival or DbtDeviceRemoveComplete)
            {
                try { _host.NotifyDevicesChanged(); }
                catch (Exception e) { _log.Error("Bluetooth: handling a device change failed", e); }
            }
        }
        base.WndProc(ref m);
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        SystemEvents.PowerModeChanged -= OnPowerModeChanged;
        if (_notification != IntPtr.Zero)
        {
            UnregisterDeviceNotification(_notification);
            _notification = IntPtr.Zero;
        }
        DestroyHandle();
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DEV_BROADCAST_DEVICEINTERFACE
    {
        public int dbcc_size;
        public int dbcc_devicetype;
        public int dbcc_reserved;
        public Guid dbcc_classguid;
        public char dbcc_name;
    }

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr RegisterDeviceNotificationW(IntPtr recipient, IntPtr filter, int flags);

    [DllImport("user32.dll")]
    private static extern bool UnregisterDeviceNotification(IntPtr handle);
}
