using System;
using System.IO;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace Krane.Desktop.Services
{
    // Persistent local Krane account: a 12-character user id, a device
    // generated secret and a display name. The id is shared with friends as
    // XXXX-XXXX-XXXX (the friend code).
    public sealed class KraneAccount
    {
        public const string Alphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
        private const int IdLength = 12;
        private const int SecretLength = 32;
        private const string SecretAlphabet =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

        private static readonly JsonSerializerOptions JsonOptions = new() { WriteIndented = true };

        public string Id { get; set; } = string.Empty;
        public string Secret { get; set; } = string.Empty;
        public string Name { get; set; } = string.Empty;

        public string Code => FormatCode(Id);

        public static string FormatCode(string id) =>
            id.Length == IdLength ? $"{id[..4]}-{id[4..8]}-{id[8..12]}" : id;

        public static string NormalizeCode(string? value)
        {
            if (string.IsNullOrWhiteSpace(value))
                return string.Empty;

            var chars = new StringBuilder();

            foreach (char c in value)
            {
                if (char.IsLetterOrDigit(c))
                    chars.Append(char.ToUpperInvariant(c));
            }

            return chars.ToString();
        }

        private static string StoragePath => System.IO.Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
            "Krane",
            "account.json");

        public static KraneAccount LoadOrCreate(string defaultName = "Windows PC")
        {
            try
            {
                if (File.Exists(StoragePath))
                {
                    var loaded = JsonSerializer.Deserialize<KraneAccount>(File.ReadAllText(StoragePath));

                    if (loaded is { Id.Length: IdLength, Secret.Length: >= 16 }
                        && !string.IsNullOrEmpty(loaded.Name))
                    {
                        return loaded;
                    }
                }
            }
            catch
            {
                // A corrupt account file is replaced with a fresh account.
            }

            var account = new KraneAccount
            {
                Id = RandomString(IdLength, Alphabet),
                Secret = RandomString(SecretLength, SecretAlphabet),
                Name = defaultName,
            };

            account.Save();
            return account;
        }

        public void Save()
        {
            try
            {
                string path = StoragePath;
                Directory.CreateDirectory(System.IO.Path.GetDirectoryName(path)!);
                File.WriteAllText(path, JsonSerializer.Serialize(this, JsonOptions));
            }
            catch
            {
                // Persisting the account is best effort; it still works for this session.
            }
        }

        private static string RandomString(int length, string alphabet)
        {
            var chars = new char[length];

            for (int i = 0; i < length; i++)
                chars[i] = alphabet[RandomNumberGenerator.GetInt32(alphabet.Length)];

            return new string(chars);
        }
    }
}
