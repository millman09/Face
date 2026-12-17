# Third-party notices

## MobileFaceNet

The app can download the MobileFaceNet TensorFlow Lite model archive from Qualcomm AI Hub at runtime.

- Model repository: https://huggingface.co/qualcomm/MobileFaceNet
- Model card: https://aihub.qualcomm.com/models/mobile_facenet
- Upstream implementation: https://github.com/foamliu/MobileFaceNet
- Upstream model license: Apache License 2.0
- Qualcomm AI Hub model recipe source identifies its source files as BSD-3-Clause.

The app does not commit the model weights into this repository. The model is downloaded directly from Qualcomm's published model asset host after the user taps the download button. The model file is stored in the app's private internal storage and used locally for face verification.

Build configuration targets stable Android API 36 to avoid requiring a preview SDK in continuous integration.

## Real-ESRGAN (Clarity app)

The Clarity app (`clarity/`) ships the AI upscaling model `realesr-general-x4v3` in `clarity/src/main/assets/realesr_general_x4v3.tflite`.

- Upstream project: https://github.com/xinntao/Real-ESRGAN
- License: BSD 3-Clause, Copyright (c) 2021, Xintao Wang. The full text is in `clarity/src/main/assets/licenses/real-esrgan.txt` and is shown in the app.
- The weights were taken from Qualcomm AI Hub's public TensorFlow Lite export of the same model (release v0.69.0, listed there as BSD-3-Clause) and repackaged with `clarity/tools/build_sr_model.py`: fixed 128 x 128 input, float16 weights, same outputs.

The model runs with LiteRT (`com.google.ai.edge.litert`), Apache License 2.0.
