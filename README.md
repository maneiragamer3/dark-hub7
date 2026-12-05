# DARK HUB + OPeRaX + DARK BRIDGE

Ecossistema modular composto por:

1. **DARK HUB** (`server/` + `src/`): Central de importação, armazenamento persistente (SQLite + Storage confinado), edição/processamento real via **FFmpeg / FFprobe**, gerenciamento de perfis, fontes de mídia, sessões, output HTTP Byte-Range e painel profissional.
2. **DARK BRIDGE** (`server/dark-bridge/` + `shared/contracts/protocol.ts`): Camada de comunicação real sobre WebSocket (`/ws/bridge`) + REST v1 (`/api/v1/*`) com autenticação por tokens gerados via CSPRNG (hash SHA-256 armazenado em SQLite), escopos de permissão, sincronização de estado e fluxo de eventos em tempo real.
3. **OPeRaX** (`operax-android/` + `OPeRaX Web Compatibility Lab`):
   - **Projeto Android Nativo (`operax-android/`)**: Aplicação Android em Kotlin, Jetpack Compose, Material 3, Room, CameraX (`CameraEngine` isolado), Media3, WebKit/WebView e OkHttp WebSocket (`DarkBridgeClient`).
   - **OPeRaX Web Compatibility Lab (`/operax-lab`)**: Cliente WebSocket vivo e bateria de testes reais de Web Media APIs (`MediaDevices`, `getUserMedia`, `MediaStream`, `RTCPeerConnection`, `Permissions`).

## Execução Local (DARK HUB + Dark Bridge + Web Lab)

```bash
npm install
npm run dev
```

Acesse `http://localhost:3000`.

### Testes Automatizados

```bash
npm test
npm run lint
npm run build
```

## Compilação do OPeRaX Android (`operax-android/`)

O ambiente cloud atual não dispõe de JDK/Gradle/Android SDK, portanto a compilação do `.apk` deve ser realizada no **Android Studio** ou em máquina com Android SDK instalado:

```bash
cd operax-android
./gradlew assembleDebug
```

Consulte `ARCHITECTURE.md` para detalhes dos contratos e limites de plataforma.
