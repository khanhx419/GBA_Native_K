# Ghi chú triển khai 2.1

## Luồng chạy

`EmulationRunner` sở hữu nhịp chạy, nhận mask phím qua atomic và gọi `nativeRunFrames` theo batch tối đa 4 ms ở phía gọi. Native giới hạn ngân sách 1–8 ms và tối đa 64 frame mỗi batch. Một frame đơn lẻ vẫn có thể vượt ngân sách trên máy chậm; không ngắt core giữa frame.

`FrameClock` dùng thời gian đơn điệu và chu kỳ `frameCycles/frequency` của core; không dựa vào callback màn hình. Khi chậm, backlog bị chặn để tránh chạy bù vô hạn. Chế độ MAX có nhường CPU giữa các batch.

GL không thực thi CPU giả lập. Native xuất ảnh mới nhất qua buffer riêng có mutex ngắn; sao chép ra khỏi mutex trước khi upload texture. Frame cũ có thể bị bỏ khi tua, nhưng CPU/timer/DMA vẫn chạy. AAudio dùng ring SPSC; callback không đóng stream lỗi mà worker xử lý kết nối lại.

Các thao tác JNI dùng chung mutex core, nên save/load/reset không xen vào giữa một frame. Đây vẫn là kiến trúc **một phiên core đang chơi**. Dừng và chờ runner cũ trước khi thay ROM.

## Các điểm cần kiểm chứng ngoài emulator

- Cảm biến nghiêng/gyro: hướng/trục, độ nhạy và tư thế cầm trên từng điện thoại.
- Rung cartridge, thay tai nghe có dây/Bluetooth và phục hồi AAudio khi đổi route.
- Tốc độ thực, frame pacing, nhiệt và pin khi chạy 1x/2x/8x/MAX lâu dài.
- Boot ROM hợp lệ do người dùng cung cấp, các mapper hiếm và cartridge ngoại vi.

## Link cable: khảo sát, chưa tích hợp

Core vendored có `GBASIOLockstep`, `GBSIOLockstep` và frontend tham khảo `MultiplayerController.cpp`. Có thể tái sử dụng giao thức của mGBA, nhưng không thể bật link bằng một cờ trong single-core bridge.

Hướng triển khai tiếp theo:

1. Thay các singleton core bằng `EmulatorSession` với handle riêng, ownership ROM/save/video/audio và hàng đợi lệnh riêng.
2. Tạo bộ điều phối hai phiên cùng hệ máy, dùng callback lock/wait/signal/addCycles của `mLockstep`; không chạy hai core độc lập theo FPS.
3. Chọn một nguồn âm thanh, hiển thị hai màn hình và chọn người chơi đang nhận điều khiển. Tách save của hai người dù cùng hash ROM.
4. Khoá các thao tác reset/load state/fast-forward trong lúc giao dịch, hoặc xử lý đồng bộ cả hai phía. Không tự lưu đè save gốc giữa giao dịch.
5. Test truyền dữ liệu homebrew hai chiều, mất kết nối, pause/resume và hoàn tác. Sau đó kiểm thử trao đổi Pokémon bằng hai bản save riêng; chỉ phát hành khi hoàn tất nhiều giao dịch và mở lại save thành công.

Netplay qua mạng là phần riêng sau local link: cần xử lý độ trễ, đồng bộ và mất kết nối. Bản 2.1 không có nút link giả hoặc cam kết trao đổi Pokémon chưa được kiểm thử.
