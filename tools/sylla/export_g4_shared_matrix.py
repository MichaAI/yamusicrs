#!/usr/bin/env python3
"""Replace fixed 599-frame positional gathers with one external FP16 input."""

from __future__ import annotations

import argparse
from pathlib import Path

import flatbuffers
import numpy as np
from ai_edge_litert import schema_py_generated as schema


FRAMES = 599
HEADS = 16
RELATIVE_POSITIONS = 73
ALIGNED_DEPTH = 73
MATRIX_NAME = "position_matrix"


def make_matrix(path: Path) -> None:
    q = np.arange(FRAMES)[:, None]
    k = np.arange(FRAMES)[None, :]
    relative = np.clip(k - q, -64, 8) + 64
    matrix = np.zeros((1, FRAMES, ALIGNED_DEPTH, FRAMES), dtype="<f2")
    matrix[0, q, relative, k] = 1
    raw = matrix.tobytes(order="C")
    raw += b"\x00" * (-len(raw) % 64)
    path.write_bytes(raw)
    if path.stat().st_size != matrix.nbytes + (-matrix.nbytes % 64):
        raise RuntimeError("matrix alignment failed")


def export(src: Path, dst: Path) -> None:
    model = schema.ModelT.InitFromObj(schema.Model.GetRootAsModel(src.read_bytes(), 0))
    if len(model.subgraphs) != 1 or len(model.signatureDefs) != 1:
        raise ValueError(f"expected one subgraph and signature: {src}")
    graph = model.subgraphs[0]
    builtin = schema.BuiltinOperator
    types = schema.TensorType

    matrix = schema.TensorT()
    matrix.name = MATRIX_NAME.encode()
    matrix.shape = [1, FRAMES, ALIGNED_DEPTH, FRAMES]
    matrix.type = types.FLOAT16
    matrix.buffer = 0
    matrix.hasRank = True
    matrix_id = len(graph.tensors)
    graph.tensors.append(matrix)
    graph.inputs = [*graph.inputs, matrix_id]

    matrix_map = schema.TensorMapT()
    matrix_map.name = MATRIX_NAME.encode()
    matrix_map.tensorIndex = matrix_id
    model.signatureDefs[0].inputs.append(matrix_map)

    def add_code(opcode: int) -> int:
        for i, code in enumerate(model.operatorCodes):
            if max(code.builtinCode, code.deprecatedBuiltinCode) == opcode:
                return i
        code = schema.OperatorCodeT()
        code.builtinCode = opcode
        code.deprecatedBuiltinCode = min(opcode, 127)
        model.operatorCodes.append(code)
        return len(model.operatorCodes) - 1

    def tensor(name: str, shape: list[int], dtype: int = types.FLOAT32, buffer: int = 0) -> int:
        t = schema.TensorT()
        t.name = name.encode()
        t.shape = shape
        t.type = dtype
        t.buffer = buffer
        t.hasRank = True
        graph.tensors.append(t)
        return len(graph.tensors) - 1

    def int_constant(name: str, values: list[int], shape: list[int]) -> int:
        b = schema.BufferT()
        b.data = np.asarray(values, dtype="<i4").view(np.uint8)
        model.buffers.append(b)
        return tensor(name, shape, types.INT32, len(model.buffers) - 1)

    def op(code: int, inputs: list[int], output: int, options_type: int, options: object) -> object:
        operation = schema.OperatorT()
        operation.opcodeIndex = add_code(code)
        operation.inputs = inputs
        operation.outputs = [output]
        operation.builtinOptionsType = options_type
        operation.builtinOptions = options
        return operation

    replacement = []
    casted_matrix = tensor("shared-position/matrix-f32", [1, FRAMES, ALIGNED_DEPTH, FRAMES])
    cast = schema.CastOptionsT()
    cast.inDataType = types.FLOAT16
    cast.outDataType = types.FLOAT32
    replacement.append(op(builtin.CAST, [matrix_id], casted_matrix,
                          schema.BuiltinOptions.CastOptions, cast))
    gathers = 0
    for operation in graph.operators:
        opcode = model.operatorCodes[operation.opcodeIndex]
        if max(opcode.builtinCode, opcode.deprecatedBuiltinCode) != builtin.GATHER:
            replacement.append(operation)
            continue

        params, indices = map(int, operation.inputs)
        result = int(operation.outputs[0])
        idx = model.buffers[graph.tensors[indices].buffer].data.view("<i4")
        rows = np.arange(FRAMES, dtype="<i4")
        expected = (rows[:, None] * RELATIVE_POSITIONS +
                    np.clip(rows[None, :] - rows[:, None], -64, 8) + 64).ravel()
        np.testing.assert_array_equal(idx, expected)
        batch = int(graph.tensors[params].shape[0])
        batch_heads = batch * HEADS
        if list(graph.tensors[params].shape) != [batch, HEADS, FRAMES * RELATIVE_POSITIONS]:
            raise ValueError(f"unexpected GATHER input shape: {graph.tensors[params].shape}")
        if list(graph.tensors[result].shape) != [batch, HEADS, FRAMES * FRAMES]:
            raise ValueError(f"unexpected GATHER output shape: {graph.tensors[result].shape}")

        values = tensor(f"shared-position/query-{gathers}", [batch_heads, FRAMES, 1, ALIGNED_DEPTH])
        reshape = schema.ReshapeOptionsT()
        reshape.newShape = [batch_heads, FRAMES, 1, RELATIVE_POSITIONS]
        replacement.append(op(builtin.RESHAPE,
                              [params, int_constant(f"shared-position/shape-{gathers}", reshape.newShape,
                                                    [len(reshape.newShape)])],
                              values, schema.BuiltinOptions.ReshapeOptions, reshape))

        if ALIGNED_DEPTH == RELATIVE_POSITIONS:
            padded = values
        else:
            padded = tensor(f"shared-position/padded-{gathers}", [batch_heads, FRAMES, 1, ALIGNED_DEPTH])
            pad = schema.PadOptionsT()
            replacement.append(op(builtin.PAD,
                                  [values, int_constant(f"shared-position/pad-{gathers}",
                                                        [0, 0, 0, 0, 0, 0, 0, ALIGNED_DEPTH - RELATIVE_POSITIONS],
                                                        [4, 2])],
                                  padded, schema.BuiltinOptions.PadOptions, pad))

        projected = tensor(f"shared-position/projected-{gathers}",
                            [batch_heads, FRAMES, 1, FRAMES])
        replacement.append(op(builtin.BATCH_MATMUL, [padded, casted_matrix], projected,
                              schema.BuiltinOptions.BatchMatMulOptions,
                              schema.BatchMatMulOptionsT()))
        out_reshape = schema.ReshapeOptionsT()
        out_reshape.newShape = [batch, HEADS, FRAMES * FRAMES]
        replacement.append(op(builtin.RESHAPE,
                              [projected, int_constant(f"shared-position/out-shape-{gathers}",
                                                       out_reshape.newShape, [3])],
                              result, schema.BuiltinOptions.ReshapeOptions, out_reshape))
        gathers += 1

    if gathers == 0:
        raise ValueError(f"no positional GATHER operations found in {src}")
    graph.operators = replacement
    builder = flatbuffers.Builder(0)
    builder.Finish(model.Pack(builder), file_identifier=b"TFL3")
    dst.write_bytes(builder.Output())
    print(f"{dst}: external {MATRIX_NAME}, replaced {gathers} GATHER operations")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("source", type=Path)
    parser.add_argument("destination", type=Path)
    parser.add_argument("matrix", type=Path)
    args = parser.parse_args()
    if not args.matrix.exists():
        make_matrix(args.matrix)
    export(args.source, args.destination)


if __name__ == "__main__":
    main()
