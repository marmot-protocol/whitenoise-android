# Dictation boundary fixtures

Synthetic speech, signed 16-bit little-endian PCM, mono, 16 kHz.
Both fixtures start with the same original test text and cross the 15-second
dictation boundary. One continues the sentence; the other has a genuine
sentence ending followed by a short pause. The exact expected transcripts are
in `ContextEdgesPairedDeviceTest`.

The opt-in test uses the real Android recognition provider; it never sends a
message or records the microphone.
