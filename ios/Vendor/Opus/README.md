# libopus 1.5.2

Source is the [Xiph.Org release](https://downloads.xiph.org/releases/opus/opus-1.5.2.tar.gz). The archive SHA-256 is `65c1d2f78b9f2fb20082c38cbe47c951ad5839345876e46941612ee87f9a7ce1`. The app uses upstream headers and includes the upstream notice.

The local archives cover iOS arm64 and the iOS simulator on arm64 and x86_64. This keeps ordinary Xcode builds offline. To rebuild with Xcode, verify and extract the upstream archive, then run `bash rebuild.sh /path/to/opus-1.5.2` in this directory.

Both Android apps bundle the corresponding JNI library for the four supported Android ABIs. The CMake project under `android/shared/src/main/cpp` verifies the same source archive. Build each ABI with Android NDK r28c, CMake 3.22, `ANDROID_PLATFORM=android-26`, `ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`, and `CMAKE_BUILD_TYPE=Release`. Strip debug symbols and copy the result to `android/shared/src/main/jniLibs/<abi>/libezcall_opus.so`.
