using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;

namespace SoF.Core;

/// <summary>
/// «Создание пары» через бесплатные публичные серверы: STUN узнаёт внешний адрес, а публичные
/// MQTT-брокеры передают офферы с кандидатами и зашифрованные кадры, пока прямой канал не поднялся.
///
/// Приватность: топик — хеш номера, содержимое — mailbox-конверт (E2E). Брокер видит только
/// факт и объём трафика.
/// </summary>
public sealed class Rendezvous : IDisposable
{
    public sealed record Candidate(string Host, int Port, string Kind)
    {
        public override string ToString() => $"{Kind}://{Host}:{Port}";
    }

    private readonly Identity _identity;
    private readonly Func<string> _displayName;
    private readonly Func<string> _fcmToken;
    private readonly Func<int> _tcpPort;
    private readonly Func<int> _udpPort;
    private readonly IReadOnlyList<string> _brokers;
    private readonly IReadOnlyList<string> _stunServers;
    private readonly Action<string, List<Candidate>> _onOffer;
    private readonly Action<string, int, byte[]> _onFrame;
    private readonly Action<string, Dictionary<string, object>> _onCallSignal;
    private readonly Action<string> _log;

    private CancellationTokenSource _cts;
    private MqttClient _client;
    private int _brokerIndex;
    private string _inbox;

    public Stun.Endpoint ExternalEndpoint { get; private set; }
    public string ConnectedBroker { get; private set; } = string.Empty;
    public bool IsConnected => _client?.Connected == true;
    public bool IsRunning => _cts is not null;

    public Rendezvous(
        Identity identity,
        Func<string> displayName,
        Func<string> fcmToken,
        Func<int> tcpPort,
        Func<int> udpPort,
        IReadOnlyList<string> brokers,
        IReadOnlyList<string> stunServers,
        Action<string, List<Candidate>> onOffer,
        Action<string, int, byte[]> onFrame,
        Action<string, Dictionary<string, object>> onCallSignal,
        Action<string> log)
    {
        _identity = identity;
        _displayName = displayName;
        _fcmToken = fcmToken;
        _tcpPort = tcpPort;
        _udpPort = udpPort;
        _brokers = brokers is { Count: > 0 } ? brokers : FreeServers.Brokers;
        _stunServers = stunServers is { Count: > 0 } ? stunServers : FreeServers.Stun;
        _onOffer = onOffer;
        _onFrame = onFrame;
        _onCallSignal = onCallSignal;
        _log = log;
        _inbox = TopicFor(identity.Number);
    }

    /// <summary>Топик собеседника: первые 24 hex-символа SHA-256 от номера.</summary>
    public static string TopicFor(string number)
    {
        var digest = Crypto.Hex(Crypto.Sha256(Encoding.UTF8.GetBytes(number)));
        return "sof/v1/r/" + digest[..24];
    }

    public void Start()
    {
        if (_cts is not null) return;
        _cts = new CancellationTokenSource();
        var token = _cts.Token;
        _log($"рандеву через free-серверы: STUN + MQTT ({_inbox})");
        _ = Task.Run(() => RefreshExternal(), token);
        _ = Task.Run(() => BrokerLoop(token), token);
    }

    public void Stop()
    {
        _cts?.Cancel();
        _cts = null;
        _client?.Close();
        _client = null;
        ConnectedBroker = string.Empty;
    }

    public void Dispose() => Stop();

    /// <summary>Обновляет внешний адрес через бесплатные STUN-серверы.</summary>
    public Stun.Endpoint RefreshExternal()
    {
        var endpoint = Stun.Discover(_stunServers);
        ExternalEndpoint = endpoint;
        if (endpoint is not null) _log($"внешний UDP: {endpoint.Host}:{endpoint.Port}");
        return endpoint;
    }

    /// <summary>Кандидаты, которые мы предлагаем собеседнику.</summary>
    public List<Candidate> LocalCandidates()
    {
        var result = new List<Candidate>();
        var tcp = _tcpPort();
        var udp = _udpPort();
        var external = ExternalEndpoint;
        if (external is not null)
        {
            result.Add(new Candidate(external.Host, udp, "udp"));
            result.Add(new Candidate(external.Host, tcp, "tcp"));
        }
        foreach (var address in LocalAddresses())
        {
            result.Add(new Candidate(address, tcp, "tcp"));
            result.Add(new Candidate(address, udp, "udp"));
        }
        return result;
    }

    /// <summary>Публикует оффер (кандидаты + метаданные) в инбокс собеседника.</summary>
    public bool PublishOffer(Contact contact)
    {
        var candidates = LocalCandidates()
            .Select(c => new Dictionary<string, object> { ["h"] = c.Host, ["p"] = c.Port, ["k"] = c.Kind })
            .ToList();
        var inner = new Dictionary<string, object>
        {
            ["t"] = "offer",
            ["n"] = _identity.Number,
            ["nm"] = _displayName(),
            ["fcm"] = _fcmToken(),
            ["ts"] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            ["c"] = candidates
        };
        return PublishSealed(contact, inner);
    }

    /// <summary>Отправляет зашифрованный кадр SoF через free-брокер (fallback-транспорт).</summary>
    public bool SendFrame(Contact contact, int frameType, byte[] payload)
    {
        var inner = new Dictionary<string, object>
        {
            ["t"] = "frame",
            ["ft"] = frameType,
            ["d"] = Crypto.B64(payload),
            ["ts"] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        };
        return PublishSealed(contact, inner);
    }

    /// <summary>Сигнализация звонка (invite/accept/reject/hangup) через free-брокер.</summary>
    public bool SendCallSignal(Contact contact, Dictionary<string, object> signal)
    {
        var inner = new Dictionary<string, object> { ["t"] = "call" };
        foreach (var pair in signal) inner[pair.Key] = pair.Value;
        return PublishSealed(contact, inner);
    }

    private bool PublishSealed(Contact contact, Dictionary<string, object> inner)
    {
        var client = _client;
        if (client is null || !client.Connected) return false;
        byte[] peerPublic;
        try
        {
            peerPublic = Crypto.Unhex(contact.PublicKeyHex);
        }
        catch (Exception)
        {
            return false;
        }
        if (peerPublic.Length != 65) return false;
        try
        {
            var keys = Mailbox.Keys(_identity, peerPublic, _identity.Number, contact.Number);
            var plaintext = Encoding.UTF8.GetBytes(Js.Dump(JsonObjectFrom(inner)));
            var envelope = Mailbox.Seal(keys, _identity, plaintext);
            var ok = client.Publish(TopicFor(contact.Number), Encoding.UTF8.GetBytes(Js.Dump(envelope)));
            if (!ok) _log($"не удалось опубликовать для {contact.Number}");
            return ok;
        }
        catch (Exception e)
        {
            _log($"publish: {e.Message}");
            return false;
        }
    }

    private static System.Text.Json.Nodes.JsonObject JsonObjectFrom(Dictionary<string, object> values)
    {
        var obj = new System.Text.Json.Nodes.JsonObject();
        foreach (var pair in values)
        {
            obj[pair.Key] = pair.Value switch
            {
                null => null,
                System.Collections.IEnumerable list when pair.Value is not string =>
                    new System.Text.Json.Nodes.JsonArray(
                        list.Cast<object>()
                            .Select(item => item is Dictionary<string, object> map ? JsonObjectFrom(map) : (System.Text.Json.Nodes.JsonNode)System.Text.Json.Nodes.JsonValue.Create(item))
                            .ToArray()),
                int number => System.Text.Json.Nodes.JsonValue.Create((long)number),
                _ => Js.ToNode(pair.Value)
            };
        }
        return obj;
    }

    private void BrokerLoop(CancellationToken token)
    {
        while (token.IsCancellationRequested == false)
        {
            var broker = _brokers[_brokerIndex % Math.Max(1, _brokers.Count)];
            _brokerIndex++;
            var separator = broker.LastIndexOf(':');
            var host = separator > 0 ? broker[..separator] : broker;
            var port = separator > 0 && int.TryParse(broker[(separator + 1)..], out var parsed) ? parsed : 1883;
            var clientId = "sof-" + _identity.Fingerprint[..Math.Min(10, _identity.Fingerprint.Length)] + "-" + Crypto.Hex(Crypto.RandomBytes(3));
            var connection = new MqttClient(host, port, clientId, (_, payload) => HandleMessage(payload), line => _log(line));
            if (!connection.Open())
            {
                Sleep(4000, token);
                continue;
            }
            _client = connection;
            ConnectedBroker = broker;
            connection.Subscribe(_inbox);
            Logx.I("rz", $"инбокс {_inbox} подписан на {broker}");
            if (ExternalEndpoint is null) RefreshExternal();
            var pingerCts = new CancellationTokenSource();
            _ = Task.Run(() =>
            {
                var lastPing = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                while (!pingerCts.IsCancellationRequested && connection.Connected)
                {
                    Sleep(1000, pingerCts.Token);
                    if (DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - lastPing > 25000)
                    {
                        connection.Ping();
                        lastPing = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                    }
                }
            }, pingerCts.Token);
            connection.Loop();
            pingerCts.Cancel();
            _client = null;
            ConnectedBroker = string.Empty;
            connection.Close();
            if (!token.IsCancellationRequested) Sleep(3000, token);
        }
    }

    private void HandleMessage(byte[] payload)
    {
        try
        {
            var envelope = Js.Parse(Encoding.UTF8.GetString(payload));
            var opened = Mailbox.Open(_identity, envelope);
            if (opened is null)
            {
                _log("конверт не расшифровался (чужой?)");
                return;
            }
            var (from, plain) = opened.Value;
            var inner = Js.Parse(Encoding.UTF8.GetString(plain));
            switch (inner.Str("t"))
            {
                case "offer":
                    var candidates = new List<Candidate>();
                    if (inner["c"] is System.Text.Json.Nodes.JsonArray array)
                    {
                        foreach (var item in array)
                        {
                            if (item is not System.Text.Json.Nodes.JsonObject json) continue;
                            var host = json.Str("h");
                            var portValue = json.Int("p");
                            var kind = json.Str("k");
                            if (host.Length == 0 || portValue == 0) continue;
                            candidates.Add(new Candidate(host, portValue, kind));
                        }
                    }
                    _onOffer(from, candidates);
                    break;
                case "frame":
                    var frameType = inner.Int("ft");
                    byte[] data;
                    try
                    {
                        data = Crypto.UnB64(inner.Str("d"));
                    }
                    catch (Exception)
                    {
                        return;
                    }
                    _onFrame(from, frameType, data);
                    break;
                case "call":
                    var signal = new Dictionary<string, object>();
                    foreach (var pair in inner)
                    {
                        signal[pair.Key] = pair.Value?.ToJsonString()?.Trim('"') ?? string.Empty;
                    }
                    _onCallSignal(from, signal);
                    break;
                default:
                    _log($"неизвестный тип сообщения: {inner.Str("t")}");
                    break;
            }
        }
        catch (Exception e)
        {
            _log($"handleMessage: {e.Message}");
        }
    }

    private static List<string> LocalAddresses()
    {
        var result = new List<string>();
        try
        {
            foreach (var networkInterface in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (networkInterface.OperationalStatus != OperationalStatus.Up) continue;
                if (networkInterface.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (var address in networkInterface.GetIPProperties().UnicastAddresses)
                {
                    if (address.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    if (IPAddress.IsLoopback(address.Address)) continue;
                    result.Add(address.Address.ToString());
                }
            }
        }
        catch (Exception e)
        {
            Logx.I("rz", $"localAddresses: {e.Message}");
        }
        return result;
    }

    private static void Sleep(int ms, CancellationToken token)
    {
        try
        {
            Task.Delay(ms, token).Wait(token);
        }
        catch (Exception)
        {
            // отмена — нормальный выход
        }
    }
}
