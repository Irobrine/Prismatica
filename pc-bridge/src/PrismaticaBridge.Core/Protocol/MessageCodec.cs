using System.Buffers.Binary;
using System.Text;

namespace PrismaticaBridge.Core.Protocol;

/// <summary>Serializes and parses protocol messages (little-endian; <c>str</c> = u16 length + UTF-8).</summary>
public static class MessageCodec
{
    private static readonly UTF8Encoding Utf8 = new(encoderShouldEmitUTF8Identifier: false, throwOnInvalidBytes: false);

    /// <summary>Encodes a full message: 5-byte header followed by the payload.</summary>
    public static byte[] Encode(BridgeMessage message)
    {
        var w = new PayloadWriter();
        w.Reserve(ProtocolConstants.HeaderSize);
        WritePayload(message, w);
        int payloadLength = w.Length - ProtocolConstants.HeaderSize;
        if (payloadLength > ProtocolConstants.MaxPayload)
            throw new ProtocolException($"payload of {payloadLength} bytes exceeds {ProtocolConstants.MaxPayload}");
        byte[] bytes = w.ToArray();
        bytes[0] = (byte)message.Type;
        BinaryPrimitives.WriteUInt32LittleEndian(bytes.AsSpan(1, 4), (uint)payloadLength);
        return bytes;
    }

    private static void WritePayload(BridgeMessage message, PayloadWriter w)
    {
        switch (message)
        {
            case HelloMessage m:
                w.Bytes(ProtocolConstants.Magic); w.U16(m.Version); w.U16(m.Flags); w.Str(m.PhoneName); w.Str(m.AppVersion);
                break;
            case WelcomeMessage m:
                w.Bytes(ProtocolConstants.Magic); w.U16(m.Version); w.U16(m.Flags); w.U32(m.MaxBufferMs); w.Str(m.PcName); w.Str(m.AppVersion);
                break;
            case ByeMessage m:
                w.U8((byte)m.Reason); w.Str(m.Message);
                break;
            case PingMessage m:
                w.U64(m.Token);
                break;
            case EngineMessage m:
                w.U8((byte)m.State); w.U8((byte)m.Abilities); w.Str(m.SeparatorVersion); w.Str(m.AlignerVersion); w.Str(m.Detail);
                break;
            case JobMessage m:
                w.U32(m.JobId); w.U8((byte)m.Kind); w.U32(m.SampleRate); w.U8(m.Channels); w.U64(m.Frames);
                if (m.Kind == JobKind.Align)
                {
                    w.U16((ushort)m.Pieces.Count);
                    foreach (var p in m.Pieces)
                    {
                        w.U32(p.FromMs); w.U32(p.ToMs); w.U16((ushort)p.Units.Count);
                        foreach (string u in p.Units) w.Str(u);
                    }
                }
                // The song, for the PC's window (added later; an older phone leaves it out).
                if (m.Title.Length > 0) w.Str(m.Title);
                break;
            case JobAudioMessage m:
                w.U32(m.JobId); w.U64(m.FirstFrame); w.Bytes(m.Pcm.Span);
                break;
            case JobCancelMessage m:
                w.U32(m.JobId);
                break;
            case JobProgressMessage m:
                w.U32(m.JobId); w.U8((byte)m.Stage); w.F32(m.Progress);
                break;
            case JobStemMessage m:
                w.U32(m.JobId); w.U8((byte)m.Stem); w.U64(m.FirstFrame); w.Bytes(m.Pcm.Span);
                break;
            case JobAlignedMessage m:
                w.U32(m.JobId);
                // Each unit's certainty came later (an older phone reads past it): sent only when there is some.
                WriteAligned(w, m.Pieces, alwaysCertainty: false);
                break;
            case JobDoneMessage m:
                w.U32(m.JobId); w.U8((byte)m.Result); w.Str(m.Message);
                break;
            case EnhanceStatusMessage m:
                w.Str(m.Song); w.U8(m.Kind); w.Str(m.Step); w.F32(m.Progress); w.U16(m.Done); w.U16(m.Total); w.Str(m.Note);
                w.U8(m.Paused ? (byte)1 : (byte)0);
                break;
            case EnhanceControlMessage m:
                w.U8((byte)m.Control);
                break;
            case PongMessage m:
                w.U64(m.Token);
                break;
            case LogMessage m:
                w.Str(m.Text);
                break;
            case NowPlayingMessage m:
                w.Str(m.Title); w.Str(m.Artist); w.Str(m.Album); w.U8((byte)m.Flags); w.U8((byte)m.Repeat);
                w.U32(m.DurationMs); w.U32(m.PositionMs); w.Str(m.SongId);
                // Like, Not for me, Sing and the lyrics' offset (added later; left out by an older phone).
                if (m.Extra is { } extra)
                {
                    w.U8((byte)extra.Flags); w.U8(extra.SingLevel); w.U8(unchecked((byte)extra.SingKey));
                    w.U32(unchecked((uint)extra.LyricsOffsetMs));
                }
                break;
            case CommandMessage m when m.Command == BridgeCommand.PlayFromList:
                w.U8((byte)m.Command);
                w.Str(m.ListId); w.U32((uint)Math.Clamp(m.Argument, 0, uint.MaxValue)); w.Str(m.Uid); w.U8((byte)m.How);
                break;
            case CommandMessage m:
                w.U8((byte)m.Command);
                if (CommandMessage.UnsignedArgument(m.Command))
                    w.U32((uint)Math.Clamp(m.Argument, 0, uint.MaxValue));
                else if (CommandMessage.SignedArgument(m.Command))
                    w.U32(unchecked((uint)(int)Math.Clamp(m.Argument, int.MinValue, int.MaxValue)));
                if (CommandMessage.TakesUid(m.Command)) w.Str(m.Uid);
                if (m.Command == BridgeCommand.MoveQueued)
                {
                    w.U32((uint)Math.Clamp(m.TargetIndex, 0, uint.MaxValue));
                    w.Str(m.TargetUid);
                }
                break;
            case QueueMessage m:
                w.U32(m.Version); w.U32(m.Count); w.U32(m.Current);
                break;
            case QueueItemsMessage m:
                if (m.Items.Count > QueueItemsMessage.MaxItems)
                    throw new ArgumentException($"QUEUE_ITEMS carries at most {QueueItemsMessage.MaxItems} items, not {m.Items.Count}", nameof(message));
                w.U32(m.Version); w.U32(m.First); w.U16((ushort)m.Items.Count);
                foreach (var it in m.Items)
                {
                    w.Str(it.Uid); w.U32(it.QueueIndex); w.Str(it.Title); w.Str(it.Artist); w.U32(it.DurationMs);
                }
                break;
            case QueueRequestMessage m:
                if (m.Count > QueueRequestMessage.MaxCount)
                    throw new ArgumentException($"QUEUE_REQUEST asks for at most {QueueRequestMessage.MaxCount} positions, not {m.Count}", nameof(message));
                w.U32(m.Version); w.U32(m.First); w.U16(m.Count);
                break;
            case ListsMessage m:
                if (m.Lists.Count > ushort.MaxValue) throw new ArgumentException("LISTS carries at most 65535 lists", nameof(message));
                w.U32(m.Version); w.U16((ushort)m.Lists.Count);
                foreach (var l in m.Lists)
                {
                    w.Str(l.Id); w.U8((byte)l.Kind); w.Str(l.Title); w.U32(l.Count);
                }
                // Search's pills (added later): only when there are some to say, as an older phone leaves them out
                // (an empty block when the Library start pill follows: fields are in order).
                if (m.Pills is not null || m.LibraryStart is not null)
                {
                    var pills = m.Pills ?? Array.Empty<SearchPill>();
                    if (pills.Count > byte.MaxValue) throw new ArgumentException("LISTS carries at most 255 pills", nameof(message));
                    w.U8((byte)pills.Count);
                    foreach (var p in pills)
                    {
                        w.Str(p.Id); w.Str(p.Label);
                    }
                }
                // The Library pill the phone opens on (added later).
                if (m.LibraryStart is { } start) w.Str(start);
                break;
            case ListInfoMessage m:
                w.Str(m.ListId); w.U32(m.Version); w.U32(m.Count);
                if (m.Filter.Length > 0) w.Str(m.Filter); // the filter answered (added later; empty: left out)
                break;
            case ListItemsMessage m:
                if (m.Items.Count > ListItemsMessage.MaxItems)
                    throw new ArgumentException($"LIST_ITEMS carries at most {ListItemsMessage.MaxItems} items, not {m.Items.Count}", nameof(message));
                w.Str(m.ListId); w.U32(m.Version); w.U32(m.First); w.U16((ushort)m.Items.Count);
                foreach (var it in m.Items)
                {
                    w.Str(it.Key); w.Str(it.Title); w.Str(it.Artist); w.U32(it.DurationMs); w.U8((byte)it.Flags);
                }
                if (m.Filter.Length > 0) w.Str(m.Filter);
                break;
            case ListRequestMessage m:
                if (m.Count > ListRequestMessage.MaxCount)
                    throw new ArgumentException($"LIST_REQUEST asks for at most {ListRequestMessage.MaxCount} positions, not {m.Count}", nameof(message));
                w.Str(m.ListId); w.U32(m.Version); w.U32(m.First); w.U16(m.Count);
                if (m.Filter.Length > 0) w.Str(m.Filter); // optional: only the songs matching it
                break;
            case SearchMessage m:
                w.U32(m.QueryId); w.Str(m.Query);
                if (m.Pill is not null) w.Str(m.Pill); // optional: absent, the phone searches songs
                break;
            case OpenMessage m:
                w.Str(m.ListId); w.U32(m.Position); w.Str(m.Key);
                break;
            case LyricsExtraMessage m:
                w.Str(m.SongId); w.U8((byte)m.Mode); w.U8(m.Over ? (byte)1 : (byte)0);
                w.U16((ushort)m.Romanized.Count);
                foreach (var r in m.Romanized)
                {
                    w.U16(r.Line); w.Str(r.Text);
                    WriteWords(w, r.Words);
                    WriteWords(w, r.Background);
                }
                w.U16((ushort)m.Furigana.Count);
                foreach (var f in m.Furigana)
                {
                    w.U16(f.Line); w.U16((ushort)f.Spans.Count);
                    foreach (var s in f.Spans)
                    {
                        w.U16(s.Start); w.U16(s.End); w.Str(s.Reading);
                    }
                }
                // Translations (added later; null: left out, as an older phone does).
                if (m.Translations is { } translations)
                {
                    w.U16((ushort)translations.Count);
                    foreach (var t in translations)
                    {
                        w.U16(t.Line); w.Str(t.Text);
                    }
                }
                break;
            case SongActionMessage m:
                w.Str(m.ListId); w.U32(m.Position); w.Str(m.Key); w.U8((byte)m.Action); w.Str(m.Argument);
                break;
            case SongActionsMessage m:
                w.Str(m.ListId); w.U8((byte)m.Action); w.Str(m.Argument); w.U32((uint)m.Songs.Count);
                foreach (var s in m.Songs) { w.U32(s.Position); w.Str(s.Key); }
                break;
            case NoticeMessage m:
                w.Str(m.Text);
                break;
            case LyricsSourcesRequestMessage m:
                w.Str(m.SongId);
                break;
            case LyricsSourcesMessage m:
                w.Str(m.SongId); w.Str(m.Shown); w.U16((ushort)m.Sources.Count);
                foreach (var s in m.Sources)
                {
                    w.Str(s.Id); w.Str(s.Name); w.U8((byte)s.State); w.U8(s.Censored ? (byte)1 : (byte)0);
                }
                break;
            case LyricsSourceMessage m:
                w.Str(m.SongId); w.Str(m.SourceId);
                break;
            case CoverMessage m:
                w.Str(m.SongId); w.Bytes(m.Jpeg.Span);
                break;
            case LyricsRequestMessage m:
                w.Str(m.SongId);
                break;
            case LyricsMessage m:
                if (m.Lines.Count > ushort.MaxValue) throw new ArgumentException("LYRICS carries at most 65535 lines", nameof(message));
                w.Str(m.SongId); w.U8((byte)m.Kind); w.Str(m.Source); w.U32(unchecked((uint)m.OffsetMs)); w.U16((ushort)m.Lines.Count);
                foreach (var line in m.Lines)
                {
                    w.U32(line.StartMs); w.U32(line.EndMs); w.Str(line.Text); w.U8((byte)line.Flags);
                    WriteWords(w, line.Words);
                    WriteWords(w, line.Background);
                }
                // Words timed in parts (added later): only when there are some, so a message without any is laid
                // out exactly as before.
                var parted = new List<(int Line, int Word, bool Background, IReadOnlyList<LyricPart> Parts)>();
                for (int l = 0; l < m.Lines.Count; l++)
                {
                    for (int i = 0; i < m.Lines[l].Words.Count; i++)
                        if (m.Lines[l].Words[i].Parts is { Count: > 0 } p) parted.Add((l, i, false, p));
                    for (int i = 0; i < m.Lines[l].Background.Count; i++)
                        if (m.Lines[l].Background[i].Parts is { Count: > 0 } p) parted.Add((l, i, true, p));
                }
                if (parted.Count > 0)
                {
                    w.U16((ushort)parted.Count);
                    foreach (var (line, word, background, parts) in parted)
                    {
                        w.U16((ushort)line); w.U16((ushort)word); w.U8(background ? (byte)1 : (byte)0); w.U16((ushort)parts.Count);
                        foreach (var part in parts)
                        {
                            w.U32(part.StartMs); w.U32(part.EndMs); w.U16(part.Length);
                        }
                    }
                }
                break;
            case OutputMessage m:
                w.Str(m.DeviceName); w.U32(m.SampleRate); w.U16(m.Channels); w.U16(m.BitsPerSample);
                break;
            case StreamOpenMessage m:
                w.U32(m.StreamId); w.U8((byte)m.Codec); w.U32(m.SampleRate); w.U8(m.Channels); w.U8(m.BitsPerSample);
                w.U32(m.ChannelMask); w.U32(m.StartThresholdMs); w.F32(m.InitialGain);
                if (m.Codec == StreamCodec.Opus) w.U32(m.PreSkip);
                break;
            case StreamAudioMessage m:
                w.U32(m.StreamId); w.U64(m.FirstFrame); w.U32(m.FrameCount); w.Bytes(m.Frame.Span);
                break;
            case StreamPlayMessage m: w.U32(m.StreamId); break;
            case StreamPauseMessage m: w.U32(m.StreamId); break;
            case StreamGainMessage m: w.U32(m.StreamId); w.F32(m.Gain); break;
            case StreamDrainMessage m: w.U32(m.StreamId); break;
            case StreamCloseMessage m: w.U32(m.StreamId); break;
            case StatusMessage m:
                w.U32((uint)m.Streams.Count);
                foreach (var s in m.Streams)
                {
                    w.U32(s.StreamId); w.U64(s.PlayedFrames); w.U64(s.ReceivedFrames); w.U8((byte)s.State); w.U32(s.Underruns);
                }
                break;
            case UnknownMessage m:
                w.Bytes(m.Payload.Span);
                break;
            default:
                if (!WriteLibrary(message, w))
                    throw new ArgumentException($"unsupported message {message.GetType().Name}", nameof(message));
                break;
        }
    }

    // ---- Library sync and render streams (docs/pc-library-sync.md, "Protocol") ----

    /// <summary>Writes a library or render stream message's payload; false when it isn't one.</summary>
    private static bool WriteLibrary(BridgeMessage message, PayloadWriter w)
    {
        switch (message)
        {
            case LibraryMessage m:
                w.U16(m.Schema); w.Str(m.LibraryId); w.U8((byte)m.State); w.U64(m.BytesUsed); w.U64(m.BytesFree); w.U64(m.Cap);
                w.U32(m.SongsHeld); w.U32(m.InventoryRevision); w.U32(m.ResultsWaiting);
                return true;
            case LibControlMessage m:
                w.U8((byte)m.Control);
                if (m.Control == LibControl.Start) w.U8((byte)m.Scope);
                return true;
            case LibStatusMessage m:
                w.U16(m.Schema); w.U8((byte)m.State); w.U32(m.SongsDone); w.U32(m.SongsToDo); w.U32(m.Failed);
                w.U64(m.BytesDone); w.U64(m.BytesToDo); w.Str(m.Song); w.Str(m.Step); w.F32(m.SongProgress);
                return true;
            case LibHaveRequestMessage m:
                if (m.Count > LibraryProtocol.MaxHavePage)
                    throw new ArgumentException($"LIB_HAVE_REQUEST asks for at most {LibraryProtocol.MaxHavePage} entries, not {m.Count}", nameof(message));
                w.U32(m.Request); w.U32(m.First); w.U16(m.Count);
                return true;
            case LibHaveMessage m:
                w.U32(m.Request); w.U32(m.Revision); w.U32(m.Total); w.U32(m.First); w.U16(Count16(m.Entries.Count, "LIB_HAVE entries"));
                foreach (var e in m.Entries)
                {
                    w.Str(e.SongId); w.Str(e.FormId); Sha(w, e.Sha256); w.U32(e.DetailsRevision); w.Str(e.LyricsHash); w.U8((byte)e.Flags);
                }
                return true;
            case LibListsMessage m:
                w.U32(m.Revision); w.U16(Count16(m.Lists.Count, "LIB_LISTS lists"));
                foreach (var l in m.Lists)
                {
                    w.Str(l.ListId); w.U8((byte)l.Kind); w.Str(l.Title); w.U32(l.Count);
                }
                return true;
            case LibListSongsMessage m:
                w.Str(m.ListId); w.U32(m.Revision); w.U32(m.Total); w.U32(m.First); w.U16(Count16(m.SongIds.Count, "LIB_LIST_SONGS songs"));
                foreach (string id in m.SongIds) w.Str(id);
                return true;
            case LibSongMessage m:
                if (m.Artists.Count > byte.MaxValue) throw new ArgumentException("LIB_SONG carries at most 255 artists", nameof(message));
                w.Str(m.SongId); w.Str(m.FormId); w.U32(m.DetailsRevision); w.Str(m.Title); w.U8((byte)m.Artists.Count);
                foreach (var a in m.Artists) { w.Str(a.Name); w.Str(a.Id); }
                w.Str(m.Album); w.Str(m.AlbumId); w.U32(m.DurationMs); w.U8((byte)m.Flags); w.F32(m.Lufs); w.F32(m.PeakDb); w.U8(m.LoudnessSource);
                return true;
            case LibFileMessage m:
                w.U32(m.Transfer); w.Str(m.SongId); w.Str(m.FormId); w.Str(m.Mime); w.Str(m.Extension); w.U64(m.Size); Sha(w, m.Sha256);
                w.U32(m.DurationMs); w.U16(Count16(m.Energy.Count, "LIB_FILE energy frames"));
                foreach (float e in m.Energy) w.F32(e);
                return true;
            case LibFileAckMessage m:
                w.U32(m.Transfer); w.U8((byte)m.Result); w.U64(m.Offset);
                return true;
            case LibFileDataMessage m:
                if (m.Data.Length > LibraryProtocol.MaxFileData)
                    throw new ArgumentException($"LIB_FILE_DATA carries at most {LibraryProtocol.MaxFileData} bytes, not {m.Data.Length}", nameof(message));
                w.U32(m.Transfer); w.U64(m.Offset); w.Bytes(m.Data.Span);
                return true;
            case LibFileDoneMessage m:
                w.U32(m.Transfer); w.U8((byte)m.Result); w.Str(m.Fingerprint); w.U32(m.Rate); w.U8(m.Channels); w.U64(m.Frames);
                return true;
            case LibArtMessage m:
                w.Str(m.SongId); w.Bytes(m.Jpeg.Span);
                return true;
            case LibLyricsMessage m:
                w.Str(m.SongId); Blob(w, m.LyricsBody); Blob(w, m.ExtraBody);
                w.Str(m.LyricsHash); w.Str(m.AudioKey); w.Str(m.Language); w.U8((byte)m.Wants); w.U32(m.PlanHash);
                w.U16(Count16(m.Pieces.Count, "LIB_LYRICS pieces"));
                foreach (var p in m.Pieces)
                {
                    w.U32(p.FromMs); w.U32(p.ToMs); w.U16(Count16(p.Units.Count, "LIB_LYRICS units"));
                    foreach (var u in p.Units)
                    {
                        w.Str(u.Spoken); w.Str(u.Clean); w.U16(u.Line); w.U16(u.Start); w.U16(u.End); w.U16(u.Group);
                    }
                }
                return true;
            case LibRemoveMessage m:
                w.U16(Count16(m.SongIds.Count, "LIB_REMOVE songs"));
                foreach (string id in m.SongIds) w.Str(id);
                return true;
            case LibSoundMessage m:
                // Cut short, JSON would be broken: refuse rather than truncate as Str does.
                if (Utf8.GetByteCount(m.Json) > ushort.MaxValue) throw new ArgumentException("LIB_SOUND's JSON is longer than 65535 bytes", nameof(message));
                w.Str(m.Json);
                return true;
            case LibResultRequestMessage m:
                w.Str(m.SongId);
                return true;
            case LibResultMessage m:
                w.Str(m.SongId); w.Str(m.LyricsHash); w.Str(m.AudioKey); w.Str(m.Language); w.U8(m.UsedVocals ? (byte)1 : (byte)0);
                w.Str(m.Fingerprint); w.Str(m.Aligner); w.Str(m.Separator); w.U32(m.PlanHash); w.U64(m.CreatedUnixMs);
                // Embedded JOB_ALIGNED bodies always carry their certainty (fields follow them).
                WriteAligned(w, m.ByReadings, alwaysCertainty: true);
                if (m.AsWritten is { } written)
                {
                    w.U8(1);
                    WriteAligned(w, written, alwaysCertainty: true);
                }
                else w.U8(0);
                w.U32((uint)m.Rms.Count);
                foreach (float v in m.Rms) w.F32(v);
                return true;
            case LibResultAckMessage m:
                w.Str(m.SongId); w.U8((byte)m.Result);
                return true;
            case RstreamOpenMessage m:
                w.U32(m.StreamId); w.U32(m.SampleRate); w.U8(m.Channels); w.U32(m.ChannelMask); w.U32(m.StartThresholdMs); w.F32(m.Gain);
                WriteFx(w, m.Fx);
                return true;
            case RstreamPieceMessage m:
                w.U32(m.StreamId); w.U64(m.At); w.U8((byte)m.Kind);
                if (m.Kind == RenderPieceKind.Copy) { w.Str(m.FormId); w.Str(m.SongId); w.U64(m.SourceFrame); }
                return true;
            case RstreamFxMessage m:
                w.U32(m.StreamId); w.U64(m.At);
                WriteFx(w, m.Fx);
                return true;
            case RstreamGrantMessage m:
                w.U32(m.StreamId); w.U64(m.OutputFrames);
                return true;
            case RstreamMissMessage m:
                w.U32(m.StreamId); w.Str(m.FormId); w.U8((byte)m.Reason);
                return true;
            case LibStemOfferMessage m:
                w.U32(m.Offer); w.Str(m.SongId); w.Str(m.FormId); w.U32(m.Rate); w.U8(m.Channels); w.U64(m.Frames); w.U64(m.Bytes);
                return true;
            case LibStemRequestMessage m:
                w.U32(m.Offer); w.U64(m.Offset);
                return true;
            case LibStemDataMessage m:
                if (m.Data.Length > LibraryProtocol.MaxStemData)
                    throw new ArgumentException($"LIB_STEM_DATA carries at most {LibraryProtocol.MaxStemData} bytes, not {m.Data.Length}", nameof(message));
                w.U32(m.Offer); w.U64(m.Offset); w.Bytes(m.Data.Span);
                return true;
            case LibStemEndMessage m:
                w.U32(m.Offer); w.U8((byte)m.Result); w.Str(m.Reason);
                return true;
            default:
                return false;
        }
    }

    private static ushort Count16(int count, string what) =>
        count <= ushort.MaxValue ? (ushort)count : throw new ArgumentException($"at most 65535 {what}, not {count}");

    private static void Sha(PayloadWriter w, ReadOnlyMemory<byte> sha)
    {
        if (sha.Length != LibraryProtocol.Sha256Length) throw new ArgumentException($"a SHA-256 is {LibraryProtocol.Sha256Length} bytes, not {sha.Length}");
        w.Bytes(sha.Span);
    }

    /// <summary>A <c>u32</c> length and the bytes (an embedded message body).</summary>
    private static void Blob(PayloadWriter w, ReadOnlyMemory<byte> b)
    {
        w.U32((uint)b.Length);
        w.Bytes(b.Span);
    }

    /// <summary>
    /// A JOB_ALIGNED body after its job id: <c>u16</c> pieces, each its confidence and unit times, then each piece's
    /// certainty. On its own (JOB_ALIGNED) the certainty goes only when some piece has it; embedded (LIB_RESULT) always.
    /// </summary>
    private static void WriteAligned(PayloadWriter w, IReadOnlyList<AlignedPiece> pieces, bool alwaysCertainty)
    {
        w.U16(Count16(pieces.Count, "aligned pieces"));
        foreach (var p in pieces)
        {
            w.F32(p.Confidence); w.U16(Count16(p.Times.Count, "aligned units"));
            foreach (var t in p.Times) { w.U32(t.StartMs); w.U32(t.EndMs); }
        }
        if (!alwaysCertainty && !pieces.Any(p => p.Certainty is not null)) return;
        foreach (var p in pieces)
        {
            var c = p.Certainty ?? Array.Empty<byte>();
            w.U16(Count16(c.Count, "certainties"));
            foreach (byte b in c) w.U8(b);
        }
    }

    /// <summary>
    /// Reads what <see cref="WriteAligned"/> writes. On its own, the certainty is there when bytes are left (an older PC
    /// leaves it out); <paramref name="embedded"/>, it always is.
    /// </summary>
    private static AlignedPiece[] ReadAligned(ref PayloadReader r, bool embedded)
    {
        int n = r.U16();
        if ((long)n * 6 > r.Remaining) throw new ProtocolException("JOB_ALIGNED piece count exceeds payload");
        var pieces = new AlignedPiece[n];
        for (int i = 0; i < n; i++)
        {
            float confidence = r.F32();
            int units = r.U16();
            if ((long)units * 8 > r.Remaining) throw new ProtocolException("JOB_ALIGNED unit count exceeds payload");
            var times = new UnitTime[units];
            for (int u = 0; u < units; u++) times[u] = new UnitTime(r.U32(), r.U32());
            pieces[i] = new AlignedPiece(confidence, times);
        }
        if (embedded || r.Remaining >= 2)
        {
            for (int i = 0; i < n; i++)
            {
                int count = r.U16();
                if (count > r.Remaining) throw new ProtocolException("JOB_ALIGNED certainty count exceeds payload");
                var c = new byte[count];
                for (int u = 0; u < count; u++) c[u] = r.U8();
                pieces[i] = pieces[i] with { Certainty = c };
            }
        }
        return pieces;
    }

    /// <summary>An FX block: <c>u8</c> n, then each parameter's id and value.</summary>
    private static void WriteFx(PayloadWriter w, IReadOnlyList<RenderFx> fx)
    {
        if (fx.Count > byte.MaxValue) throw new ArgumentException("an FX block carries at most 255 parameters");
        w.U8((byte)fx.Count);
        foreach (var f in fx)
        {
            w.U8((byte)f.Param);
            switch (f)
            {
                case SongGainFx g: w.F32(g.GainDb); w.F32(g.GlideS); break;
                case ChainVolumeFx v: w.F32(v.Volume); break;
                case EqFx e:
                    if (e.Bands.Count > byte.MaxValue) throw new ArgumentException("an EQ carries at most 255 bands");
                    w.U8(e.On ? (byte)1 : (byte)0); w.F32(e.PreampDb); w.U8((byte)e.Bands.Count);
                    foreach (float b in e.Bands) w.F32(b);
                    w.F32(e.Bass); w.F32(e.Loudness);
                    break;
                case HeadphoneEqFx h:
                    if (h.Filters.Count > byte.MaxValue) throw new ArgumentException("a headphone EQ carries at most 255 filters");
                    w.U8((byte)h.Filters.Count);
                    foreach (var filter in h.Filters) { w.U8(filter.FilterType); w.F32(filter.Hz); w.F32(filter.GainDb); w.F32(filter.Q); }
                    w.F32(h.Strength); w.F32(h.PreampDb);
                    break;
                case SpatialFx s: w.F32(s.Amount); break;
                case SingFx s: w.U8(s.On ? (byte)1 : (byte)0); w.F32(s.Level); w.U8((byte)s.Source); break;
                case SpeedPitchFx s: w.F32(s.Speed); w.F32(s.Pitch); break;
                default: throw new ArgumentException($"unsupported FX parameter {f.GetType().Name}");
            }
        }
    }

    /// <summary>Reads an FX block; at a parameter it doesn't know (no length to skip it by) it stops, ignoring the rest.</summary>
    private static RenderFx[] ReadFx(ref PayloadReader r)
    {
        int n = r.U8();
        var fx = new List<RenderFx>(n);
        for (int i = 0; i < n; i++)
        {
            RenderFx? f;
            switch ((RenderFxParam)r.U8())
            {
                case RenderFxParam.SongGain: f = new SongGainFx(r.F32(), r.F32()); break;
                case RenderFxParam.ChainVolume: f = new ChainVolumeFx(r.F32()); break;
                case RenderFxParam.Eq:
                {
                    bool on = r.U8() == 1;
                    float preamp = r.F32();
                    int bands = r.U8();
                    if ((long)bands * 4 > r.Remaining) throw new ProtocolException("FX EQ band count exceeds payload");
                    var b = new float[bands];
                    for (int k = 0; k < bands; k++) b[k] = r.F32();
                    f = new EqFx(on, preamp, b, r.F32(), r.F32());
                    break;
                }
                case RenderFxParam.HeadphoneEq:
                {
                    int count = r.U8();
                    // A filter is 13 bytes.
                    if ((long)count * 13 > r.Remaining) throw new ProtocolException("FX headphone EQ filter count exceeds payload");
                    var filters = new HeadphoneFilter[count];
                    for (int k = 0; k < count; k++) filters[k] = new HeadphoneFilter(r.U8(), r.F32(), r.F32(), r.F32());
                    f = new HeadphoneEqFx(filters, r.F32(), r.F32());
                    break;
                }
                case RenderFxParam.Spatial: f = new SpatialFx(r.F32()); break;
                case RenderFxParam.Sing: f = new SingFx(r.U8() == 1, r.F32(), (SingSource)r.U8()); break;
                case RenderFxParam.SpeedPitch: f = new SpeedPitchFx(r.F32(), r.F32()); break;
                default: f = null; break;
            }
            if (f is null) { r.Rest(); break; }
            fx.Add(f);
        }
        return fx.ToArray();
    }

    /// <summary>Parses a library or render stream message's payload; null when <paramref name="type"/> isn't one.</summary>
    private static BridgeMessage? ReadLibrary(MessageType type, ref PayloadReader r)
    {
        switch (type)
        {
            case MessageType.Library:
                return new LibraryMessage(r.U16(), r.Str(), (LibraryState)r.U8(), r.U64(), r.U64(), r.U64(), r.U32(), r.U32(), r.U32());
            case MessageType.LibControl:
            {
                var control = (LibControl)r.U8();
                return new LibControlMessage(control, control == LibControl.Start ? (LibScope)r.U8() : LibScope.None);
            }
            case MessageType.LibStatus:
                return new LibStatusMessage(r.U16(), (LibSyncState)r.U8(), r.U32(), r.U32(), r.U32(), r.U64(), r.U64(), r.Str(), r.Str(), r.F32());
            case MessageType.LibHaveRequest:
            {
                var m = new LibHaveRequestMessage(r.U32(), r.U32(), r.U16());
                if (m.Count > LibraryProtocol.MaxHavePage)
                    throw new ProtocolException($"LIB_HAVE_REQUEST for {m.Count} entries (at most {LibraryProtocol.MaxHavePage})");
                return m;
            }
            case MessageType.LibHave:
            {
                uint request = r.U32(), revision = r.U32(), total = r.U32(), first = r.U32();
                int n = r.U16();
                // An entry is at least 43 bytes (three empty strings, the SHA-256, a revision, flags).
                if ((long)n * 43 > r.Remaining) throw new ProtocolException("LIB_HAVE count exceeds payload");
                var entries = new LibHaveEntry[n];
                for (int i = 0; i < n; i++)
                    entries[i] = new LibHaveEntry(r.Str(), r.Str(), r.Slice(LibraryProtocol.Sha256Length).ToArray(), r.U32(), r.Str(), (LibHaveFlags)r.U8());
                return new LibHaveMessage(request, revision, total, first, entries);
            }
            case MessageType.LibLists:
            {
                uint revision = r.U32();
                int n = r.U16();
                // A list is at least 9 bytes (two empty strings, a kind, a count).
                if ((long)n * 9 > r.Remaining) throw new ProtocolException("LIB_LISTS count exceeds payload");
                var lists = new LibListEntry[n];
                for (int i = 0; i < n; i++) lists[i] = new LibListEntry(r.Str(), (LibListKind)r.U8(), r.Str(), r.U32());
                return new LibListsMessage(revision, lists);
            }
            case MessageType.LibListSongs:
            {
                string list = r.Str();
                uint revision = r.U32(), total = r.U32(), first = r.U32();
                return new LibListSongsMessage(list, revision, total, first, ReadStrings(ref r, "LIB_LIST_SONGS"));
            }
            case MessageType.LibSong:
            {
                string songId = r.Str(), formId = r.Str();
                uint revision = r.U32();
                string title = r.Str();
                int n = r.U8();
                if ((long)n * 4 > r.Remaining) throw new ProtocolException("LIB_SONG artist count exceeds payload");
                var artists = new LibArtist[n];
                for (int i = 0; i < n; i++) artists[i] = new LibArtist(r.Str(), r.Str());
                return new LibSongMessage(songId, formId, revision, title, artists, r.Str(), r.Str(), r.U32(), (LibSongFlags)r.U8(), r.F32(), r.F32(), r.U8());
            }
            case MessageType.LibFile:
            {
                uint transfer = r.U32();
                string songId = r.Str(), formId = r.Str(), mime = r.Str(), ext = r.Str();
                ulong size = r.U64();
                byte[] sha = r.Slice(LibraryProtocol.Sha256Length).ToArray();
                uint duration = r.U32();
                int n = r.U16();
                if ((long)n * 4 > r.Remaining) throw new ProtocolException("LIB_FILE energy count exceeds payload");
                var energy = new float[n];
                for (int i = 0; i < n; i++) energy[i] = r.F32();
                return new LibFileMessage(transfer, songId, formId, mime, ext, size, sha, duration, energy);
            }
            case MessageType.LibFileAck: return new LibFileAckMessage(r.U32(), (LibFileAckResult)r.U8(), r.U64());
            case MessageType.LibFileData:
            {
                uint transfer = r.U32();
                ulong offset = r.U64();
                var data = r.Rest();
                if (data.Length > LibraryProtocol.MaxFileData) throw new ProtocolException($"LIB_FILE_DATA of {data.Length} bytes (at most {LibraryProtocol.MaxFileData})");
                return new LibFileDataMessage(transfer, offset, data);
            }
            case MessageType.LibFileDone:
                return new LibFileDoneMessage(r.U32(), (LibFileResult)r.U8(), r.Str(), r.U32(), r.U8(), r.U64());
            case MessageType.LibArt:
            {
                string songId = r.Str();
                return new LibArtMessage(songId, r.Rest());
            }
            case MessageType.LibLyrics:
            {
                string songId = r.Str();
                var lyrics = ReadBlob(ref r);
                var extra = ReadBlob(ref r);
                string hash = r.Str(), audioKey = r.Str(), language = r.Str();
                var wants = (LibAlignWants)r.U8();
                uint planHash = r.U32();
                int n = r.U16();
                // A piece is at least 10 bytes (two u32, a unit count); a unit at least 12 (two empty strings, four u16).
                if ((long)n * 10 > r.Remaining) throw new ProtocolException("LIB_LYRICS piece count exceeds payload");
                var pieces = new LibPlanPiece[n];
                for (int i = 0; i < n; i++)
                {
                    uint from = r.U32(), to = r.U32();
                    int units = r.U16();
                    if ((long)units * 12 > r.Remaining) throw new ProtocolException("LIB_LYRICS unit count exceeds payload");
                    var list = new LibPlanUnit[units];
                    for (int u = 0; u < units; u++) list[u] = new LibPlanUnit(r.Str(), r.Str(), r.U16(), r.U16(), r.U16(), r.U16());
                    pieces[i] = new LibPlanPiece(from, to, list);
                }
                return new LibLyricsMessage(songId, lyrics, extra, hash, audioKey, language, wants, planHash, pieces);
            }
            case MessageType.LibRemove: return new LibRemoveMessage(ReadStrings(ref r, "LIB_REMOVE"));
            case MessageType.LibSound: return new LibSoundMessage(r.Str());
            case MessageType.LibResultRequest: return new LibResultRequestMessage(r.Str());
            case MessageType.LibResult:
            {
                string songId = r.Str(), hash = r.Str(), audioKey = r.Str(), language = r.Str();
                bool vocals = r.U8() == 1;
                string fingerprint = r.Str(), aligner = r.Str(), separator = r.Str();
                uint planHash = r.U32();
                ulong created = r.U64();
                var byReadings = ReadAligned(ref r, embedded: true);
                AlignedPiece[]? asWritten = r.U8() == 1 ? ReadAligned(ref r, embedded: true) : null;
                uint n = r.U32();
                if ((ulong)n * 4 > (ulong)r.Remaining) throw new ProtocolException("LIB_RESULT RMS count exceeds payload");
                var rms = new float[n];
                for (int i = 0; i < n; i++) rms[i] = r.F32();
                return new LibResultMessage(songId, hash, audioKey, language, vocals, fingerprint, aligner, separator, planHash, created,
                    byReadings, asWritten, rms);
            }
            case MessageType.LibResultAck: return new LibResultAckMessage(r.Str(), (LibResultAckResult)r.U8());
            case MessageType.RstreamOpen:
            {
                uint id = r.U32(), rate = r.U32();
                byte channels = r.U8();
                uint mask = r.U32(), threshold = r.U32();
                float gain = r.F32();
                return new RstreamOpenMessage(id, rate, channels, mask, threshold, gain, ReadFx(ref r));
            }
            case MessageType.RstreamPiece:
            {
                uint id = r.U32();
                ulong at = r.U64();
                var kind = (RenderPieceKind)r.U8();
                return kind == RenderPieceKind.Copy
                    ? new RstreamPieceMessage(id, at, kind, r.Str(), r.Str(), r.U64())
                    : new RstreamPieceMessage(id, at, kind);
            }
            case MessageType.RstreamFx:
            {
                uint id = r.U32();
                ulong at = r.U64();
                return new RstreamFxMessage(id, at, ReadFx(ref r));
            }
            case MessageType.RstreamGrant: return new RstreamGrantMessage(r.U32(), r.U64());
            case MessageType.RstreamMiss: return new RstreamMissMessage(r.U32(), r.Str(), (RenderMissReason)r.U8());
            case MessageType.LibStemOffer:
                return new LibStemOfferMessage(r.U32(), r.Str(), r.Str(), r.U32(), r.U8(), r.U64(), r.U64());
            case MessageType.LibStemRequest:
                return new LibStemRequestMessage(r.U32(), r.U64());
            case MessageType.LibStemData:
            {
                uint offer = r.U32();
                ulong offset = r.U64();
                var data = r.Rest();
                if (data.Length > LibraryProtocol.MaxStemData) throw new ProtocolException($"LIB_STEM_DATA of {data.Length} bytes (at most {LibraryProtocol.MaxStemData})");
                return new LibStemDataMessage(offer, offset, data);
            }
            case MessageType.LibStemEnd:
            {
                uint offer = r.U32();
                var result = (LibStemResult)r.U8();
                // An older phone's message ends after the result.
                string reason = r.Remaining > 0 ? r.Str() : "";
                return new LibStemEndMessage(offer, result, reason);
            }
            default:
                return null;
        }
    }

    /// <summary>A <c>u16</c> count and that many strings.</summary>
    private static string[] ReadStrings(ref PayloadReader r, string what)
    {
        int n = r.U16();
        if ((long)n * 2 > r.Remaining) throw new ProtocolException($"{what} count exceeds payload");
        var list = new string[n];
        for (int i = 0; i < n; i++) list[i] = r.Str();
        return list;
    }

    /// <summary>A <c>u32</c> length and the bytes, copied (the payload buffer isn't kept).</summary>
    private static byte[] ReadBlob(ref PayloadReader r)
    {
        uint n = r.U32();
        if (n > (uint)r.Remaining) throw new ProtocolException("an embedded body runs past the payload");
        return r.Slice((int)n).ToArray();
    }

    private static void WriteWords(PayloadWriter w, IReadOnlyList<LyricWord> words)
    {
        if (words.Count > ushort.MaxValue) throw new ArgumentException("a lyric line carries at most 65535 words");
        w.U16((ushort)words.Count);
        foreach (var word in words)
        {
            w.U32(word.StartMs); w.U32(word.EndMs); w.Str(word.Text);
        }
    }

    private static CommandMessage ReadPlayFromList(ref PayloadReader r)
    {
        string list = r.Str();
        uint position = r.U32();
        string key = r.Str();
        var how = (PlayHow)r.U8();
        return new CommandMessage(BridgeCommand.PlayFromList, position, key, ListId: list, How: how);
    }

    /// <summary>
    /// The parts block: each entry names a word (line, index, background or not) and its parts. An entry whose word
    /// doesn't exist, or whose parts don't cover the word's text exactly, is read past and ignored (that word keeps
    /// filling as a whole); a block cut short is a broken message.
    /// </summary>
    private static void ReadParts(ref PayloadReader r, LyricWord[][] main, LyricWord[][] background)
    {
        int n = r.U16();
        // An entry is at least 7 bytes (line, word, flag, part count).
        if ((long)n * 7 > r.Remaining) throw new ProtocolException("LYRICS parts count exceeds payload");
        for (int e = 0; e < n; e++)
        {
            int line = r.U16(), word = r.U16();
            bool isBackground = r.U8() == 1;
            int count = r.U16();
            // A part is 10 bytes.
            if ((long)count * 10 > r.Remaining) throw new ProtocolException("LYRICS part count exceeds payload");
            var parts = new LyricPart[count];
            for (int i = 0; i < count; i++) parts[i] = new LyricPart(r.U32(), r.U32(), r.U16());
            var words = line < main.Length ? (isBackground ? background[line] : main[line]) : null;
            if (words is null || word >= words.Length || !LyricWord.PartsFit(words[word].Text, parts)) continue;
            words[word] = words[word] with { Parts = parts };
        }
    }

    private static LyricWord[] ReadWords(ref PayloadReader r)
    {
        int n = r.U16();
        // A word is at least 10 bytes (two u32 and an empty string).
        if ((long)n * 10 > r.Remaining) throw new ProtocolException("LYRICS word count exceeds payload");
        var words = new LyricWord[n];
        for (int i = 0; i < n; i++) words[i] = new LyricWord(r.U32(), r.U32(), r.Str());
        return words;
    }

    /// <summary>
    /// Parses a payload of the given type. Unknown types give <see cref="UnknownMessage"/>. The payload array is
    /// referenced (not copied) by <see cref="StreamAudioMessage.Frame"/> and <see cref="UnknownMessage.Payload"/>.
    /// Trailing bytes after the known fields are ignored, so a later version can append fields.
    /// </summary>
    public static BridgeMessage Decode(byte type, ReadOnlyMemory<byte> payload)
    {
        var r = new PayloadReader(payload);
        try
        {
            switch ((MessageType)type)
            {
                case MessageType.Hello:
                {
                    r.Magic();
                    ushort version = r.U16();
                    if (version != ProtocolConstants.Version)
                    {
                        // Another version may lay out the rest differently: only the version matters (for BYE 3).
                        return new HelloMessage(version, 0, "", "");
                    }
                    return new HelloMessage(version, r.U16(), r.Str(), r.Str());
                }
                case MessageType.Welcome:
                {
                    r.Magic();
                    return new WelcomeMessage(r.U16(), r.U16(), r.U32(), r.Str(), r.Str());
                }
                case MessageType.Bye: return new ByeMessage((ByeReason)r.U8(), r.Str());
                case MessageType.Ping: return new PingMessage(r.U64());
                case MessageType.Pong: return new PongMessage(r.U64());
                case MessageType.Log: return new LogMessage(r.Str());
                case MessageType.NowPlaying:
                {
                    var np = new NowPlayingMessage(r.Str(), r.Str(), r.Str(), (NowPlayingFlags)r.U8(), (RepeatMode)r.U8(), r.U32(), r.U32());
                    // The song id came later: a phone that doesn't send it ends here.
                    if (r.Remaining == 0) return np;
                    np = np with { SongId = r.Str() };
                    // Like, Not for me, Sing and the lyrics' offset came later still.
                    if (r.Remaining == 0) return np;
                    var flags = (SongFlags)r.U8();
                    byte level = r.U8();
                    sbyte key = unchecked((sbyte)r.U8());
                    int offset = unchecked((int)r.U32());
                    return np with { Extra = new NowPlayingExtra(flags, level, key, offset) };
                }
                case MessageType.Command:
                {
                    var command = (BridgeCommand)r.U8();
                    return command switch
                    {
                        BridgeCommand.PlayFromList => ReadPlayFromList(ref r),
                        BridgeCommand.SeekTo or BridgeCommand.Like or BridgeCommand.NotForMe or BridgeCommand.Sing
                            or BridgeCommand.SingLevel => new CommandMessage(command, r.U32()),
                        BridgeCommand.SeekBy or BridgeCommand.SingKey or BridgeCommand.LyricsOffset => new CommandMessage(command, unchecked((int)r.U32())),
                        BridgeCommand.PlayQueued or BridgeCommand.RemoveQueued => new CommandMessage(command, r.U32(), r.Str()),
                        BridgeCommand.MoveQueued => new CommandMessage(command, r.U32(), r.Str(), r.U32(), r.Str()),
                        _ => new CommandMessage(command),
                    };
                }
                case MessageType.Queue: return new QueueMessage(r.U32(), r.U32(), r.U32());
                case MessageType.QueueItems:
                {
                    uint version = r.U32(), first = r.U32();
                    int n = r.U16();
                    if (n > QueueItemsMessage.MaxItems) throw new ProtocolException($"QUEUE_ITEMS with {n} items (at most {QueueItemsMessage.MaxItems})");
                    // Each item is at least 14 bytes (three empty strings, two u32): refuse counts the payload can't hold.
                    if ((long)n * 14 > r.Remaining) throw new ProtocolException("QUEUE_ITEMS count exceeds payload");
                    var items = new QueueItem[n];
                    for (int i = 0; i < n; i++) items[i] = new QueueItem(r.Str(), r.U32(), r.Str(), r.Str(), r.U32());
                    return new QueueItemsMessage(version, first, items);
                }
                case MessageType.QueueRequest:
                {
                    var m = new QueueRequestMessage(r.U32(), r.U32(), r.U16());
                    if (m.Count > QueueRequestMessage.MaxCount)
                        throw new ProtocolException($"QUEUE_REQUEST for {m.Count} positions (at most {QueueRequestMessage.MaxCount})");
                    return m;
                }
                case MessageType.Lists:
                {
                    uint version = r.U32();
                    int n = r.U16();
                    // An entry is at least 9 bytes (two empty strings, a kind, a count).
                    if ((long)n * 9 > r.Remaining) throw new ProtocolException("LISTS count exceeds payload");
                    var lists = new ListEntry[n];
                    for (int i = 0; i < n; i++) lists[i] = new ListEntry(r.Str(), (ListKind)r.U8(), r.Str(), r.U32());
                    // Search's pills (added later; absent from older phones).
                    SearchPill[]? pills = null;
                    if (r.Remaining > 0)
                    {
                        int np = r.U8();
                        // A pill is at least 4 bytes (two empty strings).
                        if ((long)np * 4 > r.Remaining) throw new ProtocolException("LISTS pill count exceeds payload");
                        pills = new SearchPill[np];
                        for (int i = 0; i < np; i++) pills[i] = new SearchPill(r.Str(), r.Str());
                    }
                    // The Library pill the phone opens on (added later; absent: Library starts on its first pill).
                    string? libraryStart = r.Remaining > 0 ? r.Str() : null;
                    return new ListsMessage(version, lists, pills, libraryStart);
                }
                case MessageType.ListInfo:
                {
                    var info = new ListInfoMessage(r.Str(), r.U32(), r.U32());
                    return r.Remaining > 0 ? info with { Filter = r.Str() } : info;
                }
                case MessageType.ListItems:
                {
                    string id = r.Str();
                    uint version = r.U32(), first = r.U32();
                    int n = r.U16();
                    if (n > ListItemsMessage.MaxItems) throw new ProtocolException($"LIST_ITEMS with {n} items (at most {ListItemsMessage.MaxItems})");
                    // An item is at least 11 bytes (three empty strings, a u32, flags).
                    if ((long)n * 11 > r.Remaining) throw new ProtocolException("LIST_ITEMS count exceeds payload");
                    var items = new ListItem[n];
                    for (int i = 0; i < n; i++) items[i] = new ListItem(r.Str(), r.Str(), r.Str(), r.U32(), (ListItemFlags)r.U8());
                    return new ListItemsMessage(id, version, first, items, r.Remaining > 0 ? r.Str() : "");
                }
                case MessageType.ListRequest:
                {
                    var m = new ListRequestMessage(r.Str(), r.U32(), r.U32(), r.U16());
                    if (m.Count > ListRequestMessage.MaxCount)
                        throw new ProtocolException($"LIST_REQUEST for {m.Count} positions (at most {ListRequestMessage.MaxCount})");
                    return r.Remaining > 0 ? m with { Filter = r.Str() } : m;
                }
                case MessageType.Search:
                {
                    var s = new SearchMessage(r.U32(), r.Str());
                    return r.Remaining > 0 ? s with { Pill = r.Str() } : s;
                }
                case MessageType.Open: return new OpenMessage(r.Str(), r.U32(), r.Str());
                case MessageType.LyricsExtra:
                {
                    string songId = r.Str();
                    var mode = (RomanizationMode)r.U8();
                    bool over = r.U8() == 1;
                    int nr = r.U16();
                    // A romanized line is at least 8 bytes (line, an empty text, two empty word lists).
                    if ((long)nr * 8 > r.Remaining) throw new ProtocolException("LYRICS_EXTRA romanized line count exceeds payload");
                    var romanized = new RomanizedLine[nr];
                    for (int i = 0; i < nr; i++)
                    {
                        ushort line = r.U16();
                        string text = r.Str();
                        var words = ReadWords(ref r);
                        var background = ReadWords(ref r);
                        romanized[i] = new RomanizedLine(line, text, words, background);
                    }
                    int nf = r.U16();
                    // A furigana line is at least 4 bytes (line, span count); a span at least 6.
                    if ((long)nf * 4 > r.Remaining) throw new ProtocolException("LYRICS_EXTRA furigana line count exceeds payload");
                    var furigana = new FuriganaLine[nf];
                    for (int i = 0; i < nf; i++)
                    {
                        ushort line = r.U16();
                        int ns = r.U16();
                        if ((long)ns * 6 > r.Remaining) throw new ProtocolException("LYRICS_EXTRA span count exceeds payload");
                        var spans = new FuriganaSpan[ns];
                        for (int k = 0; k < ns; k++) spans[k] = new FuriganaSpan(r.U16(), r.U16(), r.Str());
                        furigana[i] = new FuriganaLine(line, spans);
                    }
                    // Translations (added later; absent from older phones).
                    TranslatedLine[]? translations = null;
                    if (r.Remaining > 0)
                    {
                        int nt = r.U16();
                        // A translated line is at least 4 bytes (line, an empty text).
                        if ((long)nt * 4 > r.Remaining) throw new ProtocolException("LYRICS_EXTRA translation count exceeds payload");
                        translations = new TranslatedLine[nt];
                        for (int i = 0; i < nt; i++) translations[i] = new TranslatedLine(r.U16(), r.Str());
                    }
                    return new LyricsExtraMessage(songId, mode, over, romanized, furigana, translations);
                }
                case MessageType.SongAction: return new SongActionMessage(r.Str(), r.U32(), r.Str(), (SongAction)r.U8(), r.Str());
                case MessageType.Notice: return new NoticeMessage(r.Str());
                case MessageType.LyricsSourcesRequest: return new LyricsSourcesRequestMessage(r.Str());
                case MessageType.LyricsSources:
                {
                    string songId = r.Str(), shown = r.Str();
                    int n = r.U16();
                    // A source is at least 6 bytes (two empty strings, state, censored).
                    if ((long)n * 6 > r.Remaining) throw new ProtocolException("LYRICS_SOURCES count exceeds payload");
                    var sources = new LyricsSourceEntry[n];
                    for (int i = 0; i < n; i++) sources[i] = new LyricsSourceEntry(r.Str(), r.Str(), (LyricsSourceState)r.U8(), r.U8() == 1);
                    return new LyricsSourcesMessage(songId, shown, sources);
                }
                case MessageType.LyricsSource: return new LyricsSourceMessage(r.Str(), r.Str());
                case MessageType.Cover:
                {
                    string songId = r.Str();
                    return new CoverMessage(songId, r.Rest());
                }
                case MessageType.LyricsRequest: return new LyricsRequestMessage(r.Str());
                case MessageType.Lyrics:
                {
                    string songId = r.Str();
                    var kind = (LyricsKind)r.U8();
                    string source = r.Str();
                    int offset = unchecked((int)r.U32());
                    int n = r.U16();
                    // A line is at least 15 bytes (two u32, an empty string, flags, two empty word lists).
                    if ((long)n * 15 > r.Remaining) throw new ProtocolException("LYRICS line count exceeds payload");
                    var lines = new LyricLine[n];
                    var mainWords = new LyricWord[n][];
                    var backWords = new LyricWord[n][];
                    for (int i = 0; i < n; i++)
                    {
                        uint start = r.U32(), end = r.U32();
                        string text = r.Str();
                        var flags = (LyricLineFlags)r.U8();
                        mainWords[i] = ReadWords(ref r);
                        backWords[i] = ReadWords(ref r);
                        lines[i] = new LyricLine(start, end, text, flags, mainWords[i], backWords[i]);
                    }
                    // Words timed in parts (added later; absent from older phones' messages).
                    if (r.Remaining > 0) ReadParts(ref r, mainWords, backWords);
                    return new LyricsMessage(songId, kind, source, offset, lines);
                }
                case MessageType.Output: return new OutputMessage(r.Str(), r.U32(), r.U16(), r.U16());
                case MessageType.StreamOpen:
                {
                    var open = new StreamOpenMessage(r.U32(), (StreamCodec)r.U8(), r.U32(), r.U8(), r.U8(), r.U32(), r.U32(), r.F32());
                    // Opus adds its pre-skip; any other bytes after the known fields are ignored.
                    return open.Codec == StreamCodec.Opus ? open with { PreSkip = r.U32() } : open;
                }
                case MessageType.StreamAudio:
                {
                    uint id = r.U32();
                    ulong first = r.U64();
                    uint count = r.U32();
                    return new StreamAudioMessage(id, first, count, r.Rest());
                }
                case MessageType.StreamPlay: return new StreamPlayMessage(r.U32());
                case MessageType.StreamPause: return new StreamPauseMessage(r.U32());
                case MessageType.StreamGain: return new StreamGainMessage(r.U32(), r.F32());
                case MessageType.StreamDrain: return new StreamDrainMessage(r.U32());
                case MessageType.StreamClose: return new StreamCloseMessage(r.U32());
                case MessageType.Status:
                {
                    uint count = r.U32();
                    // Each entry is 25 bytes: refuse counts the payload can't hold before allocating.
                    if ((ulong)count * 25 > (ulong)r.Remaining) throw new ProtocolException("STATUS count exceeds payload");
                    var list = new StreamStatusEntry[count];
                    for (int i = 0; i < count; i++)
                        list[i] = new StreamStatusEntry(r.U32(), r.U64(), r.U64(), (StreamState)r.U8(), r.U32());
                    return new StatusMessage(list);
                }
                case MessageType.SongActions:
                {
                    string list = r.Str();
                    var action = (SongAction)r.U8();
                    string arg = r.Str();
                    uint n = r.U32();
                    // A song is at least 6 bytes (a position and an empty key).
                    if ((ulong)n * 6 > (ulong)r.Remaining) throw new ProtocolException("SONG_ACTIONS count exceeds payload");
                    var songs = new SongRef[n];
                    for (int i = 0; i < n; i++) songs[i] = new SongRef(r.U32(), r.Str());
                    return new SongActionsMessage(list, action, arg, songs);
                }
                case MessageType.Engine:
                    return new EngineMessage((EngineState)r.U8(), (EngineAbilities)r.U8(), r.Str(), r.Str(), r.Str());
                case MessageType.Job:
                {
                    uint id = r.U32();
                    var kind = (JobKind)r.U8();
                    uint rate = r.U32();
                    byte channels = r.U8();
                    ulong frames = r.U64();
                    var pieces = new List<AlignPiece>();
                    if (kind == JobKind.Align)
                    {
                        int n = r.U16();
                        // A piece is at least 10 bytes (two u32 and a unit count).
                        if ((long)n * 10 > r.Remaining) throw new ProtocolException("JOB piece count exceeds payload");
                        for (int i = 0; i < n; i++)
                        {
                            uint from = r.U32(), to = r.U32();
                            int units = r.U16();
                            if ((long)units * 2 > r.Remaining) throw new ProtocolException("JOB unit count exceeds payload");
                            var list = new string[units];
                            for (int u = 0; u < units; u++) list[u] = r.Str();
                            pieces.Add(new AlignPiece(from, to, list));
                        }
                    }
                    string title = r.Remaining >= 2 ? r.Str() : "";
                    return new JobMessage(id, kind, rate, channels, frames, pieces, title);
                }
                case MessageType.JobAudio:
                {
                    uint id = r.U32();
                    ulong first = r.U64();
                    return new JobAudioMessage(id, first, r.Rest());
                }
                case MessageType.JobCancel: return new JobCancelMessage(r.U32());
                case MessageType.JobProgress: return new JobProgressMessage(r.U32(), (JobStage)r.U8(), r.F32());
                case MessageType.JobStem:
                {
                    uint id = r.U32();
                    var stem = (JobStemKind)r.U8();
                    ulong first = r.U64();
                    return new JobStemMessage(id, stem, first, r.Rest());
                }
                case MessageType.JobAligned:
                {
                    uint id = r.U32();
                    return new JobAlignedMessage(id, ReadAligned(ref r, embedded: false));
                }
                case MessageType.JobDone: return new JobDoneMessage(r.U32(), (JobResult)r.U8(), r.Str());
                case MessageType.EnhanceStatus:
                {
                    var status = new EnhanceStatusMessage(r.Str(), r.U8(), r.Str(), r.F32(), r.U16(), r.U16(), r.Str());
                    // Paused (added later; an older phone leaves it out).
                    return r.Remaining >= 1 ? status with { Paused = r.U8() == 1 } : status;
                }
                case MessageType.EnhanceControl: return new EnhanceControlMessage((EnhanceControl)r.U8());
                default:
                    return ReadLibrary((MessageType)type, ref r) ?? new UnknownMessage(type, payload);
            }
        }
        catch (ArgumentOutOfRangeException e)
        {
            throw new ProtocolException($"message 0x{type:x2} is truncated", e);
        }
    }

    private sealed class PayloadWriter
    {
        private byte[] _buf = new byte[64];
        public int Length { get; private set; }

        private Span<byte> Grow(int n)
        {
            if (Length + n > _buf.Length)
                Array.Resize(ref _buf, Math.Max(_buf.Length * 2, Length + n));
            var span = _buf.AsSpan(Length, n);
            Length += n;
            return span;
        }

        public void Reserve(int n) => Grow(n).Clear();
        public void U8(byte v) => Grow(1)[0] = v;
        public void U16(ushort v) => BinaryPrimitives.WriteUInt16LittleEndian(Grow(2), v);
        public void U32(uint v) => BinaryPrimitives.WriteUInt32LittleEndian(Grow(4), v);
        public void U64(ulong v) => BinaryPrimitives.WriteUInt64LittleEndian(Grow(8), v);
        public void F32(float v) => BinaryPrimitives.WriteSingleLittleEndian(Grow(4), v);
        public void Bytes(ReadOnlySpan<byte> b) => b.CopyTo(Grow(b.Length));

        public void Str(string s)
        {
            byte[] bytes = Utf8.GetBytes(s);
            if (bytes.Length > ushort.MaxValue)
            {
                // Truncate at a character boundary so the string stays valid UTF-8.
                int len = ushort.MaxValue;
                while (len > 0 && (bytes[len] & 0xC0) == 0x80) len--;
                Array.Resize(ref bytes, len);
            }
            U16((ushort)bytes.Length);
            Bytes(bytes);
        }

        public byte[] ToArray() => _buf.AsSpan(0, Length).ToArray();
    }

    private ref struct PayloadReader
    {
        private readonly ReadOnlyMemory<byte> _mem;
        private int _pos;

        public PayloadReader(ReadOnlyMemory<byte> mem) { _mem = mem; _pos = 0; }

        public int Remaining => _mem.Length - _pos;

        private ReadOnlySpan<byte> Take(int n)
        {
            if (n > Remaining) throw new ArgumentOutOfRangeException(nameof(n));
            var s = _mem.Span.Slice(_pos, n);
            _pos += n;
            return s;
        }

        public void Magic()
        {
            if (!Take(4).SequenceEqual(ProtocolConstants.Magic)) throw new ProtocolException("bad magic, expected \"PRSM\"");
        }

        public byte U8() => Take(1)[0];
        public ushort U16() => BinaryPrimitives.ReadUInt16LittleEndian(Take(2));
        public uint U32() => BinaryPrimitives.ReadUInt32LittleEndian(Take(4));
        public ulong U64() => BinaryPrimitives.ReadUInt64LittleEndian(Take(8));
        public float F32() => BinaryPrimitives.ReadSingleLittleEndian(Take(4));
        public string Str() { int n = U16(); return Utf8.GetString(Take(n)); }

        /// <summary>The next <paramref name="n"/> bytes, referencing the payload.</summary>
        public ReadOnlyMemory<byte> Slice(int n)
        {
            if (n > Remaining) throw new ArgumentOutOfRangeException(nameof(n));
            var s = _mem.Slice(_pos, n);
            _pos += n;
            return s;
        }

        public ReadOnlyMemory<byte> Rest()
        {
            var rest = _mem.Slice(_pos);
            _pos = _mem.Length;
            return rest;
        }
    }
}

/// <summary>Reads whole messages from a byte stream.</summary>
public sealed class MessageReader
{
    private readonly Stream _stream;
    private readonly byte[] _header = new byte[ProtocolConstants.HeaderSize];

    public MessageReader(Stream stream) => _stream = stream;

    /// <summary>Total bytes read, headers included.</summary>
    public long BytesRead { get; private set; }

    /// <summary>
    /// Reads the next message. Returns null at a clean end of stream (between messages). Throws
    /// <see cref="ProtocolException"/> for a truncated message or a broken length, and IO exceptions from the stream.
    /// </summary>
    public BridgeMessage? Read() => ReadRaw(out _, out _);

    /// <summary>As <see cref="Read"/>, also returning the raw type and payload (for captures).</summary>
    public BridgeMessage? ReadRaw(out byte type, out byte[] payload)
    {
        type = 0;
        payload = Array.Empty<byte>();
        if (!ReadExactly(_header, allowCleanEof: true)) return null;
        type = _header[0];
        uint length = BinaryPrimitives.ReadUInt32LittleEndian(_header.AsSpan(1));
        if (length > ProtocolConstants.BrokenPayload)
            throw new ProtocolException($"message length {length} is not plausible; the stream is broken");
        payload = length == 0 ? Array.Empty<byte>() : new byte[length];
        if (length > 0 && !ReadExactly(payload, allowCleanEof: false))
            throw new ProtocolException("connection ended inside a message");
        return MessageCodec.Decode(type, payload);
    }

    private bool ReadExactly(byte[] buffer, bool allowCleanEof)
    {
        int read = 0;
        while (read < buffer.Length)
        {
            int n = _stream.Read(buffer, read, buffer.Length - read);
            if (n <= 0)
            {
                if (read == 0 && allowCleanEof) return false;
                throw new ProtocolException("connection ended inside a message");
            }
            read += n;
            BytesRead += n;
        }
        return true;
    }
}
