#!/usr/bin/env python3
"""Export GigaAM-v4 CTC E2E with its log-mel front end for Tensor G4 AOT."""

import argparse
from pathlib import Path
import litert_torch
import torch
import gigaam
from gigaam.encoder import RoPETable, ZapformerAttention
from torch import nn
from torch.nn import functional as F

SAMPLES = 22 * 16_000
FFT = 320
HOP = 160
FRAMES = (SAMPLES - FFT) // HOP + 1
ENCODED = (FRAMES + 3) // 4
PADDED = (ENCODED + 1) // 2 * 2

class AcousticStage(torch.nn.Module):
    def __init__(self, model, stage):
        super().__init__()
        encoder = model.encoder
        self.stage = stage
        self.stack = encoder.encoder.encoders[stage]
        self.step = encoder.downsampling_factor[stage]
        qdim = encoder.qdims[stage]
        tables = encoder.encoder.rope_bank.tables
        rope = tables[RoPETable.key(qdim, encoder.max_seq_len)]
        self.register_buffer('cos', rope.cos[:, :, :PADDED // self.step].clone())
        self.register_buffer('sin', rope.sin[:, :, :PADDED // self.step].clone())
        chunk = -1 if encoder.dual_mode else encoder.chunk_size
        window = encoder._context_modes[chunk] if encoder.dual_mode else encoder.window_size
        self.chunk = int(chunk)
        self.register_buffer('allowed', encoder._allowed(PADDED, torch.device('cpu'), chunk, window)[::self.step, ::self.step].clone())
        if stage == 0:
            # A strided convolution with the periodic Hann window implements the
            # original center=False STFT. Keep spectrum and mel filters on TPU.
            self.frontend = encoder.encoder_embed
            mel = model.preprocessor.featurizer[0]
            t = torch.arange(FFT, dtype=torch.float64)
            angle = 2 * torch.pi / FFT * t[:, None] * t[:FFT // 2 + 1]
            coeff = torch.cat((angle.cos(), -angle.sin()), dim=1).T
            self.register_buffer('dft', (coeff * mel.spectrogram.window).float().unsqueeze(1))
            self.register_buffer('mel', mel.mel_scale.fb.clone())
        if stage == 2:
            self.norm = encoder.encoder.out_norm
            self.head = model.heads['e2e'].decoder_layers[0]

    def forward(self, data, frames):
        if self.stage == 0:
            spectrum = F.conv1d(data[:, None, :], self.dft, stride=HOP).transpose(1, 2)
            real, imag = spectrum.chunk(2, dim=-1)
            features = (((real.square() + imag.square()) @ self.mel).clamp(1e-9, 1e9)).log()
            data, _ = self.frontend(features, frames)
            data = F.pad(data, (0, 0, 0, PADDED - ENCODED))
        valid = torch.arange(PADDED)[None] < ((frames + 3) // 4)[:, None]
        if self.step > 1:
            data = data * valid.unsqueeze(-1)
        packed = data.reshape(1, PADDED // self.step, -1)
        hidden = self.stack(packed, self.cos, self.sin, valid[:, ::self.step],
                            self.allowed, chunk_size=self.chunk // self.step if self.chunk > 0 else self.chunk)
        hidden = hidden.reshape_as(data)
        if self.stage == 2:
            return F.linear(self.norm(hidden[:, :ENCODED]), self.head.weight[..., 0], self.head.bias)
        return hidden

class GigaAm(nn.Module):
    def __init__(self, base):
        super().__init__()
        self.stages = nn.ModuleList(AcousticStage(base, i) for i in range(3))

    def forward(self, waveform, waveform_frames):
        values = waveform
        for stage in self.stages:
            values = stage(values, waveform_frames)
        return values

def apply_rope_gpu(x, cos, sin):
    """Keep the rotary tensors at rank four for the LiteRT OpenCL delegate."""
    batch, heads, time, depth = x.shape
    pairs = x.reshape(batch, heads * time, depth // 2, 2)
    real, imag = pairs.split(1, dim=-1)
    cos = cos.expand(batch, heads, time, depth // 2).reshape(batch, heads * time, depth // 2, 1)
    sin = sin.expand_as(cos.reshape(batch, heads, time, depth // 2)).reshape_as(cos)
    rotated = torch.cat((real * cos - imag * sin, real * sin + imag * cos), dim=-1)
    return rotated.reshape_as(x)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checkpoint_dir", type=Path, help="directory containing v4_ctc.ckpt")
    parser.add_argument("destination", type=Path)
    parser.add_argument("--gpu-friendly", action="store_true")
    args = parser.parse_args()
    torch.set_num_threads(4)
    if args.gpu_friendly:
        from gigaam import encoder
        encoder.apply_rope = apply_rope_gpu
    model = gigaam.load_model("v4_ctc", device="cpu", download_root=str(args.checkpoint_dir))
    # Export an explicit matmul and softmax for the LiteRT compiler.
    for module in model.encoder.modules():
        if isinstance(module, ZapformerAttention):
            module.torch_sdpa_attn = False
    with torch.no_grad():
        inputs = (torch.zeros(1, SAMPLES), torch.tensor([FRAMES], dtype=torch.int32))
        edge = litert_torch.convert(
            GigaAm(model).eval(),
            inputs,
            lightweight_conversion=True,
            runtime_constant_folding=False,
        )
        edge.export(str(args.destination))


if __name__ == "__main__":
    main()
