using System.ComponentModel;
using System.Runtime.CompilerServices;
using System.Windows;
using System.Windows.Media;

namespace SoF.Windows;

public abstract class Observable : INotifyPropertyChanged
{
    public event PropertyChangedEventHandler PropertyChanged;

    protected void Raise([CallerMemberName] string name = null) =>
        PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(name));

    protected bool Set<T>(ref T field, T value, [CallerMemberName] string name = null)
    {
        if (EqualityComparer<T>.Default.Equals(field, value)) return false;
        field = value;
        Raise(name);
        return true;
    }
}

public sealed class ContactVm : Observable
{
    private string _name = string.Empty;
    private string _meta = string.Empty;
    private string _preview = string.Empty;

    public string Number { get; init; }

    public string Name
    {
        get => _name;
        set => Set(ref _name, value);
    }

    public string Meta
    {
        get => _meta;
        set => Set(ref _meta, value);
    }

    public string Preview
    {
        get => _preview;
        set => Set(ref _preview, value);
    }
}

public sealed class MessageVm : Observable
{
    private string _text = string.Empty;
    private string _meta = string.Empty;

    public string Id { get; init; }
    public bool Outgoing { get; init; }
    public HorizontalAlignment Alignment => Outgoing ? HorizontalAlignment.Right : HorizontalAlignment.Left;
    public Brush Bubble => Outgoing
        ? new SolidColorBrush(Color.FromRgb(0x1F, 0x5E, 0x4C))
        : new SolidColorBrush(Color.FromRgb(0x24, 0x2A, 0x34));

    public string Text
    {
        get => _text;
        set => Set(ref _text, value);
    }

    public string Meta
    {
        get => _meta;
        set => Set(ref _meta, value);
    }
}
