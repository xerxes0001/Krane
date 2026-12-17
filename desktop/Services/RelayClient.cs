using System;
using System.Collections.Generic;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;

namespace Krane.Desktop.Services
{
    public sealed class FriendInfo
    {
        public string Id { get; init; } = string.Empty;
        public string Name { get; init; } = string.Empty;
        public bool Online { get; init; }
    }

    public sealed class FriendSnapshot
    {
        public IReadOnlyList<FriendInfo> Friends { get; init; } = Array.Empty<FriendInfo>();
        public IReadOnlyList<FriendInfo> Incoming { get; init; } = Array.Empty<FriendInfo>();
    }

    // WebSocket client for the Krane relay.
    // Sends clipboard text and file chunks to the paired room (or directly to
    // a linked friend) and raises events for incoming content, presence
    // updates, friend list changes and connection changes.
    //
    // File chunks are binary frames whose first 16 bytes are the ASCII
    // transfer id, followed by the payload (see docs/PROTOCOL.md).

    public sealed class RelayClient : IDisposable
    {
        public const int FileChunkHeaderLength = 16;

        private ClientWebSocket? _socket;
        private CancellationTokenSource? _cts;
        private readonly SemaphoreSlim _sendLock = new(1, 1);
        private volatile bool _intentionalClose;

        public event Action<bool>? ConnectionChanged;
        public event Action<string, string, bool>? ClipboardReceived;
        public event Action<string>? SystemMessage;

        public event Action<FriendSnapshot>? FriendsUpdated;
        public event Action<string, string>? FriendRequested;
        public event Action<string, string>? FriendRequestSent;

        public event Action<string, string, long>? FileOffered;
        public event Action<string>? FileAccepted;
        public event Action<string, long>? FileCompleted;
        public event Action<string, string>? FileCanceled;
        public event Action<string, byte[], int>? FileChunkReceived;

        public bool IsConnected => _socket?.State == WebSocketState.Open;

        public async Task ConnectAsync(
            string serverUrl,
            string room,
            string deviceName,
            string? userId = null,
            string? secret = null,
            string? displayName = null)
        {
            await DisconnectAsync();

            _intentionalClose = false;

            var cts = new CancellationTokenSource();
            var socket = new ClientWebSocket();
            string query =
                $"{serverUrl.TrimEnd('/')}/ws" +
                $"?room={Uri.EscapeDataString(room)}" +
                $"&device={Uri.EscapeDataString(deviceName)}" +
                "&role=desktop";

            if (!string.IsNullOrEmpty(userId))
            {
                query +=
                    $"&user={Uri.EscapeDataString(userId)}" +
                    $"&secret={Uri.EscapeDataString(secret ?? string.Empty)}" +
                    $"&name={Uri.EscapeDataString(displayName ?? deviceName)}";
            }

            var uri = new Uri(query);

            await socket.ConnectAsync(uri, cts.Token);

            _socket = socket;
            _cts = cts;

            ConnectionChanged?.Invoke(true);

            _ = Task.Run(() => ReceiveLoopAsync(socket, cts.Token));
        }

        public async Task SendClipboardAsync(string text, string? to = null)
        {
            if (string.IsNullOrEmpty(to))
                await SendAsync(new { type = "clipboard", text });
            else
                await SendAsync(new { type = "clipboard", text, to });
        }

        public async Task SendFileOfferAsync(string id, string name, long size, string? to = null)
        {
            if (string.IsNullOrEmpty(to))
                await SendAsync(new { type = "file-offer", id, name, size });
            else
                await SendAsync(new { type = "file-offer", id, name, size, to });
        }

        public async Task SendFriendRequestAsync(string code)
        {
            await SendAsync(new { type = "friend-request", to = code });
        }

        public async Task AcceptFriendAsync(string userId)
        {
            await SendAsync(new { type = "friend-accept", from = userId });
        }

        public async Task DeclineFriendAsync(string userId)
        {
            await SendAsync(new { type = "friend-decline", from = userId });
        }

        public async Task RemoveFriendAsync(string userId)
        {
            await SendAsync(new { type = "friend-remove", id = userId });
        }

        public async Task AcceptFileAsync(string id)
        {
            await SendAsync(new { type = "file-accept", id });
        }

        public async Task SendFileCompleteAsync(string id, long size)
        {
            await SendAsync(new { type = "file-complete", id, size });
        }

        public async Task CancelFileAsync(string id, string reason)
        {
            await SendAsync(new { type = "file-cancel", id, reason });
        }

        public async Task SendFileChunkAsync(string id, byte[] payload, int count)
        {
            var socket = _socket;
            var cts = _cts;

            if (socket is not { State: WebSocketState.Open } || cts is null)
                throw new InvalidOperationException("Not connected.");

            var frame = new byte[FileChunkHeaderLength + count];
            Encoding.ASCII.GetBytes(id.PadRight(FileChunkHeaderLength), 0, FileChunkHeaderLength, frame, 0);
            Buffer.BlockCopy(payload, 0, frame, FileChunkHeaderLength, count);

            await _sendLock.WaitAsync(cts.Token);
            try
            {
                await socket.SendAsync(frame, WebSocketMessageType.Binary, true, cts.Token);
            }
            finally
            {
                _sendLock.Release();
            }
        }

        private async Task SendAsync(object payload)
        {
            var socket = _socket;
            var cts = _cts;

            if (socket is not { State: WebSocketState.Open } || cts is null)
                throw new InvalidOperationException("Not connected.");

            byte[] bytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(payload));

            await _sendLock.WaitAsync(cts.Token);
            try
            {
                await socket.SendAsync(bytes, WebSocketMessageType.Text, true, cts.Token);
            }
            finally
            {
                _sendLock.Release();
            }
        }

        private async Task ReceiveLoopAsync(ClientWebSocket socket, CancellationToken token)
        {
            var buffer = new byte[16 * 1024];
            var text = new StringBuilder();
            var binary = new System.IO.MemoryStream();

            try
            {
                while (socket.State == WebSocketState.Open && !token.IsCancellationRequested)
                {
                    var result = await socket.ReceiveAsync(buffer, token);

                    if (result.MessageType == WebSocketMessageType.Close)
                        break;

                    if (result.MessageType == WebSocketMessageType.Binary)
                    {
                        binary.Write(buffer, 0, result.Count);

                        if (!result.EndOfMessage)
                            continue;

                        HandleBinaryFrame(binary.GetBuffer(), (int)binary.Length);
                        binary.SetLength(0);
                    }
                    else
                    {
                        text.Append(Encoding.UTF8.GetString(buffer, 0, result.Count));

                        if (!result.EndOfMessage)
                            continue;

                        HandleMessage(text.ToString());
                        text.Clear();
                    }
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

        private void HandleBinaryFrame(byte[] data, int length)
        {
            if (length <= FileChunkHeaderLength)
                return;

            string id = Encoding.ASCII.GetString(data, 0, FileChunkHeaderLength);
            var payload = new byte[length - FileChunkHeaderLength];
            Buffer.BlockCopy(data, FileChunkHeaderLength, payload, 0, payload.Length);

            FileChunkReceived?.Invoke(id, payload, payload.Length);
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
                            string from = TryGetString(root, "from") ?? string.Empty;
                            bool direct = root.TryGetProperty("direct", out var directElement)
                                && directElement.ValueKind == JsonValueKind.True;

                            ClipboardReceived?.Invoke(content, from, direct);
                        }
                        break;

                    case "friends":
                        FriendsUpdated?.Invoke(new FriendSnapshot
                        {
                            Friends = ParseFriendList(root, "friends"),
                            Incoming = ParseFriendList(root, "incoming"),
                        });
                        break;

                    case "friend-request":
                        if (root.TryGetProperty("from", out var requesterElement)
                            && TryGetString(requesterElement, "id") is { } requesterId)
                        {
                            FriendRequested?.Invoke(requesterId, TryGetString(requesterElement, "name") ?? requesterId);
                        }
                        break;

                    case "friend-requested":
                        if (root.TryGetProperty("to", out var targetElement)
                            && TryGetString(targetElement, "id") is { } targetId)
                        {
                            FriendRequestSent?.Invoke(targetId, TryGetString(targetElement, "name") ?? targetId);
                        }
                        break;

                    case "presence":
                        if (root.TryGetProperty("message", out var messageElement)
                            && messageElement.GetString() is { } note)
                        {
                            SystemMessage?.Invoke(note);
                        }
                        break;

                    case "error":
                        if (root.TryGetProperty("message", out var errorElement)
                            && errorElement.GetString() is { } error)
                        {
                            SystemMessage?.Invoke(error);
                        }
                        break;

                    case "file-offer":
                        if (TryGetString(root, "id") is { } offerId
                            && TryGetString(root, "name") is { } offerName
                            && root.TryGetProperty("size", out var sizeElement)
                            && sizeElement.TryGetInt64(out long offerSize))
                        {
                            FileOffered?.Invoke(offerId, offerName, offerSize);
                        }
                        break;

                    case "file-accept":
                        if (TryGetString(root, "id") is { } acceptId)
                            FileAccepted?.Invoke(acceptId);
                        break;

                    case "file-complete":
                        if (TryGetString(root, "id") is { } completeId
                            && root.TryGetProperty("size", out var doneElement)
                            && doneElement.TryGetInt64(out long doneSize))
                        {
                            FileCompleted?.Invoke(completeId, doneSize);
                        }
                        break;

                    case "file-cancel":
                        if (TryGetString(root, "id") is { } cancelId)
                            FileCanceled?.Invoke(cancelId, TryGetString(root, "reason") ?? "");
                        break;
                }
            }
            catch (JsonException)
            {
            }
        }

        private static List<FriendInfo> ParseFriendList(JsonElement root, string property)
        {
            var list = new List<FriendInfo>();

            if (!root.TryGetProperty(property, out var array) || array.ValueKind != JsonValueKind.Array)
                return list;

            foreach (var item in array.EnumerateArray())
            {
                string id = TryGetString(item, "id") ?? string.Empty;

                if (id.Length == 0)
                    continue;

                list.Add(new FriendInfo
                {
                    Id = id,
                    Name = TryGetString(item, "name") ?? id,
                    Online = item.TryGetProperty("online", out var online)
                        && online.ValueKind == JsonValueKind.True,
                });
            }

            return list;
        }

        private static string? TryGetString(JsonElement root, string name)
        {
            return root.TryGetProperty(name, out var element) && element.ValueKind == JsonValueKind.String
                ? element.GetString()
                : null;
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
