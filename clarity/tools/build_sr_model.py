"""Builds src/main/assets/realesr_general_x4v3.tflite, the AI upscaling model.

The network is Real-ESRGAN "realesr-general-x4v3" (SRVGGNetCompact: 64 features,
32 convolutions, PReLU, 4x pixel shuffle) by Xintao Wang et al., BSD 3-Clause
licence (see src/main/assets/licenses/real-esrgan.txt). It enlarges a picture 4x and
was trained on photos degraded with blur, noise and compression, so it also cleans
those up.

This script takes the weights from an existing float32 TFLite export of that model,
for example the one Qualcomm AI Hub publishes:

  https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/
      real_esrgan_general_x4v3/releases/v0.69.0/real_esrgan_general_x4v3-tflite-float.zip

and rebuilds the same network with:
  - a fixed input tile of TILE x TILE pixels (the app cuts frames into tiles),
  - float16 weights, which halves the file and suits phone GPUs,
  - fused PRELU and a single DEPTH_TO_SPACE for the pixel shuffle, which phone GPU
    delegates run directly.
It then checks that the new model gives the same output as the source.

Usage (Python 3.11+, tensorflow-cpu 2.22, ai-edge-litert):
  python build_sr_model.py real_esrgan_general_x4v3.tflite realesr_general_x4v3.tflite
"""

import sys

import numpy as np
import tensorflow as tf
from ai_edge_litert.interpreter import Interpreter

TILE = 128
SCALE = 4
FEATURES = 64
CONVS = 34  # first + 32 body + last
ACTIVATIONS = 33


def read_weights(path):
    source = Interpreter(model_path=path)
    source.allocate_tensors()
    convs, alphas = [], []
    for op in source._get_ops_details():
        if op["op_name"] == "CONV_2D":
            convs.append((source.get_tensor(op["inputs"][1]), source.get_tensor(op["inputs"][2])))
        elif op["op_name"] == "PRELU":
            alphas.append(source.get_tensor(op["inputs"][1]).reshape(-1))
    if len(convs) != CONVS or len(alphas) != ACTIVATIONS:
        raise SystemExit(f"Unexpected model: {len(convs)} convolutions, {len(alphas)} PReLUs")
    # PyTorch's pixel_shuffle reads channel c*16 + i*4 + j for colour c at sub-pixel
    # (i, j); TFLite's DEPTH_TO_SPACE reads (i*4 + j)*3 + c. Reorder the last layer.
    order = np.zeros(3 * SCALE * SCALE, np.int64)
    for c in range(3):
        for i in range(SCALE):
            for j in range(SCALE):
                order[(i * SCALE + j) * 3 + c] = c * SCALE * SCALE + i * SCALE + j
    weights, bias = convs[-1]
    convs[-1] = (weights[order], bias[order])
    return convs, alphas


def build(convs, alphas, out_path):
    @tf.function(input_signature=[tf.TensorSpec([1, TILE, TILE, 3], tf.float32, name="image")])
    def model(x):
        h = x
        for k, (weights, bias) in enumerate(convs):
            # TFLite stores filters as OHWI; TensorFlow wants HWIO.
            h = tf.nn.conv2d(h, tf.constant(np.transpose(weights, (1, 2, 3, 0))), 1, "SAME") + bias
            if k < ACTIVATIONS:
                # The converter fuses exactly this form, with a rank-3 alpha, into PRELU.
                negative_alpha = tf.constant(-alphas[k].reshape(1, 1, FEATURES))
                h = tf.nn.relu(h) + negative_alpha * tf.nn.relu(-h)
        h = tf.nn.depth_to_space(h, SCALE)
        return {"upscaled": h + tf.image.resize(x, [SCALE * TILE, SCALE * TILE], method="nearest")}

    converter = tf.lite.TFLiteConverter.from_concrete_functions([model.get_concrete_function()], model)
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    converter.target_spec.supported_types = [tf.float16]
    with open(out_path, "wb") as f:
        f.write(converter.convert())


def check(source_path, out_path):
    source = Interpreter(model_path=source_path)
    source.allocate_tensors()
    built = Interpreter(model_path=out_path)
    built.allocate_tensors()
    ops = sorted({op["op_name"] for op in built._get_ops_details()})
    print("Operations:", ", ".join(ops))
    size = source.get_input_details()[0]["shape"][1]
    rng = np.random.default_rng(1)
    for trial in range(3):
        x = rng.random((1, TILE, TILE, 3), np.float32)
        if trial:
            x = np.cumsum(rng.normal(0, 0.03, x.shape), axis=trial).astype(np.float32)
            x = (x - x.min()) / (x.max() - x.min())
        source.set_tensor(source.get_input_details()[0]["index"], x[:, :size, :size])
        source.invoke()
        expected = source.get_tensor(source.get_output_details()[0]["index"])
        built.set_tensor(built.get_input_details()[0]["index"], x)
        built.invoke()
        actual = built.get_tensor(built.get_output_details()[0]["index"])
        # Compare away from the borders, which differ if the tile sizes differ.
        m = 40
        end = SCALE * size - m
        diff = np.abs(expected[:, m:end, m:end] - actual[:, m:end, m:end])
        print(f"Check {trial}: largest difference {diff.max():.4f}, mean {diff.mean():.5f}")
        if diff.max() > 0.01:
            raise SystemExit("The rebuilt model does not match the source")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit(__doc__)
    build(*read_weights(sys.argv[1]), sys.argv[2])
    check(sys.argv[1], sys.argv[2])
