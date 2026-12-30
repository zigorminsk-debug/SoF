using System.Text;
using System.Text.Json.Nodes;

namespace SoF.Core;

/// <summary>
/// Хранилище состояния Windows-версии: %APPDATA%\SoF. Форматы совпадают с Android
/// (JSON/JSONL), чтобы состояние можно было переносить вручную.
/// </summary>
public sealed class Store
{
    private readonly string _root;
    private readonly string _messagesDir;
    private readonly string _identityFile;
    private readonly string _contactsFile;
    private readonly string _settingsFile;
    private readonly string _outboxFile;
    private readonly string _logFile;

    public string FilesDir { get; }

    public Store(string rootOverride = null)
    {
        _root = rootOverride ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "SoF");
        Directory.CreateDirectory(_root);
        FilesDir = Path.Combine(_root, "files");
        Directory.CreateDirectory(FilesDir);
        _messagesDir = Path.Combine(_root, "messages");
        Directory.CreateDirectory(_messagesDir);
        _identityFile = Path.Combine(_root, "identity.json");
        _contactsFile = Path.Combine(_root, "contacts.json");
        _settingsFile = Path.Combine(_root, "settings.json");
        _outboxFile = Path.Combine(_root, "outbox.jsonl");
        _logFile = Path.Combine(_root, "log.txt");
    }

    public string RootPath => _root;

    // ---- идентичность -------------------------------------------------------

    public Identity LoadOrCreateIdentity()
    {
        if (File.Exists(_identityFile))
        {
            try
            {
                var json = Js.Parse(File.ReadAllText(_identityFile));
                return Identity.FromKeys(Crypto.UnB64(json.Str("priv")), Crypto.Unhex(json.Str("pub")));
            }
            catch (Exception e)
            {
                Logx.I("store", $"identity повреждена: {e.Message}");
            }
        }
        var identity = Identity.Generate();
        SaveIdentity(identity);
        return identity;
    }

    public void SaveIdentity(Identity identity)
    {
        using var ecdsa = System.Security.Cryptography.ECDsa.Create();
        var json = Js.Dump(Js.Obj(
            ("v", 1),
            ("number", identity.Number),
            ("pub", Crypto.Hex(identity.PublicBytes)),
            ("export", identity.Export())));
        File.WriteAllText(_identityFile, json);
    }

    public void ReplaceIdentity(Identity identity)
    {
        SaveIdentity(identity);
        foreach (var file in Directory.GetFiles(_messagesDir)) File.Delete(file);
        if (File.Exists(_outboxFile)) File.Delete(_outboxFile);
        if (File.Exists(_contactsFile)) File.Delete(_contactsFile);
    }

    // ---- настройки ----------------------------------------------------------

    public AppSettings Settings()
    {
        if (!File.Exists(_settingsFile)) return new AppSettings();
        try
        {
            var json = Js.Parse(File.ReadAllText(_settingsFile));
            return new AppSettings
            {
                DisplayName = json.Str("displayName"),
                TcpPort = json.Int("tcpPort", 47544),
                UdpPort = json.Int("udpPort", 47545),
                DiscoveryEnabled = json.Bool("discoveryEnabled", true),
                RelayEnabled = json.Bool("relayEnabled", true),
                AutoAcceptFiles = json.Bool("autoAcceptFiles", true),
                FirebaseClientJson = json.Str("firebaseClientJson"),
                ServiceAccountJson = json.Str("serviceAccountJson"),
                RendezvousEnabled = json.Bool("rendezvousEnabled", true),
                Brokers = json.Str("brokers"),
                StunServers = json.Str("stunServers")
            };
        }
        catch (Exception)
        {
            return new AppSettings();
        }
    }

    public void SaveSettings(AppSettings settings)
    {
        var json = Js.Dump(Js.Obj(
            ("displayName", settings.DisplayName),
            ("tcpPort", settings.TcpPort),
            ("udpPort", settings.UdpPort),
            ("discoveryEnabled", settings.DiscoveryEnabled),
            ("relayEnabled", settings.RelayEnabled),
            ("autoAcceptFiles", settings.AutoAcceptFiles),
            ("firebaseClientJson", settings.FirebaseClientJson),
            ("serviceAccountJson", settings.ServiceAccountJson),
            ("rendezvousEnabled", settings.RendezvousEnabled),
            ("brokers", settings.Brokers),
            ("stunServers", settings.StunServers)));
        File.WriteAllText(_settingsFile, json);
    }

    // ---- контакты -----------------------------------------------------------

    public List<Contact> Contacts()
    {
        if (!File.Exists(_contactsFile)) return new List<Contact>();
        try
        {
            if (JsonNode.Parse(File.ReadAllText(_contactsFile)) is not JsonArray array) return new List<Contact>();
            var result = new List<Contact>();
            foreach (var item in array)
            {
                if (item is not JsonObject json) continue;
                var number = json.Str("number");
                if (string.IsNullOrEmpty(number)) continue;
                result.Add(new Contact
                {
                    Number = number,
                    PublicKeyHex = json.Str("publicKeyHex"),
                    Name = json.Str("name"),
                    FcmToken = json.Str("fcmToken"),
                    Endpoints = json.StrList("endpoints"),
                    AddedAt = json.Long("addedAt"),
                    LastSeen = json.Long("lastSeen"),
                    Verified = json.Bool("verified")
                });
            }
            return result;
        }
        catch (Exception)
        {
            return new List<Contact>();
        }
    }

    public void SaveContacts(IEnumerable<Contact> contacts)
    {
        var array = new JsonArray();
        foreach (var c in contacts)
        {
            array.Add(Js.Obj(
                ("number", c.Number),
                ("publicKeyHex", c.PublicKeyHex),
                ("name", c.Name),
                ("fcmToken", c.FcmToken),
                ("endpoints", new JsonArray(c.Endpoints.Select(e => (JsonNode)JsonValue.Create(e)).ToArray())),
                ("addedAt", c.AddedAt),
                ("lastSeen", c.LastSeen),
                ("verified", c.Verified)));
        }
        File.WriteAllText(_contactsFile, array.ToJsonString());
    }

    public Contact Contact(string number) => Contacts().FirstOrDefault(c => c.Number == number);

    public void UpsertContact(Contact contact)
    {
        var list = Contacts();
        var index = list.FindIndex(c => c.Number == contact.Number);
        if (index >= 0) list[index] = contact; else list.Add(contact);
        SaveContacts(list);
    }

    public void RememberEndpoint(string number, string endpoint)
    {
        if (string.IsNullOrWhiteSpace(endpoint)) return;
        var contact = Contact(number);
        if (contact is null) return;
        if (!contact.Endpoints.Contains(endpoint))
        {
            contact.Endpoints.Add(endpoint);
            if (contact.Endpoints.Count > 6)
            {
                contact.Endpoints = contact.Endpoints.Skip(contact.Endpoints.Count - 6).ToList();
            }
        }
        contact.LastSeen = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        UpsertContact(contact);
    }

    // ---- сообщения ----------------------------------------------------------

    private string MessagesFile(string peer)
    {
        var safe = new string(peer.Select(ch => char.IsLetterOrDigit(ch) ? ch : '_').ToArray());
        return Path.Combine(_messagesDir, $"m_{safe}.jsonl");
    }

    private static JsonObject Serialize(StoredMessage m) => Js.Obj(
        ("id", m.Id),
        ("peer", m.Peer),
        ("ts", m.Ts),
        ("outgoing", m.Outgoing),
        ("kind", m.Kind),
        ("body", m.Body),
        ("status", m.Status),
        ("filePath", m.FilePath),
        ("fileName", m.FileName),
        ("fileSize", m.FileSize));

    public void AppendMessage(StoredMessage message)
    {
        var line = Serialize(message).ToJsonString();
        File.AppendAllText(MessagesFile(message.Peer), line + "\n", Encoding.UTF8);
    }

    public List<StoredMessage> Messages(string peer, int limit = 500)
    {
        var file = MessagesFile(peer);
        if (!File.Exists(file)) return new List<StoredMessage>();
        var result = new List<StoredMessage>();
        try
        {
            foreach (var line in File.ReadAllLines(file))
            {
                if (string.IsNullOrWhiteSpace(line)) continue;
                var json = Js.Parse(line);
                result.Add(new StoredMessage
                {
                    Id = json.Str("id"),
                    Peer = json.Str("peer"),
                    Ts = json.Long("ts"),
                    Outgoing = json.Bool("outgoing"),
                    Kind = json.Str("kind", "text"),
                    Body = json.Str("body"),
                    Status = json.Str("status"),
                    FilePath = json.OptStr("filePath"),
                    FileName = json.OptStr("fileName"),
                    FileSize = json.Long("fileSize")
                });
            }
        }
        catch (Exception e)
        {
            Logx.I("store", $"messages({peer}): {e.Message}");
        }
        return result.Count <= limit ? result : result.Skip(result.Count - limit).ToList();
    }

    public StoredMessage LastMessage(string peer) => Messages(peer, 1).LastOrDefault();

    public void UpdateMessage(string peer, string id, Action<StoredMessage> update)
    {
        var all = Messages(peer, int.MaxValue);
        var target = all.FirstOrDefault(m => m.Id == id);
        if (target is null) return;
        update(target);
        var text = new StringBuilder();
        foreach (var m in all) text.Append(Serialize(m).ToJsonString()).Append('\n');
        File.WriteAllText(MessagesFile(peer), text.ToString(), Encoding.UTF8);
    }

    // ---- outbox -------------------------------------------------------------

    public List<OutboxItem> Outbox()
    {
        if (!File.Exists(_outboxFile)) return new List<OutboxItem>();
        var result = new List<OutboxItem>();
        try
        {
            foreach (var line in File.ReadAllLines(_outboxFile))
            {
                if (string.IsNullOrWhiteSpace(line)) continue;
                var json = Js.Parse(line);
                result.Add(new OutboxItem
                {
                    Id = json.Str("id"),
                    Peer = json.Str("peer"),
                    EnvelopeJson = json.Str("envelope"),
                    CreatedAt = json.Long("createdAt"),
                    Attempts = json.Int("attempts"),
                    NextAttemptAt = json.Long("nextAttemptAt")
                });
            }
        }
        catch (Exception e)
        {
            Logx.I("store", $"outbox: {e.Message}");
        }
        return result;
    }

    public void SaveOutbox(IEnumerable<OutboxItem> items)
    {
        var text = new StringBuilder();
        foreach (var item in items)
        {
            text.Append(Js.Obj(
                ("id", item.Id),
                ("peer", item.Peer),
                ("envelope", item.EnvelopeJson),
                ("createdAt", item.CreatedAt),
                ("attempts", item.Attempts),
                ("nextAttemptAt", item.NextAttemptAt)).ToJsonString()).Append('\n');
        }
        File.WriteAllText(_outboxFile, text.ToString(), Encoding.UTF8);
    }

    // ---- лог ----------------------------------------------------------------

    public void AppendLog(string line)
    {
        try
        {
            if (File.Exists(_logFile) && new FileInfo(_logFile).Length > 256 * 1024)
            {
                File.WriteAllText(_logFile, string.Empty);
            }
            File.AppendAllText(_logFile, line + "\n", Encoding.UTF8);
        }
        catch (IOException)
        {
            // лог не должен ломать приложение
        }
    }
}
