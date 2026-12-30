"""Rebuild guided test resources with Python 3.12, kaldifst 1.9.2 and FFmpeg/libopus.
Input directory contains the original Vosk small-fa-0.42 ZIP and Benji PCM16 mono masters.
"""
import argparse
from hashlib import sha256
from pathlib import Path
import struct
import subprocess
import tempfile
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

import kaldifst

MODEL = "vosk-model-small-fa-0.42"
SHA = "977cb5faa538f3a835ccfd35f5f6d8284b5c450b89c700b9bd4736b66536ad46"
WORDS = "<eps> صفر یک دو سه چهار پنج شش هفت هشت نه یه [unk]".split()


def digit_graph(graph):
    # The source ngram graph embeds its input and output OpenFst symbol tables.
    # Preserve the output IDs used by HCLr. Vosk builds the decoding grammar at runtime.
    magic = bytes.fromhex("74 fb b2 7e")
    assert graph.count(magic) == 2
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "symbols"
        path.write_bytes(graph[graph.rindex(magic):])
        source = kaldifst.SymbolTable.read(str(path))
        labels = {source.find(word): word for word in WORDS}
        assert labels[0] == "<eps>" and min(labels) == 0 and len(labels) == len(WORDS)
        table = kaldifst.SymbolTable("digits")
        for key in sorted(labels):
            table.add_symbol(labels[key], key)
        fst = kaldifst.compile("".join(f"0 0 {key}\n" for key in sorted(labels) if key) + "0\n", acceptor=True)
        fst.output_symbols = table
        fst.write(str(path))
        return path.read_bytes()


def model(source, target):
    if sha256(source.read_bytes()).hexdigest() != SHA:
        raise ValueError("Use the original Vosk Persian small 0.42 archive")
    with ZipFile(source) as src, ZipFile(target, "w") as dst:
        for name in sorted(src.namelist()):
            if name.endswith("/") or "/test/" in name:
                continue
            data = src.read(name)
            if name.endswith("/Gr.fst"):
                data = digit_graph(data)
            dst.writestr(ZipInfo(name), data, compress_type=ZIP_DEFLATED, compresslevel=9)


def voice(source, target, rate, frames):
    assert source.stat().st_size == frames * rate // 25
    ogg = subprocess.check_output([
        "ffmpeg", "-v", "error", "-f", "s16le", "-ar", str(rate), "-ac", "1",
        "-i", str(source), "-c:a", "libopus", "-b:a", "40k", "-frame_duration", "20",
        "-f", "ogg", "-",
    ])
    # Keep Opus packets and pre-skip. Omit container metadata, page indices and padding.
    pos, packets, packet = 0, [], bytearray()
    while pos < len(ogg):
        assert ogg[pos:pos+4] == b"OggS"
        sizes = ogg[pos+27:pos+27+ogg[pos+26]]
        pos += 27 + len(sizes)
        for size in sizes:
            packet.extend(ogg[pos:pos+size])
            pos += size
            if size < 255:
                packets.append(bytes(packet))
                packet.clear()
    assert packets[0].startswith(b"OpusHead") and packets[1].startswith(b"OpusTags")
    skip = struct.unpack_from("<H", packets[0], 10)[0]
    assert 0 < skip < 960 and len(packets) == frames + 3
    with target.open("wb") as stream:
        stream.write(struct.pack(">HH", frames, skip))
        for packet in packets[2:]:
            stream.write(struct.pack(">H", len(packet)))
            stream.write(packet)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("masters", type=Path)
    args = parser.parse_args()
    main = Path(__file__).resolve().parents[1] / "app/src/main"
    models = Path(__file__).resolve().parents[1] / "models"
    models.mkdir(exist_ok=True)
    model(args.masters / (MODEL + ".zip"), models / "vosk-fa-digits-0.42-v1.zip")
    for clip, rate, frames in [("digits", 16000, 640), ("retry", 16000, 150),
                               ("success", 48000, 240), ("unclear", 48000, 110), ("wrong", 48000, 120)]:
        voice(args.masters / f"benji_{clip}.pcm", main / f"res/raw/benji_{clip}.bin", rate, frames)
