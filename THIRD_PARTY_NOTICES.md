# Lizenzen fremder Teile

Der vollständige, in der App unter **Einstellungen → Lizenzen (Open Source)** angezeigte Text liegt in
[`app/src/main/assets/licenses/THIRD_PARTY.txt`](app/src/main/assets/licenses/THIRD_PARTY.txt) und damit auch im APK.

| Teil | Lizenz | Urheber |
|---|---|---|
| sherpa-onnx 2.0.3 (Java-API, `libsherpa-onnx-jni.so`) | Apache-2.0 | sherpa-onnx-Autoren (k2-fsa) |
| ONNX Runtime (statisch in sherpa-onnx; 1.28.2) | **MIT** (nicht Apache-2.0) | Microsoft Corporation |
| KWS-Modell `sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01` (int8) | Apache-2.0 | k2-fsa / Next-gen Kaldi |

Herkunft, Hashes und Änderungen: `docs/KWS-0.6.md`. Trainingsdaten (GigaSpeech) mit eigenen Bedingungen: nicht gesondert geprüft.
