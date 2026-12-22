# Especificación Técnica: `saggaOS beta 2.0` (`eduarpec/winlator`)

- **Commit base de integración:** `01d7390` (`feat(beta2): integrate saggaOS beta 2.0 2-slot swarm core, FTS5 researcher, thermal/RAM guard and System telemetry`)
- **Interfaz nativa de SaggaOS (4 pestañas):** `Agent`, `Models`, `Linux`, `System`

## 1. Objetivo y Contexto de Hardware
Arquitectura **`saggaOS beta 2.0`** integrada en `eduarpec/winlator`: un sistema operativo en app Android nativo (Kotlin + Jetpack Compose) que ejecuta un enjambre multiagente local sin empaquetar modelos dentro del APK.

- **Dispositivos objetivo:** POCO F8 Pro (Snapdragon 8 Elite) y Lenovo Yoga Tab Plus.
- **Modelos `.gguf`:** Externos en almacenamiento local del dispositivo (carpeta privada `<filesDir>/sagga_models/` o importación vía SAF), cargados con `use_mmap = true` y `llamaContextLimit = 2` (Slot 1 + Slot 2).
- **Entorno Linux:** Alpine Linux ARM64 en user-space vía `libzproot.so` / `libproot.so` en `jniLibs/arm64-v8a/` (BusyBox `ash` / `/bin/sh`, sin bashismos ni comandos interactivos).
- **Búsqueda documental:** SQLite FTS5 nativo de Android (BM25 + RRF), cero modelos de embeddings en RAM.
- **Dependencias:** Kotlin idiomático con `kotlinx-coroutines-android`, `kotlinx-serialization-json` y APIs nativas de Android. Cero Python, cero LangChain, cero Rust/NDK extra para JSON.

---

## 2. Arquitectura de Memoria Optimizada (2 Slots en RAM)
- **Slot 1 — Residente Fijo (`Qwen 2.5 0.5B Q4_K_M`, ~550 MB):** compartido por **`@orquesta`** y **`@runner`** (0 ms de swap).
- **Slot 2 — Dinámico (*Hot-Swap* gobernado por `@modelo`):**
  - **Por defecto:** **`@axis`** (`Gemma 3 4B Q4_K_M`) con **`@code` fusionado** (`GENERATE_CODE` + `SEARCH/REPLACE` sin hacer swap adicional).
  - **Bajo demanda:** **`@investigador`** (`Qwen 3 1.7B Q4_K_M`). *Atajo FTS5:* primero corre `SQLite FTS5 + BM25` en Kotlin puro (~5 ms); solo hace swap a `Qwen 3 1.7B` si el volumen supera el `tokenBudget` (1400 tokens) o requiere síntesis multi-documento.

---

## 3. Infraestructura Android (Manifest & Gradle)
- **Permisos:** `WAKE_LOCK`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS`.
- **Empaquetado nativo:** `android:extractNativeLibs="true"`, `abiFilters 'arm64-v8a'`, `packaging { jniLibs { useLegacyPackaging = true } }`.
- **Servicio offline:** `com.saggaos.core.system.SaggaForegroundService` (`foregroundServiceType="specialUse"`, sin `WifiLock` ni servidor RPC).

---

## 4. Paquetes del Core (`com.saggaos.core`)

### Paquete 1: `core/system/`
1. **`ExternalModelLoader.kt`**: `LlamaAndroid` con límite de 2 slots (`setContextLimit(2)`), validación mágica GGUF (`0x47, 0x47, 0x55, 0x46`), apertura de `content://` vía `openFileDescriptor("r")?.detachFd()`, `use_mmap = true`, `n_batch = 512`, `releaseSlot(slot)` y propagación de `LLMEvent.Error` con `getLastLoadError()`.
2. **`AlpineProotLauncher.kt`**: resuelve `libzproot.so`/`libproot.so` y loader desde `nativeLibraryDir`, configura `PROOT_TMP_DIR` en `cacheDir/proot_tmp`, verifica `canExecute()` y `rootfs/bin/sh`, y ejecuta BusyBox `ash` con `redirectErrorStream(true)` y timeout de 30s.
3. **`SaggaForegroundService.kt`**: servicio en primer plano `specialUse` resistente a *Doze Mode* con `PARTIAL_WAKE_LOCK` (tope 6h), notificación persistente (`IMPORTANCE_LOW`) y cola en anillo (`ConcurrentLinkedDeque`, `MAX_LOGS = 500`).

### Paquete 2: `core/models_manager/`
1. **`LocalCircuitBreaker.kt`**: máquina `CLOSED -> OPEN -> HALF_OPEN` con `Mutex`, `failureThreshold = 2`, `openWaitDurationMs = 15_000L`, sin contar `CancellationException`.
2. **`ThermalRamMonitor.kt`**: lee `MemAvailable` desde `/proc/meminfo`, calcula `calculateMaxModelBytes()` con colchón OS de 512 MB, lee `PowerManager.currentThermalStatus` + temperatura de batería, recomienda `PERFORMANCE -> BALANCED -> POWER_SAVING` y evalúa `isSafeForHeavySwap` (`thermal < SEVERE`, `batteryTemp < 43.0°C`, `availableRam >= 2800 MB`).
3. **`ModeloGuardEngine.kt`**: guardián determinista `< 2 ms` (0 MB LLM) que asigna `EXPRESS` en Slot 1 a `@orquesta`/`@runner`, `REASONING` en Slot 2 a `@axis`/`@code`, degrada a `EXPRESS` + `POWER_SAVING` si Linux/térmico/RAM/circuit-breaker fallan, y expone `executeProtectedSwap()`.

### Paquete 3: `core/agents/`
1. **`AgentSwarmTypes.kt`**: contratos serializables del enjambre (`AgentId`, `AgentTool`, `AgentProfile`, `SwarmMessage`, `ToolCall`, `AgentResult`, `SwarmResponse`).
2. **`SaggaTaskManager.kt`**: persistencia JSON en `<filesDir>/sagga_tasks/<project>.json`, modos `LINEAR`/`DAG`, detección de ciclos DFS 3 colores y `getReadyTasks()` con `depOutputs`.
3. **`CodePatchEngine.kt`**: parser y aplicador quirúrgico `<<<<<<< SEARCH / ======= / >>>>>>> REPLACE` + `stripMarkdownFences()`.
4. **`AxisDirectorEngine.kt` + `AxisProfile.kt`**: fusión `@axis` + `@code` en Slot 2, bucle `run(maxTurns = 6)`, `contextVariables` ocultas, validación de `allowedTools`, única voz sin `<think>` y memoria persistente en `axis_memory.json`.
5. **`OrquestaSchemas.kt` + `OrquestaJsonExtractor.kt` + `OrquestaRouter.kt` + `OrquestaProfile.kt`**: enrutador en Slot 1 (`temperature = 0.0f`, `maxTokens = 160`) con coerción de confianza y fallback determinista por palabras clave (`< 1 ms`).
6. **`InvestigadorMarkdownChunker.kt` + `InvestigadorDocsEngine.kt` + `InvestigadorProfile.kt`**: chunking Markdown consciente de bloques ` ``` ` (800/1200 tokens), SQLite FTS5 + WAL + triggers `docs_ai`/`docs_ad`, `buildFts5Query()`, BM25 (`5.0, 10.0, 1.0`), filtro >= 50%, fusión adyacente, presupuesto 1400 tokens y RRF (`k = 60`).
7. **`RunnerObservationProcessor.kt` + `RunnerShellEngine.kt` + `RunnerProfile.kt`**: elisión de observaciones (`keepLast = 2`), limpieza ANSI/`\r` (`maxLines = 60`), atajo determinista 0 ms en `exitCode == 0` y diagnóstico en Slot 1 únicamente ante fallo o timeout.
8. **`SaggaAgentRegistry.kt`**: fachada única que expone `suspend fun dispatchUserOrder(userMessage: String): String`.

---

## 5. Interfaz Nativa de SaggaOS (4 Pestañas)
1. **`Agent`:** chat consolidado con `@axis` conectado a `SaggaAgentRegistry.dispatchUserOrder()`.
2. **`Models`:** catálogo con descarga directa desde Hugging Face, importación local `.gguf`/`.bin` y parámetros del motor (`-ngl`, `-c`, `-t`).
3. **`Linux`:** consola PTY interactiva sobre Alpine Linux ARM64 embebido (`libproot.so` + `libsagga_pty.so`).
4. **`System`:** telemetría en vivo de `ThermalRamMonitor`, estado de `LocalCircuitBreaker`, control de `SaggaForegroundService` y buffer circular de logs.
