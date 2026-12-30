namespace SoF.Core;

/// <summary>Диагностический лог без платформенных зависимостей.</summary>
public static class Logx
{
    private const int MaxLines = 500;
    private static readonly List<string> Lines = new();
    private static readonly object Gate = new();

    public static Action<string> Sink { get; set; }

    public static void I(string tag, string message)
    {
        var line = $"{DateTime.Now:HH:mm:ss} {tag}: {message}";
        lock (Gate)
        {
            Lines.Add(line);
            while (Lines.Count > MaxLines) Lines.RemoveAt(0);
        }
        Sink?.Invoke(line);
    }

    public static List<string> Snapshot()
    {
        lock (Gate) return new List<string>(Lines);
    }

    public static void Clear()
    {
        lock (Gate) Lines.Clear();
    }
}
