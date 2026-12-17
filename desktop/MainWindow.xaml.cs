using System;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Media;
using Krane.Desktop.Services;

namespace Krane.Desktop
{
    public partial class MainWindow : Window
    {
        // KRANE MONOCHROME COLOUR SYSTEM

        private readonly Brush White =
            new SolidColorBrush(Color.FromRgb(242, 242, 242));

        private readonly Brush Grey =
            new SolidColorBrush(Color.FromRgb(133, 133, 133));

        private readonly Brush Muted =
            new SolidColorBrush(Color.FromRgb(104, 104, 104));

        private readonly Brush Black =
            new SolidColorBrush(Color.FromRgb(8, 8, 8));

        private readonly Brush Surface =
            new SolidColorBrush(Color.FromRgb(23, 23, 23));

        // RELAY CONNECTION STATE

        private readonly RelayClient _relay = new();
        private string _serverUrl = "ws://localhost:5210";
        private string _pairCode = string.Empty;

        public MainWindow()
        {
            InitializeComponent();

            StatusText.Text = "KRANE is ready.";
            StatusText.Foreground = Grey;

            DeviceStatus.Text = "●  Not connected";
            DeviceStatus.Foreground = Grey;

            _relay.ConnectionChanged += OnRelayConnectionChanged;
            _relay.ClipboardReceived += OnRemoteClipboard;
            _relay.SystemMessage += OnRelaySystemMessage;

            Closed += (_, _) => _relay.Dispose();
        }

        // DARK TITLE BAR (Windows 10 20H1 and newer, including Windows 11)

        [DllImport("dwmapi.dll", PreserveSig = true)]
        private static extern int DwmSetWindowAttribute(
            IntPtr hwnd,
            int attribute,
            ref int value,
            int size);

        protected override void OnSourceInitialized(EventArgs e)
        {
            base.OnSourceInitialized(e);

            try
            {
                IntPtr handle = new WindowInteropHelper(this).Handle;
                int enabled = 1;

                // 20 on current builds, 19 on early Windows 10 20H1 builds
                if (DwmSetWindowAttribute(handle, 20, ref enabled, sizeof(int)) != 0)
                {
                    DwmSetWindowAttribute(handle, 19, ref enabled, sizeof(int));
                }
            }
            catch
            {
                // The default title bar is fine if this is not supported.
            }
        }

        // COPY CONTENT TO WINDOWS CLIPBOARD

        private void CopyClipboard_Click(
            object sender,
            RoutedEventArgs e)
        {
            try
            {
                string content = ClipboardInput.Text;

                if (string.IsNullOrWhiteSpace(content))
                {
                    ShowStatus("Nothing to copy.", Grey);
                    return;
                }

                Clipboard.SetText(content);

                ShowStatus(
                    "Successfully copied to Windows clipboard.",
                    White);
            }
            catch (COMException)
            {
                ShowStatus(
                    "Clipboard is busy. Please try again.",
                    Grey);
            }
            catch (Exception ex)
            {
                ShowStatus(
                    "Clipboard error: " + ex.Message,
                    Grey);
            }
        }

        // READ WINDOWS CLIPBOARD

        private void ReadClipboard_Click(
            object sender,
            RoutedEventArgs e)
        {
            try
            {
                if (Clipboard.ContainsText())
                {
                    ClipboardInput.Text = Clipboard.GetText();

                    ShowStatus(
                        "Clipboard content loaded successfully.",
                        White);
                }
                else
                {
                    ShowStatus(
                        "No text available in clipboard.",
                        Grey);
                }
            }
            catch (COMException)
            {
                ShowStatus(
                    "Unable to access clipboard. Try again.",
                    Grey);
            }
            catch (Exception ex)
            {
                ShowStatus(
                    "Error: " + ex.Message,
                    Grey);
            }
        }

        // CLEAR EDITOR

        private void ClearClipboard_Click(
            object sender,
            RoutedEventArgs e)
        {
            ClipboardInput.Clear();

            ShowStatus(
                "Editor cleared.",
                Grey);
        }

        // CONNECT ANDROID DEVICE

        private async void ConnectDevice_Click(
            object sender,
            RoutedEventArgs e)
        {
            var dialog = new PairingWindow(
                _serverUrl,
                string.IsNullOrEmpty(_pairCode) ? PairingWindow.NewCode() : _pairCode)
            {
                Owner = this
            };

            if (dialog.ShowDialog() != true)
                return;

            _serverUrl = dialog.ServerUrl;
            _pairCode = dialog.PairCode;

            ShowStatus("Connecting to " + _serverUrl + "...", Grey);

            try
            {
                await _relay.ConnectAsync(_serverUrl, _pairCode, "Windows PC");
                ShowStatus("Connected. Pair code " + _pairCode + ".", White);
            }
            catch (Exception ex)
            {
                ShowStatus("Could not connect: " + ex.Message, Grey);
            }
        }

        // SEND EDITOR CONTENT TO THE PAIRED PHONE

        private async void SendToPhone_Click(
            object sender,
            RoutedEventArgs e)
        {
            if (!_relay.IsConnected)
            {
                ShowStatus("Connect your phone first.", Grey);
                return;
            }

            string content = ClipboardInput.Text;

            if (string.IsNullOrWhiteSpace(content))
            {
                ShowStatus("Nothing to send.", Grey);
                return;
            }

            try
            {
                await _relay.SendClipboardAsync(content);
                ShowStatus("Sent to phone.", White);
            }
            catch (Exception ex)
            {
                ShowStatus("Send failed: " + ex.Message, Grey);
            }
        }

        // RELAY EVENTS

        private void OnRelayConnectionChanged(bool connected)
        {
            Dispatcher.Invoke(() =>
            {
                DeviceStatus.Text = connected ? "●  Connected" : "●  Not connected";
                DeviceStatus.Foreground = connected ? White : Grey;
                SendToPhoneButton.IsEnabled = connected;

                if (!connected)
                    ShowStatus("Disconnected from the relay.", Grey);
            });
        }

        private void OnRemoteClipboard(string text)
        {
            Dispatcher.Invoke(() =>
            {
                ClipboardInput.Text = text;

                try
                {
                    Clipboard.SetText(text);
                    ShowStatus("Received from phone — copied to Windows clipboard.", White);
                }
                catch (Exception)
                {
                    ShowStatus("Received from phone.", White);
                }
            });
        }

        private void OnRelaySystemMessage(string message)
        {
            Dispatcher.Invoke(() => ShowStatus(message, Grey));
        }

        // GOOGLE SIGN-IN (PLACEHOLDER)

        private void SignIn_Click(
            object sender,
            RoutedEventArgs e)
        {
            ShowStatus("Google sign-in is coming next.", Grey);
        }

        // FRIENDS (PLACEHOLDER)

        private void AddFriend_Click(
            object sender,
            RoutedEventArgs e)
        {
            ShowStatus("Linking a friend's account is coming next.", Grey);
        }

        // FILE TRANSFER (PLACEHOLDER)

        private void SendFile_Click(
            object sender,
            RoutedEventArgs e)
        {
            ShowStatus("Sending files is coming next.", Grey);
        }

        private void Files_Drop(
            object sender,
            DragEventArgs e)
        {
            if (!e.Data.GetDataPresent(DataFormats.FileDrop))
                return;

            if (e.Data.GetData(DataFormats.FileDrop) is string[] files)
            {
                ShowStatus(
                    files.Length == 1
                        ? "1 file ready to send. Sending is coming next."
                        : files.Length + " files ready to send. Sending is coming next.",
                    White);
            }
        }

        // SIDEBAR NAVIGATION

        private void Navigation_Click(
            object sender,
            RoutedEventArgs e)
        {
            if (sender is not FrameworkElement item)
                return;

            string section = item.Tag?.ToString() ?? "Overview";

            // Buttons elsewhere on the page (for example "Open clipboard")
            // also use this handler, so keep the sidebar highlight in step.
            SyncSidebar(section);

            switch (section)
            {
                case "Overview":
                    PageTitle.Text = "Welcome to KRANE";
                    PageSubtitle.Text = "Your phone and PC, sharing one clipboard.";
                    ShowPage(OverviewPage);
                    ShowStatus("Workspace overview selected.", Grey);
                    break;

                case "Clipboard":
                    PageTitle.Text = "Clipboard";
                    PageSubtitle.Text = "Write or paste text, then copy it across.";
                    ShowPage(ClipboardPage);
                    ShowStatus("Clipboard workspace selected.", Grey);
                    ClipboardInput.Focus();
                    break;

                case "Files":
                    PageTitle.Text = "Files";
                    PageSubtitle.Text = "Send files to your phone or a friend.";
                    ShowPage(FilesPage);
                    ShowStatus("File transfer is coming soon.", Grey);
                    break;

                case "Screenshots":
                    PageTitle.Text = "Screenshots";
                    PageSubtitle.Text = "Screenshots from your phone.";
                    ShowPage(ScreenshotsPage);
                    ShowStatus("Screenshot management is coming soon.", Grey);
                    break;

                case "Friends":
                    PageTitle.Text = "Friends";
                    PageSubtitle.Text = "Share instantly with people you trust.";
                    ShowPage(FriendsPage);
                    ShowStatus("Friends selected.", Grey);
                    break;

                case "My Devices":
                    PageTitle.Text = "My devices";
                    PageSubtitle.Text = "The computers and phones on your account.";
                    ShowPage(DevicesPage);
                    ShowStatus("Device management selected.", Grey);
                    break;

                case "Settings":
                    PageTitle.Text = "Settings";
                    PageSubtitle.Text = "Account and app preferences.";
                    ShowPage(SettingsPage);
                    ShowStatus("Settings selected.", Grey);
                    break;

                default:
                    PageTitle.Text = "Welcome to KRANE";
                    PageSubtitle.Text = "Your phone and PC, sharing one clipboard.";
                    ShowPage(OverviewPage);
                    ShowStatus("Ready.", Grey);
                    break;
            }
        }

        // SHOW ONE PAGE, HIDE THE REST

        private void ShowPage(UIElement page)
        {
            OverviewPage.Visibility = Visibility.Collapsed;
            ClipboardPage.Visibility = Visibility.Collapsed;
            FilesPage.Visibility = Visibility.Collapsed;
            ScreenshotsPage.Visibility = Visibility.Collapsed;
            FriendsPage.Visibility = Visibility.Collapsed;
            DevicesPage.Visibility = Visibility.Collapsed;
            SettingsPage.Visibility = Visibility.Collapsed;

            page.Visibility = Visibility.Visible;
        }

        // KEEP THE SIDEBAR HIGHLIGHT MATCHING THE PAGE

        private void SyncSidebar(string section)
        {
            foreach (RadioButton radio in FindNavItems(this))
            {
                radio.IsChecked = radio.Tag?.ToString() == section;
            }
        }

        private static System.Collections.Generic.IEnumerable<RadioButton> FindNavItems(DependencyObject root)
        {
            int count = VisualTreeHelper.GetChildrenCount(root);

            for (int i = 0; i < count; i++)
            {
                DependencyObject child = VisualTreeHelper.GetChild(root, i);

                if (child is RadioButton radio && radio.GroupName == "nav")
                    yield return radio;

                foreach (RadioButton nested in FindNavItems(child))
                    yield return nested;
            }
        }

        // CENTRAL STATUS DISPLAY

        private void ShowStatus(string message, Brush colour)
        {
            StatusText.Text = message;
            StatusText.Foreground = colour;
        }
    }
}
