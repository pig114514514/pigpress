# TOOLS.md — 构建/环境备忘（Pig 维护）

## 编译铁律
```bash
cd /home/z/my-project/pigpress
JAVA_HOME=/home/z/jdk-17.0.20+8 nohup ./gradlew assembleDebug -q > build_xxx.log 2>&1 &
```
- **必须 JAVA_HOME=/home/z/jdk-17.0.20+8**——系统 java-21 是无 jlink 的残血 JRE，JdkImageTransform 必炸
- 出错先 `rg "error:" build_xxx.log`，JDK 类报错查 `javap -cp /home/z/android-sdk/platforms/android-34/android.jar`
- 验包：`aapt dump badging`（build-tools 里）确认 versionCode/Name；出包 cp 到 /home/z/my-project/download/
- **R8（assembleRelease）在 4GB 机上：先 pkill -9 -f gradle 清光 daemon 独占内存再跑**；gradle.properties 已提 `-Xmx3g`（root 属主只能用 Edit 工具改，10-07 实证 bash 追加 Permission denied）；R8 单任务 30min+ 属正常，耐心轮询别重启

## autotools 交叉编译（10-07 par2/wimlib 实战）
- 模板：`CC=$NDK/bin/aarch64-linux-android26-clang ./configure --host=aarch64-linux-android && make -j4`（wimlib 加 `--without-ntfs-3g --without-fuse`）
- **bionic glob()/globfree() API 28 才有**（wimlib reference.c 踩实）→ 该工具目标换 android28-clang 重编
- **OpenMP 依赖 libomp.so 不在 sysroot/usr/lib，在 $NDK/lib/clang/18/lib/linux/aarch64/**（par2 踩实）；依赖库归常驻 jniLibs，工具本体入 assets/blobs 懒池
- 宿主验证用 `CXX=g++ make`——环境残留 NDK 变量会把宿主编也带成 ARM（Exec format error）
- 产物流程：llvm-strip → cp 改名 libpigpress_<name>.so → xz -9 → assets/blobs/ → xz -t 复验

## 已知坑（血泪）
- 正则 `group(1)` 必须在同一 Matcher 上先 `matches()`/`find()`（142.3 闪退案）
- `resolveColor`：framework attr 多为 ColorStateList 引用，先查 `tv.type` 再取色（142.1 隐形字案）
- ApplicationExitInfo **没有 REASON_KILLED**，常量表用 javap 查（143.0 案）
- Android 14+ 发安装意图必须 `REQUEST_INSTALL_PACKAGES`，否则静默吞（143.3 案）
- assets 视频不能直接 File 播 → copy 到 cacheDir 再给 VideoPlayerActivity
- FileItem 在 `com.pigpress.core.ui` 不是 model
- z-ai vision 对 mp4 直接喂会 400 —— **ffmpeg 先抽帧**（fps=1/2, scale=540:-1）再看

## 版本流
- versionCode/Name 在 app/build.gradle 头两行，每发必 bump
- 发版后 `git add -A && git commit`（user: Pig / pig@pigpress.local）

## 服务与日志
- CompressTaskService：dataSync 前台服务，TaskQueue 驱动，勿重做（10-04 实查已焊完）
- LogSession：/sdcard/PigPress-logs/session-*.log，逐行直写，PigApp 启动

## dev 发版铁律（2026-10-08 AVIF 四连烧教训）
- **每次发 dev 包必须递增 versionCode**——恒定 versionCode 的覆盖装会被系统静默忽略/保留旧 native 状态，"改了四轮现象不变"时第一怀疑变更没生效
- jni/媒体链重编三件套缺一不可：NEEDED 全（--no-as-needed）+ RUNPATH $ORIGIN + 16K 对齐（-Wl,-z,max-page-size=16384）；编完必须 readelf 验 + 从 APK 反解 blob 复验
- System.load 是 RTLD_LOCAL：Java 侧预加载的库符号对其他库不可见，跨库符号只能靠 ELF 自带 DT_NEEDED

## 16K 对齐重编换装（10-09 补课配方，详见 skills/SKILL-android-16k-page-realign）
- **先验后编**：NDK r27 默认输出 16K，老产物重 readelf 可能白捡（10-09 vendor 树白捡一对 cjxl/djxl）
- **对齐合规≠能换装**：vendor 版 16K 但 BUNDLE_LIBPNG=NO（djxl 出不了 PNG）——换装前 strings 对旧件逐项核功能库痕迹
- libjxl 0.13 + libpng 1.6.40 三坑：third_party 空壳（从 libjxl-src 拷源）/ cmake4 策略（-DCMAKE_POLICY_VERSION_MINIMUM=3.5）/ target_link_libraries keyword-plain 冲突（libjxl 侧去 PUBLIC 改 plain）
- 新链接原浆 60MB 必 llvm-strip --strip-unneeded（不影响对齐，4MB 级）
- jniLibs 换装三连验：全 LOAD 0x4000 + INTERP + NEEDED 纯 bionic；versionCode 递增后 git 提交
