using System.Collections.ObjectModel;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using Microsoft.Win32;
using SoF.Core;

namespace SoF.Windows;

public partial class MainWindow : Window
{
    private readonly Store _store;
    private readonly Identity _identity;
    private readonly SessionManager _manager;
    private readonly ObservableCollection<ContactVm> _contactVms = new();
    private readonly ObservableCollection<MessageVm> _messageVms = new();
    private Contact _current;
    private bool _incomingRinging;

    public MainWindow()
    {
        InitializeComponent();

        _store = new Store();
        _identity = _store.LoadOrCreateIdentity();
        Logx.Sink = line =>
        {
            try { _store.AppendLog(line); } catch (IOException) { }
        };
        Logx.I("sof", $"идентичность {_identity.Number} готова");

        var settings = _store.Settings();
        _manager = new SessionManager(_store, _identity, () => new AudioEngine());
        _manager.DisplayName = string.IsNullOrWhiteSpace(settings.DisplayName) ? "SoF" : settings.DisplayName;
        _manager.Fcm = string.IsNullOrWhiteSpace(settings.ServiceAccountJson)
            ? null
            : new FcmSender(settings.ServiceAccountJson);

        _manager.MessageReceived += OnMessageReceived;
        _manager.MessageStatusChanged += (_, _, _) => Ui(RefreshContacts);
        _manager.FileProgress += (peer, id, done, total) => Ui(() => UpdateProgress(peer, id, done, total));
        _manager.IncomingCall += OnIncomingCall;
        _manager.CallStateChanged += OnCallStateChanged;
        _manager.PeerStatusChanged += (_, _) => Ui(RefreshContacts);

        ContactsList.ItemsSource = _contactVms;
        MessagesList.ItemsSource = _messageVms;

        _manager.Start();
        RefreshContacts();
        UpdateHeader();

        var version = typeof(MainWindow).Assembly.GetName().Version;
        FooterText.Text = $"v{version} · {_identity.Number} · {_store.RootPath}";
        Closed += (_, _) => _manager.Stop();
    }

    private void Ui(Action action)
    {
        if (Dispatcher.CheckAccess()) action();
        else Dispatcher.BeginInvoke(action);
    }

    private void UpdateHeader()
    {
        var push = _manager.Fcm?.IsConfigured == true ? "push готов" : "push не настроен";
        MyNumberText.Text = $"{_identity.Number} · {_manager.StatusSummary()} · {push}";
    }

    private void RefreshContacts()
    {
        var contacts = _store.Contacts().OrderBy(c => c.DisplayName, StringComparer.CurrentCultureIgnoreCase).ToList();
        _contactVms.Clear();
        foreach (var contact in contacts)
        {
            var last = _store.LastMessage(contact.Number);
            var preview = last switch
            {
                null => "нет сообщений — нажмите, чтобы начать",
                { Kind: "file" } => $"файл: {last.FileName ?? last.Body}",
                _ => last.Body
            };
            _contactVms.Add(new ContactVm
            {
                Number = contact.Number,
                Name = contact.DisplayName,
                Meta = $"{contact.Number} · {_manager.StatusText(contact.Number)}",
                Preview = preview
            });
        }
        UpdateHeader();
        UpdateChatStatus();
    }

    private void UpdateProgress(string peer, string id, long done, long total)
    {
        if (_current?.Number != peer) return;
        var vm = _messageVms.FirstOrDefault(m => m.Id == id);
        if (vm is null) return;
        vm.Text = $"{vm.Text.Split('\n')[0]}\n{done * 100 / Math.Max(1, total)}% ({done / 1024} / {total / 1024} КБ)";
    }

    private void Contacts_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (ContactsList.SelectedItem is not ContactVm vm) return;
        _current = _store.Contact(vm.Number);
        ChatTitle.Text = _current?.DisplayName ?? vm.Number;
        ReloadMessages();
        UpdateChatStatus();
    }

    private void UpdateChatStatus()
    {
        if (_current is null)
        {
            ChatStatus.Text = "выберите контакт слева";
            return;
        }
        var verified = _current.Verified ? "ключ сверен" : "ключ не сверен";
        ChatStatus.Text = $"{_current.Number} · {_manager.StatusText(_current.Number)} · {verified}";
    }

    private void ReloadMessages()
    {
        _messageVms.Clear();
        if (_current is null) return;
        foreach (var message in _store.Messages(_current.Number))
        {
            _messageVms.Add(ToVm(message));
        }
        MessagesScroll.ScrollToEnd();
    }

    private static MessageVm ToVm(StoredMessage message)
    {
        var text = message.Kind == "file" ? $"файл: {message.FileName ?? message.Body}" : message.Body;
        var status = message.Status switch
        {
            "pending" => " · в очереди",
            "sent" => " · отправлено",
            "delivered" => " · доставлено",
            "received" => " · получено",
            "corrupt" => " · повреждён",
            "failed" => " · не доставлено",
            "receiving" => " · приём…",
            _ => string.Empty
        };
        return new MessageVm
        {
            Id = message.Id,
            Outgoing = message.Outgoing,
            Text = text,
            Meta = DateTimeOffset.FromUnixTimeMilliseconds(message.Ts).LocalDateTime.ToString("HH:mm") + status
        };
    }

    private void OnMessageReceived(string peer, StoredMessage message)
    {
        Ui(() =>
        {
            RefreshContacts();
            if (_current?.Number == peer) ReloadMessages();
        });
    }

    private void OnIncomingCall(string peer, string callId)
    {
        Ui(() =>
        {
            _incomingRinging = true;
            _current = _store.Contact(peer) ?? _current;
            ChatTitle.Text = _store.Contact(peer)?.DisplayName ?? peer;
            CallStateText.Text = "Входящий звонок";
            AcceptCallButton.Visibility = Visibility.Visible;
            HangupButton.Visibility = Visibility.Visible;
            ReloadMessages();
        });
    }

    private void OnCallStateChanged(string state)
    {
        Ui(() =>
        {
            switch (state)
            {
                case "active":
                    CallStateText.Text = "Разговор…";
                    AcceptCallButton.Visibility = Visibility.Collapsed;
                    HangupButton.Visibility = Visibility.Visible;
                    _incomingRinging = false;
                    break;
                case "outgoing":
                    CallStateText.Text = "Вызов…";
                    AcceptCallButton.Visibility = Visibility.Collapsed;
                    HangupButton.Visibility = Visibility.Visible;
                    break;
                case "failed":
                    CallStateText.Text = "Нет прямого канала — звонок невозможен";
                    AcceptCallButton.Visibility = Visibility.Collapsed;
                    HangupButton.Visibility = Visibility.Collapsed;
                    break;
                case "ended":
                    CallStateText.Text = "Звонок завершён";
                    AcceptCallButton.Visibility = Visibility.Collapsed;
                    HangupButton.Visibility = Visibility.Collapsed;
                    _incomingRinging = false;
                    break;
            }
        });
    }

    private void Send_Click(object sender, RoutedEventArgs e)
    {
        if (_current is null)
        {
            MessageBox.Show("Сначала выберите контакт слева.", "SoF");
            return;
        }
        var text = MessageInput.Text.Trim();
        if (string.IsNullOrEmpty(text)) return;
        MessageInput.Clear();
        _manager.SendText(_current.Number, text);
        ReloadMessages();
    }

    private void MessageInput_KeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter && Keyboard.Modifiers != ModifierKeys.Shift)
        {
            Send_Click(sender, e);
            e.Handled = true;
        }
    }

    private void Attach_Click(object sender, RoutedEventArgs e)
    {
        if (_current is null)
        {
            MessageBox.Show("Сначала выберите контакт слева.", "SoF");
            return;
        }
        var dialog = new OpenFileDialog { Title = "Файл для отправки" };
        if (dialog.ShowDialog() != true) return;
        var name = Path.GetFileName(dialog.FileName);
        _manager.SendFile(_current.Number, dialog.FileName, name, "application/octet-stream");
        ReloadMessages();
    }

    private void Call_Click(object sender, RoutedEventArgs e)
    {
        if (_current is null)
        {
            MessageBox.Show("Сначала выберите контакт слева.", "SoF");
            return;
        }
        var callId = _manager.StartCall(_current.Number);
        if (callId is null)
        {
            MessageBox.Show(
                "Нет прямого канала: звонок возможен, когда установлено прямое соединение " +
                "(LAN или известный адрес/порт). Текст и файлы при этом работают через релей.",
                "SoF");
            return;
        }
        CallStateText.Text = "Вызов…";
        HangupButton.Visibility = Visibility.Visible;
        AcceptCallButton.Visibility = Visibility.Collapsed;
    }

    private void AcceptCall_Click(object sender, RoutedEventArgs e)
    {
        _manager.AcceptCall();
        _incomingRinging = false;
    }

    private void Hangup_Click(object sender, RoutedEventArgs e)
    {
        if (_incomingRinging)
        {
            _manager.RejectCall();
            _incomingRinging = false;
        }
        else
        {
            _manager.Hangup();
        }
    }

    private void AddContact_Click(object sender, RoutedEventArgs e)
    {
        var text = Prompt.Show("Добавить контакт",
            "Вставьте карточку собеседника (начинается с SOF1:). " +
            "Её можно получить в его приложении: «Мой номер» → «Копировать».");
        if (string.IsNullOrWhiteSpace(text)) return;
        var card = ContactCard.Decode(text);
        if (card is null)
        {
            MessageBox.Show("Карточка не распознана.", "SoF");
            return;
        }
        if (card.Number == _identity.Number)
        {
            MessageBox.Show("Это ваша собственная карточка.", "SoF");
            return;
        }
        var contact = _manager.RegisterCard(card);
        RefreshContacts();
        MessageBox.Show($"Контакт «{contact.DisplayName}» добавлен: {contact.Number}", "SoF");
    }

    private void MyCard_Click(object sender, RoutedEventArgs e)
    {
        var card = ContactCard.Of(_identity, _manager.DisplayName, _manager.FcmToken, Array.Empty<string>()).Encode();
        var result = Prompt.Show("Мой номер",
            $"{_identity.Number}\n\nКарточка (передайте её собеседнику):\n" +
            "отпечаток ключа: " + _identity.Fingerprint + "\n\n" + card, multiline: true, initial: card);
        if (result is not null)
        {
            try { Clipboard.SetText(result); } catch (Exception) { }
        }
    }

    private void Settings_Click(object sender, RoutedEventArgs e)
    {
        var window = new SettingsWindow(_store, _identity, _manager) { Owner = this };
        window.ShowDialog();
        RefreshContacts();
        UpdateHeader();
    }

    private void Refresh_Click(object sender, RoutedEventArgs e)
    {
        RefreshContacts();
        ReloadMessages();
    }
}
