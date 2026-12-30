namespace SoF.Core;

/// <summary>Контакт: номер, публичный ключ, push-токен, известные точки входа.</summary>
public sealed class Contact
{
    public string Number { get; set; }
    public string PublicKeyHex { get; set; } = string.Empty;
    public string Name { get; set; } = string.Empty;
    public string FcmToken { get; set; } = string.Empty;
    public List<string> Endpoints { get; set; } = new();
    public long AddedAt { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    public long LastSeen { get; set; }
    public bool Verified { get; set; }

    public string DisplayName => string.IsNullOrWhiteSpace(Name) ? Number : Name;
}

/// <summary>Сообщение истории (текст или файл).</summary>
public sealed class StoredMessage
{
    public string Id { get; set; }
    public string Peer { get; set; }
    public long Ts { get; set; }
    public bool Outgoing { get; set; }
    public string Kind { get; set; } = "text";
    public string Body { get; set; } = string.Empty;
    public string Status { get; set; } = "pending";
    public string FilePath { get; set; }
    public string FileName { get; set; }
    public long FileSize { get; set; }
    public long Progress { get; set; } = -1;
}

/// <summary>Недоставленный mailbox-конверт.</summary>
public sealed class OutboxItem
{
    public string Id { get; set; }
    public string Peer { get; set; }
    public string EnvelopeJson { get; set; }
    public long CreatedAt { get; set; }
    public int Attempts { get; set; }
    public long NextAttemptAt { get; set; }
}

public sealed class AppSettings
{
    public string DisplayName { get; set; } = string.Empty;
    public int TcpPort { get; set; } = 47544;
    public int UdpPort { get; set; } = 47545;
    public bool DiscoveryEnabled { get; set; } = true;
    public bool RelayEnabled { get; set; } = true;
    public bool AutoAcceptFiles { get; set; } = true;
    public string FirebaseClientJson { get; set; } = string.Empty;
    public string ServiceAccountJson { get; set; } = string.Empty;

    /// <summary>Разрешить «создание пары» через бесплатные публичные серверы (STUN + MQTT).</summary>
    public bool RendezvousEnabled { get; set; } = true;

    /// <summary>Свои MQTT-брокеры через запятую; пусто — бесплатные по умолчанию.</summary>
    public string Brokers { get; set; } = string.Empty;

    /// <summary>Свои STUN-серверы через запятую; пусто — бесплатные по умолчанию.</summary>
    public string StunServers { get; set; } = string.Empty;

    public List<string> BrokerList() => FreeServers.ParseList(Brokers, FreeServers.Brokers);

    public List<string> StunList() => FreeServers.ParseList(StunServers, FreeServers.Stun);
}
