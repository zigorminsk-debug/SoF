using System.Net.Sockets;
using System.Text;

namespace SoF.Core;

/// <summary>
/// Кодек MQTT 3.1.1 (минимум для рандеву): CONNECT, PUBLISH QoS1, SUBSCRIBE, PINGREQ.
/// Брокеры публичные и бесплатные — авторизации нет, поэтому содержимое всегда зашифровано.
/// </summary>
public static class MqttCodec
{
    public const int Connect = 1;
    public const int Connack = 2;
    public const int Publish = 3;
    public const int Puback = 4;
    public const int Subscribe = 8;
    public const int Suback = 9;
    public const int Pingreq = 12;
    public const int Pingresp = 13;
    public const int Disconnect = 14;

    public sealed record Packet(int Type, int Flags, byte[] Body);

    public static byte[] EncodeRemainingLength(int length)
    {
        var value = length;
        var output = new List<byte>(4);
        do
        {
            var digit = value % 128;
            value /= 128;
            if (value > 0) digit |= 0x80;
            output.Add((byte)digit);
        } while (value > 0);
        return output.ToArray();
    }

    public static int ReadRemainingLength(Stream input)
    {
        var multiplier = 1;
        var value = 0;
        var read = 0;
        while (true)
        {
            var digit = input.ReadByte();
            if (digit < 0) throw new EndOfStreamException("mqtt: stream closed");
            value += (digit & 0x7F) * multiplier;
            multiplier *= 128;
            read++;
            if ((digit & 0x80) == 0) break;
            if (read > 4) throw new IOException("mqtt: bad remaining length");
        }
        return value;
    }

    public static byte[] EncodeUtf8(string text)
    {
        var bytes = Encoding.UTF8.GetBytes(text);
        var output = new byte[2 + bytes.Length];
        output[0] = (byte)(bytes.Length >> 8);
        output[1] = (byte)bytes.Length;
        Buffer.BlockCopy(bytes, 0, output, 2, bytes.Length);
        return output;
    }

    public static byte[] EncodeConnect(string clientId, int keepAliveSeconds = 60)
    {
        var variableHeader = Crypto.Concat(
            EncodeUtf8("MQTT"),
            new byte[] { 4, 0x02 }, // уровень 3.1.1, clean session
            new byte[] { (byte)(keepAliveSeconds >> 8), (byte)keepAliveSeconds });
        var payload = EncodeUtf8(clientId);
        var body = Crypto.Concat(variableHeader, payload);
        return Crypto.Concat(new[] { (byte)(Connect << 4) }, EncodeRemainingLength(body.Length), body);
    }

    public static byte[] EncodeSubscribe(int packetId, string topic, int qos = 1)
    {
        var body = Crypto.Concat(
            new[] { (byte)(packetId >> 8), (byte)packetId },
            EncodeUtf8(topic),
            new[] { (byte)qos });
        return Crypto.Concat(new[] { (byte)((Subscribe << 4) | 0x02) }, EncodeRemainingLength(body.Length), body);
    }

    public static byte[] EncodePublish(string topic, byte[] payload, int qos, int packetId)
    {
        var topicBytes = EncodeUtf8(topic);
        var body = qos > 0
            ? Crypto.Concat(topicBytes, new[] { (byte)(packetId >> 8), (byte)packetId }, payload)
            : Crypto.Concat(topicBytes, payload);
        var header = (byte)((Publish << 4) | (qos << 1));
        return Crypto.Concat(new[] { header }, EncodeRemainingLength(body.Length), body);
    }

    public static byte[] EncodePingreq() => new[] { (byte)(Pingreq << 4), (byte)0 };

    public static byte[] EncodeDisconnect() => new[] { (byte)(Disconnect << 4), (byte)0 };

    public static byte[] EncodePuback(int packetId) =>
        new[] { (byte)(Puback << 4), (byte)2, (byte)(packetId >> 8), (byte)packetId };

    public static Packet ReadPacket(Stream input)
    {
        var first = input.ReadByte();
        if (first < 0) throw new EndOfStreamException("mqtt: stream closed");
        var remaining = ReadRemainingLength(input);
        var body = new byte[remaining];
        var read = 0;
        while (read < remaining)
        {
            var n = input.Read(body, read, remaining - read);
            if (n <= 0) throw new EndOfStreamException("mqtt: short packet");
            read += n;
        }
        return new Packet((first >> 4) & 0x0F, first & 0x0F, body);
    }

    /// <summary>Разбирает PUBLISH: тема, (packetId), payload.</summary>
    public static (string Topic, int PacketId, byte[] Payload) ParsePublish(Packet packet)
    {
        var qos = (packet.Flags >> 1) & 0x03;
        var topicLength = (packet.Body[0] << 8) | packet.Body[1];
        var topic = Encoding.UTF8.GetString(packet.Body, 2, topicLength);
        var offset = 2 + topicLength;
        var packetId = 0;
        if (qos > 0)
        {
            packetId = (packet.Body[offset] << 8) | packet.Body[offset + 1];
            offset += 2;
        }
        var payload = new byte[packet.Body.Length - offset];
        Buffer.BlockCopy(packet.Body, offset, payload, 0, payload.Length);
        return (topic, packetId, payload);
    }
}

/// <summary>Минимальный MQTT-клиент: CONNECT, SUBSCRIBE, PUBLISH QoS1, PINGREQ, приём сообщений.</summary>
public sealed class MqttClient : IDisposable
{
    private readonly string _host;
    private readonly int _port;
    private readonly string _clientId;
    private readonly Action<string, byte[]> _onMessage;
    private readonly Action<string> _log;
    private readonly object _writeLock = new();

    private TcpClient _tcp;
    private NetworkStream _stream;
    private int _packetCounter = 1;
    private volatile bool _closed;

    public bool Connected { get; private set; }
    public string Host => _host;

    public MqttClient(string host, int port, string clientId, Action<string, byte[]> onMessage, Action<string> log)
    {
        _host = host;
        _port = port;
        _clientId = clientId;
        _onMessage = onMessage;
        _log = log;
    }

    public bool Open(int timeoutMs = 6000)
    {
        try
        {
            _tcp = new TcpClient { NoDelay = true };
            var task = _tcp.ConnectAsync(_host, _port).AsTask();
            if (!task.Wait(timeoutMs)) throw new IOException("timeout");
            _stream = _tcp.GetStream();
            _stream.ReadTimeout = 0;
            Send(MqttCodec.EncodeConnect(_clientId));
            var connack = MqttCodec.ReadPacket(_stream);
            if (connack.Type != MqttCodec.Connack)
            {
                _log($"{_host}: не CONNACK (тип {connack.Type})");
                Close();
                return false;
            }
            var returnCode = connack.Body.Length >= 2 ? connack.Body[1] : -1;
            if (returnCode != 0)
            {
                _log($"{_host}: CONNACK код {returnCode}");
                Close();
                return false;
            }
            Connected = true;
            _log($"подключились к free-брокеру {_host}:{_port}");
            return true;
        }
        catch (Exception e)
        {
            _log($"{_host}: {e.Message}");
            Close();
            return false;
        }
    }

    public bool Subscribe(string topic)
    {
        try
        {
            Send(MqttCodec.EncodeSubscribe(NextPacketId(), topic));
            return true;
        }
        catch (Exception e)
        {
            _log($"subscribe: {e.Message}");
            return false;
        }
    }

    public bool Publish(string topic, byte[] payload, int qos = 1)
    {
        if (!Connected) return false;
        try
        {
            Send(MqttCodec.EncodePublish(topic, payload, qos, NextPacketId()));
            return true;
        }
        catch (Exception e)
        {
            _log($"publish: {e.Message}");
            Connected = false;
            return false;
        }
    }

    public void Ping()
    {
        try
        {
            Send(MqttCodec.EncodePingreq());
        }
        catch (Exception)
        {
            Connected = false;
        }
    }

    /// <summary>Блокирующий цикл чтения; выходит при закрытии или ошибке.</summary>
    public void Loop()
    {
        var stream = _stream;
        if (stream is null) return;
        while (!_closed && Connected)
        {
            try
            {
                var packet = MqttCodec.ReadPacket(stream);
                if (packet.Type == MqttCodec.Publish)
                {
                    var (topic, packetId, payload) = MqttCodec.ParsePublish(packet);
                    _onMessage(topic, payload);
                    if (packetId > 0) Send(MqttCodec.EncodePuback(packetId));
                }
            }
            catch (Exception e)
            {
                if (!_closed) _log($"{_host}: обрыв ({e.Message})");
                break;
            }
        }
        Connected = false;
    }

    public void Close()
    {
        _closed = true;
        Connected = false;
        try
        {
            if (_stream is not null && _tcp is { Connected: true }) Send(MqttCodec.EncodeDisconnect());
        }
        catch (Exception)
        {
            // игнорируем
        }
        try
        {
            _tcp?.Close();
        }
        catch (Exception)
        {
            // игнорируем
        }
        _tcp = null;
        _stream = null;
    }

    public void Dispose() => Close();

    private int NextPacketId()
    {
        _packetCounter = _packetCounter >= 65535 ? 1 : _packetCounter + 1;
        return _packetCounter;
    }

    private void Send(byte[] bytes)
    {
        var stream = _stream ?? throw new IOException("mqtt: not connected");
        lock (_writeLock)
        {
            stream.Write(bytes, 0, bytes.Length);
            stream.Flush();
        }
    }
}
