using System;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;

namespace Krane.Desktop.Services
{
    // WebSocket client for the Krane relay.
    // Sends clipboard text to the paired room and raises events for
    // incoming clipboard content, presence updates and connection changes.

    public sealed class RelayClient : IDisposable
    {
        private ClientWebSocket? _socket;
        private CancellationTokenSource? _cts;
        private volatile bool _intentionalClose;

        public event Action<bool>? ConnectionChanged;
        public event Action<string>? ClipboardReceived;
        public event Action<string>? SystemMessage;

        public bool IsConnected => _socket?.State == WebSocketState.Open;

        public async Task ConnectAsync(string serverUrl, string room, string deviceName)
        {
            await DisconnectAsync();

            _intentionalClose = false;

            var cts = new CancellationTokenSource();
            var socket = new ClientWebSocket();
            var uri = new Uri(
                $"{serverUrl.TrimEnd('/')}/ws" +
                $"?room={Uri.EscapeDataString(room)}" +
                $"&device={Uri.EscapeDataString(deviceName)}" +
                "&role=desktop");

            await socket.ConnectAsync(uri, cts.Token);

            _socket = socket;
            _cts = cts;

            ConnectionChanged?.Invoke(true);

            _ = Task.Run(() => ReceiveLoopAsync(socket, cts.Token));
        }

        public async Task SendClipboardAsync(string text)
        {
            var socket = _socket;
            var cts = _cts;

            if (socket is not { State: WebSocketState.Open } || cts is null)
                throw new InvalidOperationException("Not connected.");

            byte[] bytes = Encoding.UTF8.GetBytes(
                JsonSerializer.Serialize(new { type = "clipboard", text }));

            await socket.SendAsync(bytes, WebSocketMessageType.Text, true, cts.Token);
        }

        private async Task ReceiveLoopAsync(ClientWebSocket socket, CancellationToken token)
        {
            var buffer = new byte[16 * 1024];
            var message = new StringBuilder();

            try
            {
                while (socket.State == WebSocketState.Open && !token.IsCancellationRequested)
                {
                    var result = await socket.ReceiveAsync(buffer, token);

                    if (result.MessageType == WebSocketMessageType.Close)
                        break;

                    message.Append(Encoding.UTF8.GetString(buffer, 0, result.Count));

                    if (!result.EndOfMessage)
                        continue;

                    HandleMessage(message.ToString());
                    message.Clear();
                }
            }
            catch (OperationCanceledException)
            {
            }
            catch (Exception ex)
            {
                if (!_intentionalClose)
                    SystemMessage?.Invoke("Connection lost: " + ex.Message);
            }

            if (!_intentionalClose)
                ConnectionChanged?.Invoke(false);
        }

        private void HandleMessage(string json)
        {
            try
            {
                using var doc = JsonDocument.Parse(json);
                var root = doc.RootElement;

                string type = root.TryGetProperty("type", out var typeElement)
                    ? typeElement.GetString() ?? string.Empty
                    : string.Empty;

                switch (type)
                {
                    case "clipboard":
                        if (root.TryGetProperty("text", out var textElement)
                            && textElement.GetString() is { } content)
                        {
                            ClipboardReceived?.Invoke(content);
                        }
                        break;

                    case "presence":
                        if (root.TryGetProperty("message", out var messageElement)
                            && messageElement.GetString() is { } note)
                        {
                            SystemMessage?.Invoke(note);
                        }
                        break;
                }
            }
            catch (JsonException)
            {
            }
        }

        public async Task DisconnectAsync()
        {
            _intentionalClose = true;

            var socket = _socket;
            var cts = _cts;

            _socket = null;
            _cts = null;

            if (socket is not null)
            {
                try
                {
                    if (socket.State == WebSocketState.Open)
                    {
                        await socket.CloseAsync(
                            WebSocketCloseStatus.NormalClosure,
                            "bye",
                            CancellationToken.None);
                    }
                }
                catch
                {
                    // Closing a broken socket is best effort.
                }

                socket.Dispose();
            }

            cts?.Cancel();
            cts?.Dispose();
        }

        public void Dispose()
        {
            _ = DisconnectAsync();
        }
    }
}
