namespace SoF.Core;

/// <summary>
/// Звуковой канал звонка. Реализация — NAudio в Windows-приложении;
/// ядро работает только через этот интерфейс (и тестируется без звука).
/// </summary>
public interface IAudioEngine : IDisposable
{
    bool IsRunning { get; }
    int LocalPort { get; }

    /// <summary>Занимает UDP-порт и открывает микрофон/динамик. Возвращает локальный порт.</summary>
    int Open(int preferredPort, byte[] mediaSendKey, byte[] mediaRecvKey, byte[] ivPrefix);

    /// <summary>Задаёт адрес собеседника для исходящего потока.</summary>
    void Connect(string host, int port);

    void Close();
}
