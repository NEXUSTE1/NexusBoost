# Nexus Boost — Android OS Performance Optimizer (Powered by Nexus v2.1.1)

แอปพลิเคชัน Android (`.apk`) ที่พัฒนาขึ้นจากการศึกษาสถาปัตยกรรมภาษาและคอมไพเลอร์ **Nexus v2.1.1** (`NX2`, `NXI`, `android_runtime.py`, `arm64_neon.py`, `domain_os.py`, `verify_mc.py`) โดยคอมไพล์โค้ดภาษา Nexus จริงให้เป็นไลบรารีเนทีฟ `libnexus_opt.so` สำหรับทุกสถาปัตยกรรม CPU (`arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`) รองรับ Android 7.0 – Android 16 (API 24–36) และจัดเรียงหน่วยความจำแบบ 16KB Page Alignment

## สถาปัตยกรรม Nexus Engine ที่ฝังใน APK

1. **Nexus NX2 Typed IR + Provable BCE (`nx2_compiler.py`)**
   - `nexus_src/frame_analyzer.nx2` — วิเคราะห์ความลื่นไหลเฟรมเรต (`Choreographer` vsync budget, Jank, Freeze, Jitter, Smoothness Score 0–100)
   - `nexus_src/memory_pressure.nx2` — ประเมินแรงดัน RAM / Page Cache / ZRAM / Android LMKD threshold และจำแนกระดับการปรับแต่ง (0–3)
   - `nexus_src/thermal_governor.nx2` — คาดการณ์ภาวะ Thermal Throttling จากอัตราการเพิ่มอุณหภูมิ + พื้นที่ F2FS Storage และออกแผนปรับแต่ง (`action_bitmask`)
   - ผ่านการทดสอบ Differential Testing เทียบกับ `nexus_lang.run_reference` รวม 256 กรณี (0 mismatch)

2. **Nexus NXI + ARM64 NEON + Z3 Formal Machine-Code Verification (`android_runtime.py`, `arm64_neon.py`, `verify_mc.py`)**
   - `nexus_src/cpu_telemetry_sum.nxi` — 8-lane contiguous `u64` accumulator คอมไพล์เป็น ARM64 NEON (40 bytes, 0 stack) + JNI bridge สำหรับรวมค่าความถี่ CPU หลายคอร์
   - `nexus_src/score_mixer.nxi` — เคอร์เนลคำนวณคะแนนถ่วงน้ำหนักและ bijective digest ที่ผ่านการพิสูจน์ทางคณิตศาสตร์ด้วย **Z3 SMT (`QF_BV`)** (`ARM64 88 B = PROVED`, `x86_64 68 B = PROVED`)

3. **Nexus OS Domain Primitives (`domain_os.py`)**
   - `NexusRing` — Lock-Free Single-Producer Single-Consumer (SPSC) Ring Buffer แบบ 64-byte Cache-Line-Padded สำหรับรับค่าเฟรมเรตจาก UI Thread แบบ Zero-Allocation และ Zero-Lock Contention
   - `nexus_pmm_alloc` / `nexus_pmm_free` — O(1) TZCNT Bitmap Physical Page Allocator สำหรับการทดสอบประสิทธิภาพ native ในแอป

## ฟีเจอร์หลัก (ปลอดภัย 100% ไม่สร้างบัคให้ OS)

- **Smart Boost & 3 Performance Profiles (`ลื่นไหล`, `สมดุล`, `เกม / แรงสุด`)**:
  - จัดการแอปพื้นหลังเฉพาะแอปที่ไม่ถูกปกป้องผ่าน Android `ActivityManager.killBackgroundProcesses`
  - ระบบ **Protected App Whitelist** ปกป้องอัตโนมัติทั้ง Launcher, คีย์บอร์ด (IME), ระบบโทรศัพท์, นาฬิกาปลุก, SystemUI และแอปที่ผู้ใช้เลือกปกป้องเอง
  - เคลียร์แคชภายใน + สั่งคืนหน้าหน่วยความจำ Native Heap (`mallopt(M_PURGE)` ผ่าน `dlsym` รองรับ API 24–36)
  - เปิด `Window.setSustainedPerformanceMode(true)` และเลือก Display Refresh Rate สูงสุด (90/120Hz) เมื่ออุปกรณ์รองรับ
- **Live 60/120Hz Frame Pacing Monitor**: กราฟเฟรมไทม์แบบเรียลไทม์ + หยุดอัตโนมัติเมื่อแอปอยู่เบื้องหลัง (ไม่กินแบต)
- **OS Tweaks (Animation Scale & ART Optimization)**:
  - รองรับการปรับ `window_animation_scale`, `transition_animation_scale`, `animator_duration_scale` เป็น `0.5x` / `0.25x` / `0.0x` / `1.0x` ได้โดยตรงเมื่ออนุญาตสิทธิ์ `WRITE_SECURE_SETTINGS` ผ่าน ADB (1 บรรทัด ไม่ต้อง Root) หรือเมื่อมีสิทธิ์ Root
  - มีปุ่ม **คืนค่าเริ่มต้น OS ทั้งหมด** อย่างปลอดภัย
- **Nexus Engine Self-Test & Source Inspector**: รันทดสอบความเร็ว + ตรวจสอบ bit-exact vectors บนเครื่องจริง พร้อมอ่านซอร์สโค้ด `.nx2` / `.nxi` และรายงาน Z3 Proof ได้ทันทีในแอป

## วิธี Build ซ้ำจากซอร์ส

```bash
python3 compile_nexus_kernels.py   # คอมไพล์โค้ด Nexus + รัน Differential Test + Z3 Proof
python3 build_native_libs.py       # รัน Host ASan/UBSan Test + คอมไพล์ libnexus_opt.so 4 ABIs
gradle testReleaseUnitTest assembleRelease
```
