using System.Runtime.InteropServices;
using FFmpeg.AutoGen;

namespace PrismaticaBridge.Core.Media;

/// <summary>
/// FFmpeg's libraries (avutil, swresample, avcodec, avformat of the version FFmpeg.AutoGen binds: 9.0), loaded once from
/// <c>ffmpeg\</c> beside the exe (build.ps1 puts them there) or a folder given with <see cref="SearchPath"/> (the tests
/// point it at <c>tools\ffmpeg-cache\dist</c>). Core compiles without unsafe code, so the few functions the decoder needs
/// are called through delegates taking <see cref="IntPtr"/>s, and struct fields are read at the offsets of
/// FFmpeg.AutoGen's struct definitions (<see cref="Marshal.OffsetOf(Type, string)"/>), which follow the bound headers.
/// </summary>
internal static class FfmpegLibrary
{
    private static readonly object Gate = new();
    private static Api? _api;
    private static string? _error;

    /// <summary>A folder to look in first (set before the first use).</summary>
    public static string? SearchPath { get; set; }

    /// <summary>The folder the libraries were loaded from, once loaded.</summary>
    public static string? LoadedFrom { get; private set; }

    /// <summary>Whether the libraries load (false with the reason in <see cref="LoadError"/>).</summary>
    public static bool IsAvailable
    {
        get
        {
            try { _ = Get(); return true; }
            catch { return false; }
        }
    }

    public static string? LoadError => _error;

    internal static Api Get()
    {
        lock (Gate)
        {
            if (_api != null) return _api;
            if (_error != null) throw new InvalidOperationException(_error);
            var tried = new List<string>();
            foreach (var dir in Candidates())
            {
                if (!File.Exists(Path.Combine(dir, $"avformat-{ffmpeg.LIBAVFORMAT_VERSION_MAJOR}.dll"))) { tried.Add(dir); continue; }
                try
                {
                    _api = new Api(dir);
                    LoadedFrom = dir;
                    ffmpeg.RootPath = dir + Path.DirectorySeparatorChar;
                    return _api;
                }
                catch (Exception e)
                {
                    _error = $"FFmpeg in {dir} doesn't load: {e.Message}";
                    throw new InvalidOperationException(_error, e);
                }
            }
            // Not cached: a later SearchPath may still find them.
            throw new InvalidOperationException($"FFmpeg {ffmpeg.LIBAVFORMAT_VERSION_MAJOR} libraries not found (looked in {string.Join(", ", tried)})");
        }
    }

    private static IEnumerable<string> Candidates()
    {
        if (!string.IsNullOrEmpty(SearchPath)) yield return Path.GetFullPath(SearchPath);
        var env = Environment.GetEnvironmentVariable("PRISM_FFMPEG_DIR");
        if (!string.IsNullOrEmpty(env)) yield return Path.GetFullPath(env);
        var baseDir = AppContext.BaseDirectory;
        yield return Path.Combine(baseDir, "ffmpeg");
        yield return baseDir.TrimEnd(Path.DirectorySeparatorChar);
    }

    // ---- Constants

    internal const int AVMEDIA_TYPE_AUDIO = 1;
    internal const int AV_DISPOSITION_ATTACHED_PIC = 0x400;
    internal const int AVSEEK_FLAG_BACKWARD = 1;
    internal const long AV_NOPTS_VALUE = long.MinValue;
    internal static readonly int AVERROR_EOF = -MkTag('E', 'O', 'F', ' ');
    internal const int AVERROR_EAGAIN = -11;
    internal const int AV_LOG_ERROR = 16;

    private static int MkTag(char a, char b, char c, char d) => a | (b << 8) | (c << 16) | (d << 24);

    // ---- Field offsets (from FFmpeg.AutoGen's structs)

    internal static class Off
    {
        public static readonly int FmtNbStreams = O<AVFormatContext>(nameof(AVFormatContext.nb_streams));
        public static readonly int FmtStreams = O<AVFormatContext>(nameof(AVFormatContext.streams));
        public static readonly int FmtDuration = O<AVFormatContext>(nameof(AVFormatContext.duration));

        public static readonly int StCodecpar = O<AVStream>(nameof(AVStream.codecpar));
        public static readonly int StTimeBase = O<AVStream>(nameof(AVStream.time_base));
        public static readonly int StDuration = O<AVStream>(nameof(AVStream.duration));
        public static readonly int StStartTime = O<AVStream>(nameof(AVStream.start_time));
        public static readonly int StDisposition = O<AVStream>(nameof(AVStream.disposition));

        public static readonly int ParCodecType = O<AVCodecParameters>(nameof(AVCodecParameters.codec_type));
        public static readonly int ParCodecId = O<AVCodecParameters>(nameof(AVCodecParameters.codec_id));
        public static readonly int ParChLayout = O<AVCodecParameters>(nameof(AVCodecParameters.ch_layout));
        public static readonly int ParSampleRate = O<AVCodecParameters>(nameof(AVCodecParameters.sample_rate));
        public static readonly int ParFrameSize = O<AVCodecParameters>(nameof(AVCodecParameters.frame_size));
        public static readonly int ParInitialPadding = O<AVCodecParameters>(nameof(AVCodecParameters.initial_padding));
        public static readonly int ParSeekPreroll = O<AVCodecParameters>(nameof(AVCodecParameters.seek_preroll));

        public static readonly int LayoutNbChannels = O<AVChannelLayout>(nameof(AVChannelLayout.nb_channels));

        public static readonly int CtxPktTimebase = O<AVCodecContext>(nameof(AVCodecContext.pkt_timebase));
        public static readonly int CtxErrRecognition = O<AVCodecContext>(nameof(AVCodecContext.err_recognition));

        public static readonly int PktStreamIndex = O<AVPacket>(nameof(AVPacket.stream_index));

        public static readonly int FrameExtendedData = O<AVFrame>(nameof(AVFrame.extended_data));
        public static readonly int FrameNbSamples = O<AVFrame>(nameof(AVFrame.nb_samples));
        public static readonly int FrameFormat = O<AVFrame>(nameof(AVFrame.format));
        public static readonly int FramePts = O<AVFrame>(nameof(AVFrame.pts));
        public static readonly int FrameBestEffort = O<AVFrame>(nameof(AVFrame.best_effort_timestamp));
        public static readonly int FrameChLayout = O<AVFrame>(nameof(AVFrame.ch_layout));

        private static int O<T>(string field) => (int)Marshal.OffsetOf<T>(field);
    }

    // ---- The functions

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate int OpenInputFn(ref IntPtr ctx, [MarshalAs(UnmanagedType.LPUTF8Str)] string url, IntPtr fmt, IntPtr options);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate int FindStreamInfoFn(IntPtr ctx, IntPtr options);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate void CloseInputFn(ref IntPtr ctx);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate int FindBestStreamFn(IntPtr ctx, int type, int wanted, int related, IntPtr decoder, int flags);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate int ReadFrameFn(IntPtr ctx, IntPtr pkt);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate int SeekFrameFn(IntPtr ctx, int stream, long timestamp, int flags);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate IntPtr FindDecoderFn(int id);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate IntPtr AllocContextFn(IntPtr codec);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate int ParametersToContextFn(IntPtr ctx, IntPtr par);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate int Open2Fn(IntPtr ctx, IntPtr codec, IntPtr options);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate int SendPacketFn(IntPtr ctx, IntPtr pkt);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate int ReceiveFrameFn(IntPtr ctx, IntPtr frame);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate void PtrFn(IntPtr p);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate void PtrRefFn(ref IntPtr p);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate IntPtr AllocFn();
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate int StrErrorFn(int err, IntPtr buf, nuint size);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] internal delegate void LogSetLevelFn(int level);

    internal sealed class Api
    {
        public readonly OpenInputFn OpenInput;
        public readonly FindStreamInfoFn FindStreamInfo;
        public readonly CloseInputFn CloseInput;
        public readonly FindBestStreamFn FindBestStream;
        public readonly ReadFrameFn ReadFrame;
        public readonly SeekFrameFn SeekFrame;
        public readonly FindDecoderFn FindDecoder;
        public readonly AllocContextFn AllocContext;
        public readonly ParametersToContextFn ParametersToContext;
        public readonly Open2Fn Open2;
        public readonly SendPacketFn SendPacket;
        public readonly ReceiveFrameFn ReceiveFrame;
        public readonly PtrFn FlushBuffers;
        public readonly PtrRefFn FreeContext;
        public readonly AllocFn PacketAlloc;
        public readonly PtrRefFn PacketFree;
        public readonly PtrFn PacketUnref;
        public readonly AllocFn FrameAlloc;
        public readonly PtrRefFn FrameFree;
        public readonly PtrFn FrameUnref;
        public readonly StrErrorFn StrError;

        public Api(string dir)
        {
            // In dependency order, by full path: each library's imports then resolve to the ones already loaded.
            IntPtr util = Load(dir, "avutil", ffmpeg.LIBAVUTIL_VERSION_MAJOR);
            Load(dir, "swresample", ffmpeg.LIBSWRESAMPLE_VERSION_MAJOR);
            IntPtr codec = Load(dir, "avcodec", ffmpeg.LIBAVCODEC_VERSION_MAJOR);
            IntPtr format = Load(dir, "avformat", ffmpeg.LIBAVFORMAT_VERSION_MAJOR);

            OpenInput = F<OpenInputFn>(format, "avformat_open_input");
            FindStreamInfo = F<FindStreamInfoFn>(format, "avformat_find_stream_info");
            CloseInput = F<CloseInputFn>(format, "avformat_close_input");
            FindBestStream = F<FindBestStreamFn>(format, "av_find_best_stream");
            ReadFrame = F<ReadFrameFn>(format, "av_read_frame");
            SeekFrame = F<SeekFrameFn>(format, "av_seek_frame");
            FindDecoder = F<FindDecoderFn>(codec, "avcodec_find_decoder");
            AllocContext = F<AllocContextFn>(codec, "avcodec_alloc_context3");
            ParametersToContext = F<ParametersToContextFn>(codec, "avcodec_parameters_to_context");
            Open2 = F<Open2Fn>(codec, "avcodec_open2");
            SendPacket = F<SendPacketFn>(codec, "avcodec_send_packet");
            ReceiveFrame = F<ReceiveFrameFn>(codec, "avcodec_receive_frame");
            FlushBuffers = F<PtrFn>(codec, "avcodec_flush_buffers");
            FreeContext = F<PtrRefFn>(codec, "avcodec_free_context");
            PacketAlloc = F<AllocFn>(codec, "av_packet_alloc");
            PacketFree = F<PtrRefFn>(codec, "av_packet_free");
            PacketUnref = F<PtrFn>(codec, "av_packet_unref");
            FrameAlloc = F<AllocFn>(util, "av_frame_alloc");
            FrameFree = F<PtrRefFn>(util, "av_frame_free");
            FrameUnref = F<PtrFn>(util, "av_frame_unref");
            StrError = F<StrErrorFn>(util, "av_strerror");
            F<LogSetLevelFn>(util, "av_log_set_level")(AV_LOG_ERROR);
        }

        public string Error(int code)
        {
            IntPtr buf = Marshal.AllocHGlobal(256);
            try
            {
                return StrError(code, buf, 256) == 0 ? (Marshal.PtrToStringUTF8(buf) ?? $"error {code}") : $"error {code}";
            }
            finally { Marshal.FreeHGlobal(buf); }
        }

        private static IntPtr Load(string dir, string name, int major) => NativeLibrary.Load(Path.Combine(dir, $"{name}-{major}.dll"));

        private static T F<T>(IntPtr lib, string name) where T : Delegate =>
            Marshal.GetDelegateForFunctionPointer<T>(NativeLibrary.GetExport(lib, name));
    }
}
