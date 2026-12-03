#!/usr/bin/env python3
"""Exercise the decoder's production scratch-frame helpers against the pinned FFmpeg on the host."""

import argparse
import os
import platform
from pathlib import Path
import re
import subprocess
import tempfile


ROOT = Path(__file__).resolve().parents[1]

HEADERS = r"""
#include <array>
#include <cassert>
#include <cstddef>
#include <cstdint>
#include <stdexcept>
#include <utility>

extern "C" {
#include <libavutil/frame.h>
#include <libavutil/pixfmt.h>
}

void check(bool condition, const char* message) {
    if (!condition) throw std::runtime_error(message);
}
"""

REPLAY = r"""
int main() {
    AVFrame* slot = nullptr;
    auto* frame = prepareVideoScratch(slot, AV_PIX_FMT_YUV420P, 120, 96, "allocate");
    assert(frame == slot && av_frame_is_writable(frame));
    auto* pixels = frame->buf[0];
    auto* chroma = frame->data[1];
    assert(chroma && reinterpret_cast<uintptr_t>(frame->data[0]) % kConversionAlignment == 0);
    frame->data[0][0] = 37;
    assert(av_frame_new_side_data(frame, AV_FRAME_DATA_CONTENT_LIGHT_LEVEL, 8));
    frame->color_trc = AVCOL_TRC_BT709;

    frame = prepareVideoScratch(slot, AV_PIX_FMT_YUV420P, 120, 96, "reuse");
    assert(frame->buf[0] == pixels && frame->data[1] == chroma && frame->data[0][0] == 37);
    assert(frame->nb_side_data == 0 && frame->color_trc == AVCOL_TRC_UNSPECIFIED);

    auto* held = av_buffer_ref(frame->buf[0]);
    assert(held && !av_frame_is_writable(frame));
    frame = prepareVideoScratch(slot, AV_PIX_FMT_YUV420P, 120, 96, "no alias");
    assert(frame->buf[0]->data != held->data && held->data[0] == 37 && av_frame_is_writable(frame));
    av_buffer_unref(&held);

    frame = prepareVideoScratch(slot, AV_PIX_FMT_YUV420P, 320, 160, "resize");
    assert(frame->width == 320 && frame->height == 160 && frame->linesize[0] >= 320);
    assert(frame->data[1] && frame->data[2]);

    frame = prepareVideoScratch(slot, AV_PIX_FMT_RGBA, 320, 160, "change format");
    assert(frame->format == AV_PIX_FMT_RGBA && frame->linesize[0] >= 320 * 4 && !frame->data[1]);
    av_frame_free(&slot);
    assert(!slot);
}
"""


def replay_source():
    """Build a translation unit with the decoder's own helper bodies and alignment constant."""
    decoder = (ROOT / "native/media-decoder/media_decoder.cpp").read_text()
    alignment = re.search(r"^constexpr int kConversionAlignment = \d+;$", decoder, re.MULTILINE)
    if not alignment:
        raise ValueError("Missing decoder conversion alignment")
    start = decoder.index("void resetVideoScratchProperties(")
    end = decoder.index("/** Convert one validated video frame", start)
    return "\n".join((HEADERS, alignment[0], decoder[start:end], REPLAY))


def main():
    """Compile and execute the replay with AddressSanitizer enabled."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ffmpeg_source", type=Path, help="configured pinned FFmpeg tree with libavutil.a built")
    args = parser.parse_args()
    ffmpeg = args.ffmpeg_source.resolve()
    library = ffmpeg / "libavutil/libavutil.a"
    if not library.is_file():
        parser.error(f"Missing configured FFmpeg library: {library}")
    system_libraries = ["-framework", "CoreFoundation"] if platform.system() == "Darwin" else ["-pthread", "-lm"]
    with tempfile.TemporaryDirectory(prefix="media-video-scratch-") as temporary:
        work = Path(temporary)
        source = work / "video_scratch.cpp"
        source.write_text(replay_source())
        binary = work / "video_scratch"
        subprocess.run(
            [
                os.environ.get("CXX", "clang++"),
                "-std=c++17",
                "-fsanitize=address",
                "-idirafter",
                str(ffmpeg),
                str(source),
                str(library),
                *system_libraries,
                "-o",
                str(binary),
            ],
            check=True,
        )
        subprocess.run([str(binary)], check=True)
    print("Video scratch reuse, metadata reset, writable ownership, resize and format change passed.")


if __name__ == "__main__":
    main()
