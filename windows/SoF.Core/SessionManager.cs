using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;

namespace SoF.Core;

/// <summary>
/// Ядро связи: TCP-сервер, LAN-обнаружение, сессии, выбор канала, outbox, релей,
/// файлы и звонки. Полный аналог Kotlin-реализации (совместим по проводу).
/// </summary>
public sealed class SessionManager : IDisposable
{
    private const int ConnectTimeoutMs = 2500;
    private const int FileChunkSize = 64 * 1024;
    private const int MaxRelayQueue = 64;
    private const long RelayTtlMs = 24L * 60 * 60 * 1000;
    private const int PushMaxEnvelope = 3500;

    public sealed class CallState
    {
        public string Peer { get; init; }
        public string CallId { get; init; }
        public bool Outgoing { get; init; }
        public int LocalPort { get; set; }
        public int RemotePort { get; set; }
        public string RemoteHost { get; set; }
    }

    private sealed class IncomingFile
    {
        public string Id { get; init; }
        public string Peer { get; init; }
        public string Name { get; init; }
        public long Size { get; init; }
        public string Sha256 { get; init; }
        public string Path { get; init; }
        public FileStream Stream { get; init; }
        public long Received { get; set; }
    }

    private sealed record RelayItem(string Id, string From, string EnvelopeJson, long CreatedAt);

    private readonly Store _store;
    private readonly Func<IAudioEngine> _audioFactory;
    private readonly ConcurrentDictionary<string, PeerSession> _sessions = new();
    private readonly ConcurrentDictionary<string, Discovery.Beacon> _discovered = new();
    private readonly ConcurrentDictionary<string, long> _lastConnectAttempt = new();
    private readonly ConcurrentDictionary<string, IncomingFile> _incomingFiles = new();
    private readonly ConcurrentDictionary<string, ConcurrentQueue<RelayItem>> _relayQueue = new();

    private CancellationTokenSource _cts;
    private TcpListener _listener;
    private Discovery _discovery;
    private Rendezvous _rendezvous;
    private long _lastOfferBroadcast;
    private IAudioEngine _audio;
    private CallState _activeCall;

    public Identity Identity { get; }
    public Store Data => _store;
    public string DisplayName { get; set; } = "SoF";
    public string FcmToken { get; set; } = string.Empty;
    public FcmSender Fcm { get; set; }
    public bool DiscoveryEnabled { get; set; } = true;
    public bool RelayEnabled { get; set; } = true;
    public int MyTcpPort { get; private set; }
    public AppSettings Settings { get; private set; } = new();
    public CallState ActiveCall => _activeCall;

    public event Action<string, StoredMessage> MessageReceived;
    public event Action<string, string, string> MessageStatusChanged;
    public event Action<string, string, long, long> FileProgress;
    public event Action<string, string> IncomingCall;
    public event Action<string> CallStateChanged;
    public event Action<string, bool> PeerStatusChanged;

    public SessionManager(Store store, Identity identity, Func<IAudioEngine> audioFactory)
    {
        _store = store;
        Identity = identity;
        _audioFactory = audioFactory;
    }

    // ---- жизненный цикл -----------------------------------------------------

    public void Start()
    {
        if (_cts is not null) return;
        _cts = new CancellationTokenSource();
        Settings = _store.Settings();
        RelayEnabled = Settings.RelayEnabled;
        DiscoveryEnabled = Settings.DiscoveryEnabled;
        StartServer(Settings.TcpPort);
        if (DiscoveryEnabled && MyTcpPort > 0)
        {
            _discovery = new Discovery(Identity.Number, DisplayName, MyTcpPort, OnBeacon);
            _discovery.Start();
        }
        if (Settings.RendezvousEnabled) StartRendezvous();
        var token = _cts.Token;
        _ = Task.Run(() => OutboxLoop(token), token);
        _ = Task.Run(() => PingLoop(token), token);
        Logx.I("net", $"SoF запущен: TCP {MyTcpPort}, номер {Identity.Number}");
    }

    public void Stop()
    {
        _cts?.Cancel();
        _cts = null;
        try { _listener?.Stop(); } catch (Exception) { }
        _listener = null;
        _discovery?.Stop();
        _discovery = null;
        _rendezvous?.Stop();
        _rendezvous = null;
        foreach (var session in _sessions.Values) session.Close();
        _sessions.Clear();
        _audio?.Close();
        _audio = null;
        _activeCall = null;
    }

    public void Reload(AppSettings settings)
    {
        var restart = settings.TcpPort != Settings.TcpPort ||
                      settings.DiscoveryEnabled != Settings.DiscoveryEnabled ||
                      settings.RelayEnabled != Settings.RelayEnabled ||
                      settings.RendezvousEnabled != Settings.RendezvousEnabled ||
                      settings.Brokers != Settings.Brokers;
        Settings = settings;
        RelayEnabled = settings.RelayEnabled;
        DiscoveryEnabled = settings.DiscoveryEnabled;
        if (restart && _cts is not null)
        {
            Stop();
            Start();
        }
    }

    public bool IsRunning => _cts is not null;

    // ---- сервер -------------------------------------------------------------

    private void StartServer(int preferredPort)
    {
        TcpListener listener = null;
        try
        {
            listener = new TcpListener(IPAddress.Any, preferredPort);
            listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            listener.Start();
        }
        catch (Exception e)
        {
            Logx.I("net", $"порт {preferredPort} занят ({e.Message}), беру свободный");
            try
            {
                listener = new TcpListener(IPAddress.Any, 0);
                listener.Start();
            }
            catch (Exception e2)
            {
                Logx.I("net", $"не удалось открыть TCP-сервер: {e2.Message}");
                return;
            }
        }
        _listener = listener;
        MyTcpPort = ((IPEndPoint)listener.LocalEndpoint).Port;
        var token = _cts!.Token;
        _ = Task.Run(() => AcceptLoop(listener, token), token);
    }

    private async Task AcceptLoop(TcpListener listener, CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            try
            {
                var client = await listener.AcceptTcpClientAsync(token);
                _ = Task.Run(() => HandleIncoming(client), token);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception e)
            {
                if (token.IsCancellationRequested) break;
                Logx.I("net", $"accept: {e.Message}");
                await Task.Delay(200, token).ContinueWith(_ => { });
            }
        }
    }

    private void HandleIncoming(TcpClient client)
    {
        Link link = null;
        try
        {
            link = new Link(client);
            client.ReceiveTimeout = 60000;
            client.SendTimeout = 60000;
            var helloFrame = link.ReadFrame();
            if (helloFrame.Type != FrameType.Hello) { link.Dispose(); return; }
            var hello = Protocol.ParseHello(helloFrame.Payload);
            if (!Protocol.VerifyHello(hello))
            {
                Logx.I("net", $"HELLO с неверной подписью от {hello.Number}");
                link.Dispose();
                return;
            }
            using var ephemeral = ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256);
            var ephemeralParams = ephemeral.ExportParameters(true);
            var nonce = Crypto.RandomBytes(16);
            var ack = Protocol.EncodeHello(Identity, Crypto.PublicFromParams(ephemeralParams), nonce,
                DisplayName, MyTcpPort, Settings.UdpPort, FcmToken);
            link.SendPlain(FrameType.HelloAck, ack);

            var keys = SessionKdf.Derive(ephemeralParams, hello.EphPub, hello.Nonce, nonce, isClient: false);
            var secure = new SecureSession(keys.SendKey, keys.RecvKey, keys.IvPrefix, keys.MediaSendKey, keys.MediaRecvKey, keys.MediaIvPrefix);
            var session = new PeerSession
            {
                Number = hello.Number,
                DisplayName = hello.Name,
                PublicKey = hello.IdPub,
                Link = link,
                Secure = secure,
                RemoteTcpPort = hello.TcpPort,
                RemoteUdpPort = hello.UdpPort,
                RemoteFcmToken = hello.FcmToken,
                IsClient = false,
                Channel = "входящая"
            };
            client.ReceiveTimeout = 0;
            Register(session);
        }
        catch (Exception e)
        {
            Logx.I("net", $"входящее соединение: {e.Message}");
            link?.Dispose();
        }
    }

    // ---- установка сессии ---------------------------------------------------

    public PeerSession EnsureSession(Contact contact, int timeoutMs = 5000)
    {
        if (_sessions.TryGetValue(contact.Number, out var existing) && existing.Alive) return existing;
        foreach (var candidate in Candidates(contact))
        {
            var session = TryConnect(contact, candidate, timeoutMs);
            if (session is not null) return session;
        }
        return null;
    }

    private List<string> Candidates(Contact contact)
    {
        var result = new List<string>();
        if (_discovered.TryGetValue(contact.Number, out var beacon))
        {
            var age = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - beacon.Ts;
            if (age < 30000) result.Add($"{beacon.Host}:{beacon.TcpPort}");
        }
        foreach (var endpoint in contact.Endpoints)
        {
            if (!string.IsNullOrWhiteSpace(endpoint) && endpoint.Contains(':') && !result.Contains(endpoint))
            {
                result.Add(endpoint);
            }
        }
        return result;
    }

    private PeerSession TryConnect(Contact contact, string endpoint, int timeoutMs)
    {
        var parts = endpoint.Split(':');
        if (parts.Length != 2 || !int.TryParse(parts[1], out var port)) return null;
        var host = parts[0];
        if (string.IsNullOrWhiteSpace(host)) return null;
        TcpClient client = null;
        try
        {
            client = new TcpClient { NoDelay = true };
            var connectTask = client.ConnectAsync(host, port);
            if (!connectTask.Wait(ConnectTimeoutMs))
            {
                client.Close();
                Logx.I("net", $"таймаут подключения к {endpoint}");
                return null;
            }
            client.ReceiveTimeout = timeoutMs;
            var link = new Link(client);
            using var ephemeral = ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256);
            var ephemeralParams = ephemeral.ExportParameters(true);
            var nonce = Crypto.RandomBytes(16);
            link.SendPlain(FrameType.Hello, Protocol.EncodeHello(
                Identity, Crypto.PublicFromParams(ephemeralParams), nonce,
                DisplayName, MyTcpPort, Settings.UdpPort, FcmToken));

            var ackFrame = link.ReadFrame();
            if (ackFrame.Type != FrameType.HelloAck)
            {
                link.Dispose();
                return null;
            }
            var ack = Protocol.ParseHello(ackFrame.Payload);
            if (!Protocol.VerifyHello(ack) || ack.Number != contact.Number)
            {
                Logx.I("net", $"на {endpoint} отвечает {ack.Number}, ожидали {contact.Number}");
                link.Dispose();
                return null;
            }
            if (!string.IsNullOrEmpty(contact.PublicKeyHex) &&
                !string.Equals(contact.PublicKeyHex, Crypto.Hex(ack.IdPub), StringComparison.OrdinalIgnoreCase))
            {
                Logx.I("net", $"ключ на {endpoint} не совпадает с сохранённым — возможно, MITM");
                link.Dispose();
                return null;
            }

            var keys = SessionKdf.Derive(ephemeralParams, ack.EphPub, nonce, ack.Nonce, isClient: true);
            var secure = new SecureSession(keys.SendKey, keys.RecvKey, keys.IvPrefix, keys.MediaSendKey, keys.MediaRecvKey, keys.MediaIvPrefix);
            var channel = _discovered.TryGetValue(contact.Number, out var beacon) && beacon.Host == host ? "LAN" : "прямой";
            var session = new PeerSession
            {
                Number = ack.Number,
                DisplayName = ack.Name,
                PublicKey = ack.IdPub,
                Link = link,
                Secure = secure,
                RemoteTcpPort = ack.TcpPort,
                RemoteUdpPort = ack.UdpPort,
                RemoteFcmToken = ack.FcmToken,
                IsClient = true,
                Channel = channel
            };
            client.ReceiveTimeout = 0;
            Register(session);
            Logx.I("net", $"канал с {contact.Number} установлен по {endpoint}");
            return session;
        }
        catch (Exception e)
        {
            Logx.I("net", $"не удалось {endpoint}: {e.Message}");
            try { client?.Close(); } catch (Exception) { }
            return null;
        }
    }

    private void Register(PeerSession session)
    {
        if (_sessions.TryGetValue(session.Number, out var previous)) previous.Close();
        _sessions[session.Number] = session;

        var contact = _store.Contact(session.Number) ?? new Contact { Number = session.Number };
        if (string.IsNullOrEmpty(contact.PublicKeyHex)) contact.PublicKeyHex = Crypto.Hex(session.PublicKey);
        if (!string.IsNullOrWhiteSpace(session.DisplayName)) contact.Name = session.DisplayName;
        if (!string.IsNullOrWhiteSpace(session.RemoteFcmToken)) contact.FcmToken = session.RemoteFcmToken;
        contact.LastSeen = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        _store.UpsertContact(contact);
        _store.RememberEndpoint(session.Number, $"{session.RemoteHost}:{session.RemoteTcpPort}");
        PeerStatusChanged?.Invoke(session.Number, true);

        var token = _cts!.Token;
        _ = Task.Run(() => ReadLoop(session), token);
        FlushRelayQueue(session);
    }

    private void ReadLoop(PeerSession session)
    {
        try
        {
            while (session.Alive && _cts is not null && !_cts.IsCancellationRequested)
            {
                var frame = session.Link.ReadFrame();
                session.LastActivity = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                HandleFrame(session, frame);
            }
        }
        catch (Exception e)
        {
            if (session.Alive) Logx.I("net", $"сессия {session.Number} закрыта: {e.Message}");
        }
        finally
        {
            session.Close();
            _sessions.TryRemove(new KeyValuePair<string, PeerSession>(session.Number, session));
            PeerStatusChanged?.Invoke(session.Number, false);
        }
    }

    // ---- кадры --------------------------------------------------------------

    private void HandleFrame(PeerSession session, Frame frame)
    {
        byte[] plain;
        try
        {
            plain = session.Secure.Open(frame);
        }
        catch (Exception e)
        {
            Logx.I("net", $"не расшифровался кадр {FrameType.Name(frame.Type)}: {e.Message}");
            session.Close();
            return;
        }
        switch (frame.Type)
        {
            case FrameType.Ping:
                session.Send(FrameType.Pong, plain);
                break;
            case FrameType.Pong:
                var sent = Protocol.ParseJson(plain).Long("t");
                if (sent > 0) session.RttMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - sent;
                break;
            case FrameType.Text:
                OnIncomingText(session, plain);
                break;
            case FrameType.Delivered:
                var deliveredId = Protocol.ParseJson(plain).Str("id");
                _store.UpdateMessage(session.Number, deliveredId, m => m.Status = "delivered");
                MessageStatusChanged?.Invoke(session.Number, deliveredId, "delivered");
                break;
            case FrameType.Typing:
                break;
            case FrameType.FileOffer:
                OnFileOffer(session, plain);
                break;
            case FrameType.FileChunk:
                OnFileChunk(plain);
                break;
            case FrameType.FileDone:
                OnFileDone(session, plain);
                break;
            case FrameType.FileResult:
                Logx.I("net", $"файл: {Protocol.ParseJson(plain).Str("status")}");
                break;
            case FrameType.CallInvite:
                OnCallInvite(session, plain);
                break;
            case FrameType.CallAccept:
                OnCallAccept(session, plain);
                break;
            case FrameType.CallReject:
            case FrameType.CallHangup:
                EndCall("собеседник завершил звонок");
                break;
            case FrameType.RelayMsg:
                OnRelayMsg(session, plain);
                break;
            case FrameType.RelayResult:
                Logx.I("net", $"релей: {Protocol.ParseJson(plain).Str("status")}");
                break;
            case FrameType.RelayPresence:
                break;
            case FrameType.Bye:
                session.Close();
                break;
            default:
                Logx.I("net", $"неизвестный кадр {FrameType.Name(frame.Type)}");
                break;
        }
    }

    private void OnIncomingText(PeerSession session, byte[] plain)
    {
        var json = Protocol.ParseJson(plain);
        var message = new StoredMessage
        {
            Id = json.Str("id"),
            Peer = session.Number,
            Ts = json.Long("ts"),
            Outgoing = false,
            Kind = "text",
            Body = json.Str("body"),
            Status = "received"
        };
        _store.AppendMessage(message);
        session.Send(FrameType.Delivered, Protocol.Delivered(message.Id));
        MessageReceived?.Invoke(session.Number, message);
    }

    // ---- отправка -----------------------------------------------------------

    public void SendText(string peer, string body)
    {
        var contact = _store.Contact(peer);
        if (contact is null || string.IsNullOrWhiteSpace(body)) return;
        var message = new StoredMessage
        {
            Id = RandomId(),
            Peer = peer,
            Ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            Outgoing = true,
            Kind = "text",
            Body = body,
            Status = "pending"
        };
        _store.AppendMessage(message);
        MessageReceived?.Invoke(peer, message);
        _ = Task.Run(() => Deliver(contact, message));
    }

    private void Deliver(Contact contact, StoredMessage message)
    {
        var session = EnsureSession(contact);
        if (session is not null)
        {
            try
            {
                session.Send(FrameType.Text, Protocol.Text(message.Id, message.Ts, message.Body));
                SetStatus(contact.Number, message.Id, "sent");
                return;
            }
            catch (Exception)
            {
                session.Close();
            }
        }
        if (string.IsNullOrEmpty(contact.PublicKeyHex))
        {
            Logx.I("net", $"нельзя отправить {contact.Number}: нет публичного ключа (добавьте карточку)");
            SetStatus(contact.Number, message.Id, "failed");
            return;
        }
        // Бесплатные публичные брокеры: тот же E2E-конверт, но транспорт MQTT.
        if (SendCloud(contact.Number, FrameType.Text, Protocol.Text(message.Id, message.Ts, message.Body)))
        {
            SetStatus(contact.Number, message.Id, "sent");
            Logx.I("net", $"сообщение {message.Id} доставлено через free-сервер");
            return;
        }
        var envelope = SealMailbox(contact, Protocol.Text(message.Id, message.Ts, message.Body));
        if (envelope is null)
        {
            SetStatus(contact.Number, message.Id, "failed");
            return;
        }
        var relayed = TryRelay(contact, message.Id, envelope);
        var pushed = !relayed && TryPush(contact, envelope);
        if (relayed || pushed)
        {
            SetStatus(contact.Number, message.Id, "sent");
            return;
        }
        SetStatus(contact.Number, message.Id, "pending");
        var outbox = _store.Outbox();
        outbox.Add(new OutboxItem
        {
            Id = message.Id,
            Peer = contact.Number,
            EnvelopeJson = envelope.ToJsonString(),
            CreatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        });
        _store.SaveOutbox(outbox);
    }

    private void SetStatus(string peer, string id, string status)
    {
        _store.UpdateMessage(peer, id, m => m.Status = status);
        MessageStatusChanged?.Invoke(peer, id, status);
    }

    private JsonObject SealMailbox(Contact contact, byte[] plaintext)
    {
        try
        {
            var keys = Mailbox.Keys(Identity, Crypto.Unhex(contact.PublicKeyHex), Identity.Number, contact.Number);
            return Mailbox.Seal(keys, Identity, plaintext);
        }
        catch (Exception e)
        {
            Logx.I("net", $"mailbox: {e.Message}");
            return null;
        }
    }

    // ---- файлы --------------------------------------------------------------

    public void SendFile(string peer, string path, string name, string mime)
    {
        var contact = _store.Contact(peer);
        if (contact is null || !File.Exists(path)) return;
        var id = RandomId();
        var size = new FileInfo(path).Length;
        var digest = Sha256OfFile(path);
        var message = new StoredMessage
        {
            Id = id,
            Peer = peer,
            Ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            Outgoing = true,
            Kind = "file",
            Body = name,
            Status = "pending",
            FileName = name,
            FileSize = size,
            Progress = 0
        };
        _store.AppendMessage(message);
        MessageReceived?.Invoke(peer, message);

        _ = Task.Run(() =>
        {
            var session = EnsureSession(contact);
            if (session is null)
            {
                SetStatus(peer, id, "failed");
                return;
            }
            try
            {
                session.Send(FrameType.FileOffer, Protocol.FileOffer(id, name, size, digest, mime));
                using var input = File.OpenRead(path);
                var buffer = new byte[FileChunkSize];
                long offset = 0;
                while (true)
                {
                    var read = input.Read(buffer, 0, buffer.Length);
                    if (read <= 0) break;
                    session.Send(FrameType.FileChunk, Protocol.FileChunk(id, offset, buffer, read));
                    offset += read;
                    var current = offset;
                    _store.UpdateMessage(peer, id, m => m.Progress = current);
                    FileProgress?.Invoke(peer, id, offset, size);
                }
                session.Send(FrameType.FileDone, Protocol.FileDone(id, digest));
                _store.UpdateMessage(peer, id, m =>
                {
                    m.Status = "sent";
                    m.Progress = size;
                });
                MessageStatusChanged?.Invoke(peer, id, "sent");
            }
            catch (Exception e)
            {
                Logx.I("net", $"файл {id} не отправлен: {e.Message}");
                SetStatus(peer, id, "failed");
            }
        });
    }

    private void OnFileOffer(PeerSession session, byte[] plain)
    {
        var json = Protocol.ParseJson(plain);
        var id = json.Str("id");
        var name = string.IsNullOrWhiteSpace(json.Str("name")) ? "file.bin" : json.Str("name");
        var size = json.Long("size");
        var digest = json.Str("sha256");
        var safeName = new string(name.Select(ch => char.IsLetterOrDigit(ch) || ch is '.' or '_' or '-' ? ch : '_').ToArray());
        var target = Path.Combine(_store.FilesDir, $"{id}_{safeName}");
        try
        {
            var stream = new FileStream(target, FileMode.Create, FileAccess.Write, FileShare.None, 64 * 1024);
            _incomingFiles[id] = new IncomingFile
            {
                Id = id,
                Peer = session.Number,
                Name = name,
                Size = size,
                Sha256 = digest,
                Path = target,
                Stream = stream
            };
            session.Send(FrameType.FileResult, Protocol.FileResult(id, "accept", 0));
            var message = new StoredMessage
            {
                Id = id,
                Peer = session.Number,
                Ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                Outgoing = false,
                Kind = "file",
                Body = name,
                Status = "receiving",
                FilePath = target,
                FileName = name,
                FileSize = size,
                Progress = 0
            };
            _store.AppendMessage(message);
            MessageReceived?.Invoke(session.Number, message);
        }
        catch (Exception e)
        {
            Logx.I("net", $"не могу принять файл {name}: {e.Message}");
            session.Send(FrameType.FileResult, Protocol.FileResult(id, "reject", 0));
        }
    }

    private void OnFileChunk(byte[] plain)
    {
        Protocol.FileChunkData chunk;
        try
        {
            chunk = Protocol.ParseFileChunk(plain);
        }
        catch (Exception)
        {
            return;
        }
        if (!_incomingFiles.TryGetValue(chunk.Id, out var incoming)) return;
        try
        {
            incoming.Stream.Write(chunk.Data, 0, chunk.Data.Length);
            incoming.Received += chunk.Data.Length;
            var received = incoming.Received;
            _store.UpdateMessage(incoming.Peer, incoming.Id, m => m.Progress = received);
            FileProgress?.Invoke(incoming.Peer, incoming.Id, incoming.Received, incoming.Size);
        }
        catch (Exception e)
        {
            Logx.I("net", $"ошибка записи файла {chunk.Id}: {e.Message}");
        }
    }

    private void OnFileDone(PeerSession session, byte[] plain)
    {
        var json = Protocol.ParseJson(plain);
        var id = json.Str("id");
        if (!_incomingFiles.TryRemove(id, out var incoming)) return;
        try
        {
            incoming.Stream.Flush();
            incoming.Stream.Dispose();
        }
        catch (Exception)
        {
            // игнорируем
        }
        var actual = Sha256OfFile(incoming.Path);
        var ok = string.Equals(actual, incoming.Sha256, StringComparison.OrdinalIgnoreCase);
        _store.UpdateMessage(incoming.Peer, id, m =>
        {
            m.Status = ok ? "received" : "corrupt";
            m.Progress = incoming.Received;
        });
        MessageStatusChanged?.Invoke(incoming.Peer, id, ok ? "received" : "corrupt");
        session.Send(FrameType.FileResult, Protocol.FileResult(id, ok ? "ok" : "hash-mismatch", incoming.Received));
        Logx.I("net", $"файл {incoming.Name} получен ({incoming.Received} байт), sha256 {(ok ? "совпал" : "НЕ совпал")}");
    }

    // ---- звонки -------------------------------------------------------------

    public string StartCall(string peer)
    {
        var contact = _store.Contact(peer);
        if (contact is null || _activeCall is not null) return null;
        var session = EnsureSession(contact);
        if (session is null)
        {
            CallStateChanged?.Invoke("failed");
            Logx.I("call", $"нет прямого канала с {peer} — звонок невозможен");
            return null;
        }
        var engine = _audioFactory();
        int localPort;
        try
        {
            localPort = engine.Open(0, session.Secure.MediaSendKey, session.Secure.MediaRecvKey, session.Secure.MediaIvPrefix);
        }
        catch (Exception e)
        {
            Logx.I("call", $"аудио не открылось: {e.Message}");
            engine.Close();
            return null;
        }
        _audio = engine;
        var callId = RandomId();
        _activeCall = new CallState
        {
            Peer = peer,
            CallId = callId,
            Outgoing = true,
            LocalPort = localPort,
            RemotePort = 0
        };
        try
        {
            session.Send(FrameType.CallInvite, Protocol.CallInvite(callId, localPort));
        }
        catch (Exception)
        {
            EndCall("не удалось отправить приглашение");
            return null;
        }
        CallStateChanged?.Invoke("outgoing");
        return callId;
    }

    public void AcceptCall()
    {
        var call = _activeCall;
        if (call is null) return;
        if (!_sessions.TryGetValue(call.Peer, out var session)) return;
        var engine = _audioFactory();
        var localPort = engine.Open(0, session.Secure.MediaSendKey, session.Secure.MediaRecvKey, session.Secure.MediaIvPrefix);
        engine.Connect(string.IsNullOrEmpty(call.RemoteHost) ? session.RemoteHost : call.RemoteHost, call.RemotePort);
        _audio = engine;
        call.LocalPort = localPort;
        try
        {
            session.Send(FrameType.CallAccept, Protocol.CallAccept(call.CallId, localPort));
        }
        catch (Exception)
        {
            EndCall("не удалось принять звонок");
            return;
        }
        CallStateChanged?.Invoke("active");
    }

    public void RejectCall()
    {
        var call = _activeCall;
        if (call is null) return;
        if (_sessions.TryGetValue(call.Peer, out var session))
        {
            try { session.Send(FrameType.CallReject, Protocol.CallReject(call.CallId, "declined")); }
            catch (Exception) { }
        }
        EndCall("отклонён");
    }

    public void Hangup()
    {
        var call = _activeCall;
        if (call is null) return;
        if (_sessions.TryGetValue(call.Peer, out var session))
        {
            try { session.Send(FrameType.CallHangup, Protocol.CallHangup(call.CallId)); }
            catch (Exception) { }
        }
        EndCall("завершён");
    }

    private void OnCallInvite(PeerSession session, byte[] plain)
    {
        var json = Protocol.ParseJson(plain);
        var mediaHost = json.Str("mh");
        _activeCall = new CallState
        {
            Peer = session.Number,
            CallId = json.Str("callId"),
            Outgoing = false,
            LocalPort = 0,
            RemotePort = json.Int("mediaPort"),
            RemoteHost = string.IsNullOrEmpty(mediaHost) ? session.RemoteHost : mediaHost
        };
        IncomingCall?.Invoke(session.Number, _activeCall.CallId);
    }

    private void OnCallAccept(PeerSession session, byte[] plain)
    {
        var call = _activeCall;
        if (call is null) return;
        var json = Protocol.ParseJson(plain);
        call.RemotePort = json.Int("mediaPort");
        var mediaHost = json.Str("mh");
        if (!string.IsNullOrEmpty(mediaHost)) call.RemoteHost = mediaHost;
        if (string.IsNullOrEmpty(call.RemoteHost)) call.RemoteHost = session.RemoteHost;
        _audio?.Connect(call.RemoteHost, call.RemotePort);
        CallStateChanged?.Invoke("active");
    }

    private void EndCall(string reason)
    {
        _audio?.Close();
        _audio = null;
        _activeCall = null;
        CallStateChanged?.Invoke("ended");
        Logx.I("call", $"звонок завершён: {reason}");
    }

    // ---- релей и push -------------------------------------------------------

    private bool TryRelay(Contact contact, string id, JsonObject envelope)
    {
        if (!RelayEnabled) return false;
        var relay = _sessions.Values.FirstOrDefault(s => s.Alive && s.Number != contact.Number);
        if (relay is null) return false;
        try
        {
            relay.Send(FrameType.RelayMsg, Protocol.RelayMsg(contact.Number, id, envelope, 86400));
            Logx.I("net", $"конверт {id} передан релею {relay.Number}");
            return true;
        }
        catch (Exception)
        {
            return false;
        }
    }

    private bool TryPush(Contact contact, JsonObject envelope)
    {
        var sender = Fcm;
        if (sender is null || !sender.IsConfigured || string.IsNullOrWhiteSpace(contact.FcmToken)) return false;
        if (envelope.ToJsonString().Length > PushMaxEnvelope) return false;
        var data = Protocol.KnockData(Identity.Number, DisplayName, envelope, contact.Endpoints);
        var ok = sender.SendKnock(contact.FcmToken, data);
        Logx.I("push", $"побудка для {contact.Number}: {(ok ? "отправлена" : "не удалась")}");
        return ok;
    }

    private void OnRelayMsg(PeerSession session, byte[] plain)
    {
        var json = Protocol.ParseJson(plain);
        var to = json.Str("to");
        var id = json.Str("id");
        var blob = json.Str("blob");
        if (to == Identity.Number)
        {
            var envelope = Js.Parse(blob);
            var ok = AcceptMailbox(envelope, session.Number);
            session.Send(FrameType.RelayResult, Protocol.RelayResult(id, ok ? "delivered" : "rejected"));
            return;
        }
        if (_sessions.TryGetValue(to, out var target) && target.Alive)
        {
            try
            {
                target.Send(FrameType.RelayMsg, plain);
                session.Send(FrameType.RelayResult, Protocol.RelayResult(id, "forwarded"));
                return;
            }
            catch (Exception)
            {
                // уходит в очередь
            }
        }
        var queue = _relayQueue.GetOrAdd(to, _ => new ConcurrentQueue<RelayItem>());
        while (queue.Count >= MaxRelayQueue) queue.TryDequeue(out _);
        queue.Enqueue(new RelayItem(id, session.Number, blob, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()));
        session.Send(FrameType.RelayResult, Protocol.RelayResult(id, "queued"));
        Logx.I("relay", $"конверт {id} для {to} в очереди релея ({queue.Count})");
    }

    private void FlushRelayQueue(PeerSession session)
    {
        if (!_relayQueue.TryGetValue(session.Number, out var queue)) return;
        var sent = 0;
        while (queue.TryDequeue(out var item))
        {
            if (DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - item.CreatedAt > RelayTtlMs) continue;
            try
            {
                session.Send(FrameType.RelayMsg, Protocol.JsonBytes(Js.Obj(
                    ("to", session.Number), ("id", item.Id), ("blob", item.EnvelopeJson), ("ttl", 0))));
                sent++;
            }
            catch (Exception)
            {
                queue.Enqueue(item);
                break;
            }
        }
        if (sent > 0) Logx.I("relay", $"отдал {sent} конвертов для {session.Number}");
    }

    /// <summary>Mailbox-конверт (из push или релея): расшифровать, сохранить, уведомить.</summary>
    private bool AcceptMailbox(JsonObject envelope, string via)
    {
        var opened = Mailbox.Open(Identity, envelope);
        if (opened is null)
        {
            Logx.I("net", $"конверт от {via} не расшифровался");
            return false;
        }
        var (from, plain) = opened.Value;
        var pubHex = envelope.Str("pub");
        var contact = _store.Contact(from) ?? new Contact { Number = from };
        if (!string.IsNullOrEmpty(pubHex)) contact.PublicKeyHex = pubHex;
        contact.LastSeen = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        _store.UpsertContact(contact);
        try
        {
            var json = Protocol.ParseJson(plain);
            var message = new StoredMessage
            {
                Id = json.Str("id"),
                Peer = from,
                Ts = json.Long("ts"),
                Outgoing = false,
                Kind = "text",
                Body = json.Str("body"),
                Status = "received"
            };
            _store.AppendMessage(message);
            MessageReceived?.Invoke(from, message);
            Logx.I("net", $"mailbox-сообщение от {from} получено");
            return true;
        }
        catch (Exception)
        {
            return false;
        }
    }

    /// <summary>Обработка push-побудки (если Windows-версия работает через Android-пира).</summary>
    public void HandleKnock(Dictionary<string, string> data)
    {
        if (!data.TryGetValue("from", out var from)) return;
        var contact = _store.Contact(from) ?? new Contact { Number = from };
        if (data.TryGetValue("name", out var name) && !string.IsNullOrWhiteSpace(name)) contact.Name = name;
        if (data.TryGetValue("ep", out var endpoints))
        {
            foreach (var endpoint in Js.StringArray(endpoints))
            {
                if (!contact.Endpoints.Contains(endpoint)) contact.Endpoints.Add(endpoint);
            }
        }
        _store.UpsertContact(contact);
        if (data.TryGetValue("blob", out var blob) && !string.IsNullOrWhiteSpace(blob))
        {
            try { AcceptMailbox(Js.Parse(blob), "push"); }
            catch (Exception e) { Logx.I("push", $"плохой blob: {e.Message}"); }
        }
        _ = Task.Run(() =>
        {
            var fresh = _store.Contact(from);
            if (fresh is not null) EnsureSession(fresh);
        });
    }

    public Contact RegisterCard(ContactCard card, bool verified = false)
    {
        var existing = _store.Contact(card.Number);
        var contact = existing ?? new Contact { Number = card.Number };
        contact.PublicKeyHex = Crypto.Hex(card.PublicKey);
        contact.Name = string.IsNullOrWhiteSpace(card.Name) ? card.Number : card.Name;
        if (!string.IsNullOrWhiteSpace(card.FcmToken)) contact.FcmToken = card.FcmToken;
        foreach (var endpoint in card.Endpoints)
        {
            if (!contact.Endpoints.Contains(endpoint)) contact.Endpoints.Add(endpoint);
        }
        contact.Verified = verified || existing?.Verified == true;
        _store.UpsertContact(contact);
        return contact;
    }

    // ---- фоновые задачи -----------------------------------------------------

    private async Task PingLoop(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            try
            {
                await Task.Delay(20000, token);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            foreach (var session in _sessions.Values)
            {
                if (!session.Alive) continue;
                try { session.Send(FrameType.Ping, Protocol.Ping(now)); }
                catch (Exception) { session.Close(); }
                if (now - session.LastActivity > 120000)
                {
                    Logx.I("net", $"сессия {session.Number} молчит 2 минуты — закрываю");
                    session.Close();
                }
            }
            foreach (var entry in _discovered.ToArray())
            {
                if (now - entry.Value.Ts > 60000) _discovered.TryRemove(entry.Key, out _);
            }
            if (now - _lastOfferBroadcast > 30000)
            {
                _lastOfferBroadcast = now;
                PublishOffers();
            }
        }
    }

    private async Task OutboxLoop(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            try
            {
                await Task.Delay(15000, token);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            var items = _store.Outbox();
            if (items.Count == 0) continue;
            var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            var remaining = new List<OutboxItem>();
            foreach (var item in items)
            {
                if (item.NextAttemptAt > now)
                {
                    remaining.Add(item);
                    continue;
                }
                var contact = _store.Contact(item.Peer);
                if (contact is null) continue;
                JsonObject envelope;
                try { envelope = Js.Parse(item.EnvelopeJson); }
                catch (Exception) { continue; }
                var relayed = TryRelay(contact, item.Id, envelope);
                var pushed = !relayed && TryPush(contact, envelope);
                if (relayed || pushed)
                {
                    SetStatus(item.Peer, item.Id, "sent");
                }
                else
                {
                    item.Attempts++;
                    item.NextAttemptAt = now + Math.Min(300_000L, 15_000L * item.Attempts);
                    if (item.Attempts < 200) remaining.Add(item);
                }
            }
            _store.SaveOutbox(remaining);
        }
    }

    // ---- бесплатные публичные серверы (рандеву) -----------------------------

    private readonly ConcurrentDictionary<string, List<Rendezvous.Candidate>> _peerOffers = new();

    private void StartRendezvous()
    {
        var brokers = Settings.BrokerList();
        var rv = new Rendezvous(
            Identity,
            () => DisplayName,
            () => FcmToken,
            () => MyTcpPort,
            () => Settings.UdpPort,
            brokers,
            Settings.StunList(),
            OnPeerOffer,
            OnCloudFrame,
            (_, _) => Logx.I("rz", "сигнализация звонка через free-сервер не поддержана на Windows"),
            line => Logx.I("rz", line));
        _rendezvous = rv;
        rv.Start();
        Logx.I("net", $"рандеву через free-серверы: {string.Join(", ", brokers)}");
    }

    private void PublishOffers()
    {
        var rv = _rendezvous;
        if (rv is null || !rv.IsConnected) return;
        foreach (var contact in _store.Contacts())
        {
            if (string.IsNullOrEmpty(contact.PublicKeyHex)) continue;
            if (_sessions.TryGetValue(contact.Number, out var session) && session.Alive) continue;
            rv.PublishOffer(contact);
        }
    }

    private void OnPeerOffer(string from, List<Rendezvous.Candidate> candidates)
    {
        if (candidates.Count == 0) return;
        _peerOffers[from] = candidates;
        foreach (var candidate in candidates)
        {
            if (candidate.Kind == "tcp") _store.RememberEndpoint(from, $"{candidate.Host}:{candidate.Port}");
        }
        var contact = _store.Contact(from);
        if (contact is null) return;
        if (_sessions.TryGetValue(from, out var existing) && existing.Alive) return;
        // инициатор строго один — лексикографически больший номер (как и в LAN)
        if (string.CompareOrdinal(Identity.Number, from) < 0) return;
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var last = _lastConnectAttempt.TryGetValue(from, out var value) ? value : 0;
        if (now - last < 6000) return;
        _lastConnectAttempt[from] = now;
        Logx.I("net", $"рандеву: пробую прямой канал с {from} ({candidates.Count} адресов)");
        _ = Task.Run(() => EnsureSession(contact));
    }

    private void OnCloudFrame(string from, int frameType, byte[] payload)
    {
        var contact = _store.Contact(from);
        if (contact is null || string.IsNullOrEmpty(contact.PublicKeyHex))
        {
            Logx.I("net", $"кадр от {from} через free-сервер, но ключа нет — игнорирую");
            return;
        }
        switch (frameType)
        {
            case FrameType.Text:
                var json = Protocol.ParseJson(payload);
                var message = new StoredMessage
                {
                    Id = json.Str("id"),
                    Peer = from,
                    Ts = json.Long("ts"),
                    Outgoing = false,
                    Kind = "text",
                    Body = json.Str("body"),
                    Status = "received"
                };
                _store.AppendMessage(message);
                SendCloud(from, FrameType.Delivered, Protocol.Delivered(message.Id));
                MessageReceived?.Invoke(from, message);
                break;
            case FrameType.Delivered:
                var deliveredId = Protocol.ParseJson(payload).Str("id");
                _store.UpdateMessage(from, deliveredId, m => m.Status = "delivered");
                MessageStatusChanged?.Invoke(from, deliveredId, "delivered");
                break;
            default:
                Logx.I("net", $"free-сервер: кадр {FrameType.Name(frameType)} от {from} на Windows не поддержан");
                break;
        }
    }

    private bool SendCloud(string peer, int type, byte[] payload)
    {
        var rv = _rendezvous;
        if (rv is null || !rv.IsConnected) return false;
        var contact = _store.Contact(peer);
        if (contact is null || string.IsNullOrEmpty(contact.PublicKeyHex)) return false;
        return rv.SendFrame(contact, type, payload);
    }

    private void OnBeacon(Discovery.Beacon beacon)
    {
        _discovered[beacon.Number] = beacon;
        var contact = _store.Contact(beacon.Number);
        if (contact is null) return;
        if (_sessions.TryGetValue(beacon.Number, out var existing) && existing.Alive) return;
        // Детерминированный инициатор: дозванивается тот, чей номер больше (иначе два устройства
        // одновременно откроют по две сессии и будут рвать друг другу канал).
        if (string.CompareOrdinal(Identity.Number, beacon.Number) < 0) return;
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (_lastConnectAttempt.TryGetValue(beacon.Number, out var last) && now - last < 8000) return;
        _lastConnectAttempt[beacon.Number] = now;
        _ = Task.Run(() => EnsureSession(contact));
    }

    // ---- утилиты ------------------------------------------------------------

    public int OnlineCount => _sessions.Values.Count(s => s.Alive);

    public string StatusSummary() => OnlineCount == 0 ? "нет активных каналов" : $"активных каналов: {OnlineCount}";

    public string StatusText(string peer)
    {
        if (_sessions.TryGetValue(peer, out var session) && session.Alive)
        {
            var rtt = session.RttMs >= 0 ? $", RTT {session.RttMs} мс" : string.Empty;
            return $"на связи ({session.Channel}{rtt})";
        }
        return "нет прямого канала";
    }

    public List<string> ConnectedPeers() => _sessions.Values.Where(s => s.Alive).Select(s => s.Number).ToList();

    public static string RandomId() => Crypto.Hex(Crypto.RandomBytes(8));

    public static string Sha256OfFile(string path)
    {
        using var sha = SHA256.Create();
        using var stream = File.OpenRead(path);
        return Crypto.Hex(sha.ComputeHash(stream));
    }

    public void Dispose() => Stop();
}
