using System;
using System.Windows;

namespace Krane.Desktop
{
    public partial class PairingWindow : Window
    {
        private const string CodeAlphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

        public string ServerUrl => ServerBox.Text.Trim();
        public string PairCode => CodeBox.Text.Trim().ToUpperInvariant();

        public PairingWindow(string serverUrl, string pairCode)
        {
            InitializeComponent();
            ServerBox.Text = serverUrl;
            CodeBox.Text = pairCode;
        }

        public static string NewCode()
        {
            var random = new Random();
            var chars = new char[6];

            for (int i = 0; i < chars.Length; i++)
                chars[i] = CodeAlphabet[random.Next(CodeAlphabet.Length)];

            return new string(chars);
        }

        private void Connect_Click(object sender, RoutedEventArgs e)
        {
            if (string.IsNullOrWhiteSpace(ServerBox.Text) || PairCode.Length < 4)
            {
                MessageBox.Show(
                    this,
                    "Enter a server address and a pair code of at least 4 characters.",
                    "Krane",
                    MessageBoxButton.OK,
                    MessageBoxImage.Warning);
                return;
            }

            DialogResult = true;
        }

        private void Cancel_Click(object sender, RoutedEventArgs e)
        {
            DialogResult = false;
        }
    }
}
