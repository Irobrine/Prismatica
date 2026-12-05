using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Local;

/// <summary>
/// Which player the window shows and drives (docs/pc-library-sync.md, "The player on the PC"): the phone's while one is
/// connected ("From &lt;phone&gt;"), else the PC's own ("On this PC"). A phone connecting (HELLO) takes over: the local
/// player pauses, its queue kept; when the phone leaves, the window is back on the PC's player (still paused, so
/// nothing starts by itself). With no library on this PC there is only the phone's.
/// </summary>
internal sealed class BackendSwitch
{
    private readonly IPlayerBackend _phone;
    private readonly IPlayerBackend? _local;
    private readonly Func<bool> _phoneConnected;
    private readonly object _lock = new();
    private bool _onPhone;

    public BackendSwitch(IPlayerBackend phone, IPlayerBackend? local, Func<bool> phoneConnected)
    {
        _phone = phone;
        _local = local;
        _phoneConnected = phoneConnected;
        _onPhone = local is null || phoneConnected();
    }

    /// <summary>The window switched between the phone and the PC (any thread).</summary>
    public event Action? Switched;

    /// <summary>The player shown now (the state is brought up to date first).</summary>
    public IPlayerBackend Active
    {
        get
        {
            Update();
            lock (_lock) return _onPhone || _local is null ? _phone : _local;
        }
    }

    public bool LocalActive => !ReferenceEquals(Active, _phone);

    /// <summary>The PC's player, when there is a library.</summary>
    public IPlayerBackend? Local => _local;

    public IPlayerBackend Phone => _phone;

    /// <summary>A phone said HELLO: it takes over now, and the local player pauses (its queue kept).</summary>
    public void PhoneConnected()
    {
        bool switched;
        lock (_lock)
        {
            switched = !_onPhone;
            _onPhone = true;
        }
        _local?.SendCommand(BridgeCommand.Pause);
        if (switched) Switched?.Invoke();
    }

    /// <summary>Follows the connection: no phone any more (its grace over), the PC's player shows again.</summary>
    public void Update()
    {
        if (_local is null) return;
        bool connected = _phoneConnected();
        bool switched = false;
        bool pause = false;
        lock (_lock)
        {
            if (connected && !_onPhone)
            {
                // Connected without a HELLO seen here (the event raced): the same as PhoneConnected.
                _onPhone = switched = pause = true;
            }
            else if (!connected && _onPhone)
            {
                _onPhone = false;
                switched = true;
            }
        }
        if (pause) _local.SendCommand(BridgeCommand.Pause);
        if (switched) Switched?.Invoke();
    }
}
