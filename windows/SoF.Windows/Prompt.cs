using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

namespace SoF.Windows;

/// <summary>Простой ввод текста (WPF не имеет встроенного InputBox).</summary>
public static class Prompt
{
    public static string Show(string title, string message, bool multiline = true, string initial = "")
    {
        var window = new Window
        {
            Title = title,
            Width = 560,
            Height = multiline ? 360 : 190,
            Background = new SolidColorBrush(Color.FromRgb(0x12, 0x16, 0x1C)),
            WindowStartupLocation = WindowStartupLocation.CenterOwner
        };

        var panel = new DockPanel { Margin = new Thickness(12) };

        var buttons = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            HorizontalAlignment = HorizontalAlignment.Right,
            Margin = new Thickness(0, 8, 0, 0)
        };
        var ok = new Button { Content = "OK", Width = 96, Margin = new Thickness(0, 0, 8, 0), IsDefault = true };
        var cancel = new Button { Content = "Отмена", Width = 96, IsCancel = true };
        buttons.Children.Add(ok);
        buttons.Children.Add(cancel);

        var input = new TextBox
        {
            Text = initial,
            AcceptsReturn = multiline,
            AcceptsTab = multiline,
            Height = multiline ? 220 : 28,
            TextWrapping = TextWrapping.Wrap,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            Background = new SolidColorBrush(Color.FromRgb(0x1B, 0x20, 0x29)),
            Foreground = new SolidColorBrush(Color.FromRgb(0xE6, 0xED, 0xF3))
        };

        var label = new TextBlock
        {
            Text = message,
            TextWrapping = TextWrapping.Wrap,
            Margin = new Thickness(0, 0, 0, 8),
            Foreground = new SolidColorBrush(Color.FromRgb(0x8B, 0x98, 0xA5))
        };

        DockPanel.SetDock(buttons, Dock.Bottom);
        DockPanel.SetDock(input, Dock.Bottom);
        panel.Children.Add(buttons);
        panel.Children.Add(input);
        panel.Children.Add(label);

        window.Content = panel;
        ok.Click += (_, _) => window.DialogResult = true;
        cancel.Click += (_, _) => window.DialogResult = false;
        return window.ShowDialog() == true ? input.Text : null;
    }
}
