using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Core.Session;

/// <summary>
/// The phone's connection as an extension sees it (docs/pc-library-sync.md, "Work packages": later packages plug in
/// here instead of editing <see cref="BridgeServer"/>).
/// </summary>
public interface IExtensionLink
{
    /// <summary>The connection's number (as in the log); a new connection gets a new one.</summary>
    int Id { get; }

    /// <summary>
    /// The phone session this connection belongs to (its number): the same phone on another link (USB ↔ Bluetooth)
    /// continues one session, so two connections can share it. 0 when the link doesn't say (an old/test link). An
    /// extension keyed by session (the library's stems) keeps its state across both connections.
    /// </summary>
    long SessionId => 0;

    /// <summary>The phone's name from HELLO.</summary>
    string PhoneName { get; }

    /// <summary>HELLO's flags (<see cref="ProtocolConstants.FlagLibrary"/>: the phone speaks the library messages).</summary>
    ushort PhoneFlags { get; }

    /// <summary>The phone speaks library sync and render streams (HELLO's flags bit 0).</summary>
    bool PhoneLibrary => (PhoneFlags & ProtocolConstants.FlagLibrary) != 0;

    /// <summary>
    /// When the last message of any kind arrived on this link (the server's clock, as <see cref="IBridgeExtension.OnTick"/>'s
    /// now). <see cref="long.MaxValue"/>: not known (a link that can't tell never counts as stalled).
    /// </summary>
    long LastReceiveMs => long.MaxValue;

    /// <summary>The link is the USB cable (files go only there).</summary>
    bool IsWired { get; }

    /// <summary>Queues a message; false when the connection is closing or closed.</summary>
    bool Send(BridgeMessage message);

    /// <summary>Bytes queued and not yet written: big answers are paced by it, so they never crowd out the rest.</summary>
    long QueuedBytes { get; }

    bool IsClosed { get; }
}

/// <summary>
/// Something that speaks messages <see cref="BridgeServer"/> doesn't handle itself (the library sync, render streams,
/// lyrics results), registered with <see cref="BridgeServer.AddExtension"/>. Every call is on the connection's reader
/// thread (or the server's tick thread for <see cref="OnTick"/>), never under the server's lock; an extension guards
/// its own state. An exception thrown by an extension is logged and doesn't end the connection, except a
/// <see cref="ProtocolException"/>, which ends it as any broken message does.
/// </summary>
public interface IBridgeExtension
{
    /// <summary>
    /// What this extension adds to WELCOME's flags (e.g. <see cref="ProtocolConstants.FlagLibrary"/>): the PC offers it
    /// only while something here can answer.
    /// </summary>
    ushort WelcomeFlags => 0;

    /// <summary>A phone completed HELLO on <paramref name="link"/>; WELCOME, OUTPUT (and ENGINE on the cable) have gone.</summary>
    void OnWelcome(IExtensionLink link);

    /// <summary>
    /// A message of the current connection the server doesn't handle itself, or a stream control (STREAM_PLAY, PAUSE,
    /// GAIN, DRAIN, CLOSE) for a stream id it has no stream for (a render stream). True when handled: the next
    /// extension doesn't see it.
    /// </summary>
    bool OnMessage(IExtensionLink link, BridgeMessage message);

    /// <summary>A connection that completed HELLO has ended.</summary>
    void OnClosed(IExtensionLink link);

    /// <summary>The server's tick (about every 20 ms) for the current connection.</summary>
    void OnTick(IExtensionLink link, long nowMs) { }

    /// <summary>
    /// This extension's streams' lines for STATUS (render streams share stream ids with STREAM_OPEN's), merged with the
    /// server's own by stream id.
    /// </summary>
    IReadOnlyList<StreamStatusEntry> StreamStatus(IExtensionLink link) => Array.Empty<StreamStatusEntry>();

    /// <summary>Any of this extension's streams wants STATUS every interval (play asked for and not over), as <c>StreamBuffer.IsActive</c>.</summary>
    bool AnyStreamActive(IExtensionLink link) => false;

    /// <summary>Any of this extension's streams is actually playing (NOW_PLAYING's clock moves on only then).</summary>
    bool AnyStreamPlaying(IExtensionLink link) => false;
}
