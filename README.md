# Game Boy Native K — 2.1.4

Trình giả lập Android dùng mGBA C/C++, AAudio và Jetpack Compose, hỗ trợ ROM **GBA, GB và GBC**. Android 8.0 trở lên; APK gồm arm64-v8a, armeabi-v7a và x86_64.

## Chơi game

- Android cố định màn hình ngang, giữ tỉ lệ game gốc; nút toàn màn hình không xuất hiện trên màn chơi. Menu chia ba mục với nút lớn và các lựa chọn tự xuống hàng.
- Bộ chọn ROM mở mặc định tại Downloads. Intent mở ROM được xử lý một lần, không tự đọc lại nguồn Drive khi mở lại ứng dụng.

- Chọn `.gba`, `.gb` hoặc `.gbc`. Ứng dụng nhận diện bằng nội dung ROM; định danh save/cheat bằng SHA-256.
- Nhập ROM hiển thị số MB đã đọc, có nút huỷ và giới hạn chờ 45 giây. Nếu Drive chưa tải tệp hoặc không trả dữ liệu, ứng dụng báo lỗi và trở lại thư viện; có thể tải ROM về Downloads rồi chọn lại.
- Thư viện hiển thị tên và hệ máy. Mở game sẽ nạp battery save đã lưu thủ công; không tự tiếp tục phiên cũ.
- Kích thước/tỉ lệ gốc lấy từ core (GBA 240×160, GB/GBC 160×144). Có Pixel, Bilinear, LCD, CRT và bảng màu GB xanh.
- Cấu hình màn hình, tốc độ, âm lượng, bố cục và cảm biến được lưu riêng từng ROM. Game mới kế thừa cấu hình mặc định cũ.
- Tay cầm hỗ trợ phím, analog và hat, có vùng chết và ánh xạ nút trong menu. Tháo tay cầm sẽ xoá trạng thái phím đang giữ.

## xSpeed

Giả lập chạy trên worker riêng; GL chỉ hiển thị ảnh mới nhất. Vòng chạy có ngân sách thời gian cho mỗi batch để không giữ core quá lâu. Vẽ lại được giới hạn độc lập với số frame giả lập.

- Mở Menu → Chơi game để chọn tốc độ; mỗi lần mở ROM bắt đầu ở 1x. Màn chơi không hiển thị nhãn tốc độ.
- Chọn 1x, 1.5x, 2x, 4x, 8x hoặc MAX. Menu hiển thị tốc độ đang chọn; khi tắt tua nhanh, luôn hiển thị 1x.
- MAX chạy nhanh nhất thiết bị đáp ứng; không bảo đảm một hệ số cố định trên mọi ROM/điện thoại.
- Mặc định tắt tiếng khi tua. Có thể bật tiếng tua với cao độ tăng; MAX luôn tắt tiếng. Chưa có time-stretch giữ nguyên cao độ.
- Pause, resume và đổi tốc độ reset bộ tích luỹ, tránh chạy bù thời gian đã ở nền.

## Lưu game và RTC

- Không tự lưu định kỳ, khi ra nền, đổi hoặc đóng game. Dùng slot lưu thủ công hoặc xuất `.sav` / JSON để giữ tiến độ. Thao tác Save bên trong game chỉ cập nhật cartridge trong RAM cho tới khi bạn lưu/xuất thủ công.
- Có 5 slot thủ công và một checkpoint trước cheat/sửa RAM. Checkpoint này vẫn được tạo để có thể hoàn tác thao tác cheat. Ghi file qua file tạm rồi thay thế.
- Mỗi lần bấm LƯU, ảnh màn hình game được nhúng cùng state và hiển thị trong slot; ảnh đi theo backup JSON. State cũ chưa có ảnh vẫn có thể tải nếu còn hợp lệ.
- Tải thành công đóng hộp thoại và vẽ lại màn hình game ngay; tải thất bại hiển thị nguyên nhân tại đúng slot. Worker dừng hết batch đang chạy trước khi lưu/tải.
- Nạp state lỗi sẽ hoàn tác về trạng thái trước khi tải; state khác hệ máy/CRC ROM bị từ chối.
- GB/GBC kiểm tra kích thước battery theo cartridge, giữ phần đuôi RTC MBC3. GBA lưu offset RTC trong file `.rtc` đi kèm; JSON backup mang cả dữ liệu này.
- `.sav` thô không mang offset RTC riêng của ứng dụng. Dùng JSON để chuyển đầy đủ dữ liệu. State từ bản web không tương thích mGBA.
- Save cũ theo tên được sao chép một lần nếu các ROM gần đây không cho thấy tên trùng; bản cũ vẫn được giữ, cheat cũ được tắt.

## Cheat và scanner

Cheat/scanner hiện chỉ dành cho **GBA**; bị chặn khi chạy GB/GBC để tránh dùng sai sơ đồ bộ nhớ.

- Chỉ cho phép mã đã giải mã thành ghi trực tiếp EWRAM. Chặn BIOS, I/O, IWRAM, hook, patch ROM, ghi gián tiếp và fill hàng loạt.
- Cần chọn đúng GameShark / Action Replay thay vì tự đoán mã mã hoá. Một số master code và cheat phức tạp vì vậy không được hỗ trợ.
- Kết quả dò RAM chỉ là ứng viên, không chứng minh đó là item/HP. Thay đổi giá trị trong game rồi lọc tiếp; giao diện hiển thị tối đa 500 ứng viên và không ghi tất cả các ô trùng số.
- Cheat nhập/tạo từ scanner được lưu ở trạng thái tắt. Bật cheat/sửa RAM tạo checkpoint; menu save có thể khôi phục và tắt mọi cheat. Tắt riêng một cheat không hoàn tác dữ liệu đã ghi.

## Cartridge và boot ROM

Có cầu nối cảm biến nghiêng/gyro điện thoại, thanh ánh sáng Boktai và rung cartridge. Chỉ bật cảm biến khi cần; thiết bị thiếu cảm biến vẫn có thể mở game thông thường. Các cầu nối này cần kiểm chứng thêm trên điện thoại thật và từng cartridge.

Có thể nhập boot ROM/BIOS từ bộ chọn file; không kèm BIOS thương mại. Thay boot ROM khởi động lại game. Chọn dùng boot mặc định sẽ áp dụng ở lần mở game tiếp theo.

Chưa tích hợp link cable, netplay, camera hoặc máy in Game Boy. Không hỗ trợ game DS/3DS/PSP. Xem [ghi chú kiến trúc](IMPLEMENTATION_NOTES_2.1.md) cho phần link cable đã khảo sát.

## Build và kiểm thử

Yêu cầu JDK 17/21, Android SDK 35, NDK 27.2.12479018 và CMake 3.22.1; cấu hình SDK bằng `local.properties`.

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
# Cần điện thoại hoặc emulator kết nối ADB:
.\gradlew.bat :app:connectedDebugAndroidTest
# Release, zipalign 16 KB và ký bằng cùng debug keystore của các APK cũ:
.\build.bat
# Kiểm tra ring buffer / vùng nhớ trên host:
g++ -std=c++20 -O2 -pthread app/src/test/cpp/safety_test.cpp -o app/build/safety_test.exe
.\app\build\safety_test.exe
```

Bộ test Android dùng homebrew được tạo trong test, không cần ROM thương mại. Test thời gian mô phỏng các lịch 30/60/90/120/144 Hz; kết quả này không thay thế benchmark nhiệt, pin và độ trễ trên điện thoại thật.
