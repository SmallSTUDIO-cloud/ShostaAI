# sherpa-onnx Android bindings (vendored)

The Kotlin sources in this package are copied verbatim (minus unused files)
from the official sherpa-onnx repository, release **v2.0.4**, directory
`android/SherpaOnnxAar/sherpa_onnx/src/main/java/com/k2fsa/sherpa/onnx/`:

  https://github.com/k2-fsa/sherpa-onnx/tree/v2.0.4/android/SherpaOnnxAar

License: Apache-2.0 (Copyright Xiaomi Corporation and the sherpa-onnx authors).
The native libraries (`libsherpa-onnx-jni.so`, `libonnxruntime.so`) are NOT
committed to this repository; they are fetched at build time by
`scripts/fetch-sherpa-onnx.sh` from the official v2.0.4 release asset
`sherpa-onnx-v2.0.4-android.tar.bz2`.

Do not modify these files locally; upgrade by re-copying from a newer tag.
