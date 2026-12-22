# SaggaOS beta 2.0 — Native Linux ARM64 + Local AI Swarm Core

**SaggaOS** (`com.saggaos.app`) is a rootless Android platform combining an embedded **Alpine Linux ARM64** runtime (`proot` + JNI PTY) with a 2-slot local multi-agent AI swarm (`llama.cpp` Vulkan/NDK + SQLite FTS5), optimized for **Snapdragon 8 Elite** devices (POCO F8 Pro / Android 15–16 / HyperOS) and tablets.

- **Base integration commit:** `01d7390`
- **Native UI (4 tabs):** `Agent`, `Models`, `Linux`, `System`
- **Specification:** See [SAGGA_OS_BETA_2_0_SPEC.md](SAGGA_OS_BETA_2_0_SPEC.md)

## Architecture & Philosophy
- **Zero x86 emulation:** 100% of Wine, Box64, DXVK, VKD3D, WineD3D, Vortek, Gladio, VirGL, and X11 have been purged.
- **2-Slot Local AI Swarm:**
  - **Slot 1 (fixed resident):** `@orquesta` + `@runner` (`Qwen 2.5 0.5B Q4_K_M`, 0 ms swap).
  - **Slot 2 (dynamic hot-swap):** `@axis` + fused `@code` (`Gemma 3 4B Q4_K_M`) and on-demand `@investigador` (`Qwen 3 1.7B Q4_K_M`) with pure Kotlin SQLite FTS5 + BM25 + RRF shortcut.
- **SELinux W^X compliant:** All native executables (`libllama_server.so`, `libproot.so`, `libsagga_pty.so`) are packaged inside `app/src/main/jniLibs/arm64-v8a/` with `android:extractNativeLibs="true"` and `useLegacyPackaging = true`.
- **Clean 4-Tab Studio UI:** Built with Kotlin, Coroutines, `kotlinx.serialization`, `StateFlow`, and Jetpack Compose (`Agent`, `Models`, `Linux`, `System`).

## Credits & License
Derived from [Winlator](https://github.com/brunodev85/winlator) by **brunodev85**.
Licensed under the **GNU Lesser General Public License v2.1 (LGPL-2.1)** — see [LICENSE](LICENSE).