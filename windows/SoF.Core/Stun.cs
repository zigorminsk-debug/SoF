using System.Net;
using System.Net.Sockets;

namespace SoF.Core;

/// <summary>
/// Минимальный STUN-клиент (RFC 5389, Binding Request) на бесплатных публичных серверах.
/// Нужен, чтобы узнать свой внешний адрес:порт и предложить его собеседнику в рандеву.
/// </summary>
public static class Stun
{
    private const int Magic = 0x2112A442;
    private const int TypeBindingRequest = 0x0001;
    private const int TypeBindingSuccess = 0x0101;
    private const int AttrMappedAddress = 0x0001;
    private const int AttrXorMappedAddress = 0x0020;

    public static IReadOnlyList<string> DefaultServers => FreeServers.Stun;

    public sealed record Endpoint(string Host, int Port, int LocalPort)
    {
        public override string ToString() => $"{Host}:{Port} (local {LocalPort})";
    }

    public static byte[] BuildBindingRequest(byte[] transactionId)
    {
        if (transactionId.Length != 12) throw new ArgumentException("transaction id must be 12 bytes");
        var packet = new byte[20];
        packet[0] = 0x00;
        packet[1] = TypeBindingRequest;
        // длина атрибутов = 0 (packet[2..3])
        packet[4] = unchecked((byte)(Magic >> 24));
        packet[5] = unchecked((byte)(Magic >> 16));
        packet[6] = unchecked((byte)(Magic >> 8));
        packet[7] = unchecked((byte)Magic);
        Buffer.BlockCopy(transactionId, 0, packet, 8, 12);
        return packet;
    }

    /// <summary>Разбирает Binding Success Response и достаёт внешний адрес:порт.</summary>
    public static Endpoint ParseBindingResponse(byte[] packet, int localPort = 0)
    {
        if (packet.Length < 20) return null;
        var type = (packet[0] << 8) | packet[1];
        if (type != TypeBindingSuccess) return null;
        var length = (packet[2] << 8) | packet[3];
        var offset = 20;
        var end = Math.Min(packet.Length, 20 + length);
        while (offset + 4 <= end)
        {
            var attrType = (packet[offset] << 8) | packet[offset + 1];
            var attrLength = (packet[offset + 2] << 8) | packet[offset + 3];
            var valueStart = offset + 4;
            if (valueStart + attrLength > end) break;
            if ((attrType == AttrXorMappedAddress || attrType == AttrMappedAddress) && attrLength >= 8)
            {
                var family = packet[valueStart + 1];
                if (family == 0x01)
                {
                    var port = (packet[valueStart + 2] << 8) | packet[valueStart + 3];
                    var address = new byte[4];
                    Buffer.BlockCopy(packet, valueStart + 4, address, 0, 4);
                    if (attrType == AttrXorMappedAddress)
                    {
                        port ^= Magic >> 16;
                        address[0] ^= unchecked((byte)(Magic >> 24));
                        address[1] ^= unchecked((byte)(Magic >> 16));
                        address[2] ^= unchecked((byte)(Magic >> 8));
                        address[3] ^= unchecked((byte)Magic);
                    }
                    var host = new IPAddress(address).ToString();
                    return new Endpoint(host, port, localPort);
                }
            }
            offset = valueStart + ((attrLength + 3) & ~3);
        }
        return null;
    }

    /// <summary>Спрашивает конкретный сервер. Возвращает внешний адрес и локальный порт сокета.</summary>
    public static Endpoint Query(string server, int timeoutMs = 1500)
    {
        var host = server.Contains(':') ? server[..server.LastIndexOf(':')] : server;
        var portText = server.Contains(':') ? server[(server.LastIndexOf(':') + 1)..] : "3478";
        var port = int.TryParse(portText, out var parsed) ? parsed : 3478;
        try
        {
            using var udp = new UdpClient();
            udp.Client.ReceiveTimeout = timeoutMs;
            udp.Connect(host, port);
            var request = BuildBindingRequest(Crypto.RandomBytes(12));
            udp.Send(request, request.Length);
            var remote = new IPEndPoint(IPAddress.Any, 0);
            var response = udp.Receive(ref remote);
            var localPort = ((IPEndPoint)udp.Client.LocalEndPoint).Port;
            return ParseBindingResponse(response, localPort);
        }
        catch (Exception e)
        {
            Logx.I("stun", $"{server}: {e.Message}");
            return null;
        }
    }

    /// <summary>Первый успешный ответ среди бесплатных серверов.</summary>
    public static Endpoint Discover(IEnumerable<string> servers = null)
    {
        foreach (var server in servers ?? DefaultServers)
        {
            var endpoint = Query(server);
            if (endpoint is not null)
            {
                Logx.I("stun", $"внешний адрес: {endpoint} (через {server})");
                return endpoint;
            }
        }
        Logx.I("stun", "не удалось определить внешний адрес (STUN недоступен)");
        return null;
    }
}
