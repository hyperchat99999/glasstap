"""Writes res/raw/silence.wav (1.5 s of digital silence) and res/raw/tone.wav (1 s of a faint 440 Hz tone,
whole cycles so it loops without a click). 44.1 kHz, 16-bit mono PCM."""
import math
import os
import struct
import sys
import wave

RATE = 44100
out = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "res", "raw")
os.makedirs(out, exist_ok=True)


def write(name, samples):
    with wave.open(os.path.join(out, name), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(RATE)
        w.writeframes(b"".join(struct.pack("<h", s) for s in samples))


write("silence.wav", [0] * int(RATE * 1.5))
amp = int(32767 * 0.02)  # about -34 dBFS: a faint hum at normal volume
write("tone.wav", [int(amp * math.sin(2 * math.pi * 440 * i / RATE)) for i in range(RATE)])
print("wrote", os.path.normpath(out), file=sys.stderr)
