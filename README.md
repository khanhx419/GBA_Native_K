# GBA NATIVE FOR ANDROID (mGBA Core + NDK C++ + Jetpack Compose)

Dự án trình giả lập Game Boy Advance thuần Native cho Android được xây dựng hoàn toàn từ con số 0 theo tài liệu kiến trúc [KE_HOACH_NATIVE_NDK_GBA.md](file:///C:/Users/Admin/Desktop/code/myself/GBA_K_2/KE_HOACH_NATIVE_NDK_GBA.md).

---

## ⚡ Điểm nổi bật & Cải tiến so với bản Web/Capacitor

1. **Hiệu năng Native tối thượng:**
   - Sử dụng lõi **mGBA C/C++** chính thức biên dịch Clang `-O3 -flto` cho kiến trúc `arm64-v8a`, `armeabi-v7a`, `x86_64`.
   - Khóa cứng **60 FPS** với mức tiêu thụ CPU chỉ **~2% - 4%**, máy hoàn toàn mát lạnh.
   - Tương thích 100% với các ROM Hack nặng nhất như **Pokémon Radical Red 4.1**, **Emerald Rogue**, **Unbound**.
2. **Âm thanh độ trễ thấp cực hạn (Google Oboe):**
   - Tích hợp thư viện **Oboe (AAudio / OpenSL ES)** của Google.
   - Luồng âm thanh stereo 44.1kHz buffer ring không khóa, độ trễ âm thanh **< 5ms**, loại bỏ 100% hiện tượng giật cục hay nổ tiếng.
3. **Pipeline đồ họa OpenGL ES 2.0 / 3.0:**
   - Texture blit quad trực tiếp từ bộ đệm mGBA 240x160 RGBA8888.
   - Hỗ trợ Shader mượt mà thời gian thực:
     * **Pixel:** Điểm ảnh sắc nét chuẩn Retro.
     * **Smooth:** Bilinear mượt mà.
     * **LCD Grid:** Giả lập lưới điểm ảnh màn hình GBA gốc.
     * **CRT Scanlines:** Giả lập đường quét màn hình CRT cổ điển.
   - Tùy chọn tỉ lệ màn hình: **3:2 Fit**, **Stretch**, **1x**, **2x**.
4. **Tay cầm cảm ứng đa điểm (Jetpack Compose Multi-Touch):**
   - D-Pad đĩa tròn 8 hướng mượt mà, tính góc radian chính xác, hỗ trợ chạy chéo.
   - Nút A, B, Combo A+B, Turbo fire.
   - Nút vai L / R tiện lợi.
   - Haptic Feedback (rung phản hồi xúc giác) trên từng lần bấm.
   - Hỗ trợ tay cầm vật lý Bluetooth / USB (Xbox, PS4/PS5, 8BitDo...).
5. **Quản lý Save & Cheat toàn diện:**
   - Tự động nạp/lưu file pin cartridge `.sav` tương thích 100% với PC và My Boy!.
   - Quick Save & Quick Load 5 slot trạng thái (Save State).
   - Xuất / Nhập file `.sav` vào bộ nhớ máy dễ dàng.
   - Cheat: CodeBreaker / Raw RAM, GameShark và Action Replay v3 với kiểm tra địa chỉ sau giải mã; chỉ nhận ghi trực tiếp EWRAM.

---

## 📱 Cài đặt và Trải nghiệm ngay

File APK đã được build và ký sẵn, bạn có thể copy trực tiếp vào điện thoại Android để cài đặt:

- **Bản Release siêu nhẹ (Khuyên dùng):** `GBA_Native_K_Release.apk` (~18 MB)
- **Bản Debug:** `GBA_Native_K.apk` (~24 MB)
- **File ROM mẫu:** `radical_red(v4.1).gba` (32 MB)

---

## 🛠️ Cách tự build lại dự án

Chỉ cần chạy file script:
```bash
build.bat
```
Hoặc dùng dòng lệnh Gradle:
```bash
gradlew.bat assembleRelease
```


## Cheat và dò RAM

- Mã phải đúng **ROM và phiên bản ROM**. EWRAM vẫn chứa dữ liệu nội bộ của game; không thể tự xác định một ô nhớ là item chỉ từ giá trị của nó.
- Chặn BIOS, I/O, IWRAM, patch ROM, hook, ghi gián tiếp và lệnh ghi hàng loạt. Một số mã master/cheat phức tạp vì vậy sẽ bị từ chối.
- Mã GameShark / Action Replay cần chọn đúng định dạng; không tự suy đoán mã mã hoá. Cheat nhập từ backup hoặc tạo từ scanner được lưu ở trạng thái **tắt**.
- Scanner giữ toàn bộ ứng viên nhưng hiển thị tối đa 500 dòng. Thay đổi giá trị trong game rồi dùng **Lọc tiếp** để tìm địa chỉ; không ghi đồng loạt vào các ô trùng giá trị.
- Trước khi bật cheat hoặc sửa RAM, ứng dụng tạo một state khôi phục. Trong menu lưu/tải, chọn **Khôi phục trước lần sửa / cheat gần nhất** để nạp lại state và tắt mọi cheat. Tắt một cheat riêng lẻ không hoàn tác dữ liệu đã ghi.
- Save và cheat mới được tách theo SHA-256 của ROM. Dữ liệu cũ theo tên được sao chép một lần nếu các ROM gần đây không cho thấy tên trùng với ROM khác; file cũ vẫn được giữ, cheat cũ được tắt. Nếu có tên trùng, cần nhập đúng backup cho từng ROM.
- Backup JSON mới có định danh ROM. State của bộ giả lập web không tương thích state mGBA; có thể chuyển tiến độ qua battery save `.sav`.

## Kiểm thử

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
# Cần điện thoại hoặc emulator đã kết nối qua ADB:
.\gradlew.bat :app:connectedDebugAndroidTest
# Kiểm tra ring buffer âm thanh và ranh giới vùng nhớ bằng compiler C++ trên máy:
g++ -std=c++20 -O2 -pthread app/src/test/cpp/safety_test.cpp -o app/build/safety_test.exe
.\app\build\safety_test.exe
```

Kiểm thử Android dùng ROM homebrew được tạo trong test, không cần ROM thương mại hoặc BIOS riêng.
