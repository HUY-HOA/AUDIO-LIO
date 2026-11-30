using NAudio.Wave;
using NAudio.CoreAudioApi;

namespace LioAudio.Windows;

internal sealed class MainForm : Form
{
    private readonly TextBox _roomCode = new()
    {
        Dock = DockStyle.Fill,
        PlaceholderText = "Nhập mã phòng 64 ký tự từ điện thoại"
    };
    private readonly ComboBox _loopbackDevices = new()
    {
        DropDownStyle = ComboBoxStyle.DropDownList,
        Dock = DockStyle.Fill
    };
    private readonly ComboBox _playbackDevices = new()
    {
        DropDownStyle = ComboBoxStyle.DropDownList,
        Dock = DockStyle.Fill
    };
    private readonly Label _status = new()
    {
        AutoSize = false,
        Dock = DockStyle.Fill,
        Text = "Chưa kết nối",
        TextAlign = ContentAlignment.MiddleLeft
    };
    private readonly Button _createButton = new() { Text = "Tạo phòng trên PC", AutoSize = true };
    private readonly Button _joinButton = new() { Text = "Tham gia mã phòng", AutoSize = true };
    private readonly Button _copyButton = new() { Text = "Sao chép mã", AutoSize = true };
    private readonly Button _muteButton = new() { Text = "Tắt âm thanh PC", AutoSize = true };
    private readonly Button _hangupButton = new() { Text = "Ngắt kết nối", AutoSize = true, Enabled = false };

    private AudioRelaySession? _session;
    private bool _muted;

    public MainForm()
    {
        Text = "LIO-AUDIO – Windows";
        StartPosition = FormStartPosition.CenterScreen;
        MinimumSize = new Size(660, 430);
        Size = new Size(760, 500);
        BackColor = Color.FromArgb(16, 21, 30);
        ForeColor = Color.FromArgb(238, 243, 249);
        Font = new Font("Segoe UI", 10f);
        BuildLayout();
        LoadPlaybackDevices();
        LoadLoopbackDevices();

        _createButton.Click += async (_, _) => await CreateRoomAsync();
        _joinButton.Click += async (_, _) => await JoinRoomAsync();
        _copyButton.Click += (_, _) => CopyRoomCode();
        _muteButton.Click += (_, _) => ToggleMute();
        _hangupButton.Click += async (_, _) => await HangUpAsync();
        FormClosing += async (_, _) => await DisposeSessionAsync();
    }

    private void BuildLayout()
    {
        var root = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            Padding = new Padding(24),
            ColumnCount = 1,
            RowCount = 8,
            BackColor = BackColor
        };
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 52));
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 42));
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 40));
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 40));
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 48));
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 62));
        root.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 42));

        var title = new Label
        {
            Text = "LIO-AUDIO",
            Dock = DockStyle.Fill,
            Font = new Font("Segoe UI Semibold", 24f, FontStyle.Bold),
            ForeColor = Color.White,
            TextAlign = ContentAlignment.MiddleLeft
        };
        root.Controls.Add(title, 0, 0);

        var description = new Label
        {
            Text = "Kết nối âm thanh PC ↔ Android qua WebRTC",
            Dock = DockStyle.Fill,
            ForeColor = Color.FromArgb(166, 180, 199),
            TextAlign = ContentAlignment.MiddleLeft
        };
        root.Controls.Add(description, 0, 1);

        var loopbackRow = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2 };
        loopbackRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 175));
        loopbackRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        loopbackRow.Controls.Add(new Label
        {
            Text = "Âm thanh PC gửi đi",
            Dock = DockStyle.Fill,
            TextAlign = ContentAlignment.MiddleLeft
        }, 0, 0);
        loopbackRow.Controls.Add(_loopbackDevices, 1, 0);
        root.Controls.Add(loopbackRow, 0, 2);

        var deviceRow = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2 };
        deviceRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 175));
        deviceRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        deviceRow.Controls.Add(new Label
        {
            Text = "Đầu ra nhận từ Android",
            Dock = DockStyle.Fill,
            TextAlign = ContentAlignment.MiddleLeft
        }, 0, 0);
        deviceRow.Controls.Add(_playbackDevices, 1, 0);
        root.Controls.Add(deviceRow, 0, 3);

        root.Controls.Add(_roomCode, 0, 4);
        var connectRow = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.LeftToRight };
        connectRow.Controls.Add(_createButton);
        connectRow.Controls.Add(_joinButton);
        connectRow.Controls.Add(_copyButton);
        root.Controls.Add(connectRow, 0, 5);

        var info = new Label
        {
            Dock = DockStyle.Fill,
            ForeColor = Color.FromArgb(166, 180, 199),
            Text = "PC → Android: gửi âm thanh đang phát trên Windows. Android → PC: phát micro điện thoại vào thiết bị đầu ra đã chọn. " +
                   "Để ứng dụng PC khác nhận âm thanh như micro, chọn đầu ra ảo VB-CABLE Input tại đây rồi chọn CABLE Output làm micro trong ứng dụng đó.\r\n" +
                   "Nếu phòng được tạo từ PC, hãy sao chép mã và nhập vào Android. Nếu phòng được tạo từ Android, nhập mã đó tại đây.",
            TextAlign = ContentAlignment.TopLeft
        };
        root.Controls.Add(info, 0, 6);

        var footer = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2 };
        footer.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        footer.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        footer.Controls.Add(_status, 0, 0);
        var actions = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.RightToLeft };
        actions.Controls.Add(_hangupButton);
        actions.Controls.Add(_muteButton);
        footer.Controls.Add(actions, 1, 0);
        root.Controls.Add(footer, 0, 7);

        foreach (Control control in connectRow.Controls)
        {
            if (control is Button button)
            {
                button.Height = 36;
                button.BackColor = Color.FromArgb(36, 50, 69);
                button.ForeColor = Color.White;
                button.FlatStyle = FlatStyle.Flat;
            }
        }
        foreach (var button in new[] { _muteButton, _hangupButton })
        {
            button.BackColor = Color.FromArgb(36, 50, 69);
            button.ForeColor = Color.White;
            button.FlatStyle = FlatStyle.Flat;
        }

        _roomCode.BackColor = Color.FromArgb(29, 38, 52);
        _roomCode.ForeColor = Color.White;
        _roomCode.BorderStyle = BorderStyle.FixedSingle;
        _playbackDevices.BackColor = Color.FromArgb(29, 38, 52);
        _playbackDevices.ForeColor = Color.White;
        _loopbackDevices.BackColor = Color.FromArgb(29, 38, 52);
        _loopbackDevices.ForeColor = Color.White;

        Controls.Add(root);
    }

    private void LoadPlaybackDevices()
    {
        _playbackDevices.Items.Clear();
        _playbackDevices.Items.Add(new PlaybackDevice(-1, "Thiết bị đầu ra mặc định"));
        try
        {
            for (var index = 0; index < WaveOut.DeviceCount; index++)
            {
                var capabilities = WaveOut.GetCapabilities(index);
                _playbackDevices.Items.Add(new PlaybackDevice(index, capabilities.ProductName));
            }
        }
        catch (Exception ex)
        {
            SetStatus("Không liệt kê được thiết bị âm thanh: " + ex.Message);
        }

        _playbackDevices.SelectedIndex = 0;
    }

    private void LoadLoopbackDevices()
    {
        _loopbackDevices.Items.Clear();
        _loopbackDevices.Items.Add(new LoopbackDevice(null, "Thiết bị phát mặc định"));
        try
        {
            using var enumerator = new MMDeviceEnumerator();
            using var devices = enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
            foreach (var device in devices)
            {
                try
                {
                    _loopbackDevices.Items.Add(new LoopbackDevice(device.ID, device.FriendlyName));
                }
                finally
                {
                    // MMDeviceCollection materializes an independent COM wrapper for each item.
                    device.Dispose();
                }
            }
        }
        catch (Exception ex)
        {
            SetStatus("Không liệt kê được thiết bị WASAPI: " + ex.Message);
        }

        _loopbackDevices.SelectedIndex = 0;
    }

    private MMDevice? OpenSelectedLoopbackDevice()
    {
        if (_loopbackDevices.SelectedItem is not LoopbackDevice selected || string.IsNullOrWhiteSpace(selected.Id))
        {
            return null;
        }

        using var enumerator = new MMDeviceEnumerator();
        return enumerator.GetDevice(selected.Id);
    }

    private int SelectedPlaybackDeviceIndex =>
        _playbackDevices.SelectedItem is PlaybackDevice device ? device.Index : -1;

    private async Task CreateRoomAsync()
    {
        await StartOperationAsync(async session =>
        {
            var code = await session.CreateRoomAndConnectAsync(OpenSelectedLoopbackDevice(), SelectedPlaybackDeviceIndex, CancellationToken.None);
            SetRoomCode(code);
        });
    }

    private async Task JoinRoomAsync()
    {
        var code = _roomCode.Text.Trim().ToLowerInvariant();
        if (code.Length != 64 || code.Any(character =>
                !(character is >= '0' and <= '9' or >= 'a' and <= 'f')))
        {
            SetStatus("Mã phòng chưa đúng. Cần đủ 64 ký tự hex.");
            return;
        }

        await StartOperationAsync(session =>
            session.ConnectToRoomAsync(code, OpenSelectedLoopbackDevice(), SelectedPlaybackDeviceIndex, CancellationToken.None));
    }

    private async Task StartOperationAsync(Func<AudioRelaySession, Task> operation)
    {
        if (_session is not null)
        {
            SetStatus("Đang có phiên hoạt động. Hãy ngắt trước khi tạo phiên mới.");
            return;
        }

        _session = new AudioRelaySession(SetStatus);
        var activeSession = _session;
        activeSession.RemoteHangupReceived += () =>
        {
            if (IsDisposed || !IsHandleCreated) return;
            BeginInvoke(new Action(async () =>
            {
                if (!ReferenceEquals(_session, activeSession)) return;
                SetStatus("Thiết bị bên kia đã ngắt. Đang giải phóng âm thanh Windows…");
                try { await activeSession.HangUpAsync(notifyPeer: false); }
                catch (Exception ex) { SetStatus("Lỗi dọn phiên từ xa: " + ex.Message); }
                await DisposeSessionAsync();
                SetStatus("Thiết bị Android đã ngắt cuộc gọi.");
            }));
        };
        SetControlsEnabled(false);
        _hangupButton.Enabled = true;
        try
        {
            await operation(_session);
        }
        catch (Exception ex)
        {
            var failureMessage = "Không khởi tạo được cuộc gọi: " + ex.Message;
            await DisposeSessionAsync();
            SetStatus(failureMessage);
        }
    }

    private void ToggleMute()
    {
        if (_session is null) return;
        _muted = !_muted;
        _session.SetMuted(_muted);
        _muteButton.Text = _muted ? "Bật âm thanh PC" : "Tắt âm thanh PC";
    }

    private void CopyRoomCode()
    {
        if (string.IsNullOrWhiteSpace(_roomCode.Text)) return;
        try
        {
            Clipboard.SetText(_roomCode.Text);
            SetStatus("Đã sao chép mã phòng.");
        }
        catch (Exception ex)
        {
            SetStatus("Không sao chép được mã: " + ex.Message);
        }
    }

    private async Task HangUpAsync()
    {
        if (_session is null) return;
        try { await _session.HangUpAsync(); }
        catch (Exception ex) { SetStatus("Lỗi khi ngắt kết nối: " + ex.Message); }
        await DisposeSessionAsync();
    }

    private async Task DisposeSessionAsync()
    {
        var session = _session;
        _session = null;
        if (session is not null)
        {
            try { await session.DisposeAsync(); }
            catch { /* Keep the window responsive during shutdown. */ }
        }

        _muted = false;
        _muteButton.Text = "Tắt âm thanh PC";
        SetControlsEnabled(true);
        _hangupButton.Enabled = false;
    }

    private void SetControlsEnabled(bool enabled)
    {
        if (InvokeRequired)
        {
            BeginInvoke(new Action(() => SetControlsEnabled(enabled)));
            return;
        }
        _createButton.Enabled = enabled;
        _joinButton.Enabled = enabled;
        _playbackDevices.Enabled = enabled;
        _loopbackDevices.Enabled = enabled;
    }

    private void SetRoomCode(string code)
    {
        if (InvokeRequired)
        {
            BeginInvoke(new Action(() => SetRoomCode(code)));
            return;
        }
        _roomCode.Text = code;
    }

    private void SetStatus(string message)
    {
        if (IsDisposed) return;
        if (InvokeRequired)
        {
            BeginInvoke(new Action(() => SetStatus(message)));
            return;
        }
        _status.Text = message;
    }

    private sealed record LoopbackDevice(string? Id, string Name)
    {
        public override string ToString() => Name;
    }

    private sealed record PlaybackDevice(int Index, string Name)
    {
        public override string ToString() => Name;
    }
}
