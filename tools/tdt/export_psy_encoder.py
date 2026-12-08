#!/usr/bin/env python3
"""Export the adapted TranscribePsy EU encoder for Tensor G4 compiler probes."""
import argparse
import sys
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checkpoint", type=Path, help="directory with the extracted EU .nemo checkpoint")
    parser.add_argument("adapters", type=Path, help="EU adapters.safetensors")
    parser.add_argument("reference_scripts", type=Path, help="directory with the upstream converters")
    parser.add_argument("output", type=Path)
    parser.add_argument("--mel-frames", type=int, default=504)
    parser.add_argument("--layers-per-stage", type=int, default=24)
    parser.add_argument("--separate-files", action="store_true", help="write one TFLite file per stage into output")
    args = parser.parse_args()
    if args.mel_frames < 8 or args.layers_per_stage < 1:
        parser.error("Use at least eight mel frames and one encoder layer")

    import litert_torch
    import torch
    import yaml
    from torch import nn
    from transformers import ParakeetForTDT

    sys.path.insert(0, str(args.reference_scripts.resolve()))
    from convert_nemo_to_hf import (
        convert_encoder_config,
        convert_tdt_config,
        load_and_convert_tdt_state_dict,
    )
    from inference import ADAPTER_LAYERS, attach_adapters

    class ChannelNorm(nn.LayerNorm):
        def forward(self, inputs):
            return super().forward(inputs.transpose(1, 2)).transpose(1, 2)

    class ExportGelu(nn.Module):
        def forward(self, x):
            # Express the tanh approximation with sigmoid to avoid the
            # StableHLO FMA form emitted by JAX for GELU.
            return x * torch.sigmoid(1.5957691216 * (x + 0.044715 * x * x * x))

    class Stage(nn.Module):
        def __init__(self, encoder, start, end):
            super().__init__()
            self.layers = encoder.layers[start:end]
            self.subsampling = encoder.subsampling if start == 0 else None
            self.positions = encoder.encode_positions
            self.input_scale = encoder.input_scale

        def forward(self, data):
            if self.subsampling is not None:
                data = self.subsampling(data, None) * self.input_scale
            positions = self.positions(data)
            for layer in self.layers:
                data = layer(data, position_embeddings=positions)
            return data

    torch.set_num_threads(4)
    nemo_config = yaml.safe_load((args.checkpoint / "model_config.yaml").read_text())
    encoder_config = convert_encoder_config(nemo_config)
    nemo_encoder = nemo_config["encoder"]
    if nemo_encoder["conv_norm_type"] != "layer_norm":
        raise ValueError("Expected the TranscribePsy EU checkpoint with channel LayerNorm")
    encoder_config.intermediate_size = nemo_encoder["d_model"] * nemo_encoder["ff_expansion_factor"]
    model_config = convert_tdt_config(nemo_config, encoder_config)
    with torch.device("meta"):
        model = ParakeetForTDT(model_config)
        for layer in model.encoder.layers:
            layer.conv.norm = ChannelNorm(encoder_config.hidden_size)
    state_dict = load_and_convert_tdt_state_dict(
        {"model_weights": args.checkpoint / "model_weights.ckpt"}, model_config.vocab_size
    )
    model.load_state_dict(state_dict, strict=True, assign=True)
    model.encoder.encode_positions = type(model.encoder.encode_positions)(encoder_config)
    model.eval()
    attach_adapters(model, str(args.adapters), "cpu", torch.float32)

    with torch.no_grad():
        mel = torch.randn(
            (1, args.mel_frames, encoder_config.num_mel_bins),
            generator=torch.Generator().manual_seed(7),
        )
        exact = model.encoder(input_features=mel).last_hidden_state
        for index, adapter in zip(ADAPTER_LAYERS, model._adapters, strict=True):
            model.encoder.layers[index].add_module("language_adapter", adapter)
            adapter.act = ExportGelu()
        approximate = model.encoder(input_features=mel).last_hidden_state
        print(f"GELU approximation max abs diff: {(exact - approximate).abs().max().item():.6g}", flush=True)

        state = mel
        converter = litert_torch
        width = args.layers_per_stage
        if args.separate_files:
            args.output.mkdir(parents=True, exist_ok=True)
        for index, start in enumerate(range(0, len(model.encoder.layers), width)):
            stage = Stage(model.encoder, start, start + width).eval()
            if args.separate_files:
                edge = litert_torch.convert(stage, (state,), lightweight_conversion=True, runtime_constant_folding=False)
                edge.export(str(args.output / f"stage-{index}.tflite"))
            else:
                converter = converter.signature(f"stage_{index}", stage, (state,))
            state = stage(state)
        torch.testing.assert_close(state, approximate)
        if not args.separate_files:
            converter.convert(lightweight_conversion=True, runtime_constant_folding=False).export(str(args.output))


if __name__ == "__main__":
    main()
