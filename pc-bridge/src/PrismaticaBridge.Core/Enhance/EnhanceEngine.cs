using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Core.Enhance;

/// <summary>The lyrics engine's state, as ENGINE tells the phone and the window shows it.</summary>
public sealed record EngineStatus(EngineState State, string SeparatorVersion = "", string AlignerVersion = "", string Detail = "", double? Progress = null)
{
    public static readonly EngineStatus NotSetUp = new(EngineState.NotSetUp);

    public EngineAbilities Abilities => State == EngineState.Ready ? EngineAbilities.Separate | EngineAbilities.Align : EngineAbilities.None;

    public EngineMessage ToMessage() => new(State, Abilities, SeparatorVersion, AlignerVersion, Detail);

    /// <summary>The window's "Lyrics engine:" line.</summary>
    public string Describe() => State switch
    {
        EngineState.NotSetUp => Detail.Length > 0
            ? $"Lyrics engine: setting up failed ({Detail})"
            : "Lyrics engine: not set up. It times lyrics word by word and separates vocals for the phone, on this PC's GPU (AMD with ROCm, or NVIDIA with CUDA; about 8 GB to download)",
        EngineState.SettingUp => $"Lyrics engine: setting up, {Detail}…",
        EngineState.Starting => "Lyrics engine: starting…",
        EngineState.Ready => Detail.Length > 0 ? $"Lyrics engine: ready on {Detail} (for the phone over USB)" : "Lyrics engine: ready (for the phone over USB)",
        _ => $"Lyrics engine: {(Detail.Length > 0 ? Detail : "failed")}",
    };

    /// <summary>The button beside the line, or null for none.</summary>
    public string? Action => State switch
    {
        EngineState.NotSetUp => Detail.Length > 0 ? "Try again" : "Set up",
        EngineState.Failed => "Set up again",
        _ => null,
    };
}

/// <summary>Separate a song (16-bit PCM file) into its vocals and the rest, each at the input's rate and channels.</summary>
public sealed record SeparateRequest(string Input, int SampleRate, int Channels, string Vocals, string Instrumental);

/// <summary>Time the units of each piece in a song (16-bit PCM file).</summary>
public sealed record AlignRequest(string Input, int SampleRate, int Channels, IReadOnlyList<AlignPiece> Pieces);

/// <summary>
/// The engine that does the work (the Python helper in the app, a fake in tests). Its methods are called one at a
/// time; they throw <see cref="OperationCanceledException"/> when cancelled and any other exception for a failure,
/// whose message is told to the phone.
/// </summary>
public interface IEnhanceEngine
{
    EngineStatus Status { get; }

    /// <summary>The status changed (any thread).</summary>
    event Action? StatusChanged;

    /// <summary>Gets the engine running if it isn't (the helper starts on the first job and stops when idle).</summary>
    Task EnsureStartedAsync(CancellationToken token);

    Task SeparateAsync(SeparateRequest request, IProgress<float> progress, CancellationToken token);

    Task<IReadOnlyList<AlignedPiece>> AlignAsync(AlignRequest request, IProgress<float> progress, CancellationToken token);
}
