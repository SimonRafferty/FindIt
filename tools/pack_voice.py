"""Packs the voices for the devices into data/voice, from which make_package.py makes the "voice" part.

    python tools/pack_voice.py clips     (needs numpy and av: data/voice-work/opus-tool/venv)
    python tools/pack_voice.py models    (needs numpy and onnx)

clips: the sound made by make_voice.py for all of its SPEAKERS, as Opus, read by ClipBook.kt.
models: Kokoro and Cori with their weights in 8 bits. When a model is opened the weights are turned back into ordinary numbers once,
so it runs as fast as the published one; the usual int8 models calculate with the small numbers, which took three times as long.
Of the 54 speakers in Kokoro only SPEAKERS stay, in that order: Speaker.kt counts on it.
Python because the tools for these files are, and it only runs on the PC.
"""
import json
import re
import shutil
import struct
import sys
from pathlib import Path

import numpy as np

APP = Path(__file__).resolve().parents[1]
OUT = APP.parent / "data/voice"
WORK = APP.parent / "data/voice-work"
FIRST, COUNT = 20, 8  # alice to lewis, as in make_voice.py
VOICES = ["alice", "emma", "isabella", "lily", "daniel", "fable", "george", "lewis"]
STYLE = 510 * 256  # numbers for each speaker
RATE = 24000
BITS = 24000  # a second
LOUD = 0.12  # of the voiced parts, for all alike


def opus(samples):
    """(sound as [length, packet]..., samples at 48 kHz to leave out at the beginning)"""
    import av
    c = av.CodecContext.create("libopus", "w")
    c.sample_rate, c.layout, c.format, c.bit_rate = RATE, "mono", "s16", BITS
    c.options = {"application": "audio", "vbr": "on", "frame_duration": "20", "compression_level": "10"}
    c.open()
    skip = struct.unpack("<H", bytes(c.extradata)[10:12])[0]
    n = c.frame_size
    whole = (len(samples) + skip + n) // n * n
    x = np.zeros(whole, dtype=np.int16)
    x[:len(samples)] = (np.clip(samples, -0.98, 0.98) * 32767).astype(np.int16)
    packets = []
    for i in range(0, whole, n):
        f = av.AudioFrame.from_ndarray(x[None, i:i + n], format="s16", layout="mono")
        f.sample_rate, f.pts = RATE, i
        packets += c.encode(f)
    packets += c.encode(None)
    return b"".join(struct.pack(">H", p.size) + bytes(p) for p in packets if p.size), skip


def rms(x):
    v = x[np.abs(x) > 0.02]
    return float(np.sqrt(np.mean(v ** 2)))


def clips():
    folder = OUT / "clips"
    folder.mkdir(parents=True, exist_ok=True)
    rows = {r.split("\t")[0] for r in (APP / "guidance/build/clips.tsv").read_text(encoding="utf8").splitlines() if r}
    for voice in VOICES:
        made = {}
        for file in sorted((WORK / "british" / voice).glob("made*.json")):
            made.update(json.loads(file.read_text(encoding="utf8")))
        if missing := rows - made.keys():
            sys.exit(f"{voice}: {len(missing)} sentences haven't been made")
        sounds = {key: np.load(WORK / "british" / voice / (re.sub(r"\W+", "-", key) + ".npy")) for key in made}
        # One factor for all pieces of sentences, so that they fit together. The hands-free questions are each made as loud.
        gain = round(LOUD / rms(np.concatenate([sounds[k] for k in rows])), 3)
        index, data = [], bytearray()
        for key, x in sounds.items():
            packed, skip = opus(x * (gain if key in rows else LOUD / rms(x)))
            index.append(f"{key}\t{len(data)}\t{len(x)}\t{len(packed)}")
            data += packed
        for name, content in ((f"{voice}.bin", bytes(data)), (f"{voice}.tsv", ("\n".join([f"FindIt clips 2\t{RATE}\t{gain}\t{skip}"] + index) + "\n").encode())):
            (folder / name).unlink(missing_ok=True)  # an earlier package may share the file (hard links)
            (folder / name).write_bytes(content)
        print(f"{voice}: {len(sounds)} clips, {sum(map(len, sounds.values())) / RATE / 60:.1f} minutes, {len(data) / 1e6:.1f} MB, gain {gain}", flush=True)


def small(source, target, properties=()):
    import onnx
    from onnx import TensorProto, helper, numpy_helper
    m = onnx.load(source)
    weights, nodes = [], []
    for t in m.graph.initializer:
        a = numpy_helper.to_array(t)
        if a.dtype != np.float32 or a.size < 2048:
            weights.append(t)
            continue
        # One factor for each row along the longest side, where the rows are long enough to be worth it.
        axis = max(range(a.ndim), key=lambda i: a.shape[i] if a.size / a.shape[i] >= 32 else 0) if a.ndim > 1 else None
        rest = tuple(i for i in range(a.ndim) if i != axis) if axis is not None else None
        top = np.abs(a).max(axis=rest, keepdims=axis is not None) / 127
        top = np.where(top == 0, 1, top).astype(np.float32)
        weights += [numpy_helper.from_array(np.clip(np.round(a / top), -127, 127).astype(np.int8), t.name + "_q"), numpy_helper.from_array(top, t.name + "_k")]
        nodes += [helper.make_node("Cast", [t.name + "_q"], [t.name + "_f"], to=TensorProto.FLOAT), helper.make_node("Mul", [t.name + "_f", t.name + "_k"], [t.name])]
    nodes += list(m.graph.node)
    del m.graph.node[:], m.graph.initializer[:]
    m.graph.node.extend(nodes)
    m.graph.initializer.extend(weights)
    for p in m.metadata_props:
        p.value = dict(properties).get(p.key, p.value)
    target.unlink(missing_ok=True)
    onnx.save(m, target)
    print(f"{target.name}: {source.stat().st_size / 1e6:.0f} -> {target.stat().st_size / 1e6:.0f} MB", flush=True)


def models():
    full, k = WORK / "full/kokoro", OUT / "kokoro"
    k.mkdir(parents=True, exist_ok=True)
    small(full / "model.onnx", k / "model.onnx", {"n_speakers": str(COUNT), "speaker_names": ",".join(VOICES),
                                                  "id2speaker": ",".join(f"{i}->{v}" for i, v in enumerate(VOICES)), "speaker2id": ",".join(f"{v}->{i}" for i, v in enumerate(VOICES))})
    small(WORK / "full/female.onnx", OUT / "female.onnx")
    styles = np.fromfile(full / "voices.bin", dtype=np.float32).reshape(-1, STYLE)
    (k / "voices.bin").unlink(missing_ok=True)
    styles[FIRST:FIRST + COUNT].tofile(k / "voices.bin")
    for name in ("tokens.txt", "LICENSE", "lexicon-gb-en.txt"):
        (k / name).unlink(missing_ok=True)
        shutil.copyfile(full / name, k / name)


if __name__ == "__main__":
    {"clips": clips, "models": models}[sys.argv[1]]()
