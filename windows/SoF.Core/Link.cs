using System.Net;
using System.Net.Sockets;

namespace SoF.Core;

/// <summary>TCP-соединение с `SOF1`-фреймингом.</summary>
public sealed class Link : IDisposable
{
    private readonly TcpClient _client;
    private readonly NetworkStream _stream;
    private readonly object _writeGate = new();
    private bool _closed;

    public string RemoteHost { get; }

    public Link(TcpClient client)
    {
        _client = client;
        _client.NoDelay = true;
        _stream = client.GetStream();
        RemoteHost = (client.Client.RemoteEndPoint as IPEndPoint)?.Address.ToString() ?? string.Empty;
    }

    public void SendRaw(byte[] bytes)
    {
        lock (_writeGate)
        {
            if (_closed) throw new IOException("link closed");
            _stream.Write(bytes, 0, bytes.Length);
            _stream.Flush();
        }
    }

    public void SendPlain(int type, byte[] payload) => SendRaw(FrameCodec.Encode(type, payload, 0));

    public Frame ReadFrame() => FrameCodec.Read(_stream);

    public void Dispose()
    {
        _closed = true;
        try { _stream.Dispose(); } catch (Exception) { }
        try { _client.Close(); } catch (Exception) { }
    }
}
