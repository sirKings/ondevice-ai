"""Authored ONNX protobuf fixtures, not model weights. Python standard library only.

Field numbers follow the published ONNX schema. Graphs use IR8/opset13 and verify
INT64 inputs -> FLOAT token tensors through actual ONNX Runtime on both platforms.
"""
from pathlib import Path
import struct


def varint(n):
    out = bytearray()
    while n > 127:
        out.append((n & 127) | 128)
        n >>= 7
    out.append(n)
    return bytes(out)


def integer(field, n):
    return varint(field << 3) + varint(n)


def data(field, value):
    if isinstance(value, str):
        value = value.encode()
    return varint((field << 3) | 2) + varint(len(value)) + value


def shape(dims):
    return b"".join(data(1, integer(1, d) if isinstance(d, int) else data(2, d)) for d in dims)


def value(name, dtype, dims):
    return data(1, name) + data(2, data(1, integer(1, dtype) + data(2, shape(dims))))


def attribute(name, number):
    return data(1, name) + integer(3, number) + integer(20, 2)


def node(op, inputs, outputs, attrs=()):
    return b"".join(data(1, v) for v in inputs) + b"".join(data(2, v) for v in outputs) + data(4, op) + b"".join(data(5, attribute(*a)) for a in attrs)


def tensor(name, dtype, dims, raw):
    return b"".join(integer(1, d) for d in dims) + integer(2, dtype) + data(8, name) + data(9, raw)


def model(fixed=False, zero=False, nan=False, float_ids=False, int_output=False, token_types=True):
    seq = 4 if fixed else "sequence"
    dtype = 7 if int_output else 1
    cast = 7 if int_output else 1
    active = node("Add", ["attention_mask", "token_type_ids"], ["active"]) if token_types else node("Identity", ["attention_mask"], ["active"])
    nodes = [node("Cast", ["input_ids"], ["ids"], [("to", cast)]), active,
             node("Cast", ["active"], ["mask"], [("to", cast)])]
    initializers = [tensor("axes", 7, [1], struct.pack("<q", 2))]
    left, right = "ids", "mask"
    if zero or nan:
        initializers.append(tensor("scale", 1, [], struct.pack("<f", float("nan") if nan else 0.0)))
        nodes += [node("Mul", ["ids", "scale"], ["scaled_ids"]), node("Mul", ["mask", "scale"], ["scaled_mask"])]
        left, right = "scaled_ids", "scaled_mask"
    nodes += [node("Unsqueeze", [left, "axes"], ["column_ids"]),
              node("Unsqueeze", [right, "axes"], ["column_mask"]),
              node("Concat", ["column_ids", "column_mask"], ["last_hidden_state"], [("axis", 2)])]
    graph = b"".join(data(1, n) for n in nodes) + data(2, "authored-token-fixture")
    graph += b"".join(data(5, t) for t in initializers)
    graph += data(11, value("input_ids", 1 if float_ids else 7, [1, seq]))
    graph += data(11, value("attention_mask", 7, [1, seq]))
    if token_types:
        graph += data(11, value("token_type_ids", 7, [1, seq]))
    graph += data(12, value("last_hidden_state", dtype, [1, seq, 2]))
    return integer(1, 8) + data(2, "ondevice-ai-test-fixtures") + data(7, graph) + data(8, integer(2, 13))


if __name__ == "__main__":
    here = Path(__file__).resolve().parent
    apple = here.parents[1] / "apple/Tests/OnDeviceAIOnnxTests/Fixtures"
    apple.mkdir(parents=True, exist_ok=True)
    for name, options in {
        "tokens.onnx": {}, "fixed-tokens.onnx": {"fixed": True},
        "zero.onnx": {"zero": True}, "nan.onnx": {"nan": True},
        "float-input.onnx": {"float_ids": True}, "integer-output.onnx": {"int_output": True},
        "no-token-types.onnx": {"token_types": False},
    }.items():
        payload = model(**options)
        (here / name).write_bytes(payload)
        (apple / name).write_bytes(payload)
