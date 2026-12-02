namespace PrismaticaBridge.Core.Session;

/// <summary>
/// When a listener should be torn down and set up again (socket, SDP record), for <see cref="ListenerHost"/>.
/// A Bluetooth listener can stop working without any error (seen: after the PC slept, the phone couldn't connect
/// for 17 hours while accept() just kept waiting), so it is renewed:
/// <list type="bullet">
/// <item>after Windows resumes, twice (radios come up late): <see cref="ResumeFirstDelayMs"/> and <see cref="ResumeSecondDelayMs"/>;</item>
/// <item>after device changes (a radio added, removed, turned off or on), once a burst has been quiet for
/// <see cref="DeviceDebounceMs"/>, but no later than <see cref="DeviceMaxDelayMs"/> after its first event;</item>
/// <item>every <see cref="IdleWatchdogMs"/> while no phone is connected (re-registering is cheap);</item>
/// <item>after a failure (creating it, or accept() throwing), with growing delays: <see cref="RetryDelay"/>.</item>
/// </list>
/// Nothing is renewed while a phone is connected: what's due waits until the connection ends. (Renewing wouldn't
/// touch the connection, which has its own socket, but there's no need, and a renewal can't fix a working link.)
/// Not thread-safe: the host serializes calls. Times are milliseconds on the host's clock.
/// </summary>
public sealed class ListenerRestartPolicy
{
    private readonly List<(long At, string Reason, bool Device)> _pending = new();
    private long _deviceBurstStartMs = -1;
    private long _idleSinceMs;
    private bool _wasConnected;
    private int _failures;
    private long _startedAtMs = long.MinValue;
    private long _lastFailureMs = long.MinValue;

    public ListenerRestartPolicy(long nowMs, int baseRetryMs = 5000)
    {
        _idleSinceMs = nowMs;
        BaseRetryMs = Math.Max(1, baseRetryMs);
    }

    public long ResumeFirstDelayMs { get; init; } = 3000;
    public long ResumeSecondDelayMs { get; init; } = 15000;
    public long DeviceDebounceMs { get; init; } = 3000;
    public long DeviceMaxDelayMs { get; init; } = 10000;
    public long IdleWatchdogMs { get; init; } = 10 * 60 * 1000;
    public int BaseRetryMs { get; }
    public int MaxRetryMs { get; init; } = 60_000;
    /// <summary>A listener that lasted this long since the last failure clears the failure count.</summary>
    public long StableMs { get; init; } = 60_000;

    /// <summary>Restarts waiting for their time (or for the connection to end).</summary>
    public int PendingCount => _pending.Count;

    /// <summary>Windows resumed from sleep or hibernation.</summary>
    public void Resumed(long nowMs)
    {
        _pending.Add((nowMs + ResumeFirstDelayMs, "resumed from sleep", false));
        _pending.Add((nowMs + ResumeSecondDelayMs, "resumed from sleep, second check", false));
    }

    /// <summary>A device notification (WM_DEVICECHANGE: devnodes changed, a Bluetooth radio arrived or left).</summary>
    public void DevicesChanged(long nowMs)
    {
        if (_deviceBurstStartMs < 0) _deviceBurstStartMs = nowMs;
        _pending.RemoveAll(p => p.Device);
        long at = Math.Min(nowMs + DeviceDebounceMs, _deviceBurstStartMs + DeviceMaxDelayMs);
        _pending.Add((at, "Bluetooth devices changed", true));
    }

    /// <summary>A listener is up (first start or after a restart).</summary>
    public void Started(long nowMs)
    {
        _startedAtMs = nowMs;
        _idleSinceMs = nowMs;
    }

    /// <summary>
    /// Creating the listener failed or accept() threw: how long to wait before the next try. The delay doubles with
    /// each failure in a row (from <see cref="BaseRetryMs"/> up to <see cref="MaxRetryMs"/>); a listener that stayed
    /// up for <see cref="StableMs"/> since the last failure starts the count over.
    /// </summary>
    public int RetryDelay(long nowMs)
    {
        if (_startedAtMs > _lastFailureMs && nowMs - _startedAtMs >= StableMs) _failures = 0;
        _lastFailureMs = nowMs;
        int shift = Math.Min(_failures++, 16);
        return (int)Math.Min((long)BaseRetryMs << shift, MaxRetryMs);
    }

    /// <summary>Failures in a row so far.</summary>
    public int Failures => _failures;

    /// <summary>
    /// Called periodically: the reason to renew the listener now, or null. Nothing while a phone is connected; when
    /// the connection ends, whatever came due meanwhile is renewed at once and the idle watchdog starts over.
    /// </summary>
    public string? Due(long nowMs, bool connected)
    {
        if (connected)
        {
            _wasConnected = true;
            return null;
        }
        if (_wasConnected)
        {
            _wasConnected = false;
            _idleSinceMs = nowMs;
        }

        string? reason = null;
        long earliest = long.MaxValue;
        foreach (var p in _pending)
        {
            if (p.At <= nowMs && p.At < earliest)
            {
                earliest = p.At;
                reason = p.Reason;
            }
        }
        if (reason is not null)
        {
            // One renewal covers everything that is due now; later ones (the second resume check) stay.
            if (_pending.RemoveAll(p => p.At <= nowMs && p.Device) > 0) _deviceBurstStartMs = -1;
            _pending.RemoveAll(p => p.At <= nowMs);
        }
        else if (nowMs - _idleSinceMs >= IdleWatchdogMs)
        {
            reason = $"idle check: no phone for {IdleWatchdogMs / 60000.0:0.#} min";
        }
        if (reason is not null) _idleSinceMs = nowMs;
        return reason;
    }
}
