using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Bluetooth;

/// <summary>
/// SOCKADDR_BTH (ws2bth.h, packed to 1 byte): u16 addressFamily (AF_BTH = 32), u64 btAddr, GUID serviceClassId,
/// u32 port. 30 bytes.
/// </summary>
public sealed class BluetoothEndPoint : EndPoint
{
    public const AddressFamily AfBth = (AddressFamily)32;
    public const uint PortAny = 0xFFFFFFFF;
    public const int Size = 30;

    public BluetoothEndPoint(ulong address, Guid serviceClassId, uint port)
    {
        Address = address;
        ServiceClassId = serviceClassId;
        Port = port;
    }

    public ulong Address { get; }
    public Guid ServiceClassId { get; }
    public uint Port { get; }

    public override AddressFamily AddressFamily => AfBth;

    public override SocketAddress Serialize()
    {
        var sa = new SocketAddress(AfBth, Size);
        Span<byte> b = stackalloc byte[Size];
        b.Clear();
        BitConverter.TryWriteBytes(b[0..2], (ushort)32);
        BitConverter.TryWriteBytes(b[2..10], Address);
        ServiceClassId.TryWriteBytes(b[10..26]);
        BitConverter.TryWriteBytes(b[26..30], Port);
        for (int i = 2; i < Size; i++) sa[i] = b[i];
        return sa;
    }

    public override EndPoint Create(SocketAddress socketAddress)
    {
        if (socketAddress.Size < Size) throw new ArgumentException("not a SOCKADDR_BTH", nameof(socketAddress));
        var b = new byte[Size];
        for (int i = 0; i < Size; i++) b[i] = socketAddress[i];
        return new BluetoothEndPoint(BitConverter.ToUInt64(b, 2), new Guid(b.AsSpan(10, 16)), BitConverter.ToUInt32(b, 26));
    }

    /// <summary>The raw 30 bytes, for WSASetService's CSADDR_INFO.</summary>
    public byte[] ToBytes()
    {
        var sa = Serialize();
        var b = new byte[Size];
        for (int i = 0; i < Size; i++) b[i] = sa[i];
        b[0] = 32;
        b[1] = 0;
        return b;
    }

    public string AddressText => string.Join(":", Enumerable.Range(0, 6).Select(i => ((Address >> (8 * (5 - i))) & 0xFF).ToString("X2")));

    public override string ToString() => $"{AddressText} channel {Port}";
}

/// <summary>
/// RFCOMM server via Winsock (AF_BTH / BTHPROTO_RFCOMM), advertised by an SDP record registered with WSASetService
/// (the approach of Microsoft's bthcxn sample). Needs a Bluetooth adapter with the radio on; the constructor throws
/// otherwise, and <see cref="ListenerHost"/> retries.
/// </summary>
public sealed class RfcommListener : IBridgeListener
{
    private const ProtocolType BthProtoRfcomm = (ProtocolType)3;
    private const int NsBth = 16;
    private const int RnrServiceRegister = 0;
    private const int RnrServiceDelete = 2;
    private const int SolRfcomm = 3;
    private const int SoBthAuthenticate = unchecked((int)0x80000001);
    private const int SoBthEncrypt = 0x00000002;

    private readonly Socket? _socket;
    private readonly IBridgeLog _log;
    private readonly List<IntPtr> _allocations = new();
    private WSAQUERYSETW _querySet;
    private bool _registered;
    private int _disposed;

    public RfcommListener(IBridgeLog log)
    {
        _log = log;
        string step = "creating an RFCOMM socket";
        try
        {
            _socket = new Socket(BluetoothEndPoint.AfBth, SocketType.Stream, BthProtoRfcomm);
            // Only paired (authenticated), encrypted links: the phone connects with a secure socket anyway.
            TrySetOption(SoBthAuthenticate, log, "authentication");
            TrySetOption(SoBthEncrypt, log, "encryption");
            step = "binding";
            _socket.Bind(new BluetoothEndPoint(0, Guid.Empty, BluetoothEndPoint.PortAny));
            step = "listening";
            _socket.Listen(4);
            step = "reading the channel";
            var local = (BluetoothEndPoint)_socket.LocalEndPoint!;
            Channel = local.Port;
            LocalAddress = local.AddressText;
            step = "registering the SDP record";
            Register(local);
        }
        catch (Exception e)
        {
            Dispose();
            int code = e is SocketException se ? se.ErrorCode : 0;
            throw new IOException($"{step} failed: {e.Message}{(code != 0 ? $" ({code})" : "")}", e);
        }
        Description = $"RFCOMM channel {Channel}";
    }

    public uint Channel { get; }
    public string LocalAddress { get; } = "";
    public string Description { get; }

    private void TrySetOption(int option, IBridgeLog log, string what)
    {
        try { _socket!.SetSocketOption((SocketOptionLevel)SolRfcomm, (SocketOptionName)option, true); }
        catch (SocketException e) { log.Warn($"RFCOMM: requiring {what} failed: {e.Message}"); }
    }

    private IntPtr Alloc(int size)
    {
        IntPtr p = Marshal.AllocHGlobal(size);
        _allocations.Add(p);
        return p;
    }

    private void Register(BluetoothEndPoint local)
    {
        byte[] sockaddr = local.ToBytes();
        IntPtr pSockaddr = Alloc(sockaddr.Length);
        Marshal.Copy(sockaddr, 0, pSockaddr, sockaddr.Length);

        var csAddr = new CSADDR_INFO
        {
            LocalAddr = new SOCKET_ADDRESS { lpSockaddr = pSockaddr, iSockaddrLength = sockaddr.Length },
            iSocketType = (int)SocketType.Stream,
            iProtocol = (int)BthProtoRfcomm,
        };
        IntPtr pCsAddr = Alloc(Marshal.SizeOf<CSADDR_INFO>());
        Marshal.StructureToPtr(csAddr, pCsAddr, false);

        IntPtr pGuid = Alloc(16);
        Marshal.Copy(ProtocolConstants.ServiceUuid.ToByteArray(), 0, pGuid, 16);

        IntPtr pName = Marshal.StringToHGlobalUni(ProtocolConstants.ServiceName);
        _allocations.Add(pName);
        IntPtr pComment = Marshal.StringToHGlobalUni("Lossless audio from Prismatica on your phone");
        _allocations.Add(pComment);

        _querySet = new WSAQUERYSETW
        {
            dwSize = Marshal.SizeOf<WSAQUERYSETW>(),
            lpszServiceInstanceName = pName,
            lpServiceClassId = pGuid,
            lpszComment = pComment,
            dwNameSpace = NsBth,
            dwNumberOfCsAddrs = 1,
            lpcsaBuffer = pCsAddr,
        };
        if (WSASetServiceW(ref _querySet, RnrServiceRegister, 0) != 0)
            throw new SocketException(Marshal.GetLastPInvokeError());
        _registered = true;
    }

    public IBridgeTransport Accept()
    {
        var s = _socket!.Accept();
        string remote = s.RemoteEndPoint is BluetoothEndPoint bt ? $"Bluetooth {bt.AddressText}" : "Bluetooth";
        return new SocketTransport(s, remote);
    }

    /// <summary>
    /// Removes the SDP record and closes the listening socket only. Connections it accepted have their own sockets
    /// (Winsock: closing a listening socket doesn't close the sockets accept() returned) and are not affected.
    /// </summary>
    public void Dispose()
    {
        if (Interlocked.Exchange(ref _disposed, 1) != 0) return;
        if (_registered)
        {
            _registered = false;
            // After sleep or a radio restart the record may already be gone; nothing to do about a failure here.
            if (WSASetServiceW(ref _querySet, RnrServiceDelete, 0) != 0)
                _log.Info($"RFCOMM: removing the SDP record reported error {Marshal.GetLastPInvokeError()} (it may be gone already)");
        }
        try { _socket?.Dispose(); } catch { /* closing */ }
        foreach (var p in _allocations) Marshal.FreeHGlobal(p);
        _allocations.Clear();
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct WSAQUERYSETW
    {
        public int dwSize;
        public IntPtr lpszServiceInstanceName;
        public IntPtr lpServiceClassId;
        public IntPtr lpVersion;
        public IntPtr lpszComment;
        public int dwNameSpace;
        public IntPtr lpNSProviderId;
        public IntPtr lpszContext;
        public int dwNumberOfProtocols;
        public IntPtr lpafpProtocols;
        public IntPtr lpszQueryString;
        public int dwNumberOfCsAddrs;
        public IntPtr lpcsaBuffer;
        public int dwOutputFlags;
        public IntPtr lpBlob;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct SOCKET_ADDRESS
    {
        public IntPtr lpSockaddr;
        public int iSockaddrLength;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct CSADDR_INFO
    {
        public SOCKET_ADDRESS LocalAddr;
        public SOCKET_ADDRESS RemoteAddr;
        public int iSocketType;
        public int iProtocol;
    }

    [DllImport("ws2_32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern int WSASetServiceW(ref WSAQUERYSETW lpqsRegInfo, int essOperation, int dwControlFlags);
}
