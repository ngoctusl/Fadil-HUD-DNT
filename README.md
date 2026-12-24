# Fadil OBD2 HUD (Android Kotlin Native)

Ứng dụng Android hiển thị thông số OBD2 dạng cửa sổ nổi (Floating Overlay) kèm cảnh báo giọng nói tiếng Việt, tối ưu cho **VinFast Fadil 2019 (profile Opel Karl)** chạy trên màn hình Android ô tô **OXPRO X360 (FYT/UIS7862, Android 10–13)** song song Vietmap Live & Google Maps.

## Tính năng chính
- **Kết nối ELM327 V1.5 (PIC18F25K80):** Ưu tiên Bluetooth Classic SPP (có fallback insecure RFCOMM cho đầu FYT), dự phòng Wi-Fi TCP (`192.168.0.10:35000`). Khởi tạo chuẩn `ATZ`, `ATE0`, `ATL0`, `ATS0`, `ATH0`, `ATSP0` (hoặc chọn thủ công `ATSP6` CAN 11-bit 500k cho Fadil).
- **Thông số OBD2 Mode 01:** Nhiệt độ nước làm mát (`01 05`), Điện áp (`01 42` + dự phòng `ATRV`), RPM (`01 0C`), Tốc độ (`01 0D`), Tải động cơ (`01 04`), Bướm ga (`01 11`), STFT/LTFT (`01 06`, `01 07`) và **PID mở rộng tùy chỉnh** (thử nghiệm dầu hộp số CVT).
- **Cửa sổ nổi (Floating HUD):** Kéo thả tự do, tự lưu tọa độ, chạm 1 lần để thu gọn thành nút tròn / mở rộng, nhấn giữ để mở Dashboard, chỉnh độ mờ, cỡ chữ và bật/tắt từng thông số.
- **Cảnh báo giọng nói tiếng Việt (Offline TTS):** Nhắc nhiệt độ nước (vàng 100°C / đỏ 105°C), điện áp (<12.8V khi nổ máy, <11.8V khi bật ACC), có **Cooldown** + **Hysteresis** + `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` (hạ nhẹ nhạc chứ không ngắt).
- **Đọc & Xóa mã lỗi (DTC):** Quét Mode `03` & `07`, tra cứu offline bằng tiếng Việt (`assets/dtc_vi.json`), tùy chọn gọi Gemini/Groq API khi có 4G, và xóa lỗi Mode `04` có hộp thoại xác nhận.

## Build APK bằng GitHub Actions
1. Giải nén thư mục `Fadil-HUD-DNT` và đẩy lên repository GitHub.
2. GitHub Actions (`.github/workflows/build-apk.yml`) sẽ tự động chạy và xuất ra 2 file APK trong mục **Artifacts**:
   - `Fadil-HUD-DNT-release-apk`
   - `Fadil-HUD-DNT-debug-apk`
3. *(Tùy chọn ký release keystore riêng)*: Thêm 4 Secrets vào GitHub repo (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`). Nếu không thêm, workflow tự động ký bằng debug keystore để cài đặt ngay lên OXPRO X360.


## Tự cập nhật trong ứng dụng (4 lớp)
- Kiểm tra tự động từ repository `ngoctusl/Fadil-HUD-DNT` (ETag + fallback redirect), tải APK ngầm có Range-resume, kiểm định SHA-256 + `ZipFile`/`PackageManager`, thông báo cài đặt 1 chạm qua `FileProvider`.
- Sử dụng keystore cố định 25 năm tại `scripts/fadil_hud_dnt_upload_key.jks` giúp cập nhật đè giữ nguyên mọi cài đặt trên màn hình OXPRO X360.
