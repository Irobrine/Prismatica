using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Core.Session;

/// <summary>
/// What's playing and where, as the window shows it. <see cref="PositionMs"/> is the last NOW_PLAYING's position moved
/// on only by time during which one of the connection's streams was actually playing (capped at a known duration).
/// <see cref="Advancing"/>: a stream is playing now, so the position is moving.
/// </summary>
public sealed record NowPlayingSnapshot(NowPlayingMessage Message, long PositionMs, bool Advancing);

/// <summary>
/// The connection's now-playing clock (docs/pc-bridge.md, NOW_PLAYING): it never runs ahead of what's heard. It is
/// sampled (the server's tick, every snapshot) with whether a stream is PLAYING (not buffering, starved, paused or
/// held by a link stall); time between two samples counts only when both found a stream playing, so a start is
/// picked up one sample late and a stop never overshoots. A new NOW_PLAYING starts over from its position.
/// </summary>
internal sealed class NowPlayingClock
{
    private readonly object _lock = new();
    private NowPlayingMessage? _message;
    private long _advancedMs;
    private long _lastSampleMs;
    private bool _lastPlaying;

    public void Set(NowPlayingMessage? message, long nowMs, bool playing)
    {
        lock (_lock)
        {
            _message = message;
            _advancedMs = 0;
            _lastSampleMs = nowMs;
            _lastPlaying = playing;
        }
    }

    public void Sample(long nowMs, bool playing)
    {
        lock (_lock)
        {
            if (_message is null) return;
            if (nowMs > _lastSampleMs)
            {
                if (_lastPlaying && playing) _advancedMs += nowMs - _lastSampleMs;
                _lastSampleMs = nowMs;
            }
            _lastPlaying = playing;
        }
    }

    public NowPlayingSnapshot? Snapshot()
    {
        lock (_lock)
        {
            if (_message is null) return null;
            long pos = _message.PositionMs + _advancedMs;
            if (_message.DurationMs > 0) pos = Math.Min(pos, _message.DurationMs);
            return new NowPlayingSnapshot(_message, pos, _lastPlaying);
        }
    }
}
