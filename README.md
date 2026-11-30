# LIO-AUDIO

Ứng dụng kết nối âm thanh riêng tư giữa Android và Windows.

## Nền tảng đã có trong nhánh phát triển

Android:
- Ứng dụng Android dùng package name cố định \`com.audio.lio\`.
- Ghép đôi riêng tối đa hai điện thoại bằng mã bảo mật ngẫu nhiên 256-bit.
- Mã ghép đôi được lưu mã hóa bằng Android Keystore AES-GCM.
- Xem danh sách tối đa hai điện thoại đã ghép, thu hồi một cài đặt hoặc thu hồi toàn bộ mã và tạo mã mới.
- Cài đặt đã bị thu hồi không thể tự đăng ký lại bằng cùng mã cũ.
- WebRTC truyền âm thanh micro hai chiều khi P2P thành công.
- Có dịch vụ foreground trong cuộc gọi, thông báo trạng thái, điều khiển micro/loa và thử khôi phục ICE.
- FCM dùng để gửi lời mời cuộc gọi; điện thoại nhận phải chạm vào thông báo rồi tự nhấn tham gia.

Windows:
- Dự án desktop WinForms riêng tại \`windows/LioAudio.Windows\`.
- Dùng cùng Cloudflare signalling room protocol với Android.
- Có thể tạo phòng trên PC hoặc nhập mã phòng được tạo từ điện thoại.
- WASAPI loopback thu âm thanh hệ thống Windows và truyền sang Android.
- Phát âm thanh nhận từ Android qua đầu ra Windows do người dùng chọn.
- Có lựa chọn thiết bị WASAPI nguồn và thiết bị đầu ra nhận âm thanh.
- Có nút tắt/bật âm thanh PC, tạo/tham gia phòng và ngắt cuộc gọi.
- Để ứng dụng khác trên Windows nhận âm thanh Android như micro, có thể chọn VB-CABLE Input làm đầu ra của LIO-AUDIO rồi chọn CABLE Output làm micro trong ứng dụng đích. LIO-AUDIO không cài driver ảo.

Backend:
- Cloudflare Worker và Durable Objects chỉ chuyển tín hiệu WebRTC (offer/answer/ICE), không chuyển tiếp luồng âm thanh.
- FCM HTTP v1 sender dùng Worker Secret \`FIREBASE_SERVICE_ACCOUNT_JSON\`; bí mật này không được đưa vào APK hoặc GitHub.
- Tài liệu kiến trúc VPN WireGuard tùy chọn: `docs/WIREGUARD-OVERLAY.md` (mới ở mức thiết kế, chưa tích hợp).
- Mỗi mã ghép đôi giới hạn tối đa hai thiết bị Android.
- Project Firebase ID: \`audio-lio\`.

## Giới hạn hiện tại

- WebRTC sử dụng STUN để tìm đường P2P. Một số mạng NAT đối xứng, firewall hoặc mạng di động có thể chặn kết nối trực tiếp.
- Chưa có TURN relay. Không bật sản phẩm trả phí hoặc Billing tự động.
- Chất lượng Windows ở giai đoạn đầu giới hạn Opus 48 kHz mono để tương thích WebRTC Android hiện tại; đây là âm thanh băng rộng hơn, phù hợp thoại và âm thanh hệ thống thông thường.
- Windows CI có thể biên dịch mã nguồn trên runner, nhưng cần máy Windows thật để kiểm tra loa, driver âm thanh, WASAPI loopback, VB-CABLE và độ trễ thực tế.
- FCM chỉ là thông báo mời. Android có thể trì hoãn thông báo do hạn chế nền, pin hoặc quyền thông báo; người dùng phải chủ động chấp nhận cuộc gọi và cấp quyền micro.

## CI và build

GitHub Actions kiểm tra:
- JavaScript syntax của Cloudflare Worker.
- Kiểm thử hành vi Worker cho ghép đôi, thu hồi thiết bị/mã, giới hạn tạo phòng, lỗi FCM và peer disconnect.
- Biên dịch Kotlin Android bằng \`compileDebugKotlin\` (không tạo APK).
- Build dự án Windows trên runner Windows.

Quy trình APK vẫn là thủ công và chỉ chạy khi workflow input đúng chính xác:

\`BUILD APK\`

Không đưa service-account private key, Cloudflare API token, pairing secret hoặc signing key vào source control.

## Trạng thái triển khai

Các thay đổi đang ở nhánh \`feature/device-pairing-fcm\` và PR nháp #2. Chúng chưa được merge vào \`main\` và Worker chưa được deploy. FCM production chưa hoạt động cho đến khi chủ tài khoản thêm Worker Secret và cho phép deploy. Không coi bản hiện tại là đã kiểm thử end-to-end trên hai điện thoại hoặc máy Windows thật.
