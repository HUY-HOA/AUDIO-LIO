using System.Collections.Concurrent;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using NAudio.Wave;
using NAudio.CoreAudioApi;
using SIPSorcery.Media;
using SIPSorcery.Net;
using SIPSorceryMedia.Abstractions;
using SIPSorceryMedia.Windows;

namespace LioAudio.Windows;

/// <summary>
/// Windows WebRTC endpoint for LIO-AUDIO.
/// Captures the default Windows output mix with WASAPI loopback and plays
/// remote Android microphone audio to the selected Windows playback device.
/// </summary>
internal sealed class AudioRelaySession : IAsyncDisposable
{
    private const string SignalBaseUrl = "wss://lio-audio-signal.botlio-lio.workers.dev";
    private const string RoomApiUrl = "https://lio-audio-signal.botlio-lio.workers.dev/v1/rooms";
    private const int MaxSignalBytes = 64 * 1024;
    private const int CaptureRate = 48000;
    private const int SamplesPerPacket = 960; // 20 ms at 48 kHz, mono.

    private readonly Action<string> _status;
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private readonly SemaphoreSlim _shutdownLock = new(1, 1);
    private readonly ConcurrentQueue<short[]> _audioFrames = new();
    private readonly List<short> _partialSamples = new();
    private readonly List<RTCIceCandidateInit> _pendingRemoteCandidates = new();
    private readonly object _sampleLock = new();

    private ClientWebSocket? _socket;
    private RTCPeerConnection? _peer;
    private AudioEncoder? _encoder;
    private WindowsAudioEndPoint? _playbackEndpoint;
    private MMDevice? _systemAudioDevice;
    private WasapiRecorder? _loopbackRecorder;
    private AudioFormat? _selectedFormat;
    private List<RTCIceServer> _iceServers = new()
    {
        new RTCIceServer { urls = "stun:stun.cloudflare.com:3478" }
    };
    private CancellationTokenSource? _sessionCts;
    private Task? _receiveTask;
    private Task? _audioSendTask;
    private bool _isOfferer;
    private bool _remoteDescriptionReady;
    private bool _iceRestartAttempted;
    private bool _shutdownCompleted;
    private bool _remoteHangupHandled;
    private bool _muted;
    private bool _loopbackStarted;
    private bool _disposed;
    private string? _roomCode;

    public AudioRelaySession(Action<string> status)
    {
        _status = status;
    }

    public string? RoomCode => _roomCode;
    public event Action? RemoteHangupReceived;

    public async Task<string> CreateRoomAndConnectAsync(MMDevice? systemAudioDevice, int playbackDeviceIndex, CancellationToken cancellationToken)
    {
        _systemAudioDevice = systemAudioDevice;
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(15) };
        using var response = await http.PostAsync(
            RoomApiUrl,
            new StringContent("{}", Encoding.UTF8, "application/json"),
            cancellationToken).ConfigureAwait(false);

        var body = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);
        if (!response.IsSuccessStatusCode)
        {
            throw new InvalidOperationException("Không tạo được phòng LIO-AUDIO: HTTP " + (int)response.StatusCode);
        }

        using var json = JsonDocument.Parse(body);
        var code = json.RootElement.GetProperty("roomCode").GetString();
        if (string.IsNullOrWhiteSpace(code) || !IsValidRoomCode(code))
        {
            throw new InvalidOperationException("Máy chủ trả về mã phòng không hợp lệ.");
        }

        _roomCode = code;
        await ConnectToRoomAsync(code, systemAudioDevice, playbackDeviceIndex, cancellationToken).ConfigureAwait(false);
        return code;
    }

    public async Task ConnectToRoomAsync(string roomCode, MMDevice? systemAudioDevice, int playbackDeviceIndex, CancellationToken cancellationToken)
    {
        ThrowIfDisposed();
        if (!IsValidRoomCode(roomCode))
        {
            throw new ArgumentException("Mã phòng phải gồm 64 ký tự hex.", nameof(roomCode));
        }

        if (_socket is not null || _peer is not null)
        {
            throw new InvalidOperationException("Đang có phiên âm thanh. Hãy ngắt phiên hiện tại trước.");
        }

        _roomCode = roomCode.ToLowerInvariant();
        _systemAudioDevice = systemAudioDevice;
        _shutdownCompleted = false;
        _remoteHangupHandled = false;
        _remoteDescriptionReady = false;
        _pendingRemoteCandidates.Clear();
        _sessionCts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        _socket = new ClientWebSocket();
        _socket.Options.KeepAliveInterval = TimeSpan.FromSeconds(20);

        var uri = new Uri(SignalBaseUrl + "/v1/rooms/" + _roomCode + "/connect");
        _status("Đang kết nối máy chủ ghép nối…");
        await _socket.ConnectAsync(uri, _sessionCts.Token).ConfigureAwait(false);

        _receiveTask = Task.Run(() => ReceiveLoopAsync(_sessionCts.Token), CancellationToken.None);
        _status("Đã mở kênh báo hiệu. Đang chờ điện thoại tham gia…");
        _playbackDeviceIndex = playbackDeviceIndex;
    }

    private int _playbackDeviceIndex = -1;

    public void SetMuted(bool muted)
    {
        _muted = muted;
        _status(muted ? "Đã tắt âm thanh hệ thống gửi sang điện thoại." : "Đã bật âm thanh hệ thống.");
    }

    public async Task HangUpAsync(bool notifyPeer = true)
    {
        await _shutdownLock.WaitAsync().ConfigureAwait(false);
        try
        {
            if (_shutdownCompleted) return;
            _shutdownCompleted = true;

            if (notifyPeer && _socket is { State: WebSocketState.Open })
            {
                try { await SendSignalAsync("hangup", new { }, CancellationToken.None).ConfigureAwait(false); }
                catch { /* The signalling channel may already be unavailable. */ }
            }

            _sessionCts?.Cancel();
            try { _socket?.Abort(); } catch { }
            if (_audioSendTask is not null)
            {
                try { await _audioSendTask.WaitAsync(TimeSpan.FromSeconds(2)).ConfigureAwait(false); } catch { }
                _audioSendTask = null;
            }
            if (_receiveTask is not null)
            {
                try { await _receiveTask.WaitAsync(TimeSpan.FromSeconds(2)).ConfigureAwait(false); } catch { }
                _receiveTask = null;
            }

            try { _peer?.Close("LIO-AUDIO call ended"); } catch { }
            _peer?.Dispose();
            _peer = null;
            _remoteDescriptionReady = false;
            _pendingRemoteCandidates.Clear();

            if (_encoder is IDisposable disposableEncoder) disposableEncoder.Dispose();
            _encoder = null;
            _selectedFormat = null;

            if (_loopbackRecorder is not null)
            {
                try { _loopbackRecorder.StopRecording(); } catch { }
                try { await _loopbackRecorder.DisposeAsync().ConfigureAwait(false); } catch { }
                _loopbackRecorder = null;
            }

            if (_playbackEndpoint is not null)
            {
                try { await _playbackEndpoint.CloseAudioSink().ConfigureAwait(false); } catch { }
                try { await _playbackEndpoint.CloseAudio().ConfigureAwait(false); } catch { }
                _playbackEndpoint = null;
            }

            try { _socket?.Dispose(); } catch { }
            _socket = null;
            try { _systemAudioDevice?.Dispose(); } catch { }
            _systemAudioDevice = null;

            _loopbackStarted = false;
            _iceRestartAttempted = false;
            _muted = false;
            lock (_sampleLock) _partialSamples.Clear();
            while (_audioFrames.TryDequeue(out _)) { }
            _sessionCts?.Dispose();
            _sessionCts = null;
            _status("Đã ngắt kết nối.");
            _roomCode = null;
        }
        finally
        {
            _shutdownLock.Release();
        }
    }

    private async Task ReceiveLoopAsync(CancellationToken cancellationToken)
    {
        if (_socket is null) return;

        var buffer = new byte[8192];
        var message = new MemoryStream();

        try
        {
            while (!cancellationToken.IsCancellationRequested && _socket.State == WebSocketState.Open)
            {
                var result = await _socket.ReceiveAsync(new ArraySegment<byte>(buffer), cancellationToken)
                    .ConfigureAwait(false);

                if (result.MessageType == WebSocketMessageType.Close)
                {
                    _status("Máy chủ đã đóng kênh ghép nối.");
                    return;
                }

                if (result.MessageType != WebSocketMessageType.Text)
                {
                    continue;
                }

                message.Write(buffer, 0, result.Count);
                if (message.Length > MaxSignalBytes)
                {
                    throw new InvalidOperationException("Gói tín hiệu vượt quá giới hạn cho phép.");
                }

                if (result.EndOfMessage)
                {
                    var text = Encoding.UTF8.GetString(message.ToArray());
                    message.SetLength(0);
                    await HandleSignalAsync(text, cancellationToken).ConfigureAwait(false);
                }
            }
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            // Normal teardown.
        }
        catch (Exception ex)
        {
            _status("Mất kênh báo hiệu: " + ex.Message);
        }
        finally
        {
            message.Dispose();
        }
    }

    private async Task HandleSignalAsync(string text, CancellationToken cancellationToken)
    {
        using var packet = JsonDocument.Parse(text);
        var root = packet.RootElement;
        if (root.ValueKind != JsonValueKind.Object)
        {
            _status("Đã bỏ qua gói signaling không phải JSON object.");
            return;
        }

        var type = root.TryGetProperty("type", out var typeElement) &&
            typeElement.ValueKind == JsonValueKind.String
                ? typeElement.GetString()
                : null;
        var data = root.TryGetProperty("data", out var dataElement) ? dataElement : default;

        switch (type)
        {
            case "ready":
                _isOfferer = root.TryGetProperty("role", out var roleElement) &&
                    roleElement.GetString() == "offerer";
                _iceServers = root.TryGetProperty("iceServers", out var iceElement)
                    ? ParseIceServers(iceElement)
                    : DefaultIceServers();
                await InitializePeerConnectionAsync(cancellationToken).ConfigureAwait(false);
                _status(_isOfferer
                    ? "Windows đã tạo phòng. Đang chờ thiết bị Android tham gia…"
                    : "Windows đã tham gia phòng. Đang chờ SDP từ thiết bị chủ…");
                break;

            case "peer_joined":
                if (_isOfferer) await CreateAndSendOfferAsync(cancellationToken).ConfigureAwait(false);
                break;

            case "offer":
                if (data.ValueKind != JsonValueKind.Object ||
                    !data.TryGetProperty("sdp", out var offerSdp) ||
                    offerSdp.ValueKind != JsonValueKind.String ||
                    string.IsNullOrWhiteSpace(offerSdp.GetString()))
                {
                    _status("Đã bỏ qua offer không hợp lệ.");
                    break;
                }
                await AcceptOfferAndSendAnswerAsync(offerSdp.GetString()!, cancellationToken)
                    .ConfigureAwait(false);
                break;

            case "answer":
                if (data.ValueKind == JsonValueKind.Object &&
                    data.TryGetProperty("sdp", out var answerSdp) &&
                    answerSdp.ValueKind == JsonValueKind.String &&
                    !string.IsNullOrWhiteSpace(answerSdp.GetString()))
                {
                    _remoteDescriptionReady = false;
                    var result = _peer?.setRemoteDescription(new RTCSessionDescriptionInit
                    {
                        type = RTCSdpType.answer,
                        sdp = answerSdp.GetString()
                    });
                    if (result == SetDescriptionResultEnum.OK)
                    {
                        _remoteDescriptionReady = true;
                        FlushPendingRemoteCandidates();
                        _status("Đã nhận phản hồi WebRTC. Đang kết nối âm thanh…");
                    }
                    else
                    {
                        _status("Không chấp nhận được answer từ thiết bị Android.");
                    }
                }
                break;

            case "ice":
                await AddRemoteIceCandidateAsync(data).ConfigureAwait(false);
                break;

            case "hangup":
            case "peer_left":
                _status("Thiết bị bên kia đã ngắt cuộc gọi.");
                NotifyRemoteHangup();
                break;
        }
    }

    private void NotifyRemoteHangup()
    {
        if (_remoteHangupHandled) return;
        _remoteHangupHandled = true;
        RemoteHangupReceived?.Invoke();
    }

    private static List<RTCIceServer> DefaultIceServers() => new()
    {
        new RTCIceServer { urls = "stun:stun.cloudflare.com:3478" }
    };

    private static List<RTCIceServer> ParseIceServers(JsonElement items)
    {
        var result = new List<RTCIceServer>();
        if (items.ValueKind != JsonValueKind.Array) return DefaultIceServers();
        foreach (var item in items.EnumerateArray())
        {
            var username = item.TryGetProperty("username", out var usernameElement) &&
                usernameElement.ValueKind == JsonValueKind.String
                    ? usernameElement.GetString() ?? ""
                    : "";
            var credential = item.TryGetProperty("credential", out var credentialElement) &&
                credentialElement.ValueKind == JsonValueKind.String
                    ? credentialElement.GetString() ?? ""
                    : "";
            var urls = new List<string>();
            if (item.TryGetProperty("urls", out var urlElement) && urlElement.ValueKind == JsonValueKind.Array)
            {
                foreach (var url in urlElement.EnumerateArray())
                {
                    if (url.ValueKind == JsonValueKind.String && !string.IsNullOrWhiteSpace(url.GetString())) urls.Add(url.GetString()!);
                }
            }
            else if (item.TryGetProperty("urls", out urlElement) && urlElement.ValueKind == JsonValueKind.String && !string.IsNullOrWhiteSpace(urlElement.GetString()))
            {
                urls.Add(urlElement.GetString()!);
            }

            foreach (var url in urls)
            {
                if (!(url.StartsWith("stun:", StringComparison.OrdinalIgnoreCase) ||
                      url.StartsWith("turn:", StringComparison.OrdinalIgnoreCase) ||
                      url.StartsWith("turns:", StringComparison.OrdinalIgnoreCase))) continue;
                result.Add(new RTCIceServer { urls = url, username = username, credential = credential });
            }
        }
        return result.Count > 0 ? result : DefaultIceServers();
    }
    private Task InitializePeerConnectionAsync(CancellationToken cancellationToken)
    {
        if (_peer is not null) return Task.CompletedTask;

        var configuration = new RTCConfiguration
        {
            iceServers = _iceServers
        };
        _peer = new RTCPeerConnection(configuration);
        _encoder = new AudioEncoder(includeOpus: true);

        _playbackEndpoint = new WindowsAudioEndPoint(
            _encoder,
            _playbackDeviceIndex,
            -1,
            disableSource: true,
            disableSink: false);
        _playbackEndpoint.RestrictFormats(format => format.Codec == AudioCodecsEnum.OPUS);

        var audioFormats = _playbackEndpoint.GetAudioSinkFormats();
        if (audioFormats.Count == 0)
        {
            throw new InvalidOperationException("Không tìm được định dạng phát Opus tương thích cho âm thanh Android.");
        }

        var audioTrack = new MediaStreamTrack(audioFormats, MediaStreamStatusEnum.SendRecv);
        _peer.addTrack(audioTrack);
        _peer.OnAudioFormatsNegotiated += formats =>
        {
            var supportedFormats = formats.Where(IsSupportedVoiceCodec).ToList();
            if (supportedFormats.Count == 0)
            {
                _status("Hai thiết bị không có codec âm thanh tương thích.");
                return;
            }

            var format = supportedFormats[0];
            _selectedFormat = format;
            _playbackEndpoint.SetAudioSinkFormat(format);
        };
        _peer.OnAudioFrameReceived += _playbackEndpoint.GotEncodedMediaFrame;
        _peer.onicecandidate += candidate =>
        {
            _ = SendSignalAsync("ice", new
            {
                sdpMid = candidate.sdpMid,
                sdpMLineIndex = candidate.sdpMLineIndex,
                candidate = candidate.candidate
            }, cancellationToken);
        };
        _peer.onconnectionstatechange += async state =>
        {
            _status("WebRTC: " + state);
            if (state == RTCPeerConnectionState.connected)
            {
                _iceRestartAttempted = false;
                if (_playbackEndpoint is not null)
                {
                    await _playbackEndpoint.StartAudioSink().ConfigureAwait(false);
                }
                await StartLoopbackCaptureAsync(cancellationToken).ConfigureAwait(false);
                _status("Đã kết nối PC ↔ Android. Đang truyền âm thanh hệ thống PC.");
            }
            else if (state == RTCPeerConnectionState.failed)
            {
                if (_isOfferer && !_iceRestartAttempted)
                {
                    _iceRestartAttempted = true;
                    await RestartIceAsync().ConfigureAwait(false);
                }
                else
                {
                    _status("Đường truyền P2P bị lỗi. Mạng này có thể cần TURN hoặc đổi mạng.");
                }
            }
            else if (state == RTCPeerConnectionState.closed)
            {
                if (_playbackEndpoint is not null)
                {
                    await _playbackEndpoint.CloseAudioSink().ConfigureAwait(false);
                }
            }
        };

        return Task.CompletedTask;
    }

    private async Task RestartIceAsync()
    {
        var peer = _peer;
        var socket = _socket;
        var cancellationToken = _sessionCts?.Token ?? CancellationToken.None;
        if (peer is null || socket is null || socket.State != WebSocketState.Open) return;

        try
        {
            _remoteDescriptionReady = false;
            peer.restartIce();
            var offer = peer.createOffer(null);
            await peer.setLocalDescription(offer).ConfigureAwait(false);
            await SendSignalAsync("offer", new { sdp = offer.sdp }, cancellationToken).ConfigureAwait(false);
            _status("Đã gửi yêu cầu khôi phục ICE từ Windows…");
        }
        catch (Exception ex)
        {
            _status("Không khôi phục được ICE từ Windows: " + ex.Message);
        }
    }
    private async Task CreateAndSendOfferAsync(CancellationToken cancellationToken)
    {
        if (_peer is null) return;
        _status("Android đã tham gia. Đang tạo offer WebRTC…");
        var offer = _peer.createOffer(null);
        await _peer.setLocalDescription(offer).ConfigureAwait(false);
        await SendSignalAsync("offer", new { sdp = offer.sdp }, cancellationToken).ConfigureAwait(false);
    }

    private async Task AcceptOfferAndSendAnswerAsync(string sdp, CancellationToken cancellationToken)
    {
        if (_peer is null) return;

        _remoteDescriptionReady = false;
        var result = _peer.setRemoteDescription(new RTCSessionDescriptionInit
        {
            type = RTCSdpType.offer,
            sdp = sdp
        });
        if (result != SetDescriptionResultEnum.OK)
        {
            _status("Không chấp nhận được offer WebRTC: " + result);
            return;
        }

        _remoteDescriptionReady = true;
        FlushPendingRemoteCandidates();
        _status("Đang tạo phản hồi WebRTC…");
        var answer = _peer.createAnswer(null);
        await _peer.setLocalDescription(answer).ConfigureAwait(false);
        await SendSignalAsync("answer", new { sdp = answer.sdp }, cancellationToken).ConfigureAwait(false);
    }

    private Task AddRemoteIceCandidateAsync(JsonElement data)
    {
        if (_peer is null || data.ValueKind != JsonValueKind.Object ||
            !data.TryGetProperty("candidate", out var candidateElement) ||
            candidateElement.ValueKind != JsonValueKind.String)
        {
            return Task.CompletedTask;
        }

        var candidate = candidateElement.GetString();
        if (string.IsNullOrWhiteSpace(candidate)) return Task.CompletedTask;

        var mid = data.TryGetProperty("sdpMid", out var midElement) &&
            midElement.ValueKind == JsonValueKind.String
                ? midElement.GetString()
                : null;
        var line = data.TryGetProperty("sdpMLineIndex", out var lineElement) && lineElement.TryGetUInt16(out var parsedLine)
            ? parsedLine
            : (ushort)0;

        var candidateInit = new RTCIceCandidateInit
        {
            candidate = candidate,
            sdpMid = mid,
            sdpMLineIndex = line
        };
        if (_remoteDescriptionReady)
        {
            _peer.addIceCandidate(candidateInit);
        }
        else
        {
            _pendingRemoteCandidates.Add(candidateInit);
        }
        return Task.CompletedTask;
    }

    private void FlushPendingRemoteCandidates()
    {
        if (_peer is null || !_remoteDescriptionReady || _pendingRemoteCandidates.Count == 0) return;
        foreach (var candidate in _pendingRemoteCandidates)
        {
            _peer.addIceCandidate(candidate);
        }
        _pendingRemoteCandidates.Clear();
    }
    private async Task SendSignalAsync<T>(string type, T data, CancellationToken cancellationToken)
    {
        var socket = _socket;
        if (socket is null || socket.State != WebSocketState.Open) return;

        var payload = JsonSerializer.SerializeToUtf8Bytes(new { type, data });
        await _sendLock.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            if (socket.State == WebSocketState.Open)
            {
                await socket.SendAsync(payload, WebSocketMessageType.Text, true, cancellationToken)
                    .ConfigureAwait(false);
            }
        }
        finally
        {
            _sendLock.Release();
        }
    }

    private async Task StartLoopbackCaptureAsync(CancellationToken cancellationToken)
    {
        if (_loopbackStarted || _selectedFormat is null || _peer is null) return;

        var recorderBuilder = new WasapiRecorderBuilder()
            .WithLoopbackCapture()
            .WithPollingSync()
            .WithBufferLength(40)
            .WithFormat(new WaveFormat(CaptureRate, 16, 1));
        if (_systemAudioDevice is not null) recorderBuilder.WithDevice(_systemAudioDevice);
        _loopbackRecorder = recorderBuilder.Build();

        _loopbackRecorder.DataAvailable += (buffer, _, _, _) =>
        {
            if (_muted || _disposed || buffer.Length == 0) return;
            var copy = buffer.ToArray();
            short[] samples = new short[copy.Length / sizeof(short)];
            Buffer.BlockCopy(copy, 0, samples, 0, samples.Length * sizeof(short));

            lock (_sampleLock)
            {
                _partialSamples.AddRange(samples);
                while (_partialSamples.Count >= SamplesPerPacket)
                {
                    var frame = _partialSamples.GetRange(0, SamplesPerPacket).ToArray();
                    _partialSamples.RemoveRange(0, SamplesPerPacket);
                    if (_audioFrames.Count >= 10) _audioFrames.TryDequeue(out _);
                    _audioFrames.Enqueue(frame);
                }
            }
        };

        _audioSendTask = Task.Run(() => SendLoopbackFramesAsync(cancellationToken), cancellationToken);
        _loopbackRecorder.StartRecording();
        _loopbackStarted = true;
        await Task.CompletedTask.ConfigureAwait(false);
    }

    private async Task SendLoopbackFramesAsync(CancellationToken cancellationToken)
    {
        using var pacer = new PeriodicTimer(TimeSpan.FromMilliseconds(20));
        var silenceFrame = new short[SamplesPerPacket];
        try
        {
            while (await pacer.WaitForNextTickAsync(cancellationToken).ConfigureAwait(false))
            {
                var frame = _audioFrames.TryDequeue(out var capturedFrame) ? capturedFrame : silenceFrame;
                var format = _selectedFormat;
                var peer = _peer;
                var encoder = _encoder;
                if (format is null || peer is null || encoder is null || _muted) continue;

                try
                {
                    var encoded = encoder.EncodeAudio(frame, format.Value);
                    var duration = (uint)Math.Max(1, format.Value.RtpClockRate / 50);
                    if (encoded.Length > 0) peer.SendAudio(duration, encoded);
                }
                catch (Exception ex)
                {
                    _status("Không gửi được gói âm thanh PC: " + ex.Message);
                }
            }
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            // Normal teardown.
        }
    }

    private static bool IsSupportedVoiceCodec(AudioFormat format) =>
        format.Codec == AudioCodecsEnum.OPUS;

    private static bool IsValidRoomCode(string value) =>
        value.Length == 64 && value.All(character =>
            character is >= '0' and <= '9' or >= 'a' and <= 'f' or >= 'A' and <= 'F');

    private void ThrowIfDisposed()
    {
        if (_disposed) throw new ObjectDisposedException(nameof(AudioRelaySession));
    }

    public async ValueTask DisposeAsync()
    {
        if (_disposed) return;
        _disposed = true;
        try { await HangUpAsync().ConfigureAwait(false); } catch { }
        _sendLock.Dispose();
        _sessionCts?.Dispose();
    }
}
