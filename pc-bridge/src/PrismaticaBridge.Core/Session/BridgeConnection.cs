using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge.Core.Session;

internal enum ConnectionPhase
{
    /// <summary>Accepted, waiting for HELLO.</summary>
    Pending,
    /// <summary>Completed HELLO: the current connection.</summary>
    Active,
    /// <summary>Replaced, disconnected or failed: on its way out, everything it receives is ignored.</summary>
    Retired,
}

/// <summary>A stream of the active connection.</summary>
internal sealed class ActiveStream
{
    public ActiveStream(StreamBuffer buffer, uint channelMask, IStreamDecoder decoder)
    {
        Buffer = buffer;
        ChannelMask = channelMask;
        Decoder = decoder;
    }

    public StreamBuffer Buffer { get; }
    public uint ChannelMask { get; }
    public IStreamDecoder Decoder { get; }
    public IStreamOutput? Output { get; set; }
}

/// <summary>
/// One connection: a reader thread (owned by <see cref="BridgeServer"/>'s handler) and a writer thread fed by a bounded
/// queue, so nothing that sends (the tick, the UI, the audio side) ever blocks on the network.
/// </summary>
internal sealed class BridgeConnection : Enhance.IJobLink, IExtensionLink
{
    /// <summary>A peer that doesn't read this much queued output is stalled; the connection is dropped.</summary>
    private const long MaxQueuedBytes = 4 * 1024 * 1024;

    private readonly object _writeLock = new();
    private readonly Queue<byte[]> _queue = new();
    private readonly ManualResetEventSlim _closedEvent = new(false);
    private readonly IBridgeLog _log;
    private long _queuedBytes;
    private bool _closeAfterFlush;
    private bool _closed;
    private Thread? _writer;

    public BridgeConnection(int id, IBridgeTransport transport, long nowMs, IBridgeLog log)
    {
        Id = id;
        Transport = transport;
        LastReceiveMs = nowMs;
        _log = log;
    }

    public int Id { get; }
    /// <summary>The phone session this connection belongs to (shared with the same phone's other link).</summary>
    public long SessionId { get; set; }
    public IBridgeTransport Transport { get; }
    public ConnectionPhase Phase { get; set; } = ConnectionPhase.Pending;
    public string PhoneName { get; set; } = "";
    public string PhoneAppVersion { get; set; } = "";
    /// <summary>HELLO's flags (<see cref="ProtocolConstants.FlagLibrary"/>: the phone speaks library sync and render streams).</summary>
    public ushort PhoneFlags { get; set; }
    /// <summary>The link is the USB cable (adb's forwarding), not Bluetooth.</summary>
    public bool IsWired => LinkKinds.Of(Transport.RemoteDescription) == LinkKind.Usb;
    /// <summary>The extensions told of this connection's HELLO (null: none were): they're told of its end too.</summary>
    public volatile IBridgeExtension[]? ExtensionsWelcomed;
    public long LastReceiveMs;
    long IExtensionLink.LastReceiveMs => Volatile.Read(ref LastReceiveMs);
    public long LastStatusMs = long.MinValue / 2;
    public long ClosingSinceMs = -1;
    public long BytesReceived;
    /// <summary>The phone's latest NOW_PLAYING and its position moved on by played time.</summary>
    public NowPlayingClock NowPlaying { get; private set; } = new();

    /// <summary>The phone's queue as far as it has been sent.</summary>
    public QueueMirror Queue { get; private set; } = new();

    /// <summary>The phone's lists (LISTS), what's loaded of each, and the search.</summary>
    public ListCatalog Lists { get; private set; } = new();

    /// <summary>The latest LYRICS and its extras (guarded by the server's lock); whether the PC wants lyrics now.</summary>
    public LyricsState Lyrics { get; private set; } = new();
    public bool? LyricsWanted;

    /// <summary>The covers the phone sent (COVER), by song.</summary>
    public CoverCache Covers { get; private set; } = new();

    /// <summary>The latest LYRICS_SOURCES (guarded by the server's lock).</summary>
    public LyricsSourcesMessage? LyricsSources;

    /// <summary>The PC ended it (Disconnect): no grace for the phone to come back on another link.</summary>
    public volatile bool ClosedByPc;

    /// <summary>
    /// Takes over what <paramref name="old"/> knew of the phone (now playing, queue, lists, lyrics, covers): the same
    /// phone on another link (USB ↔ Bluetooth) continues where it was, and the new session's messages update it as
    /// usual. <paramref name="old"/> is left with empty state. Call with the server's lock held.
    /// </summary>
    public void AdoptState(BridgeConnection old)
    {
        (NowPlaying, old.NowPlaying) = (old.NowPlaying, new NowPlayingClock());
        (Queue, old.Queue) = (old.Queue, new QueueMirror());
        (Lists, old.Lists) = (old.Lists, new ListCatalog());
        (Lyrics, old.Lyrics) = (old.Lyrics, new LyricsState());
        (Covers, old.Covers) = (old.Covers, new CoverCache());
        (LyricsSources, old.LyricsSources) = (old.LyricsSources, null);
    }

    /// <summary>Whether any stream is actually playing (reported PLAYING: not buffering, starved, paused or stalled).</summary>
    public bool AnyStreamPlaying()
    {
        ActiveStream[] streams;
        lock (StreamsLock) streams = Streams.Values.ToArray();
        return streams.Any(s => s.Buffer.State == StreamState.Playing);
    }

    public object StreamsLock { get; } = new();
    public Dictionary<uint, ActiveStream> Streams { get; } = new();
    public bool StreamsDiscarded { get; set; }
    /// <summary>Playout is held because nothing arrived for a while (guarded by <see cref="StreamsLock"/> for writes).</summary>
    public volatile bool LinkStalled;
    /// <summary>The last STATUS sent, to send the next only on change while no stream is active.</summary>
    public StreamStatusEntry[]? LastStatus;

    public bool IsClosed { get { lock (_writeLock) return _closed; } }

    /// <summary>Bytes queued and not written yet (an enhancement job's stems are paced by it).</summary>
    public long QueuedBytes { get { lock (_writeLock) return _queuedBytes; } }

    public void StartWriter()
    {
        _writer = new Thread(WriterLoop) { IsBackground = true, Name = $"Bridge writer #{Id}" };
        _writer.Start();
    }

    /// <summary>Queues a message. Returns false if the connection is closing or closed.</summary>
    public bool Send(BridgeMessage message)
    {
        byte[] bytes = MessageCodec.Encode(message);
        lock (_writeLock)
        {
            if (_closed || _closeAfterFlush) return false;
            if (_queuedBytes + bytes.Length > MaxQueuedBytes)
            {
                _log.Warn($"connection #{Id}: the phone isn't reading; dropping the connection");
                CloseLocked();
            }
            else
            {
                _queue.Enqueue(bytes);
                _queuedBytes += bytes.Length;
                Monitor.PulseAll(_writeLock);
                return true;
            }
        }
        DisposeTransport();
        return false;
    }

    /// <summary>Sends <paramref name="last"/> (if any) after everything queued, then closes.</summary>
    public void SendAndClose(BridgeMessage? last, long nowMs)
    {
        byte[]? bytes = last is null ? null : MessageCodec.Encode(last);
        lock (_writeLock)
        {
            if (_closed || _closeAfterFlush) return;
            if (bytes is not null)
            {
                _queue.Enqueue(bytes);
                _queuedBytes += bytes.Length;
            }
            _closeAfterFlush = true;
            ClosingSinceMs = nowMs;
            Monitor.PulseAll(_writeLock);
        }
        if (_writer is null) Abort();
    }

    /// <summary>Closes at once; unblocks the reader and the writer.</summary>
    public void Abort()
    {
        lock (_writeLock) CloseLocked();
        DisposeTransport();
    }

    private void CloseLocked()
    {
        _closed = true;
        _queue.Clear();
        _queuedBytes = 0;
        Monitor.PulseAll(_writeLock);
    }

    private void DisposeTransport()
    {
        try { Transport.Dispose(); }
        catch (Exception e) { _log.Warn($"connection #{Id}: closing the transport failed: {e.Message}"); }
        _closedEvent.Set();
    }

    /// <summary>Waits until the transport is closed (e.g. after <see cref="SendAndClose"/> flushed).</summary>
    public bool WaitClosed(TimeSpan timeout) => _closedEvent.Wait(timeout);

    private void WriterLoop()
    {
        bool flushedForClose = false, graceful = false;
        try
        {
            var stream = Transport.Stream;
            while (true)
            {
                byte[] item;
                lock (_writeLock)
                {
                    while (_queue.Count == 0 && !_closed && !_closeAfterFlush) Monitor.Wait(_writeLock);
                    if (_closed) break;
                    if (_queue.Count == 0)
                    {
                        flushedForClose = true; // close after flush, everything written
                        break;
                    }
                    item = _queue.Dequeue();
                    _queuedBytes -= item.Length;
                }
                stream.Write(item, 0, item.Length);
                bool more;
                lock (_writeLock) more = _queue.Count > 0;
                if (!more) stream.Flush();
            }
            if (flushedForClose)
            {
                // Half-close so the last message (BYE) arrives instead of being lost to a reset; the reader drains
                // until the peer closes, and the server's tick aborts it if that takes too long.
                Transport.ShutdownOutput();
                graceful = true;
                _closedEvent.Set();
            }
        }
        catch (Exception e) when (e is IOException or ObjectDisposedException or InvalidOperationException or NotSupportedException)
        {
            _log.Info($"connection #{Id}: send failed: {e.Message}");
        }
        catch (Exception e)
        {
            _log.Error($"connection #{Id}: writer failed", e);
        }
        finally
        {
            if (!graceful) Abort();
        }
    }
}
