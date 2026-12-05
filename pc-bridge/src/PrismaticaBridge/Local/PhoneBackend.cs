using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Local;

/// <summary>
/// The phone's player as an <see cref="IPlayerBackend"/>: today's mirrors and commands on <see cref="BridgeServer"/>,
/// passed through unchanged (the window behaves exactly as it did before there was a local player).
/// </summary>
internal sealed class PhoneBackend : IPlayerBackend
{
    private readonly BridgeServer _server;

    public PhoneBackend(BridgeServer server)
    {
        _server = server;
        _server.Changed += () => Changed?.Invoke();
    }

    public string Name => _server.GetSnapshot().PhoneName ?? "phone";

    public bool IsLocal => false;

    public event Action? Changed;

    public BridgeSnapshot GetSnapshot() => _server.GetSnapshot();

    public bool SendCommand(BridgeCommand command, long argument = 0, string uid = "", long targetIndex = 0, string targetUid = "") =>
        _server.SendCommand(command, argument, uid, targetIndex, targetUid);

    public bool RequestList(string listId, int first, int count)
    {
        _server.RequestListRange(listId, first, first + Math.Max(1, count) - 1);
        return _server.IsConnected;
    }

    public bool SetListFilter(string listId, string filter) => _server.SetListFilter(listId, filter);
    public bool OpenPage(string listId, int position, string key) => _server.OpenPage(listId, position, key);
    public bool Search(string query, string? pill = null) => _server.Search(query, pill);
    public bool PlayFromList(string listId, int position, string key, PlayHow how) => _server.PlayFromList(listId, position, key, how);
    public bool PlayQueued(uint queueIndex, string uid, int position = -1) => _server.PlayQueued(queueIndex, uid, position);
    public bool MoveQueued(int from, int to) => _server.MoveQueued(from, to);
    public bool RemoveQueued(uint queueIndex, string uid) => _server.RemoveQueued(queueIndex, uid);

    public bool RequestQueue(int first, int count)
    {
        _server.RequestQueueRange(first, first + Math.Max(1, count) - 1);
        return _server.IsConnected;
    }

    public bool SongAction(string listId, int position, string key, SongAction action, string argument = "") =>
        _server.SongAction(listId, position, key, action, argument);

    public bool SongActions(string listId, SongAction action, string argument, IReadOnlyList<SongRef> songs) =>
        _server.SongActions(listId, action, argument, songs);

    public bool RequestLyrics(string songId) => _server.SetLyricsWanted(true, songId);

    public bool StopLyrics() => _server.SetLyricsWanted(false);
}
