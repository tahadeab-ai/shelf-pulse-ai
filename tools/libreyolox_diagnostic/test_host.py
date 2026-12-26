"""Dependency-free golden pixels for the isolated host-only adapter.
Expected tensors were independently rendered using LibreYOLO's PIL RGB
BILINEAR 416 BGR preprocessing, Pillow 13.0.0; SHA covers float32 LE CHW.
No models, package installs, images from datasets, or network requests.
"""
from hashlib import sha256
from pathlib import Path
import struct
import subprocess
import sys
import tempfile

CASES = [
    (416,416,3,0,"1880a0f704c2f303b9f0be63ebe95b27c840804801ff3aae46738b2eb1d376f5"),
    (503,271,4,11,"c0f9b5f0963712ab38f30053fbec342dab366178e9766441a54224ff487bb415"),
    (223,499,3,5,"d3c73961f1ec0d60c17d8ee810614e2c1a58154b24a351f02b71ccfe0ec593db"),
    (159,97,4,2,"87da69c813502c532947e890f3f5f0ae2ee011007a419dfa3a953d40d20d7d9d"),
    (2000,1,3,1,"b5231058953c70f4c0972585159e8418babd0b6194f7c92803ef921943b56a5c"),
    (1,2000,4,3,"db1ddf2ec95366cc7f641ef60cbb27959aa9dcdc2c989d4efba14ab51d3b933e"),
    (487,833,3,0,"76321a97810179de6fc17f85e3bc2babe212b87444b9eaee77ccc34aa20428e2"),
    (416,31,4,7,"1a18d060ac4f2ccd75bca723f890835f78098dcf6b39a5806fd2d1810d516d6b"),
]

def input_bytes(w, h, channels, padding):
    stride = w * channels + padding
    raw = bytearray([237]) * (h * stride)
    for y in range(h):
        for x in range(w):
            i = y * stride + x * channels
            raw[i:i+3] = bytes(((3*x+y)%256, (2*y+x)%256, (x+7*y)%256))
            if channels == 4:
                raw[i+3] = (x+y)%256
    return bytes(raw), stride

def main():
    if sys.byteorder != "little" or struct.calcsize("f") != 4:
        raise RuntimeError("Golden diagnostic requires a little-endian FP32 host")
    source = Path(__file__).with_name("adapter.cpp")
    with tempfile.TemporaryDirectory(prefix="shelfpulse-libreyolox-") as work:
        binary = Path(work) / "adapter"
        subprocess.run(["g++", "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror", "-pedantic", str(source), "-o", str(binary)], check=True)
        subprocess.run([str(binary)], check=True)
        for w,h,c,pad,expected in CASES:
            raw, stride = input_bytes(w,h,c,pad)
            actual = subprocess.check_output([str(binary),str(w),str(h),str(c),str(stride)],input=raw,timeout=15)
            assert len(actual) == 3*416*416*4
            digest = sha256(actual).hexdigest()
            assert digest == expected, (w,h,c,pad,digest,expected)
            print(f"PASS {w}x{h} C={c} stride={stride}: {digest}")
        print("PASS: eight exact native-preprocessing golden tensors")
if __name__ == "__main__":
    main()
