using System.Text;
using System.Text.Json.Nodes;

namespace SoF.Core;

/// <summary>Разобранный HELLO / HELLO_ACK.</summary>
public sealed class HelloInfo
{
    public string Number { get; init; }
    public byte[] IdPub { get; init; }
    public byte[] EphPub { get; init; }
    public byte[] Nonce { get; init; }
    public byte[] Signature { get; init; }
    public string Name { get; init; }
    public int TcpPort { get; init; }
    public int UdpPort { get; init; }
    public string FcmToken { get; init; }
    public long Ts { get; init; }
}

/// <summary>Построение и разбор payload'ов SoF/1 (docs/PROTOCOL.md).</summary>
public static class Protocol
{
    public const int Version = 1;

    public static byte[] JsonBytes(JsonObject obj) => Encoding.UTF8.GetBytes(obj.ToJsonString());

    public static JsonObject ParseJson(byte[] payload) => Js.Parse(Encoding.UTF8.GetString(payload));

    // ---- рукопожатие --------------------------------------------------------

    public static byte[] EncodeHello(
        Identity identity,
        byte[] ephPub,
        byte[] nonce,
        string name,
        int tcpPort,
        int udpPort,
        string fcmToken)
    {
        var ephHex = Crypto.Hex(ephPub);
        var nonceHex = Crypto.Hex(nonce);
        var signature = identity.Sign(Identity.HelloSignatureData(identity.Number, ephHex, nonceHex));
        var json = Js.Obj(
            ("v", Version),
            ("number", identity.Number),
            ("idPub", Crypto.Hex(identity.PublicBytes)),
            ("ephPub", ephHex),
            ("nonce", nonceHex),
            ("sig", Crypto.Hex(signature)),
            ("name", name ?? string.Empty),
            ("tcpPort", tcpPort),
            ("udpPort", udpPort),
            ("fcm", fcmToken ?? string.Empty),
            ("ts", DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()));
        return JsonBytes(json);
    }

    public static HelloInfo ParseHello(byte[] payload)
    {
        var json = ParseJson(payload);
        var info = new HelloInfo
        {
            Number = json.Str("number"),
            IdPub = Crypto.Unhex(json.Str("idPub")),
            EphPub = Crypto.Unhex(json.Str("ephPub")),
            Nonce = Crypto.Unhex(json.Str("nonce")),
            Signature = Crypto.Unhex(json.Str("sig")),
            Name = json.Str("name"),
            TcpPort = json.Int("tcpPort"),
            UdpPort = json.Int("udpPort"),
            FcmToken = json.Str("fcm"),
            Ts = json.Long("ts")
        };
        if (info.IdPub.Length != 65) throw new ArgumentException("bad idPub");
        if (info.EphPub.Length != 65) throw new ArgumentException("bad ephPub");
        if (info.Nonce.Length != 16) throw new ArgumentException("bad nonce");
        return info;
    }

    public static bool VerifyHello(HelloInfo info)
    {
        if (Identity.NumberFor(info.IdPub) != info.Number) return false;
        var data = Identity.HelloSignatureData(info.Number, Crypto.Hex(info.EphPub), Crypto.Hex(info.Nonce));
        return Identity.Verify(info.IdPub, data, info.Signature);
    }

    // ---- сообщения ----------------------------------------------------------

    public static byte[] Text(string id, long ts, string body) =>
        JsonBytes(Js.Obj(("id", id), ("ts", ts), ("body", body)));

    public static byte[] Delivered(string id) => JsonBytes(Js.Obj(("id", id)));

    public static byte[] Typing(bool on) => JsonBytes(Js.Obj(("on", on)));

    public static byte[] Ping(long ts) => JsonBytes(Js.Obj(("t", ts)));

    // ---- файлы --------------------------------------------------------------

    public static byte[] FileOffer(string id, string name, long size, string sha256, string mime) =>
        JsonBytes(Js.Obj(("id", id), ("name", name), ("size", size), ("sha256", sha256), ("mime", mime)));

    public static byte[] FileChunk(string id, long offset, byte[] data, int length)
    {
        var idBytes = Encoding.UTF8.GetBytes(id);
        if (idBytes.Length > 255) throw new ArgumentException("file id too long");
        var result = new byte[1 + idBytes.Length + 8 + length];
        result[0] = (byte)idBytes.Length;
        Buffer.BlockCopy(idBytes, 0, result, 1, idBytes.Length);
        var pos = 1 + idBytes.Length;
        for (var i = 7; i >= 0; i--) result[pos++] = (byte)(offset >> (i * 8));
        Buffer.BlockCopy(data, 0, result, pos, length);
        return result;
    }

    public sealed class FileChunkData
    {
        public string Id { get; init; }
        public long Offset { get; init; }
        public byte[] Data { get; init; }
    }

    public static FileChunkData ParseFileChunk(byte[] payload)
    {
        var idLength = payload[0];
        var id = Encoding.UTF8.GetString(payload, 1, idLength);
        long offset = 0;
        for (var i = 0; i < 8; i++) offset = (offset << 8) | payload[1 + idLength + i];
        var start = 1 + idLength + 8;
        return new FileChunkData { Id = id, Offset = offset, Data = payload[start..] };
    }

    public static byte[] FileResult(string id, string status, long offset) =>
        JsonBytes(Js.Obj(("id", id), ("status", status), ("offset", offset)));

    public static byte[] FileDone(string id, string sha256) =>
        JsonBytes(Js.Obj(("id", id), ("sha256", sha256)));

    // ---- звонки -------------------------------------------------------------

    /// <summary>
    /// Приглашение в звонок. `mh` — адрес, куда собеседнику слать медиа (внешний из STUN),
    /// `mh2` — запасной (локальный). Без них звонок работал только внутри LAN.
    /// </summary>
    public static byte[] CallInvite(string callId, int mediaPort, string mediaHost = "", string altHost = "") =>
        JsonBytes(Js.Obj(("callId", callId), ("mediaPort", mediaPort), ("mh", mediaHost), ("mh2", altHost)));

    public static byte[] CallAccept(string callId, int mediaPort, string mediaHost = "", string altHost = "") =>
        JsonBytes(Js.Obj(("callId", callId), ("mediaPort", mediaPort), ("mh", mediaHost), ("mh2", altHost)));

    public static byte[] CallReject(string callId, string reason) =>
        JsonBytes(Js.Obj(("callId", callId), ("reason", reason)));

    public static byte[] CallHangup(string callId) => JsonBytes(Js.Obj(("callId", callId)));

    // ---- релей --------------------------------------------------------------

    public static byte[] RelayMsg(string to, string id, JsonObject envelope, int ttlSeconds) =>
        JsonBytes(Js.Obj(("to", to), ("id", id), ("blob", envelope.ToJsonString()), ("ttl", ttlSeconds)));

    public static byte[] RelayResult(string id, string status) =>
        JsonBytes(Js.Obj(("id", id), ("status", status)));

    public static byte[] RelayPresence(string number, bool fcmAvailable) =>
        JsonBytes(Js.Obj(("number", number), ("fcm", fcmAvailable)));

    // ---- push-побудка -------------------------------------------------------

    public static Dictionary<string, string> KnockData(
        string from, string fromName, JsonObject envelope, IEnumerable<string> endpoints)
    {
        var data = new Dictionary<string, string>
        {
            ["sof"] = "knock",
            ["v"] = Version.ToString(),
            ["from"] = from,
            ["name"] = fromName ?? string.Empty,
            ["ep"] = Js.Dump(new JsonArray(endpoints.Select(e => (JsonNode)JsonValue.Create(e)).ToArray())),
            ["ts"] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds().ToString()
        };
        if (envelope is not null) data["blob"] = envelope.ToJsonString();
        return data;
    }
}
