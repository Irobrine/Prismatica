using System.Net.Sockets;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Bluetooth;

/// <summary>
/// Rings the phone's doorbell (docs/pc-bridge.md "Reconnecting from the PC"): an RFCOMM connection, through Winsock as
/// the listener, to the phone's <see cref="ProtocolConstants.DoorbellUuid"/> service, closed at once. No bytes go either
/// way; the phone then connects to this PC's listener.
/// </summary>
internal static class PhoneDoorbell
{
    private const ProtocolType BthProtoRfcomm = (ProtocolType)3;

    /// <summary>Throws when the phone can't be reached; cancelling closes the socket, which ends a connect in progress.</summary>
    public static void Ring(ulong address, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        using var socket = new Socket(BluetoothEndPoint.AfBth, SocketType.Stream, BthProtoRfcomm);
        using var cancel = token.Register(() =>
        {
            try { socket.Dispose(); } catch { /* closing */ }
        });
        try
        {
            // Port 0 with a service class id: Winsock finds the channel with an SDP query to the phone.
            socket.Connect(new BluetoothEndPoint(address, ProtocolConstants.DoorbellUuid, 0));
        }
        catch (Exception) when (token.IsCancellationRequested)
        {
            throw new OperationCanceledException(token);
        }
        catch (SocketException e)
        {
            throw new IOException($"{e.Message} ({e.ErrorCode})", e);
        }
        // Answered: hang up (the doorbell carries nothing).
        try { socket.Shutdown(SocketShutdown.Both); } catch (SocketException) { /* the phone may have hung up first */ }
    }
}
