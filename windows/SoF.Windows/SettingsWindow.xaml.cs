using System.Windows;
using SoF.Core;

namespace SoF.Windows;

public partial class SettingsWindow : Window
{
    private readonly Store _store;
    private readonly Identity _identity;
    private readonly SessionManager _manager;
    private AppSettings _settings;

    public SettingsWindow(Store store, Identity identity, SessionManager manager)
    {
        InitializeComponent();
        _store = store;
        _identity = identity;
        _manager = manager;
        _settings = store.Settings();

        var version = typeof(SettingsWindow).Assembly.GetName().Version;
        VersionText.Text = $"v{version} · протокол SoF/1 · {store.RootPath}";
        MyNumberText.Text = identity.Number;
        FingerprintText.Text = $"Отпечаток ключа: {identity.Fingerprint}";
        CardBox.Text = ContactCard.Of(identity, manager.DisplayName, manager.FcmToken, Array.Empty<string>()).Encode();

        DisplayNameBox.Text = _settings.DisplayName;
        TcpPortBox.Text = _settings.TcpPort.ToString();
        UdpPortBox.Text = _settings.UdpPort.ToString();
        DiscoveryCheck.IsChecked = _settings.DiscoveryEnabled;
        RelayCheck.IsChecked = _settings.RelayEnabled;
        ServiceAccountBox.Text = _settings.ServiceAccountJson;
        FirebaseClientBox.Text = _settings.FirebaseClientJson;
        LogBox.Text = string.Join(Environment.NewLine, Logx.Snapshot().TakeLast(80));
    }

    private void CopyCard_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            Clipboard.SetText(CardBox.Text);
            MessageBox.Show("Карточка скопирована в буфер обмена.", "SoF");
        }
        catch (Exception ex)
        {
            MessageBox.Show($"Не удалось скопировать: {ex.Message}", "SoF");
        }
    }

    private void Save_Click(object sender, RoutedEventArgs e)
    {
        _settings.DisplayName = DisplayNameBox.Text.Trim();
        _settings.TcpPort = int.TryParse(TcpPortBox.Text, out var tcp) ? tcp : 47544;
        _settings.UdpPort = int.TryParse(UdpPortBox.Text, out var udp) ? udp : 47545;
        _settings.DiscoveryEnabled = DiscoveryCheck.IsChecked == true;
        _settings.RelayEnabled = RelayCheck.IsChecked == true;
        _store.SaveSettings(_settings);
        _manager.DisplayName = string.IsNullOrWhiteSpace(_settings.DisplayName) ? "SoF" : _settings.DisplayName;
        _manager.Reload(_settings);
        MessageBox.Show("Настройки сохранены. Порт и обнаружение применяются сразу.", "SoF");
    }

    private void SavePush_Click(object sender, RoutedEventArgs e)
    {
        _settings.ServiceAccountJson = ServiceAccountBox.Text.Trim();
        _settings.FirebaseClientJson = FirebaseClientBox.Text.Trim();
        _store.SaveSettings(_settings);
        var fcmSender = string.IsNullOrWhiteSpace(_settings.ServiceAccountJson)
            ? null
            : new FcmSender(_settings.ServiceAccountJson);
        _manager.Fcm = fcmSender;
        MessageBox.Show(
            fcmSender?.IsConfigured == true
                ? "Service account принят: побудки Android-контактов включены."
                : "Service account не разобран — отправка push недоступна.",
            "SoF");
    }

    private void Export_Click(object sender, RoutedEventArgs e)
    {
        var result = Prompt.Show("Экспорт идентичности",
            "Это приватный ключ. Перенесите его только на своё устройство и удалите из буфера после импорта.",
            multiline: true, initial: _identity.Export());
        if (result is not null)
        {
            try { Clipboard.SetText(result); } catch (Exception) { }
        }
    }

    private void Import_Click(object sender, RoutedEventArgs e)
    {
        var text = Prompt.Show("Импорт идентичности",
            "Внимание: номер и вся история на этом устройстве будут заменены. Вставьте строку SOFID1:…",
            multiline: true);
        if (string.IsNullOrWhiteSpace(text)) return;
        try
        {
            var imported = Identity.Import(text);
            _store.ReplaceIdentity(imported);
            MessageBox.Show($"Идентичность импортирована: {imported.Number}. Перезапустите SoF.", "SoF");
            Close();
        }
        catch (Exception ex)
        {
            MessageBox.Show($"Не удалось импортировать: {ex.Message}", "SoF");
        }
    }

    private void RefreshLog_Click(object sender, RoutedEventArgs e)
    {
        LogBox.Text = string.Join(Environment.NewLine, Logx.Snapshot().TakeLast(120));
    }

    private void Close_Click(object sender, RoutedEventArgs e) => Close();
}
