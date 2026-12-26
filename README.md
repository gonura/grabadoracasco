# Grabadora Casco

Aplicación Android diseñada para grabar voz con claridad desde intercomunicadores Bluetooth de motocicleta, con supresión neuronal de ruido **RNNoise** en tiempo real y grabación continua en segundo plano.

## Descarga rápida

Descarga el APK `app-release.apk` desde la sección **[Releases](https://github.com/gonura/grabadoracasco/releases/latest)** e instálalo en tu teléfono Android (Android 8.0 o superior).

## Qué incluye

- **Listo para usar al primer toque**: configuración predeterminada optimizada para intercomunicadores Bluetooth (canal SCO/HFP, modo comunicación, llamada fantasma anti-corte para HyperOS/MIUI y limpieza neuronal RNNoise activada).
- **Motor DSP nativo en tiempo real (48 kHz)**:
  - Supresión neuronal **RNNoise** (elimina ruido de motor, viento y tráfico manteniendo la voz clara).
  - Filtro pasa-altos Butterworth de 85 Hz para cortar vibraciones graves del escape.
  - Compresor vocal automático + ganancia configurable (`-6 dB` a `+18 dB`) con limitador suave anti-saturación.
- **Formatos profesionales**:
  - **M4A (AAC 48 kHz)**: máxima compatibilidad con WhatsApp, Telegram, editores y PC.
  - **OGG Opus (48 kHz)**: archivos livianos con alta nitidez vocal (estilo notas de voz de Telegram).
  - **WAV (PCM 16-bit)**: sin compresión para edición.
- **Pensada para usar en moto**:
  - Controles grandes y de alto contraste, forma de onda en vivo y medidor de decibeles.
  - **Pausar y reanudar** sin cortar el archivo, más **marcadores con marca de tiempo** durante la grabación.
  - Grabación en **segundo plano y con pantalla apagada** con controles directos en la notificación.
  - Liberación automática del canal SCO al terminar para que vuelva tu música o navegación (A2DP).
- **Biblioteca y reproductor integrado**:
  - Reproducción con barra de progreso, saltos de ±10 s, control de velocidad (`1x`, `1.25x`, `1.5x`, `2x`), salto directo a marcadores, renombrado y compartir rápido.
- **Panel Estudio / Laboratorio**:
  - Perfiles rápidos (`Moto HyperOS`, `Estilo Telegram`, `Llamada IN_CALL`, `Asistente Voz BT`, `Mic Teléfono`) y escáner de micrófonos conectados con opción de forzado manual.
- **Respaldo automático por Wi-Fi / Tailscale**:
  - Sincronización en segundo plano con `WorkManager` al detectar Wi-Fi (y botón manual **Sincronizar** con barra de progreso e indicador de archivos respaldados).
  - Incluye servidor receptor ligero sin dependencias en `sync-server/` para PC Windows o servidor Linux.

## Compilación local

```bash
./gradlew assembleRelease
```

## Licencias de terceros

- [RNNoise](https://github.com/xiph/rnnoise) (BSD-3-Clause), ubicado en `app/src/main/cpp/rnnoise/`.
