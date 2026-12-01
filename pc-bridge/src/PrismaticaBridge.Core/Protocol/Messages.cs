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
