# Authored ONNX test graphs

`generate.py` uses only Python's standard library to encode the published ONNX
protobuf schema with IR8 and opset13. It generates the committed fixtures here
and their identical Swift test-resource copies. No trained weights or model
downloads are involved.

The base graph casts token IDs, adds mask and segment IDs, then stacks those two
features as FLOAT `[1, sequence, 2]`. Fixed-length, zero, NaN, input-type and
output-type variants exercise strict binding validation. A two-input variant
verifies explicit support for models without segment IDs. Tests run the real
ONNX Runtime, then verify shared masked-mean/L2 output. They demonstrate tensor
handoff and ownership, not the semantic quality of an embedding model.

Regenerate from the repository root:

```sh
python3 native-test-fixtures/onnx/generate.py
```

[ONNX protobuf schema](https://github.com/onnx/onnx/blob/v1.17.0/onnx/onnx.proto3)
