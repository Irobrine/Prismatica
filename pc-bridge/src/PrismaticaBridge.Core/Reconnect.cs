using System.Globalization;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Core;

/// <summary>Bluetooth addresses as the app shows them ("AA:BB:CC:DD:EE:FF").</summary>
public static class BluetoothAddress
{
    public static bool TryParse(string? text, out ulong address)
    {
        address = 0;
        if (text is null) return false;
        var parts = text.Trim().Split(':');
        if (parts.Length != 6) return false;
        foreach (var p in parts)
        {
            if (p.Length != 2 || !byte.TryParse(p, NumberStyles.HexNumber, CultureInfo.InvariantCulture, out byte b)) return false;
            address = (address << 8) | b;
        }
        return address != 0;
    }

    public static string Format(ulong address) =>
        string.Join(":", Enumerable.Range(0, 6).Select(i => ((address >> (8 * (5 - i))) & 0xFF).ToString("X2", CultureInfo.InvariantCulture)));

    /// <summary>The phone's address from a connection's remote description ("Bluetooth AA:BB:…"); null over TCP.</summary>
    public static string? FromRemote(string? remote)
    {
        const string prefix = "Bluetooth ";
        if (remote is null || !remote.StartsWith(prefix, StringComparison.Ordinal)) return null;
        return TryParse(remote[prefix.Length..], out ulong a) ? Format(a) : null;
    }
}

public enum ReconnectStatus
{
    /// <summary>Nothing asked (or the phone is connected).</summary>
    Idle,
    /// <summary>Ringing the phone's doorbell.</summary>
    Asking,
    /// <summary>The phone answered the doorbell: it connects next.</summary>
    Waiting,
    /// <summary>The phone didn't answer (not in range, its bridge off, Bluetooth off, or the time ran out).</summary>
    Failed,
}

/// <summary>
/// The PC's Reconnect (docs/pc-bridge.md "Reconnecting from the PC"): connect to the last phone's doorbell
/// (<see cref="Protocol.ProtocolConstants.DoorbellUuid"/>) and hang up at once; the phone then connects to the PC's
/// listener as usual. <see cref="Ring"/> (the Bluetooth part) is given; this keeps the state, the timeout and the log.
/// Thread-safe; <see cref="Changed"/> may be raised on any thread.
/// </summary>
public sealed class PhoneReconnector
{
    public const int DefaultTimeoutMs = 10_000;
    public const string AskingText = "Asking the phone to connect…";
    public const string WaitingText = "The phone was asked to connect…";
    public const string FailedText = "The phone didn't answer: is Prismatica's PC bridge on and Bluetooth on?";

    private readonly Func<ulong, CancellationToken, Task> _ring;
    private readonly IBridgeLog _log;
    private readonly int _timeoutMs;
    private readonly object _lock = new();
    private ReconnectStatus _status;
    private int _attempt;

    /// <param name="ring">Connects to the doorbell of the phone at this address and hangs up; throws if it can't.
    /// Should give up when the token is cancelled (the timeout).</param>
    public PhoneReconnector(Func<ulong, CancellationToken, Task> ring, IBridgeLog log, int timeoutMs = DefaultTimeoutMs)
    {
        _ring = ring;
        _log = log;
        _timeoutMs = timeoutMs;
    }

    public event Action? Changed;

    public ReconnectStatus Status
    {
        get { lock (_lock) return _status; }
    }

    /// <summary>The short status line to show, or null when there's nothing to say.</summary>
    public string? StatusText => Status switch
    {
        ReconnectStatus.Asking => AskingText,
        ReconnectStatus.Waiting => WaitingText,
        ReconnectStatus.Failed => FailedText,
        _ => null,
    };

    /// <summary>Whether Reconnect can be pressed: no phone connected, a phone known by its Bluetooth address, not asking now.</summary>
    public static bool CanReconnect(bool connected, string? lastPhoneAddress, ReconnectStatus status) =>
        !connected && status != ReconnectStatus.Asking && BluetoothAddress.TryParse(lastPhoneAddress, out _);

    /// <summary>A phone connected: whatever was asked is done.</summary>
    public void OnConnected()
    {
        lock (_lock)
        {
            if (_status == ReconnectStatus.Idle) return;
            _status = ReconnectStatus.Idle;
            _attempt++; // a ring still running no longer changes the status
        }
        Changed?.Invoke();
    }

    /// <summary>
    /// Rings the phone's doorbell (off the caller's thread, at most the timeout). True if the phone answered. False if it
    /// didn't, the address isn't a Bluetooth address, or a ring is already running.
    /// </summary>
    public async Task<bool> RingAsync(string address)
    {
        if (!BluetoothAddress.TryParse(address, out ulong bt))
        {
            _log.Warn($"reconnect: no Bluetooth address to call (\"{address}\")");
            return false;
        }
        int attempt;
        lock (_lock)
        {
            if (_status == ReconnectStatus.Asking) return false;
            _status = ReconnectStatus.Asking;
            attempt = ++_attempt;
        }
        Changed?.Invoke();
        _log.Info($"reconnect: ringing the phone at {BluetoothAddress.Format(bt)}");

        bool answered;
        string outcome;
        using var cts = new CancellationTokenSource();
        try
        {
            var ring = Task.Run(() => _ring(bt, cts.Token), CancellationToken.None);
            var done = await Task.WhenAny(ring, Task.Delay(_timeoutMs, CancellationToken.None)).ConfigureAwait(false);
            if (done != ring)
            {
                cts.Cancel();
                _ = ring.ContinueWith(t => _ = t.Exception, TaskScheduler.Default); // observed: it fails once cancelled
                answered = false;
                outcome = $"no answer in {_timeoutMs / 1000.0:0.#} s";
            }
            else
            {
                await ring.ConfigureAwait(false);
                answered = true;
                outcome = "the phone answered; it connects next";
            }
        }
        catch (Exception e)
        {
            answered = false;
            outcome = $"no answer: {e.Message}";
        }

        if (answered) _log.Info("reconnect: " + outcome);
        else _log.Warn("reconnect: " + outcome);
        lock (_lock)
        {
            if (attempt != _attempt) return answered; // the phone connected meanwhile
            _status = answered ? ReconnectStatus.Waiting : ReconnectStatus.Failed;
        }
        Changed?.Invoke();
        return answered;
    }
}
