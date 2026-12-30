namespace SoF.Core;

/// <summary>
/// Бесплатные публичные серверы, которые SoF использует для «создания пары» (рандеву).
/// Своего сервера у приложения нет.
///
/// STUN — только узнаём свой внешний адрес:порт (RFC 5389, без регистрации).
/// MQTT — публичные брокеры без авторизации: обмен офферами и зашифрованными кадрами.
/// Топик — хеш номера, содержимое — mailbox-конверт (E2E), брокер читать не может.
/// </summary>
public static class FreeServers
{
    public static readonly IReadOnlyList<string> Stun = new[]
    {
        "stun.l.google.com:19302",
        "stun1.l.google.com:19302",
        "stun.cloudflare.com:3478",
        "stun.nextcloud.com:3478"
    };

    public static readonly IReadOnlyList<string> Brokers = new[]
    {
        "broker.hivemq.com:1883",
        "test.mosquitto.org:1883",
        "broker.emqx.io:1883"
    };

    public static List<string> ParseList(string value, IReadOnlyList<string> fallback)
    {
        var items = (value ?? string.Empty)
            .Split(new[] { ',', '\n', ' ', ';' }, StringSplitOptions.RemoveEmptyEntries)
            .Select(x => x.Trim())
            .Where(x => x.Length > 0)
            .ToList();
        return items.Count == 0 ? fallback.ToList() : items;
    }
}
