# DARK HUB + OPeRaX + DARK BRIDGE — Architecture Specification

## 1. Environment Assessment & Honest Platform Boundaries

- **Runtime Sandbox (Current Host)**: Linux x86_64, Node.js v22, Express, `ws` WebSockets, `better-sqlite3`, `ffmpeg` & `ffprobe` binaries, and Playwright.
- **Android Build Environment**: JDK (`javac`), Gradle, and Android SDK (`sdkmanager`, `adb`) are **not** present in this cloud container. Therefore:
  - **DARK HUB** and **DARK BRIDGE** are implemented as full, live, runnable software with real FFmpeg processing, real SQLite persistence, real REST v1 APIs, and real WebSocket communication on port `3000`.
  - **OPeRaX (Android)** is delivered as a complete, modular Kotlin + Jetpack Compose + Material 3 + CameraX + Room + Media3 + OkHttp Gradle project under `operax-android/`, ready to compile into an APK inside Android Studio / Android SDK.
  - **OPeRaX Web Compatibility Lab** is included as an isolated client module inside the live web runtime (`/operax-lab`) to exercise real Web Media APIs (`MediaDevices`, `getUserMedia`, `MediaStream`, `MediaStreamTrack`, `RTCPeerConnection`, `Permissions`) and a live WebSocket client connected to Dark Bridge.
- **Engine Transparency**: `operax-android` uses Android's `WebView` + `WebSettings` + `WebChromeClient` permission/media bridge rather than bundling a custom compiled Chromium binary; limitations of WebView vs native CameraX are explicitly separated and documented.
- **Compliance & Authenticity**: Neither DARK HUB nor OPeRaX implements mechanisms to disguise media origins or spoof physical hardware camera verification in third-party biometric or anti-fraud checks.

## 2. Three-System Separation

### A. DARK HUB (`server/` + `src/`)
- **Storage (`server/storage/`)**: SQLite database (`data/darkhub.db`) + confined filesystem storage (`data/storage/{originals,processed,thumbnails}`) with strict `path.resolve` boundary verification.
- **Media Engine (`server/engine/`)**:
  - `MediaImportEngine`: File validation, `ffprobe` metadata inspection, thumbnail generation.
  - `ImageProcessingEngine`: Real FFmpeg image pipeline (crop, scale, transpose/rotate, hflip/vflip, eq brightness/contrast/saturation, color temperature, unsharp, format/quality).
  - `VideoProcessingEngine`: Real FFmpeg video pipeline (trim `-ss`/`-t`, crop, scale, rotate, flip, eq color grading, `setpts` speed, stream loop, FPS, bitrate, codec H.264/VP9/VP8, MP4/WebM export).
  - `MediaProcessingEngine`: Job queue, progress tracking, error isolation.
  - `MediaProfileEngine`: Reusable output profiles & duplication.
  - `MediaSourceEngine`: Unique Media Sources (`AVAILABLE`, `PREPARING`, `PROCESSING`, `ACTIVE`, `PAUSED`, `CLOSED`, `ERROR`) bound to Media + Profile.
  - `MediaSessionEngine`: Output session lifecycle & buffer/delivery state.
  - `MediaOutputEngine`: HTTP Byte-Range streaming (`/api/v1/output/:sourceId/stream`) + WebRTC signaling bridge.
  - `MediaDiagnosticsEngine`: Real FFmpeg probe, storage analytics, log inspection.
- **REST API v1 (`server/api/v1Router.ts`)**: Versioned `/api/v1/*` endpoints with Zod validation and `/api/v1/docs` OpenAPI-style specification.

### B. DARK BRIDGE (`server/dark-bridge/` + `shared/contracts/protocol.ts`)
- **Transport**: Real WebSocket server (`ws`) attached to the HTTP server at `/ws/bridge`.
- **Security (`BridgeAuth.ts`)**: Generates cryptographically random pairing tokens (`crypto.randomBytes(32)`), stores only SHA-256 hashes in SQLite, validates `Authorization: Bearer <token>` or WebSocket subprotocol/query handshake, rejects unauthorized clients with close code `4001`, and supports token revocation.
- **Event Bus & Sessions**: Real-time typed event propagation (`browser:connected`, `browser:disconnected`, `source:available`, `source:selected`, `source:closed`, `session:started`, `session:ended`, `profile:updated`, `config:updated`, `webrtc:offer`, `webrtc:answer`, `webrtc:ice`, `bridge:error`).

### C. OPeRaX (`operax-android/` + `src/components/operax-lab/`)
- **Browser Core & UI**: Multi-tab navigation, private tabs, bookmarks, history, downloads, settings.
- **Permission Manager**: Runtime + per-origin permissions persisted in Room.
- **Camera Engine**: Isolated `CameraEngine` using CameraX (`Preview`, `ImageAnalysis`, lens selection, resolution/FPS inspection), completely decoupled from `MediaIntegrationManager`.
- **Dark Bridge Client & Media Integration**: OkHttp WebSocket client consuming `shared/contracts/protocol.ts` contracts to list authorized DARK HUB sources and coordinate sessions.
- **Compatibility Lab**: Real testing suite for `getUserMedia`, `MediaDevices`, `MediaStream`, `RTCPeerConnection`, and permission flows.
