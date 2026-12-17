using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.ComponentModel;
using System.IO;
using System.Threading;
using System.Threading.Tasks;

namespace Krane.Desktop.Services
{
    public enum TransferState
    {
        Running,
        Completed,
        Failed,
        Canceled,
    }

    public sealed class TransferUpdate
    {
        public string Id { get; init; } = string.Empty;
        public string Name { get; init; } = string.Empty;
        public bool Incoming { get; init; }
        public long Bytes { get; init; }
        public long Total { get; init; }
        public TransferState State { get; init; }
        public string? Error { get; init; }
    }

    // Row model for the "Recent transfers" list on the Files page.
    public sealed class TransferItem : INotifyPropertyChanged
    {
        private double _progress;
        private string _detail = string.Empty;

        public TransferItem(string name)
        {
            Name = name;
        }

        public string Name { get; }

        public double Progress
        {
            get => _progress;
            set
            {
                _progress = value;
                PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(Progress)));
            }
        }

        public string Detail
        {
            get => _detail;
            set
            {
                _detail = value;
                PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(Detail)));
            }
        }

        public event PropertyChangedEventHandler? PropertyChanged;
    }

    // Streams files to the paired device and receives incoming files.
    // Outgoing files are read in 64 KiB chunks and sent over the relay;
    // incoming files are written to Downloads\Krane (configurable).
    public sealed class FileTransferService : IDisposable
    {
        private const int ChunkSize = 64 * 1024;
        private const int AcceptTimeoutMs = 15000;
        private const int ProgressIntervalMs = 120;

        private sealed class Outgoing
        {
            public required string Path { get; init; }
            public required string Name { get; init; }
            public required long Total { get; init; }
            public TaskCompletionSource<bool>? Accept { get; set; }
        }

        private sealed class Incoming
        {
            public required string Name { get; init; }
            public required long Total { get; init; }
            public required string PartPath { get; init; }
            public required FileStream Stream { get; init; }
            public long Bytes;
            public long LastUpdate;
        }

        private readonly RelayClient _relay;
        private readonly string _receiveFolder;
        private readonly ConcurrentDictionary<string, Outgoing> _outgoing = new();
        private readonly ConcurrentDictionary<string, Incoming> _incoming = new();
        private readonly ConcurrentDictionary<string, bool> _canceled = new();

        public event Action<TransferUpdate>? Updated;

        public FileTransferService(RelayClient relay, string? receiveFolder = null)
        {
            _relay = relay;
            _receiveFolder = receiveFolder ?? System.IO.Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
                "Downloads",
                "Krane");

            Directory.CreateDirectory(_receiveFolder);

            _relay.FileOffered += OnFileOffered;
            _relay.FileAccepted += OnFileAccepted;
            _relay.FileCompleted += OnFileCompleted;
            _relay.FileCanceled += OnFileCanceled;
            _relay.FileChunkReceived += OnFileChunkReceived;
            _relay.ConnectionChanged += OnConnectionChanged;
        }

        public async Task SendFilesAsync(IEnumerable<string> paths, string? to = null)
        {
            if (!_relay.IsConnected)
            {
                Updated?.Invoke(new TransferUpdate
                {
                    Id = Guid.NewGuid().ToString("N")[..16],
                    Name = "Files",
                    State = TransferState.Failed,
                    Error = string.IsNullOrEmpty(to) ? "Connect your phone first." : "Connect to Krane first.",
                });
                return;
            }

            foreach (string path in paths)
                await SendOneAsync(path, to);
        }

        private async Task SendOneAsync(string path, string? to)
        {
            string name = System.IO.Path.GetFileName(path);
            string id = Guid.NewGuid().ToString("N")[..16];

            long total;
            try
            {
                total = new FileInfo(path).Length;
            }
            catch (Exception ex)
            {
                Raise(new TransferUpdate
                {
                    Id = id,
                    Name = name,
                    State = TransferState.Failed,
                    Error = ex.Message,
                });
                return;
            }

            var accept = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            _outgoing[id] = new Outgoing { Path = path, Name = name, Total = total, Accept = accept };

            Raise(new TransferUpdate
            {
                Id = id,
                Name = name,
                Incoming = false,
                Bytes = 0,
                Total = total,
                State = TransferState.Running,
            });

            try
            {
                await _relay.SendFileOfferAsync(id, name, total, to);

                var winner = await Task.WhenAny(accept.Task, Task.Delay(AcceptTimeoutMs));

                if (winner != accept.Task || !await accept.Task)
                {
                    Raise(new TransferUpdate
                    {
                        Id = id,
                        Name = name,
                        Incoming = false,
                        Bytes = 0,
                        Total = total,
                        State = TransferState.Failed,
                        Error = "The other device did not accept.",
                    });
                    return;
                }

                await using var stream = new FileStream(
                    path, FileMode.Open, FileAccess.Read, FileShare.Read, ChunkSize, FileOptions.Asynchronous);

                var buffer = new byte[ChunkSize];
                long sent = 0;
                long last = 0;
                int read;

                while ((read = await stream.ReadAsync(buffer)) > 0)
                {
                    if (_canceled.ContainsKey(id))
                        throw new OperationCanceledException("The other device canceled the transfer.");

                    await _relay.SendFileChunkAsync(id, buffer, read);
                    sent += read;

                    long now = Environment.TickCount64;
                    if (now - last >= ProgressIntervalMs || sent == total)
                    {
                        last = now;
                        Raise(new TransferUpdate
                        {
                            Id = id,
                            Name = name,
                            Incoming = false,
                            Bytes = sent,
                            Total = total,
                            State = TransferState.Running,
                        });
                    }
                }

                await _relay.SendFileCompleteAsync(id, sent);

                Raise(new TransferUpdate
                {
                    Id = id,
                    Name = name,
                    Incoming = false,
                    Bytes = sent,
                    Total = total,
                    State = TransferState.Completed,
                });
            }
            catch (Exception ex)
            {
                bool wasCanceled = _canceled.ContainsKey(id);

                if (!wasCanceled)
                {
                    try
                    {
                        await _relay.CancelFileAsync(id, ex.Message);
                    }
                    catch
                    {
                        // Best effort.
                    }
                }

                Raise(new TransferUpdate
                {
                    Id = id,
                    Name = name,
                    Incoming = false,
                    State = wasCanceled ? TransferState.Canceled : TransferState.Failed,
                    Error = wasCanceled ? null : ex.Message,
                });
            }
            finally
            {
                _outgoing.TryRemove(id, out _);
                _canceled.TryRemove(id, out _);
            }
        }

        // INCOMING FILES

        private void OnFileOffered(string id, string name, long size)
        {
            if (_incoming.ContainsKey(id))
                return;

            string safeName = SanitizeFileName(name);
            string partPath = System.IO.Path.Combine(_receiveFolder, safeName + ".krane-part");

            try
            {
                var stream = new FileStream(
                    partPath, FileMode.Create, FileAccess.Write, FileShare.None, ChunkSize, FileOptions.Asynchronous);

                _incoming[id] = new Incoming
                {
                    Name = safeName,
                    Total = size,
                    PartPath = partPath,
                    Stream = stream,
                };

                Raise(new TransferUpdate
                {
                    Id = id,
                    Name = safeName,
                    Incoming = true,
                    Bytes = 0,
                    Total = size,
                    State = TransferState.Running,
                });

                _ = _relay.AcceptFileAsync(id);
            }
            catch (Exception ex)
            {
                Raise(new TransferUpdate
                {
                    Id = id,
                    Name = safeName,
                    Incoming = true,
                    Total = size,
                    State = TransferState.Failed,
                    Error = ex.Message,
                });

                _ = _relay.CancelFileAsync(id, "Cannot save file");
            }
        }

        private void OnFileChunkReceived(string id, byte[] data, int length)
        {
            if (!_incoming.TryGetValue(id, out var transfer))
                return;

            try
            {
                transfer.Stream.Write(data, 0, length);
                transfer.Bytes += length;

                long now = Environment.TickCount64;
                if (now - transfer.LastUpdate >= ProgressIntervalMs)
                {
                    transfer.LastUpdate = now;
                    Raise(new TransferUpdate
                    {
                        Id = id,
                        Name = transfer.Name,
                        Incoming = true,
                        Bytes = transfer.Bytes,
                        Total = transfer.Total,
                        State = TransferState.Running,
                    });
                }
            }
            catch (Exception ex)
            {
                AbortIncoming(id, ex.Message);
            }
        }

        private void OnFileCompleted(string id, long size)
        {
            if (!_incoming.TryRemove(id, out var transfer))
                return;

            try
            {
                transfer.Stream.Flush();
                transfer.Stream.Close();
                transfer.Stream.Dispose();

                string finalPath = GetUniquePath(_receiveFolder, transfer.Name);
                File.Move(transfer.PartPath, finalPath);

                Raise(new TransferUpdate
                {
                    Id = id,
                    Name = transfer.Name,
                    Incoming = true,
                    Bytes = transfer.Bytes,
                    Total = transfer.Total,
                    State = TransferState.Completed,
                });
            }
            catch (Exception ex)
            {
                TryDelete(transfer.PartPath);
                Raise(new TransferUpdate
                {
                    Id = id,
                    Name = transfer.Name,
                    Incoming = true,
                    Bytes = transfer.Bytes,
                    Total = transfer.Total,
                    State = TransferState.Failed,
                    Error = ex.Message,
                });
            }
        }

        private void OnFileCanceled(string id, string reason)
        {
            _canceled[id] = true;

            if (_incoming.ContainsKey(id))
            {
                AbortIncoming(id, reason);
            }
        }

        private void AbortIncoming(string id, string reason)
        {
            if (!_incoming.TryRemove(id, out var transfer))
                return;

            try
            {
                transfer.Stream.Close();
                transfer.Stream.Dispose();
            }
            catch
            {
                // Best effort.
            }

            TryDelete(transfer.PartPath);

            Raise(new TransferUpdate
            {
                Id = id,
                Name = transfer.Name,
                Incoming = true,
                Bytes = transfer.Bytes,
                Total = transfer.Total,
                State = TransferState.Canceled,
                Error = reason,
            });
        }

        private void OnFileAccepted(string id)
        {
            if (_outgoing.TryGetValue(id, out var transfer))
                transfer.Accept?.TrySetResult(true);
        }

        private void OnConnectionChanged(bool connected)
        {
            if (connected)
                return;

            foreach (var id in _incoming.Keys)
                AbortIncoming(id, "Connection lost.");

            foreach (var transfer in _outgoing.Values)
                transfer.Accept?.TrySetResult(false);
        }

        private void Raise(TransferUpdate update)
        {
            Updated?.Invoke(update);
        }

        private static string SanitizeFileName(string name)
        {
            string baseName = System.IO.Path.GetFileName(name);

            if (string.IsNullOrWhiteSpace(baseName))
                return "file";

            foreach (char invalid in System.IO.Path.GetInvalidFileNameChars())
                baseName = baseName.Replace(invalid, '_');

            baseName = baseName.Trim().TrimEnd('.');

            if (string.IsNullOrWhiteSpace(baseName))
                return "file";

            return baseName.Length > 200 ? baseName[..200] : baseName;
        }

        private static string GetUniquePath(string folder, string name)
        {
            string candidate = System.IO.Path.Combine(folder, name);

            if (!File.Exists(candidate))
                return candidate;

            string stem = System.IO.Path.GetFileNameWithoutExtension(name);
            string extension = System.IO.Path.GetExtension(name);

            for (int index = 1; ; index++)
            {
                candidate = System.IO.Path.Combine(folder, $"{stem} ({index}){extension}");

                if (!File.Exists(candidate))
                    return candidate;
            }
        }

        private static void TryDelete(string path)
        {
            try
            {
                if (File.Exists(path))
                    File.Delete(path);
            }
            catch
            {
                // Best effort.
            }
        }

        public void Dispose()
        {
            foreach (var id in _incoming.Keys)
                AbortIncoming(id, "Transfer canceled.");

            _relay.FileOffered -= OnFileOffered;
            _relay.FileAccepted -= OnFileAccepted;
            _relay.FileCompleted -= OnFileCompleted;
            _relay.FileCanceled -= OnFileCanceled;
            _relay.FileChunkReceived -= OnFileChunkReceived;
            _relay.ConnectionChanged -= OnConnectionChanged;
        }
    }
}
