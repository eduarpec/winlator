# SaggaOS — Native Linux ARM64 + Local AI Core

**SaggaOS** (`com.saggaos.app`) is a rootless Android platform combining a pure **Linux ARM64** container runtime (`proot` + Alpine Linux) with a native **Vulkan/NDK** local AI inference engine (`llama.cpp`), optimized for **Snapdragon 8 Elite** devices (POCO F8 Pro / Android 15–16 / HyperOS).

## Architecture & Philosophy
- **Zero x86 emulation:** 100% of Wine, Box64, DXVK, VKD3D, WineD3D, Vortek, Gladio, VirGL, and X11 have been purged.
- **SELinux W^X compliant:** All native executables (`libllama_server.so`, `libproot.so`) are packaged inside `app/src/main/jniLibs/arm64-v8a/` with `android:extractNativeLibs="true"`.
- **Retro-Terminal + Modern Dashboard:** Built with Kotlin, Coroutines, `StateFlow`, and Jetpack Compose.

## Credits & License
Derived from [Winlator](https://github.com/brunodev85/winlator) by **brunodev85**.
Licensed under the **GNU Lesser General Public License v2.1 (LGPL-2.1)** — see [LICENSE](LICENSE).