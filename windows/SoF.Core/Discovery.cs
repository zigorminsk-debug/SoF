using System.Net;
using System.Net.Sockets;
using System.Text;

namespace SoF.Core;

/// <summary>LAN-обнаружение: multicast-побудка (239.255.72.79:47543).</summary>
public sealed class Discovery
{
    public const string GroupAddress = "239.255.72.79";
    public const int Port = 47543;

    public sealed class Beacon
    {
        public string Number { get; init; }
        public string Name { get; init; }
        public string Host { get; init; }
        public int TcpPort { get; init; }
        public long Ts { get; init; }
    }

    private readonly string _selfNumber;
    private readonly string _displayName;
    private readonly int _tcpPort;
    private readonly Action<Beacon> _onBeacon;

    private UdpClient _udp;
    private CancellationTokenSource _cts;

    public Discovery(string selfNumber, string displayName, int tcpPort, Action<Beacon> onBeacon)
    {
        _selfNumber = selfNumber;
        _displayName = displayName;
        _tcpPort = tcpPort;
        _onBeacon = onBeacon;
    }

    public void Start()
    {
        if (_cts is not null) return;
        _cts = new CancellationTokenSource();
        try
        {
            _udp = new UdpClient();
            _udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            _udp.Client.Bind(new IPEndPoint(IPAddress.Any, Port));
            _udp.JoinMulticastGroup(IPAddress.Parse(GroupAddress));
        }
        catch (Exception e)
        {
            Logx.I("lan", $"multicast недоступен: {e.Message}");
            Stop();
            return;
        }
        var token = _cts.Token;
        _ = Task.Run(() => ListenLoop(token), token);
        _ = Task.Run(() => BeaconLoop(token), token);
    }

    public void Stop()
    {
        _cts?.Cancel();
        try { _udp?.DropMulticastGroup(IPAddress.Parse(GroupAddress)); } catch (Exception) { }
        try { _udp?.Dispose(); } catch (Exception) { }
        _udp = null;
        _cts = null;
    }

    private async Task ListenLoop(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            try
            {
                var result = await _udp.ReceiveAsync(token);
                var json = Js.Parse(Encoding.UTF8.GetString(result.Buffer));
                if (json.Str("sof") != "beacon") continue;
                var number = json.Str("number");
                if (string.IsNullOrEmpty(number) || number == _selfNumber) continue;
                _onBeacon?.Invoke(new Beacon
                {
                    Number = number,
                    Name = json.Str("name"),
                    Host = result.RemoteEndPoint.Address.ToString(),
                    TcpPort = json.Int("tcpPort"),
                    Ts = json.Long("ts")
                });
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception)
            {
                // сокет закрыт или мусорный пакет
            }
        }
    }

    private async Task BeaconLoop(CancellationToken token)
    {
        var group = new IPEndPoint(IPAddress.Parse(GroupAddress), Port);
        while (!token.IsCancellationRequested)
        {
            try
            {
                var payload = Encoding.UTF8.GetBytes(Js.Dump(Js.Obj(
                    ("sof", "beacon"),
                    ("v", 1),
                    ("number", _selfNumber),
                    ("name", _displayName),
                    ("tcpPort", _tcpPort),
                    ("ts", DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()))));
                await _udp.SendAsync(payload, group, token);
            }
            catch (Exception)
            {
                // сеть недоступна — повторим через 5 секунд
            }
            try
            {
                await Task.Delay(5000, token);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }
    }
}
