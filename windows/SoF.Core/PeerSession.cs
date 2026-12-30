namespace SoF.Core;

/// <summary>Установленная, аутентифицированная и зашифрованная сессия с абонентом.</summary>
public sealed class PeerSession : IDisposable
{
    public string Number { get; init; }
    public string DisplayName { get; init; }
    public byte[] PublicKey { get; init; }
    public Link Link { get; init; }
    public SecureSession Secure { get; init; }
    public int RemoteTcpPort { get; init; }
    public int RemoteUdpPort { get; init; }
    public string RemoteFcmToken { get; init; }
    public bool IsClient { get; init; }
    public string Channel { get; init; }

    public volatile bool Alive = true;
    public long LastActivity = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    public long RttMs = -1;

    public string RemoteHost => Link.RemoteHost;

    public void Send(int type, byte[] payload)
    {
        if (!Alive) throw new IOException("session closed");
        Link.SendRaw(Secure.Seal(type, payload));
    }

    public void Close()
    {
        Alive = false;
        Link.Dispose();
    }

    public void Dispose() => Close();
}
