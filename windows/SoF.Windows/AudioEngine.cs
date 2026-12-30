using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using NAudio.Wave;
using SoF.Core;

namespace SoF.Windows;

/// <summary>
/// Голосовой канал Windows: PCM 16 кГц моно → ADPCM (4:1) → AES-256-GCM → UDP.
/// 20 мс на пакет (~72 кбит/с с заголовками). Совместим с Android-версией побитово.
/// </summary>
public sealed class AudioEngine : IAudioEngine
{
    public const int SampleRate = 16000;
    private const int FrameSamples = 320;

    private UdpClient _udp;
    private WaveInEvent _waveIn;
    private WaveOutEvent _waveOut;
    private BufferedWaveProvider _playback;
    private CancellationTokenSource _cts;
    private IPEndPoint _remote;

    private byte[] _sendKey = Array.Empty<byte>();
    private byte[] _recvKey = Array.Empty<byte>();
    private byte[] _ivPrefix = Array.Empty<byte>();
    private readonly int[] _encodeState = Adpcm.NewState();
    private readonly int[] _decodeState = Adpcm.NewState();

    private long _sendSequence;
    private long _lastReceived = -1;
    private volatile bool _running;

    public bool IsRunning => _running;
    public int LocalPort { get; private set; }

    public int Open(int preferredPort, byte[] mediaSendKey, byte[] mediaRecvKey, byte[] ivPrefix)
    {
        Close();
        _sendKey = mediaSendKey;
        _recvKey = mediaRecvKey;
        _ivPrefix = ivPrefix;
        try
        {
            _udp = new UdpClient(new IPEndPoint(IPAddress.Any, preferredPort));
        }
        catch (SocketException)
        {
            _udp = new UdpClient(new IPEndPoint(IPAddress.Any, 0));
        }
        LocalPort = ((IPEndPoint)_udp.Client.LocalEndPoint).Port;
        _running = true;
        _cts = new CancellationTokenSource();
        _ = Task.Run(() => ReceiveLoop(_cts.Token));
        StartDevices();
        Logx.I("audio", $"медиа-канал открыт на UDP {LocalPort}");
        return LocalPort;
    }

    public void Connect(string host, int port)
    {
        try
        {
            var address = IPAddress.TryParse(host, out var parsed)
                ? parsed
                : Dns.GetHostAddresses(host).FirstOrDefault();
            if (address is null) return;
            _remote = new IPEndPoint(address, port);
            Logx.I("audio", $"медиа -> {host}:{port}");
        }
        catch (Exception e)
        {
            Logx.I("audio", $"connect: {e.Message}");
        }
    }

    public void Close()
    {
        _running = false;
        _cts?.Cancel();
        _cts = null;
        try
        {
            if (_waveIn is not null)
            {
                _waveIn.DataAvailable -= OnMicrophone;
                _waveIn.StopRecording();
                _waveIn.Dispose();
            }
        }
        catch (Exception) { }
        _waveIn = null;
        try { _waveOut?.Stop(); } catch (Exception) { }
        try { _waveOut?.Dispose(); } catch (Exception) { }
        _waveOut = null;
        _playback = null;
        try { _udp?.Dispose(); } catch (Exception) { }
        _udp = null;
        _remote = null;
    }

    public void Dispose() => Close();

    private void StartDevices()
    {
        try
        {
            _playback = new BufferedWaveProvider(new WaveFormat(SampleRate, 16, 1))
            {
                BufferDuration = TimeSpan.FromMilliseconds(600),
                DiscardOnBufferOverflow = true
            };
            _waveOut = new WaveOutEvent { DesiredLatency = 120 };
            _waveOut.Init(_playback);
            _waveOut.Play();
        }
        catch (Exception e)
        {
            Logx.I("audio", $"динамик: {e.Message}");
        }

        try
        {
            _waveIn = new WaveInEvent
            {
                WaveFormat = new WaveFormat(SampleRate, 16, 1),
                BufferMilliseconds = 20,
                NumberOfBuffers = 3
            };
            _waveIn.DataAvailable += OnMicrophone;
            _waveIn.StartRecording();
        }
        catch (Exception e)
        {
            Logx.I("audio", $"микрофон: {e.Message}");
        }
    }

    private void OnMicrophone(object sender, WaveInEventArgs e)
    {
        if (!_running || _remote is null || _udp is null) return;
        var samples = e.BytesRecorded / 2;
        var pcm = new short[FrameSamples];
        var offset = 0;
        while (offset + FrameSamples <= samples)
        {
            for (var i = 0; i < FrameSamples; i++)
            {
                pcm[i] = BitConverter.ToInt16(e.Buffer, (offset + i) * 2);
            }
            var encoded = Adpcm.Encode(pcm, FrameSamples, _encodeState);
            var sequence = _sendSequence++;
            var sealedPart = Crypto.AesEncrypt(_sendKey, Nonce(sequence), encoded, new byte[] { 0x4D });
            var packet = new byte[4 + sealedPart.Length];
            packet[0] = (byte)(sequence >> 24);
            packet[1] = (byte)(sequence >> 16);
            packet[2] = (byte)(sequence >> 8);
            packet[3] = (byte)sequence;
            Buffer.BlockCopy(sealedPart, 0, packet, 4, sealedPart.Length);
            try
            {
                _udp.Send(packet, packet.Length, _remote);
            }
            catch (Exception)
            {
                // сеть моргнула — пакет теряется, как и положено в реальном времени
            }
            offset += FrameSamples;
        }
    }

    private async Task ReceiveLoop(CancellationToken token)
    {
        var pcm = new short[FrameSamples];
        var bytes = new byte[FrameSamples * 2];
        while (!token.IsCancellationRequested)
        {
            try
            {
                var result = await _udp.ReceiveAsync(token);
                var buffer = result.Buffer;
                if (buffer.Length <= 4) continue;
                var sequence = ((long)buffer[0] << 24) | ((long)buffer[1] << 16) | ((long)buffer[2] << 8) | buffer[3];
                if (sequence <= _lastReceived && _lastReceived - sequence < 128) continue;
                _lastReceived = sequence;
                byte[] plain;
                try
                {
                    plain = Crypto.AesDecrypt(_recvKey, Nonce(sequence), buffer[4..], new byte[] { 0x4D });
                }
                catch (CryptographicException)
                {
                    continue;
                }
                var count = Adpcm.Decode(plain, pcm, _decodeState);
                if (count <= 0) continue;
                for (var i = 0; i < count; i++)
                {
                    bytes[i * 2] = (byte)(pcm[i] & 0xFF);
                    bytes[i * 2 + 1] = (byte)((pcm[i] >> 8) & 0xFF);
                }
                _playback?.AddSamples(bytes, 0, count * 2);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception)
            {
                if (token.IsCancellationRequested) break;
            }
        }
    }

    private byte[] Nonce(long sequence)
    {
        var nonce = new byte[12];
        Buffer.BlockCopy(_ivPrefix, 0, nonce, 0, 8);
        nonce[8] = (byte)(sequence >> 24);
        nonce[9] = (byte)(sequence >> 16);
        nonce[10] = (byte)(sequence >> 8);
        nonce[11] = (byte)sequence;
        return nonce;
    }
}
