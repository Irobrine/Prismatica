namespace PrismaticaBridge.Core.Protocol;

/// <summary>Message type bytes of protocol version 1 (docs/pc-bridge.md, "Messages").</summary>
public enum MessageType : byte
{
    Hello = 0x01,
    Welcome = 0x02,
    Bye = 0x03,
    Ping = 0x04,
    Pong = 0x05,
    Output = 0x06,
    /// <summary>Phone → PC: a line for the PC's log (the phone's own view of the link), docs/pc-bridge.md.</summary>
    Log = 0x07,
    /// <summary>Phone → PC: what's playing, its state and position (docs/pc-bridge.md).</summary>
    NowPlaying = 0x08,
    /// <summary>PC → phone: a playback button pressed on the PC (docs/pc-bridge.md).</summary>
    Command = 0x09,
    /// <summary>Phone → PC: the queue's version, length and current position ("The queue on the PC").</summary>
    Queue = 0x0A,
    /// <summary>Phone → PC: up to 25 of the queue's songs.</summary>
    QueueItems = 0x0B,
    /// <summary>PC → phone: positions of the queue it wants (scrolled into view).</summary>
    QueueRequest = 0x0C,
    StreamOpen = 0x10,
    StreamAudio = 0x11,
    StreamPlay = 0x12,
    StreamPause = 0x13,
    StreamGain = 0x14,
    StreamDrain = 0x15,
    StreamClose = 0x16,
    Status = 0x20,
}

/// <summary>BYE reasons.</summary>
public enum ByeReason : byte
{
    Normal = 0,
    DisconnectedByUser = 1,
    Replaced = 2,
    UnsupportedVersion = 3,
    ShuttingDown = 4,
}

/// <summary>Stream states reported in STATUS.</summary>
public enum StreamState : byte
{
    Buffering = 0,
    Playing = 1,
    Paused = 2,
    Ended = 3,
    Starved = 4,
}

/// <summary>Codec byte of STREAM_OPEN.</summary>
public enum StreamCodec : byte
{
    Flac = 1,
    /// <summary>Opus at 48 kHz, 1–2 channels (docs/pc-bridge.md, "Opus streams (low bitrate)").</summary>
    Opus = 2,
}

/// <summary>Bits of NOW_PLAYING's flags byte.</summary>
[Flags]
public enum NowPlayingFlags : byte
{
    None = 0,
    Playing = 1 << 0,
    Shuffle = 1 << 1,
    HasNext = 1 << 2,
    /// <summary>There is a previous song, or a position to go back to.</summary>
    HasPrevious = 1 << 3,
}

/// <summary>NOW_PLAYING's repeat byte.</summary>
public enum RepeatMode : byte
{
    Off = 0,
    All = 1,
    One = 2,
}

/// <summary>COMMAND's command byte.</summary>
public enum BridgeCommand : byte
{
    PlayPause = 1,
    Play = 2,
    Pause = 3,
    Next = 4,
    Previous = 5,
    /// <summary>Shuffle on/off.</summary>
    Shuffle = 6,
    /// <summary>Repeat off → all → one → off.</summary>
    Repeat = 7,
    /// <summary>Seek to <see cref="CommandMessage.Argument"/> ms (sent as u32).</summary>
    SeekTo = 8,
    /// <summary>Seek by <see cref="CommandMessage.Argument"/> ms, negative back (sent as i32).</summary>
    SeekBy = 9,
    /// <summary>
    /// Play a queued song: <see cref="CommandMessage.Argument"/> is its queue index (u32), <see cref="CommandMessage.Uid"/>
    /// its uid (the phone plays the song with that uid, at that index if it's still there).
    /// </summary>
    PlayQueued = 10,
    /// <summary>
    /// Move a queued song: <see cref="CommandMessage.Argument"/>/<see cref="CommandMessage.Uid"/> the song,
    /// <see cref="CommandMessage.TargetIndex"/>/<see cref="CommandMessage.TargetUid"/> the song whose place it takes
    /// (the songs between move along by one, as a drag in Prismatica's Up next).
    /// </summary>
    MoveQueued = 11,
}

public static class ProtocolConstants
{
    public const ushort Version = 1;
    public const int HeaderSize = 5;
    /// <summary>The largest payload a sender may produce.</summary>
    public const int MaxPayload = 4 * 1024 * 1024;
    /// <summary>A length above this means the byte stream is broken; the receiver closes the connection.</summary>
    public const int BrokenPayload = 8 * 1024 * 1024;
    public const int TcpPort = 47820;
    public static readonly Guid ServiceUuid = new("b8f1d1a4-5e3c-4c0e-9a3b-7d2f6c41e9a7");
    public const string ServiceName = "Prismatica Audio Bridge";
    public static ReadOnlySpan<byte> Magic => "PRSM"u8;
}

/// <summary>Base of every protocol message.</summary>
public abstract record BridgeMessage
{
    public abstract MessageType Type { get; }
}

public sealed record HelloMessage(ushort Version, ushort Flags, string PhoneName, string AppVersion) : BridgeMessage
{
    public override MessageType Type => MessageType.Hello;
}

public sealed record WelcomeMessage(ushort Version, ushort Flags, uint MaxBufferMs, string PcName, string AppVersion) : BridgeMessage
{
    public override MessageType Type => MessageType.Welcome;
}

public sealed record ByeMessage(ByeReason Reason, string Message) : BridgeMessage
{
    public override MessageType Type => MessageType.Bye;
}

public sealed record PingMessage(ulong Token) : BridgeMessage
{
    public override MessageType Type => MessageType.Ping;
}

public sealed record LogMessage(string Text) : BridgeMessage
{
    public override MessageType Type => MessageType.Log;
}

public sealed record PongMessage(ulong Token) : BridgeMessage
{
    public override MessageType Type => MessageType.Pong;
}

/// <summary>
/// NOW_PLAYING: an empty <see cref="Title"/> means nothing is playing. <see cref="DurationMs"/> 0 is unknown or live;
/// <see cref="PositionMs"/> is the position when the phone sent it (it moves on by itself while playing).
/// </summary>
public sealed record NowPlayingMessage(
    string Title,
    string Artist,
    string Album,
    NowPlayingFlags Flags,
    RepeatMode Repeat,
    uint DurationMs,
    uint PositionMs) : BridgeMessage
{
    public override MessageType Type => MessageType.NowPlaying;

    public bool IsPlaying => (Flags & NowPlayingFlags.Playing) != 0;
    public bool Shuffle => (Flags & NowPlayingFlags.Shuffle) != 0;
    public bool HasNext => (Flags & NowPlayingFlags.HasNext) != 0;
    public bool HasPrevious => (Flags & NowPlayingFlags.HasPrevious) != 0;
    public bool IsEmpty => Title.Length == 0;
}

/// <summary>
/// COMMAND. <see cref="Argument"/> is sent only for the commands that take one: <see cref="BridgeCommand.SeekTo"/>
/// (u32 position ms, clamped to 0..u32 max), <see cref="BridgeCommand.SeekBy"/> (i32 ms, clamped) and
/// <see cref="BridgeCommand.PlayQueued"/> (u32 queue index, then <see cref="Uid"/> as <c>str</c>) and
/// <see cref="BridgeCommand.MoveQueued"/> (u32 index and <c>str</c> uid of the song, then u32 <see cref="TargetIndex"/>
/// and <c>str</c> <see cref="TargetUid"/> of the song whose place it takes); otherwise 0 and "".
/// </summary>
public sealed record CommandMessage(BridgeCommand Command, long Argument = 0, string Uid = "", long TargetIndex = 0, string TargetUid = "") : BridgeMessage
{
    public override MessageType Type => MessageType.Command;

    public static bool TakesArgument(BridgeCommand command) =>
        command is BridgeCommand.SeekTo or BridgeCommand.SeekBy or BridgeCommand.PlayQueued or BridgeCommand.MoveQueued;
}

/// <summary>QUEUE: <see cref="Current"/> is <see cref="NoCurrent"/> when nothing plays.</summary>
public sealed record QueueMessage(uint Version, uint Count, uint Current) : BridgeMessage
{
    public const uint NoCurrent = 0xFFFFFFFF;

    public override MessageType Type => MessageType.Queue;
}

/// <summary>One song of the queue. <see cref="Uid"/> is stable while it stays queued; <see cref="QueueIndex"/> is the phone's own, for COMMAND 10.</summary>
public readonly record struct QueueItem(string Uid, uint QueueIndex, string Title, string Artist, uint DurationMs);

/// <summary>QUEUE_ITEMS: the songs at positions <see cref="First"/>.. of queue <see cref="Version"/>, at most <see cref="MaxItems"/>.</summary>
public sealed record QueueItemsMessage(uint Version, uint First, IReadOnlyList<QueueItem> Items) : BridgeMessage
{
    public const int MaxItems = 25;

    public override MessageType Type => MessageType.QueueItems;

    public bool Equals(QueueItemsMessage? other) =>
        other is not null && Version == other.Version && First == other.First && Items.SequenceEqual(other.Items);

    public override int GetHashCode() => HashCode.Combine(Version, First, Items.Count);
}

/// <summary>QUEUE_REQUEST: the PC wants positions <see cref="First"/>.. (<see cref="Count"/> of them, at most <see cref="MaxCount"/>).</summary>
public sealed record QueueRequestMessage(uint Version, uint First, ushort Count) : BridgeMessage
{
    public const int MaxCount = 100;

    public override MessageType Type => MessageType.QueueRequest;
}

public sealed record OutputMessage(string DeviceName, uint SampleRate, ushort Channels, ushort BitsPerSample) : BridgeMessage
{
    public override MessageType Type => MessageType.Output;
}

public sealed record StreamOpenMessage(
    uint StreamId,
    StreamCodec Codec,
    uint SampleRate,
    byte Channels,
    byte BitsPerSample,
    uint ChannelMask,
    uint StartThresholdMs,
    float InitialGain,
    /// <summary>Opus only: decoded frames to drop at the stream's start (the encoder's look-ahead). Not sent for FLAC.</summary>
    uint PreSkip = 0) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamOpen;
}

/// <summary>
/// STREAM_AUDIO: after the stream id, first frame and frame count, the codec's payload in <see cref="Frame"/>: exactly
/// one FLAC frame, or for Opus the packet list (<see cref="OpusPayload"/>).
/// </summary>
public sealed record StreamAudioMessage(uint StreamId, ulong FirstFrame, uint FrameCount, ReadOnlyMemory<byte> Frame) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamAudio;
}

public sealed record StreamPlayMessage(uint StreamId) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamPlay;
}

public sealed record StreamPauseMessage(uint StreamId) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamPause;
}

public sealed record StreamGainMessage(uint StreamId, float Gain) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamGain;
}

public sealed record StreamDrainMessage(uint StreamId) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamDrain;
}

public sealed record StreamCloseMessage(uint StreamId) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamClose;
}

public readonly record struct StreamStatusEntry(uint StreamId, ulong PlayedFrames, ulong ReceivedFrames, StreamState State, uint Underruns);

public sealed record StatusMessage(IReadOnlyList<StreamStatusEntry> Streams) : BridgeMessage
{
    public override MessageType Type => MessageType.Status;

    public bool Equals(StatusMessage? other) => other is not null && Streams.SequenceEqual(other.Streams);

    public override int GetHashCode() => Streams.Count;
}

/// <summary>A message of a type this version doesn't know. Receivers skip it.</summary>
public sealed record UnknownMessage(byte RawType, ReadOnlyMemory<byte> Payload) : BridgeMessage
{
    public override MessageType Type => (MessageType)RawType;
}

/// <summary>The byte stream violates the protocol: the connection must be closed.</summary>
public sealed class ProtocolException : Exception
{
    public ProtocolException(string message) : base(message) { }
    public ProtocolException(string message, Exception inner) : base(message, inner) { }
}
